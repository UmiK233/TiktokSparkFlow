package com.umik.tiktoksparkflow.service;

import com.umik.tiktoksparkflow.browser.BrowserRuntime;
import com.umik.tiktoksparkflow.browser.SingleUserProfileGuard;
import com.umik.tiktoksparkflow.config.TiktokSenderConfiguration;
import com.umik.tiktoksparkflow.dto.BulkSendCommand;
import com.umik.tiktoksparkflow.entity.FriendSelectionEntity;
import com.umik.tiktoksparkflow.entity.SendTaskEntity;
import com.umik.tiktoksparkflow.entity.SendTaskItemEntity;
import com.umik.tiktoksparkflow.enums.SendTaskItemStatus;
import com.umik.tiktoksparkflow.enums.SendTaskStatus;
import com.umik.tiktoksparkflow.exception.LoginRequiredException;
import com.umik.tiktoksparkflow.mapper.FriendSelectionMapper;
import com.umik.tiktoksparkflow.mapper.FriendListMapper;
import com.umik.tiktoksparkflow.mapper.SendHistoryMapper;
import com.umik.tiktoksparkflow.mapper.SendTaskMapper;
import com.umik.tiktoksparkflow.service.impl.SendTaskServiceImpl;
import com.umik.tiktoksparkflow.vo.RuntimeSettingsVO;
import com.umik.tiktoksparkflow.utils.SendReceiptParser;
import com.umik.tiktoksparkflow.vo.SendTaskVO;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SendTaskServiceImplTest {
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "chat.dom.test", matches = "true")
    void groupSparkDryRunChecksPickerWithoutSending(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var config = new TiktokSenderConfiguration();
        config.setProfileDir(dir.toString());
        var settings = mock(com.umik.tiktoksparkflow.entity.RuntimeSettingsEntity.class);
        when(settings.headless()).thenReturn(true);
        when(settings.openBrowserOnlyForTasks()).thenReturn(true);
        var mapper = mock(com.umik.tiktoksparkflow.mapper.RuntimeSettingsMapper.class);
        when(mapper.load()).thenReturn(java.util.Optional.of(settings));
        var runtime = new BrowserRuntime(config, mapper);
        var selection = mock(FriendSelectionMapper.class);
        when(selection.load()).thenReturn(new FriendSelectionEntity(List.of("测试群")));
        var friends = mock(FriendListMapper.class);
        when(friends.load()).thenReturn(new com.umik.tiktoksparkflow.entity.FriendListEntity(
                List.of("测试群"), java.util.Map.of(), java.util.Map.of("测试群",
                com.umik.tiktoksparkflow.enums.ConversationType.GROUP), ""));
        var history = mock(SendHistoryMapper.class);
        var tasks = new SendTaskServiceImpl(config, new SendReceiptParser(), new SingleUserProfileGuard(),
                runtime, selection, friends, mock(SendTaskMapper.class), history,
                mock(RuntimeSettingsService.class), mock(LoginExpiryEmailNotifier.class));
        try (var lease = runtime.retainForTask()) {
            runtime.execute(page -> {
                page.route("**/*", route -> route.abort());
                page.setContent("""
                        <button role="tab">群消息</button>
                        <aside><div class="sessionItem"><img><span class="displayName">测试群</span></div></aside>
                        <main><header>测试群（8）</header><footer><textarea placeholder="输入消息"></textarea>
                          <button aria-label="表情" onclick="picker.hidden=false;document.title='opened'">表情</button>
                        </footer></main>
                        <div id="pc-im-popup-container">
                          <div id="picker" class="semi-modal-wrap" hidden style="position:fixed;inset:80px 0 0 80px"
                               onclick="if(event.target===this)this.hidden=true">
                            <div class="emoji-panel" style="margin:100px">
                              <button title="续火花" onclick="document.title='sent'">火</button>
                            </div>
                          </div>
                        </div>
                        """);
                return null;
            });
            var task = tasks.create(new BulkSendCommand(
                    com.umik.tiktoksparkflow.browser.TiktokCreatorClient.NATIVE_SPARK, false));
            var result = awaitTerminal(tasks, task.taskId(), 12);
            assertEquals(SendTaskStatus.COMPLETED, result.status());
            assertEquals("opened", runtime.execute(page -> page.title()));
            assertEquals(Boolean.FALSE, runtime.execute(page -> page.locator("#picker").isVisible()));
            verify(history, never()).record(any());
        } finally {
            tasks.destroy();
            runtime.destroy();
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "chat.dom.test", matches = "true")
    void qrCanBeReadWhileTaskIsWaitingForLogin(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var config = new TiktokSenderConfiguration();
        config.setProfileDir(dir.toString());
        var settings = mock(com.umik.tiktoksparkflow.entity.RuntimeSettingsEntity.class);
        when(settings.headless()).thenReturn(true);
        when(settings.openBrowserOnlyForTasks()).thenReturn(true);
        var mapper = mock(com.umik.tiktoksparkflow.mapper.RuntimeSettingsMapper.class);
        when(mapper.load()).thenReturn(java.util.Optional.of(settings));
        var runtime = new BrowserRuntime(config, mapper);
        var selection = mock(FriendSelectionMapper.class);
        when(selection.load()).thenReturn(new FriendSelectionEntity(List.of("测试好友甲")));
        var tasks = service(runtime, selection, mock(SendTaskMapper.class), mock(SendHistoryMapper.class),
                mock(RuntimeSettingsService.class));
        try (var lease = runtime.retainForTask()) {
            runtime.execute(page -> {
                page.route("**/*", route -> route.abort());
                page.setContent("<div class='login-img-code-wrapper'><canvas width='150' height='150'></canvas></div>");
                return null;
            });
            var task = tasks.create(new BulkSendCommand("", false));
            for (int i = 0; i < 100 && tasks.get(task.taskId()).status() != SendTaskStatus.WAITING_FOR_LOGIN; i++) {
                Thread.sleep(50);
            }
            assertEquals(SendTaskStatus.WAITING_FOR_LOGIN, tasks.get(task.taskId()).status());
            Thread.sleep(200);
            var read = java.util.concurrent.CompletableFuture.supplyAsync(() -> runtime.executeForLogin(page -> {
                var qr = new com.umik.tiktoksparkflow.browser.TiktokCreatorClient(
                        page, config, new SendReceiptParser()).captureLoginQr();
                page.setContent("<button role='tab'>朋友私信</button>"
                        + "<div class='sessionItem'><img><span class='displayName'>测试好友甲</span></div>");
                return qr;
            }));
            assertEquals(false, read.get(4, java.util.concurrent.TimeUnit.SECONDS).imageData().isBlank());
            runtime.releaseLoginSession();
            assertEquals(SendTaskStatus.COMPLETED, awaitTerminal(tasks, task.taskId(), 10).status());
        } finally {
            tasks.destroy();
            runtime.destroy();
        }
    }

    @Test
    void skipsFriendsAlreadySentTodayWithoutOpeningBrowser() {
        BrowserRuntime browserRuntime = mock(BrowserRuntime.class);
        FriendSelectionMapper selectionMapper = mock(FriendSelectionMapper.class);
        SendTaskMapper taskMapper = mock(SendTaskMapper.class);
        SendHistoryMapper historyMapper = mock(SendHistoryMapper.class);
        com.umik.tiktoksparkflow.service.RuntimeSettingsService runtimeSettingsService = mock(com.umik.tiktoksparkflow.service.RuntimeSettingsService.class);
        when(runtimeSettingsService.get()).thenReturn(new RuntimeSettingsVO(false, "00:00", "续火花", true, false, true, false,
                "", "", 587, "", "", "", true, "subject", "content"));
        when(taskMapper.loadAll()).thenReturn(List.of());
        when(selectionMapper.load()).thenReturn(new FriendSelectionEntity(List.of("测试好友甲", "测试好友丙")));
        when(historyMapper.wasSentToday(anyString())).thenReturn(true);

        SendTaskServiceImpl service = service(
                browserRuntime, selectionMapper, taskMapper, historyMapper, runtimeSettingsService);
        try {
            service.restoreTasks();
            SendTaskVO created = service.create(new BulkSendCommand("续火花", true));
            SendTaskVO completed = awaitTerminal(service, created.taskId());

            assertEquals(SendTaskStatus.COMPLETED, completed.status());
            assertEquals(2, completed.completed());
            assertEquals(2, completed.skipped());
            assertEquals(SendTaskItemStatus.SKIPPED_ALREADY_SENT,
                    completed.results().get(0).status());
            verify(browserRuntime, never()).execute(any());
        } finally {
            service.destroy();
        }
    }

    @Test
    void waitsForLoginAndRetriesCurrentFriend() {
        BrowserRuntime browserRuntime = mock(BrowserRuntime.class);
        FriendSelectionMapper selectionMapper = mock(FriendSelectionMapper.class);
        SendTaskMapper taskMapper = mock(SendTaskMapper.class);
        SendHistoryMapper historyMapper = mock(SendHistoryMapper.class);
        com.umik.tiktoksparkflow.service.RuntimeSettingsService runtimeSettingsService = mock(com.umik.tiktoksparkflow.service.RuntimeSettingsService.class);
        when(runtimeSettingsService.get()).thenReturn(new RuntimeSettingsVO(false, "00:00", "续火花", true, false, true, false,
                "", "", 587, "", "", "", true, "subject", "content"));
        when(taskMapper.loadAll()).thenReturn(List.of());
        when(selectionMapper.load()).thenReturn(new FriendSelectionEntity(List.of("测试好友甲")));

        AtomicInteger calls = new AtomicInteger();
        when(browserRuntime.execute(any())).thenAnswer(invocation -> {
            int call = calls.getAndIncrement();
            if (call == 0) {
                throw new LoginRequiredException("登录失效");
            }
            if (call == 1) {
                return true;
            }
            return null;
        });

        SendTaskServiceImpl service = service(
                browserRuntime, selectionMapper, taskMapper, historyMapper, runtimeSettingsService);
        try {
            service.restoreTasks();
            SendTaskVO created = service.create(new BulkSendCommand("", false));
            SendTaskVO completed = awaitTerminal(service, created.taskId());

            assertEquals(SendTaskStatus.COMPLETED, completed.status());
            assertEquals(SendTaskItemStatus.SELECTED, completed.results().get(0).status());
            verify(browserRuntime, times(3)).execute(any());
        } finally {
            service.destroy();
        }
    }

    @Test
    void retriesRejectedFriendImmediatelyThenAfterTenSeconds() {
        BrowserRuntime browserRuntime = mock(BrowserRuntime.class);
        FriendSelectionMapper selectionMapper = mock(FriendSelectionMapper.class);
        SendTaskMapper taskMapper = mock(SendTaskMapper.class);
        SendHistoryMapper historyMapper = mock(SendHistoryMapper.class);
        com.umik.tiktoksparkflow.service.RuntimeSettingsService runtimeSettingsService = mock(com.umik.tiktoksparkflow.service.RuntimeSettingsService.class);
        when(runtimeSettingsService.get()).thenReturn(new RuntimeSettingsVO(false, "00:00", "续火花", true, false, true, false,
                "", "", 587, "", "", "", true, "subject", "content"));
        when(taskMapper.loadAll()).thenReturn(List.of());
        when(selectionMapper.load()).thenReturn(new FriendSelectionEntity(List.of("测试好友甲", "测试好友丙")));
        var attempts = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        AtomicInteger calls = new AtomicInteger();
        when(browserRuntime.execute(any())).thenAnswer(invocation -> {
            int call = calls.incrementAndGet();
            attempts.add(System.nanoTime());
            if (call == 1) return "ok";
            throw new com.umik.tiktoksparkflow.browser.TiktokCreatorClient.RetryableRejection("status_code=8610");
        });
        var service = service(browserRuntime, selectionMapper, taskMapper, historyMapper, runtimeSettingsService);
        try {
            var task = service.create(new BulkSendCommand("续火花", true));
            var done = awaitTerminal(service, task.taskId(), 30);
            assertEquals(4, calls.get());
            assertEquals(1, done.succeeded());
            assertEquals(1, done.failed());
            assertEquals(2, done.completed());
            assertEquals(SendTaskItemStatus.SENT, done.results().get(0).status());
            org.junit.jupiter.api.Assertions.assertTrue(attempts.get(2) - attempts.get(1) < Duration.ofSeconds(2).toNanos());
            org.junit.jupiter.api.Assertions.assertTrue(attempts.get(3) - attempts.get(2) >= Duration.ofSeconds(10).toNanos());
        } finally {
            service.destroy();
        }
    }

    @Test
    void retryTaskContainsOnlyFailedFriends() {
        BrowserRuntime browserRuntime = mock(BrowserRuntime.class);
        FriendSelectionMapper selectionMapper = mock(FriendSelectionMapper.class);
        SendTaskMapper taskMapper = mock(SendTaskMapper.class);
        SendHistoryMapper historyMapper = mock(SendHistoryMapper.class);
        com.umik.tiktoksparkflow.service.RuntimeSettingsService runtimeSettingsService = mock(com.umik.tiktoksparkflow.service.RuntimeSettingsService.class);
        when(runtimeSettingsService.get()).thenReturn(new RuntimeSettingsVO(false, "00:00", "续火花", true, false, true, false,
                "", "", 587, "", "", "", true, "subject", "content"));
        SendTaskEntity source = new SendTaskEntity(
                "source-task",
                SendTaskStatus.PARTIAL_FAILED,
                "续火花",
                true,
                List.of("成功好友", "失败好友"),
                2, 2, 2, 1, 1, 0, "",
                List.of(
                        new SendTaskItemEntity("成功好友", SendTaskItemStatus.SENT,
                                "发送成功", "2026-08-04T10:00:00+08:00"),
                        new SendTaskItemEntity("失败好友", SendTaskItemStatus.FAILED,
                                "发送失败", "2026-08-04T10:01:00+08:00")),
                "2026-08-04T09:59:00+08:00",
                "2026-08-04T09:59:01+08:00",
                "2026-08-04T10:01:00+08:00",
                false,
                "存在失败好友", java.util.Map.of());
        when(taskMapper.loadAll()).thenReturn(List.of(source));
        when(historyMapper.wasSentToday("失败好友")).thenReturn(true);

        SendTaskServiceImpl service = service(
                browserRuntime, selectionMapper, taskMapper, historyMapper, runtimeSettingsService);
        try {
            service.restoreTasks();
            SendTaskVO retried = service.retryFailed(source.taskId());
            SendTaskVO completed = awaitTerminal(service, retried.taskId());

            assertEquals(List.of("失败好友"), retried.targets());
            assertEquals(1, completed.total());
            assertEquals(1, completed.skipped());
            verify(browserRuntime, never()).execute(any());
        } finally {
            service.destroy();
        }
    }

    private SendTaskServiceImpl service(
            BrowserRuntime browserRuntime,
            FriendSelectionMapper selectionMapper,
            SendTaskMapper taskMapper,
            SendHistoryMapper historyMapper,
            com.umik.tiktoksparkflow.service.RuntimeSettingsService runtimeSettingsService
    ) {
        TiktokSenderConfiguration configuration = new TiktokSenderConfiguration();
        configuration.setBulkSendInterval(Duration.ofMillis(1));
        FriendListMapper friendListMapper = mock(FriendListMapper.class);
        when(friendListMapper.load()).thenReturn(com.umik.tiktoksparkflow.entity.FriendListEntity.empty());
        return new SendTaskServiceImpl(
                configuration,
                new SendReceiptParser(),
                new SingleUserProfileGuard(),
                browserRuntime,
                selectionMapper,
                friendListMapper,
                taskMapper,
                historyMapper,
                runtimeSettingsService,
                mock(LoginExpiryEmailNotifier.class));
    }

    private SendTaskVO awaitTerminal(SendTaskService service, String taskId) {
        return awaitTerminal(service, taskId, 3);
    }

    private SendTaskVO awaitTerminal(SendTaskService service, String taskId, int seconds) {
        long deadline = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        while (System.nanoTime() < deadline) {
            SendTaskVO task = service.get(taskId);
            if (task.status() == SendTaskStatus.COMPLETED
                    || task.status() == SendTaskStatus.PARTIAL_FAILED
                    || task.status() == SendTaskStatus.FAILED
                    || task.status() == SendTaskStatus.CANCELLED) {
                return task;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待任务完成时被中断", error);
            }
        }
        throw new AssertionError("发送任务未在测试时限内结束");
    }
}
