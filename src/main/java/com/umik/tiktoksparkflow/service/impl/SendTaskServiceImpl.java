package com.umik.tiktoksparkflow.service.impl;

import com.umik.tiktoksparkflow.browser.BrowserRuntime;
import com.umik.tiktoksparkflow.browser.TiktokCreatorClient;
import com.umik.tiktoksparkflow.browser.SingleUserProfileGuard;
import com.umik.tiktoksparkflow.config.TiktokSenderConfiguration;
import com.umik.tiktoksparkflow.dto.BulkSendCommand;
import com.umik.tiktoksparkflow.entity.SendHistoryRecordEntity;
import com.umik.tiktoksparkflow.entity.SendTaskEntity;
import com.umik.tiktoksparkflow.entity.SendTaskItemEntity;
import com.umik.tiktoksparkflow.vo.SendTaskItemVO;
import com.umik.tiktoksparkflow.enums.SendTaskItemStatus;
import com.umik.tiktoksparkflow.vo.SendTaskVO;
import com.umik.tiktoksparkflow.vo.SendTaskPage;
import com.umik.tiktoksparkflow.enums.SendTaskStatus;
import com.umik.tiktoksparkflow.exception.LoginRequiredException;
import com.umik.tiktoksparkflow.exception.RiskVerificationRequiredException;
import com.umik.tiktoksparkflow.mapper.FriendSelectionMapper;
import com.umik.tiktoksparkflow.mapper.FriendListMapper;
import com.umik.tiktoksparkflow.enums.ConversationType;
import com.umik.tiktoksparkflow.mapper.SendHistoryMapper;
import com.umik.tiktoksparkflow.service.SendTaskService;
import com.umik.tiktoksparkflow.service.RuntimeSettingsService;
import com.umik.tiktoksparkflow.service.LoginExpiryEmailNotifier;
import com.umik.tiktoksparkflow.mapper.SendTaskMapper;
import com.umik.tiktoksparkflow.utils.Gmt8Time;
import com.umik.tiktoksparkflow.utils.SendReceiptParser;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
public class SendTaskServiceImpl implements SendTaskService, DisposableBean {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SendTaskServiceImpl.class);
    private final Map<String, String> unrecordedDates = new LinkedHashMap<>();
    private static final DateTimeFormatter TASK_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final TiktokSenderConfiguration configuration;
    private final SendReceiptParser receiptParser;
    private final SingleUserProfileGuard profileGuard;
    private final BrowserRuntime browserRuntime;
    private final FriendSelectionMapper selectionMapper;
    private final FriendListMapper friendListMapper;
    private final SendTaskMapper taskMapper;
    private final SendHistoryMapper historyMapper;
    private final RuntimeSettingsService runtimeSettingsService;
    private final LoginExpiryEmailNotifier loginExpiryEmailNotifier;
    private final ZoneId zoneId;
    // Guard all indexes with tasks. Never acquire a state lock while holding this lock.
    private final Map<String, TaskState> tasks = new LinkedHashMap<>();
    private final Map<String, SendTaskPage.Summary> summaries = new LinkedHashMap<>();
    private final List<String> chronological = new ArrayList<>();
    private final Map<String, TaskState> unsaved = new LinkedHashMap<>();
    private final LinkedHashMap<String, TaskState> recent = new LinkedHashMap<>();
    private final ExecutorService taskThread = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "tiktok-send-task");
        thread.setDaemon(false);
        return thread;
    });

    public SendTaskServiceImpl(
            TiktokSenderConfiguration configuration,
            SendReceiptParser receiptParser,
            SingleUserProfileGuard profileGuard,
            BrowserRuntime browserRuntime,
            FriendSelectionMapper selectionMapper,
            FriendListMapper friendListMapper,
            SendTaskMapper taskMapper,
            SendHistoryMapper historyMapper,
            RuntimeSettingsService runtimeSettingsService,
            LoginExpiryEmailNotifier loginExpiryEmailNotifier
    ) {
        this.configuration = configuration;
        this.receiptParser = receiptParser;
        this.profileGuard = profileGuard;
        this.browserRuntime = browserRuntime;
        this.selectionMapper = selectionMapper;
        this.friendListMapper = friendListMapper;
        this.taskMapper = taskMapper;
        this.historyMapper = historyMapper;
        this.runtimeSettingsService = runtimeSettingsService;
        this.loginExpiryEmailNotifier = loginExpiryEmailNotifier;
        this.zoneId = ZoneId.of(configuration.getTimeZone());
    }

    @PostConstruct
    public void restoreTasks() {
        List<String> pending = new ArrayList<>();
        for (SendTaskEntity entity : taskMapper.loadAll()) {
            TaskState state = TaskState.from(entity);
            for (var result : state.results) {
                if (result.status() == SendTaskItemStatus.SENT_RECORD_FAILED) {
                    rememberUnrecorded(result.targetNickname(), result.completedAt());
                }
            }
            if (isActive(state.status) && state.cancelRequested) {
                finishCancelled(state);
            } else if (isActive(state.status)) {
                state.status = SendTaskStatus.PENDING;
                state.currentTarget = "";
                state.detail = "服务重启后继续执行未完成任务";
                persist(state);
                pending.add(state.taskId);
            } else {
                publish(state, true);
            }
        }
        chronological.sort(Comparator.comparing(id -> summaries.get(id).createdAt()));
        // Load all fallback deduplication records before starting any recovered task.
        pending.forEach(this::submit);
    }

    @Override
    public SendTaskVO create(BulkSendCommand command) {
        List<String> targets = orderByConversationType(selectionMapper.load().selectedFriends());
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("尚未配置需要处理的好友");
        }
        return create(command, targets, "任务已经创建，等待执行");
    }

    @Override
    public SendTaskVO get(String taskId) {
        return snapshot(requireTask(taskId));
    }

    @Override
    public List<SendTaskVO> list() {
        List<String> ids;
        synchronized (tasks) {
            ids = new ArrayList<>(chronological);
        }
        java.util.Collections.reverse(ids);
        return ids.stream().map(this::get).toList();
    }

    @Override
    public boolean hasActiveTask() {
        synchronized (tasks) {
            return !tasks.isEmpty();
        }
    }

    @Override
    public SendTaskPage page(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new IllegalArgumentException("页码须为正数，每页数量须在 1 到 100 之间");
        }
        synchronized (tasks) {
            int total = chronological.size();
            int end = (int) Math.max(0L, total - (long) (page - 1) * size);
            List<SendTaskPage.Summary> items = new ArrayList<>();
            for (int i = end - 1; i >= Math.max(0, end - size); i--) {
                items.add(summaries.get(chronological.get(i)));
            }
            String waiting = tasks.keySet().stream()
                    .filter(id -> summaries.get(id).status() == SendTaskStatus.WAITING_FOR_VERIFICATION)
                    .findFirst().orElse(null);
            return new SendTaskPage(items, total, !tasks.isEmpty(), waiting);
        }
    }

    @Override
    public SendTaskVO cancel(String taskId) {
        TaskState state = requireTask(taskId);
        synchronized (state) {
            if (isTerminal(state.status)) {
                return state.snapshot();
            }
            state.cancelRequested = true;
            state.notifyAll();
            state.detail = "已请求取消，将在当前好友处理完成后停止";
            persist(state);
            return state.snapshot();
        }
    }

    @Override
    public SendTaskVO retryFailed(String taskId) {
        SendTaskVO source = get(taskId);
        if (!isTerminal(source.status())) throw new IllegalArgumentException("请等待原任务结束后再重试");
        List<String> failedTargets = source.results().stream()
                .filter(result -> result.status() == SendTaskItemStatus.FAILED)
                .map(SendTaskItemVO::targetNickname)
                .distinct()
                .toList();
        if (failedTargets.isEmpty()) {
            throw new IllegalArgumentException("任务中没有可以重试的失败好友");
        }
        return create(
                new BulkSendCommand(source.message(), source.sendMessage()),
                orderByConversationType(failedTargets),
                "失败好友重试任务已经创建");
    }

    private SendTaskVO create(
            BulkSendCommand command,
            List<String> targets,
            String detail
    ) {
        String now = now();
        String taskId = TASK_ID_TIME.format(OffsetDateTime.now(zoneId))
                + "-" + UUID.randomUUID().toString().substring(0, 8);
        TaskState state = TaskState.create(taskId, command, targets, now, detail);
        persist(state);
        SendTaskVO created = snapshot(state);
        submit(taskId);
        return created;
    }

    private void submit(String taskId) {
        TaskState state = requireTask(taskId);
        try {
            taskThread.execute(() -> {
                try {
                    runTask(taskId);
                } catch (RuntimeException error) {
                    abort(state, error);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException error) {
            abort(state, error);
            throw error;
        }
    }

    private void abort(TaskState state, RuntimeException error) {
        log.error("任务 {} 执行异常", state.taskId, error);
        synchronized (state) {
            if (isActive(state.status)) {
                state.status = state.cancelRequested ? SendTaskStatus.CANCELLED : SendTaskStatus.FAILED;
                state.finishedAt = now();
                state.detail = state.cancelRequested ? "任务已取消"
                        : "任务异常终止，请核对发送结果并查看日志：" + error.getClass().getSimpleName();
                state.currentTarget = "";
            }
            try {
                persist(state);
            } catch (RuntimeException saveError) {
                log.error("任务 {} 终止状态保存失败", state.taskId, saveError);
                state.detail += "（状态未保存，重启前请检查任务文件）";
                publish(state, false);
            }
        }
    }

    private void runTask(String taskId) {
        // Always take a task lease. In on-demand mode this is the strict boundary that prevents
        // Chromium from being closed between individual targets; in persistent mode it is a no-op.
        try (BrowserRuntime.TaskSession ignored = browserRuntime.retainForTask()) {
            runTaskWithBrowserSession(taskId);
        }
    }

    private void runTaskWithBrowserSession(String taskId) {
        TaskState state = requireTask(taskId);
        markRunning(state);

        while (true) {
            String target;
            synchronized (state) {
                if (state.cancelRequested) {
                    finishCancelled(state);
                    return;
                }
                if (state.nextTargetIndex < state.targets.size()) {
                    target = state.targets.get(state.nextTargetIndex);
                } else if (state.pendingRetries.isEmpty()) {
                    finishNormally(state);
                    return;
                } else {
                    var next = state.pendingRetries.entrySet().stream().min(Map.Entry.comparingByValue()).orElseThrow();
                    if (next.getValue() > state.retryRound) {
                        state.retryRound = next.getValue();
                        if (state.retryRound == 1) continue;
                        state.detail = "10 秒后开始第 " + state.retryRound + "/2 轮失败补发";
                        persist(state);
                        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                        try {
                            while (!state.cancelRequested && System.nanoTime() < deadline) {
                                state.wait(Math.max(1, (deadline - System.nanoTime()) / 1_000_000));
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            state.cancelRequested = true;
                        }
                        continue;
                    }
                    target = next.getKey();
                }
                state.currentTarget = target;
                state.detail = state.retryRound == 0 ? "正在处理好友：" + target
                        : "第 " + state.retryRound + "/2 轮补发：" + target;
                persist(state);
            }

            if (state.sendMessage
                    && !runtimeSettingsService.get().allowRepeatedSend()
                    && (now().substring(0, 10).equals(unrecordedDates.get(target))
                        || historyMapper.wasSentToday(target))) {
                completeTarget(state, new SendTaskItemVO(
                        target,
                        SendTaskItemStatus.SKIPPED_ALREADY_SENT,
                        "今日已确认发送，本次自动跳过",
                        now()));
                waitBetweenTargets(state);
                continue;
            }

            String sentAt;
            try {
                sentAt = executeTargetWithLoginRecovery(state, target);
            } catch (LoginRequiredException error) {
                failCurrentAndRemainingForLogin(state, error.getMessage());
                return;
            } catch (RuntimeException error) {
                String detail = error.getMessage() == null || error.getMessage().isBlank()
                        ? "处理失败，未返回具体原因"
                        : error.getMessage();
                completeTarget(state, new SendTaskItemVO(
                        target, SendTaskItemStatus.FAILED, detail, now()),
                        state.sendMessage && error instanceof TiktokCreatorClient.RetryableRejection);
                waitBetweenTargets(state);
                continue;
            }
            completeTarget(state, state.sendMessage
                    ? recordConfirmedSend(state, target, sentAt)
                    : new SendTaskItemVO(target, SendTaskItemStatus.SELECTED,
                        TiktokCreatorClient.NATIVE_SPARK.equals(state.message)
                                ? "已核对会话并找到可点击的原生大火花，未发送"
                                : "已选中会话，未发送", now()));
            waitBetweenTargets(state);
        }
    }

    private void rememberUnrecorded(String target, String sentAt) {
        if (sentAt.length() >= 10 && now().startsWith(sentAt.substring(0, 10))) {
            unrecordedDates.put(target, sentAt.substring(0, 10));
        }
    }

    private SendTaskItemVO recordConfirmedSend(TaskState state, String target, String sentAt) {
        try {
            historyMapper.record(new SendHistoryRecordEntity(state.taskId, target, state.message, sentAt));
            return new SendTaskItemVO(target, SendTaskItemStatus.SENT, "抖音已接受发送请求，已记入发送历史", sentAt);
        } catch (RuntimeException error) {
            log.warn("任务 {} 已确认发送，保存历史失败", state.taskId, error);
            rememberUnrecorded(target, sentAt);
            return new SendTaskItemVO(target, SendTaskItemStatus.SENT_RECORD_FAILED,
                    "已确认发送，保存历史失败，请勿重复发送", sentAt);
        }
    }

    private String executeTargetWithLoginRecovery(TaskState state, String target) {
        try {
            return executeTarget(state, target);
        } catch (RiskVerificationRequiredException error) {
            markWaitingForVerification(state);
            if (!waitForLogin()) {
                throw new RiskVerificationRequiredException(
                        "身份验证未在 " + configuration.getLoginTimeout().toMinutes() + " 分钟内完成");
            }
            markRunningAfterVerification(state);
            return executeTarget(state, target);
        } catch (LoginRequiredException error) {
            loginExpiryEmailNotifier.notifyLoginExpired();
            markWaitingForLogin(state);
            boolean restored = waitForLogin();
            if (!restored) {
                throw new LoginRequiredException(
                        "登录失效，并且未在 " + configuration.getLoginTimeout().toMinutes()
                                + " 分钟内恢复登录");
            }
            markRunningAfterLogin(state);
            loginExpiryEmailNotifier.markLoginRecovered();
            return executeTarget(state, target);
        }
    }

    private String executeTarget(TaskState state, String target) {
        try (SingleUserProfileGuard.Lease ignored =
                     profileGuard.acquire(Duration.ofMinutes(1))) {
            return browserRuntime.execute(page -> {
                var cached = friendListMapper.load();
                TiktokCreatorClient creator = new TiktokCreatorClient(
                        page, configuration, receiptParser, cached.friends());
                creator.requireAuthentication();
                creator.selectFriend(target, cached.conversationTypes().getOrDefault(target, ConversationType.FRIEND));
                if (!state.sendMessage) {
                    if (TiktokCreatorClient.NATIVE_SPARK.equals(state.message)) creator.checkSparkPicker();
                    return null;
                }
                creator.sendAndConfirm(state.message);
                return now();
            });
        }
    }

    private List<String> orderByConversationType(List<String> targets) {
        if (targets.size() < 2) return targets;
        var types = friendListMapper.load().conversationTypes();
        return targets.stream()
                .sorted(Comparator.comparingInt(target ->
                        conversationTypeOrder(types.getOrDefault(target, ConversationType.FRIEND))))
                .toList();
    }

    private int conversationTypeOrder(ConversationType type) {
        return type == ConversationType.GROUP ? 1 : 0;
    }

    private boolean waitForLogin() {
        // 任务会话保留 Chromium，资料锁阻止其他发送。只在探测页面时占用浏览器线程，
        // 让登录页的 executeForLogin 能在两次探测之间读取同一个页面的二维码。
        try (SingleUserProfileGuard.Lease ignored = profileGuard.acquire(Duration.ofMinutes(1))) {
            long deadline = System.nanoTime() + configuration.getLoginTimeout().toNanos();
            long nextVisit = System.nanoTime();
            while (System.nanoTime() < deadline) {
                boolean revisit = System.nanoTime() >= nextVisit;
                if (revisit) nextVisit = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                boolean ready = browserRuntime.execute(page -> new TiktokCreatorClient(
                        page, configuration, receiptParser).checkInteractiveLogin(revisit));
                if (ready) return true;
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }
    }

    private void completeTarget(TaskState state, SendTaskItemVO result) {
        completeTarget(state, result, false);
    }

    private void completeTarget(TaskState state, SendTaskItemVO result, boolean retryable) {
        synchronized (state) {
            String target = result.targetNickname();
            state.pendingRetries.remove(target);
            if (retryable && state.retryRound < 2) {
                state.pendingRetries.put(target, state.retryRound + 1);
            }
            if (state.retryRound == 0) {
                state.results.add(result);
                state.nextTargetIndex++;
            } else {
                state.results.set(state.targets.indexOf(target), result);
            }
            state.currentTarget = "";
            state.detail = "已完成 " + state.results.size() + "/" + state.targets.size();
            persist(state);
        }
    }

    private void failCurrentAndRemainingForLogin(TaskState state, String detail) {
        synchronized (state) {
            while (state.nextTargetIndex < state.targets.size()) {
                String target = state.targets.get(state.nextTargetIndex++);
                state.results.add(new SendTaskItemVO(
                        target,
                        SendTaskItemStatus.FAILED,
                        detail,
                        now()));
            }
            state.status = SendTaskStatus.FAILED;
            state.currentTarget = "";
            state.finishedAt = now();
            state.detail = detail;
            persist(state);
        }
    }

    private void markRunning(TaskState state) {
        synchronized (state) {
            state.status = SendTaskStatus.RUNNING;
            if (state.startedAt == null || state.startedAt.isBlank()) {
                state.startedAt = now();
            }
            state.finishedAt = null;
            state.detail = "任务正在执行";
            persist(state);
        }
    }

    private void markWaitingForLogin(TaskState state) {
        synchronized (state) {
            state.status = SendTaskStatus.WAITING_FOR_LOGIN;
            state.detail = "检测到登录失效，正在等待扫码恢复登录";
            persist(state);
        }
    }

    private void markWaitingForVerification(TaskState state) {
        synchronized (state) {
            state.status = SendTaskStatus.WAITING_FOR_VERIFICATION;
            state.detail = "检测到抖音身份验证，请在浏览器实时画面中手动完成验证";
            persist(state);
        }
    }

    private void markRunningAfterLogin(TaskState state) {
        synchronized (state) {
            state.status = SendTaskStatus.RUNNING;
            state.detail = "登录已经恢复，继续执行任务";
            persist(state);
        }
    }

    private void markRunningAfterVerification(TaskState state) {
        synchronized (state) {
            state.status = SendTaskStatus.RUNNING;
            state.detail = "身份验证已完成，继续执行任务";
            persist(state);
        }
    }

    private void finishNormally(TaskState state) {
        synchronized (state) {
            long failed = state.results.stream()
                    .filter(result -> result.status() == SendTaskItemStatus.FAILED)
                    .count();
            state.status = failed == 0
                    ? SendTaskStatus.COMPLETED
                    : failed == state.targets.size()
                    ? SendTaskStatus.FAILED
                    : SendTaskStatus.PARTIAL_FAILED;
            state.currentTarget = "";
            state.finishedAt = now();
            if (state.sendMessage) {
                state.detail = failed == 0 ? "任务执行完成" : "任务执行完成，存在失败会话";
            } else {
                state.detail = failed > 0 ? "部分会话检查未通过，未发送"
                        : TiktokCreatorClient.NATIVE_SPARK.equals(state.message)
                        ? "大火花检查通过，未发送" : "会话选择完成，未发送";
            }
            persist(state);
        }
    }

    private void finishCancelled(TaskState state) {
        synchronized (state) {
            state.status = SendTaskStatus.CANCELLED;
            state.currentTarget = "";
            state.finishedAt = now();
            state.detail = "任务已取消";
            persist(state);
        }
    }

    private void waitBetweenTargets(TaskState state) {
        synchronized (state) {
            if (state.cancelRequested || (state.nextTargetIndex >= state.targets.size()
                    && !state.pendingRetries.containsValue(state.retryRound))) {
                return;
            }
        }
        try {
            Thread.sleep(configuration.getBulkSendInterval().toMillis());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            synchronized (state) {
                state.cancelRequested = true;
            }
        }
    }

    private TaskState requireTask(String taskId) {
        synchronized (tasks) {
            TaskState state = tasks.get(taskId);
            if (state != null) return state;
            if (unsaved.containsKey(taskId)) return unsaved.get(taskId);
            if (recent.containsKey(taskId)) return recent.get(taskId);
            if (!summaries.containsKey(taskId)) {
                throw new IllegalArgumentException("发送任务不存在：" + taskId);
            }
        }
        return TaskState.from(taskMapper.load(taskId));
    }

    private SendTaskVO snapshot(TaskState state) {
        synchronized (state) {
            return state.snapshot();
        }
    }

    private void persist(TaskState state) {
        taskMapper.save(state.entity());
        publish(state, true);
    }

    private void publish(TaskState state, boolean saved) {
        var summary = SendTaskPage.Summary.from(state.snapshot());
        synchronized (tasks) {
            if (summaries.put(state.taskId, summary) == null) chronological.add(state.taskId);
            if (isActive(state.status)) {
                tasks.put(state.taskId, state);
            } else {
                tasks.remove(state.taskId);
                if (!saved) {
                    unsaved.put(state.taskId, state);
                } else {
                    recent.put(state.taskId, state);
                    if (recent.size() > 20) recent.remove(recent.keySet().iterator().next());
                }
            }
        }
    }

    private String now() {
        return Gmt8Time.now();
    }

    private boolean isActive(SendTaskStatus status) {
        return status == SendTaskStatus.PENDING
                || status == SendTaskStatus.RUNNING
                || status == SendTaskStatus.WAITING_FOR_LOGIN
                || status == SendTaskStatus.WAITING_FOR_VERIFICATION;
    }

    private boolean isTerminal(SendTaskStatus status) {
        return status == SendTaskStatus.COMPLETED
                || status == SendTaskStatus.PARTIAL_FAILED
                || status == SendTaskStatus.FAILED
                || status == SendTaskStatus.CANCELLED;
    }

    @Override
    public void destroy() {
        taskThread.shutdownNow();
    }

    private static final class TaskState {
        private String taskId;
        private SendTaskStatus status;
        private String message;
        private boolean sendMessage;
        private List<String> targets;
        private int nextTargetIndex;
        private final Map<String, Integer> pendingRetries = new LinkedHashMap<>();
        private int retryRound;
        private List<SendTaskItemVO> results;
        private String createdAt;
        private String startedAt;
        private String finishedAt;
        private boolean cancelRequested;
        private String currentTarget;
        private String detail;

        private static TaskState create(
                String taskId,
                BulkSendCommand command,
                List<String> targets,
                String createdAt,
                String detail
        ) {
            TaskState state = new TaskState();
            state.taskId = taskId;
            state.status = SendTaskStatus.PENDING;
            state.message = command.message();
            state.sendMessage = command.sendMessage();
            state.targets = List.copyOf(targets);
            state.results = new ArrayList<>();
            state.createdAt = createdAt;
            state.currentTarget = "";
            state.detail = detail;
            return state;
        }

        private static TaskState from(SendTaskEntity entity) {
            TaskState state = new TaskState();
            state.taskId = entity.taskId();
            state.status = entity.status();
            state.message = entity.message();
            state.sendMessage = entity.sendMessage();
            state.targets = List.copyOf(entity.targets());
            state.nextTargetIndex = entity.nextTargetIndex();
            state.pendingRetries.putAll(entity.pendingRetries());
            state.results = entity.results().stream()
                    .map(result -> new SendTaskItemVO(
                            result.targetNickname(),
                            result.status(),
                            result.detail(),
                            Gmt8Time.normalize(result.completedAt())))
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            state.createdAt = Gmt8Time.normalize(entity.createdAt());
            state.startedAt = Gmt8Time.normalize(entity.startedAt());
            state.finishedAt = Gmt8Time.normalize(entity.finishedAt());
            state.cancelRequested = entity.cancelRequested();
            state.currentTarget = entity.currentTarget();
            state.detail = entity.detail();
            return state;
        }

        private SendTaskEntity entity() {
            List<SendTaskItemEntity> persistedResults = results.stream()
                    .map(result -> new SendTaskItemEntity(
                            result.targetNickname(),
                            result.status(),
                            result.detail(),
                            result.completedAt()))
                    .toList();
            SendTaskVO view = snapshot();
            return new SendTaskEntity(
                    view.taskId(), view.status(), view.message(), view.sendMessage(),
                    view.targets(), view.nextTargetIndex(), view.total(), view.completed(),
                    view.succeeded(), view.failed(), view.skipped(), view.currentTarget(),
                    persistedResults, view.createdAt(), view.startedAt(), view.finishedAt(),
                    view.cancelRequested(), view.detail(), pendingRetries);
        }

        private SendTaskVO snapshot() {
            int succeeded = (int) results.stream().filter(result ->
                    result.status() == SendTaskItemStatus.SENT
                            || result.status() == SendTaskItemStatus.SENT_RECORD_FAILED
                            || result.status() == SendTaskItemStatus.SELECTED).count();
            int failed = (int) results.stream()
                    .filter(result -> result.status() == SendTaskItemStatus.FAILED).count();
            int skipped = (int) results.stream().filter(result ->
                    result.status() == SendTaskItemStatus.SKIPPED_ALREADY_SENT).count();
            return new SendTaskVO(
                    taskId, status, message, sendMessage, targets, nextTargetIndex,
                    targets.size(), results.size(), succeeded, failed, skipped,
                    currentTarget, results, createdAt, startedAt, finishedAt,
                    cancelRequested, detail);
        }
    }
}
