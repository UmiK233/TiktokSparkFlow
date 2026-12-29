package com.umik.tiktoksparkflow.browser;

import com.umik.tiktoksparkflow.config.TiktokSenderConfiguration;
import com.umik.tiktoksparkflow.enums.LoginStatus;
import com.umik.tiktoksparkflow.enums.ConversationType;
import com.umik.tiktoksparkflow.vo.LoginQrVO;
import com.umik.tiktoksparkflow.exception.LoginRequiredException;
import com.umik.tiktoksparkflow.exception.RiskVerificationRequiredException;
import com.umik.tiktoksparkflow.utils.TextNormalizer;
import com.umik.tiktoksparkflow.utils.SendReceiptParser;
import com.umik.tiktoksparkflow.vo.SendReceiptVO;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.WaitUntilState;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 封装单用户流程中对抖音创作者中心页面的全部操作。
 * Playwright 页面对象只作为浏览器运行时对象保存在这里，不会进入接口数据对象。
 */
public final class TiktokCreatorClient {
    public static final String NATIVE_SPARK = "【抖音原生大火花】";
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TiktokCreatorClient.class);
    static final String CHAT_URL =
            "https://creator.douyin.com/creator-micro/data/following/chat";
    private final ChatDom dom;
    private boolean openedChatForAuthentication;
    private boolean selectedGroup;
    // 每个目标使用新客户端，但共享页面。部分群消息标签没有 aria-selected。
    private static final Set<Page> GROUP_PAGES = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));
    private String selectedTarget;
    private static final String FRIEND_LIST_LOADING_SELECTOR =
            "#sub-app div[class*='semi-spin']";
    private static final String FRIEND_LIST_END_SELECTOR =
            "#sub-app div[class*='no-more-tip-']";
    private static final List<String> LOGIN_QR_SELECTORS = List.of(
            "img[aria-label='二维码']",
            "img[alt*='二维码']",
            ".login-img-code-wrapper img",
            "[class*='login-img-code'] img",
            "[class*='qrcode'] img",
            "[class*='qr-code'] img",
            ".login-img-code-wrapper canvas",
            "[class*='login-img-code'] canvas",
            "[class*='qrcode'] canvas",
            "[class*='qr-code'] canvas",
            "[class*='qrcode'] svg",
            "[class*='qr-code'] svg");
    private static final int FRIEND_LIST_IDLE_ROUNDS = 5;
    private static final int FRIEND_LIST_STUCK_ROUNDS = 2;
    // 聊天首页在 DOMContentLoaded 后还会异步挂载二级标签，不能只等待一次固定延时。
    private static final Duration CONVERSATION_TAB_READY_TIMEOUT = Duration.ofSeconds(15);

    private final Page page;
    private final TiktokSenderConfiguration properties;
    private final SendReceiptParser receiptParser;

    public TiktokCreatorClient(Page page, TiktokSenderConfiguration properties, SendReceiptParser receiptParser) {
        this(page, properties, receiptParser, List.of());
    }

    public TiktokCreatorClient(Page page, TiktokSenderConfiguration properties,
                               SendReceiptParser receiptParser, List<String> knownNames) {
        this.page = page;
        this.receiptParser = receiptParser;
        this.dom = new ChatDom(page, knownNames);
        this.properties = properties;
    }

    public boolean checkAuthentication() {
        openedChatForAuthentication = false;
        requireNoRiskVerification();
        if (loginPromptVisible()) return false;
        if (workspaceVisible()) {
            return true;
        }
        if (!page.url().startsWith(CHAT_URL)) {
            navigateForWorkspace();
            openedChatForAuthentication = true;
        }
        return waitForWorkspace(properties.getAuthenticationCheckTimeout());
    }

    public void requireAuthentication() {
        if (!checkAuthentication()) {
            throw new LoginRequiredException(
                    "抖音账号未登录，请调用 POST /api/session/login 扫码登录");
        }
    }

    /** 仅检测并上报人工身份验证，不操作验证控件。 */
    public void requireNoRiskVerification() {
        if (riskVerificationVisible()) {
            throw new RiskVerificationRequiredException(
                    "检测到抖音身份验证。请打开浏览器实时画面，手动完成验证后任务将自动继续。");
        }
    }

    /** 只探测一次，等待期间让二维码读取也能使用同一浏览器。 */
    public boolean checkInteractiveLogin(boolean revisitChat) {
        if (loginPromptVisible()) return false;
        if (workspaceVisible()) return true;
        if (revisitChat && !page.url().startsWith(CHAT_URL)) {
            try {
                navigateToChat();
            } catch (RuntimeException ignored) {
                // 登录跳转可能中断导航，下次检查沿用当前页面。
            }
        }
        return false;
    }

    private boolean loginPromptVisible() {
        if (page.locator(".login-img-code-wrapper:visible, [class*='login-img-code']:visible").count() > 0
                || riskVerificationVisible()) return true;
        return !page.url().startsWith(CHAT_URL)
                && page.getByText(java.util.regex.Pattern.compile("^(扫码登录|扫码成功|已扫码|请在手机上确认)"))
                        .and(page.locator(":visible")).count() > 0;
    }

    /** 读取当前二维码，保留正在进行的扫码登录。 */
    public LoginQrVO captureLoginQr() {
        boolean inLoginFlow = loginPromptVisible();
        if (!inLoginFlow && workspaceVisible()) {
            return new LoginQrVO(LoginStatus.LOGGED_IN, "", "浏览器页面已确认登录有效");
        }
        // 抖音可能将私信页重定向到扫码页。轮询时保留该页和手机确认中的扫码状态。
        if (!inLoginFlow && !page.url().startsWith(CHAT_URL)) {
            navigateToChat();
        }

        // 每轮只读取一次。合并查询，避免逐个查找不存在的二维码时阻塞浏览器线程。
        try {
            Locator candidates = page.locator(String.join(", ", LOGIN_QR_SELECTORS));
            int count = candidates.count();
            for (int i = 0; i < count; i++) {
                Locator candidate = candidates.nth(i);
                if (isQrCandidate(candidate, true)) return loginQrResult(candidate);
            }
        } catch (RuntimeException ignored) {
            // 扫码跳转或二维码刷新可能导致元素失效。
        }
        if (!loginPromptVisible() && workspaceVisible()) {
            return new LoginQrVO(LoginStatus.LOGGED_IN, "", "二维码登录成功，浏览器资料已保存");
        }
        return new LoginQrVO(LoginStatus.LOGIN_REQUIRED, "", "正在加载登录二维码，请稍后重试");
    }

    private boolean isQrCandidate(Locator candidate, boolean requireQrLikeShape) {
        if (candidate.count() == 0 || !candidate.isVisible()) {
            return false;
        }
        BoundingBox box = candidate.boundingBox();
        if (box == null) {
            return false;
        }
        double ratio = box.width / box.height;
        return box.width >= 70 && box.height >= 70 && ratio >= 0.88 && ratio <= 1.12;
    }

    private LoginQrVO loginQrResult(Locator qrElement) {
        String originalImageData = readQrSource(qrElement);
        if (!originalImageData.isBlank()) {
            return new LoginQrVO(LoginStatus.LOGIN_REQUIRED, originalImageData,
                    "请使用抖音 App 扫码登录（来源：二维码原始数据）");
        }
        byte[] screenshot = qrElement.screenshot();
        String imageData = "data:image/png;base64,"
                + Base64.getEncoder().encodeToString(screenshot);
        return new LoginQrVO(LoginStatus.LOGIN_REQUIRED, imageData,
                "请使用抖音 App 扫码登录（来源：二维码元素截图兜底）");
    }

    /**
     * 优先导出二维码的原始数据，避免截图受页面缩放影响而变模糊。
     * 远程 URL 与 blob URL 在浏览器上下文中读取后也会转为 data URL，
     * 前端无需携带抖音 Cookie 或处理跨域问题。
     */
    private String readQrSource(Locator qrElement) {
        try {
            String src = qrElement.getAttribute("src");
            if (src != null && src.startsWith("data:image/")) {
                return src;
            }
            if (src != null && !src.isBlank()) {
                Object result = page.evaluate("""
                        async (source) => {
                          try {
                            const response = await fetch(source);
                            if (!response.ok) return '';
                            const blob = await response.blob();
                            return await new Promise((resolve) => {
                              const reader = new FileReader();
                              reader.onloadend = () => resolve(typeof reader.result === 'string' ? reader.result : '');
                              reader.onerror = () => resolve('');
                              reader.readAsDataURL(blob);
                            });
                          } catch (_) {
                            return '';
                          }
                        }
                        """, src);
                if (result instanceof String imageData && imageData.startsWith("data:image/")) {
                    return imageData;
                }
            }

            Object tagNameResult = qrElement.evaluate("node => node.tagName.toLowerCase()");
            String tagName = tagNameResult instanceof String value ? value : "";
            if ("canvas".equals(tagName)) {
                Object canvasDataResult = qrElement.evaluate("node => node.toDataURL('image/png')");
                String canvasData = canvasDataResult instanceof String value ? value : "";
                return canvasData == null ? "" : canvasData;
            }
            if ("svg".equals(tagName)) {
                Object svgResult = qrElement.evaluate("node => node.outerHTML");
                String svg = svgResult instanceof String value ? value : "";
                return svg == null ? "" : "data:image/svg+xml;base64,"
                        + Base64.getEncoder().encodeToString(svg.getBytes(StandardCharsets.UTF_8));
            }
        } catch (RuntimeException ignored) {
            // 资源可能因二维码刷新而失效，改由元素截图作为兼容兜底。
        }
        return "";
    }

    private boolean waitForWorkspace(Duration timeout) {
        long start = System.nanoTime();
        long deadline = start + timeout.toNanos();
        do {
            requireNoRiskVerification();
            if (loginPromptVisible()) {
                log.info("检测到扫码登录页面，等待 {} ms", Duration.ofNanos(System.nanoTime() - start).toMillis());
                return false;
            }
            if (workspaceVisible()) return true;
            if (System.nanoTime() >= deadline) break;
            page.waitForTimeout(500);
        } while (true);
        // 页面加载慢、网络错误和会话列表改版都不能直接推断为登录失效。
        log.warn("私信工作区未就绪，超时 {} ms，位于私信页={}，{}",
                timeout.toMillis(), page.url().startsWith(CHAT_URL), dom.diagnostics());
        throw new IllegalStateException("私信页面加载超时，未检测到扫码提示，无法确认登录状态。请查看浏览器监控后重试");
    }

    private boolean workspaceVisible() {
        try {
            return dom.tab(ConversationType.FRIEND.tabText()).count() == 1 || dom.tab(ConversationType.GROUP.tabText()).count() == 1
                    || dom.entries().count() > 0;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean riskVerificationVisible() {
        try {
            Locator title = page.getByText("身份验证", new Page.GetByTextOptions().setExact(true));
            Locator sms = page.getByText("接收短信验证码", new Page.GetByTextOptions().setExact(true));
            return title.count() > 0 && title.first().isVisible()
                    && sms.count() > 0 && sms.first().isVisible();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public void selectFriend(String targetNickname) {
        requireNoRiskVerification();
        // 发送上一个目标后页面会停留在该会话，不能依据当前列表推断标签页。
        for (String tabText : List.of("朋友私信", "群消息")) {
            if (selectTargetInTab(targetNickname, tabText)) {
                return;
            }
        }
        throw new IllegalStateException("未在“朋友私信”或“群消息”中找到目标：" + targetNickname);
    }

    /** 已同步过的会话携带类型时，只扫描其所属标签。 */
    public void selectFriend(String targetNickname, ConversationType conversationType) {
        requireNoRiskVerification();
        if (!selectTargetInTab(targetNickname, conversationType.tabText(), false)) {
            throw new IllegalStateException("未在“" + conversationType.tabText() + "”中找到目标：" + targetNickname);
        }
    }

    private boolean selectTargetInTab(String targetNickname, String tabText) {
        return selectTargetInTab(targetNickname, tabText, true);
    }

    private boolean selectTargetInTab(String targetNickname, String tabText, boolean tryOtherTab) {
        selectedTarget = null;
        new SparkPicker(page).dismissIfOpen();
        boolean defaultList = ConversationType.DEFAULT.tabText().equals(tabText)
                || (ConversationType.FRIEND.tabText().equals(tabText) && dom.tab(tabText).count() == 0);
        boolean reuse = defaultList && !GROUP_PAGES.contains(page) && firstFriendEntryVisible()
                && dom.tab(ConversationType.GROUP.tabText()).and(page.locator("[aria-selected='true']")).count() == 0;
        if (reuse) {
            if (scanCurrentList(targetNickname, tabText, true)) return true;
            // 进入会话后可能只剩精简列表。仅在查找未命中后恢复首页一次。
            requireNoRiskVerification();
            log.info("当前会话列表未命中，重新打开私信首页");
        }
        try {
            if (reuse || defaultList || dom.tab(tabText).count() != 1) {
                navigateForWorkspace();
                page.waitForTimeout(800);
            }
            boolean group = ConversationType.GROUP.tabText().equals(tabText);
            openConversationTab(tabText, group ? targetNickname : null);
            if (!group) page.waitForTimeout(800);
            if (!waitForConversationListReady(Duration.ofSeconds(60))) {
                throw new IllegalStateException(tabText + "列表加载超时" + dom.diagnostics());
            }
        } catch (RuntimeException failure) {
            log.warn("打开{}失败，{}，原因={}", tabText, dom.diagnostics(), failure.getClass().getSimpleName());
            if (!tryOtherTab) throw failure;
            return false;
        }
        return scanCurrentList(targetNickname, tabText, false);
    }

    private boolean scanCurrentList(String targetNickname, String tabText, boolean reuse) {
        int idleRounds = 0;
        resetFriendListToTop();
        long deadline = System.nanoTime() + properties.getFriendScanTimeout().toNanos();
        long idleTimeoutNanos = Duration.ofSeconds(15).toNanos();
        long lastListActivity = System.nanoTime();
        String previousSignature = "";
        LinkedHashSet<String> scanned = new LinkedHashSet<>();
        while (System.nanoTime() < deadline) {
            List<ChatDom.Row> rows = dom.snapshot();
            StringBuilder signature = new StringBuilder();
            ChatDom.Row target = null;
            for (ChatDom.Row row : rows) {
                String name = row.name();
                if (!name.isBlank()) scanned.add(name);
                signature.append(name).append('|');
                if (targetNickname.equals(name)) {
                    if (target != null) throw new IllegalStateException("列表中存在同名会话，停止发送");
                    target = row;
                }
            }
            if (target != null) {
                friendEntries().nth(target.index()).click();
                selectedGroup = ConversationType.GROUP.tabText().equals(tabText);
                selectedTarget = targetNickname;
                return true;
            }
            String currentSignature = signature.toString();
            long now = System.nanoTime();
            boolean changed = !currentSignature.equals(previousSignature);
            if (changed) {
                lastListActivity = now;
            }
            previousSignature = currentSignature;
            boolean scrolled = scrollFriendList();
            // 仅快速放弃复用的旧列表，重新打开首页后仍按完整超时扫描。
            if (reuse) {
                idleRounds = changed || scrolled || friendListLoadingVisible() ? 0 : idleRounds + 1;
                if (idleRounds >= 3) break;
            }
            if (scrolled) {
                lastListActivity = now;
            } else if (friendListEndVisible() || now - lastListActivity >= idleTimeoutNanos) {
                break;
            }
            page.waitForTimeout(800);
        }
        log.warn("{}未找到目标，累计识别昵称数={}，页面精确匹配数={}，{}", tabText, scanned.size(),
                page.getByText(targetNickname, new Page.GetByTextOptions().setExact(true)).count(), dom.diagnostics());
        return false;
    }

    public List<String> listFriends() {
        return listFriendsWithAvatars().friends();
    }

    public FriendListSnapshot listFriendsWithAvatars() {
        LinkedHashSet<String> friends = new LinkedHashSet<>();
        java.util.LinkedHashMap<String, String> avatars = new java.util.LinkedHashMap<>();
        java.util.LinkedHashMap<String, ConversationType> conversationTypes = new java.util.LinkedHashMap<>();
        collectFriends(friends, avatars, conversationTypes);
        return new FriendListSnapshot(List.copyOf(friends), avatars, conversationTypes);
    }

    private void collectFriends(
            LinkedHashSet<String> friends,
            java.util.Map<String, String> avatars,
            java.util.Map<String, ConversationType> conversationTypes
    ) {
        // 默认列表可能混合好友和群聊，只有明确进入好友标签才标记为好友。
        // 按需启动时登录检查已经打开并确认私信页，避免立即刷新第二次。
        if (!openedChatForAuthentication || !page.url().startsWith(CHAT_URL)) navigateToChat();
        openedChatForAuthentication = false;
        ConversationType source = openConversationTab(ConversationType.FRIEND.tabText());
        if (!waitForConversationListReady(Duration.ofSeconds(60))) {
            throw new IllegalStateException("“朋友私信”在 60 秒内没有加载完成" + dom.diagnostics());
        }
        resetFriendListToTop();
        long deadline = System.nanoTime() + properties.getFriendScanTimeout().toNanos();
        int stuckRounds = 0;

        while (System.nanoTime() < deadline) {
            int sizeBefore = friends.size();
            for (ChatDom.Row row : dom.snapshot()) {
                String name = row.name();
                if (!name.isBlank()) {
                    friends.add(name);
                    conversationTypes.putIfAbsent(name, source);
                    String avatarUrl = row.avatar();
                    if (!avatarUrl.isBlank()) {
                        avatars.put(name, avatarUrl);
                    }
                }
            }
            if (friendListLoadingVisible()) {
                page.waitForTimeout(1200);
            }

            FriendListScrollState scrollState = scrollFriendListWithState();
            if (!scrollState.containerFound()) {
                if (friends.isEmpty()) {
                    throw new IllegalStateException("未找到“朋友私信”列表滚动容器，可能是抖音网页结构已更新");
                }
                break;
            }

            stuckRounds = scrollState.moved() || friends.size() > sizeBefore ? 0 : stuckRounds + 1;
            if (stuckRounds >= FRIEND_LIST_STUCK_ROUNDS) break;
            page.waitForTimeout(1200);
        }

        if (friends.isEmpty()) {
            throw new IllegalStateException("扫描结束，未能识别会话昵称，已保留原名单" + dom.diagnostics());
        }
        if (dom.tab(ConversationType.GROUP.tabText()).count() == 1) {
            collectGroupConversations(friends, avatars, conversationTypes);
        }
    }

    private void collectGroupConversations(
            LinkedHashSet<String> conversations,
            java.util.Map<String, String> avatars,
            java.util.Map<String, ConversationType> conversationTypes
    ) {
        // 好友扫描结束时群标签已经可见。重载私信页会丢失当前状态并再次等待网络加载。
        openConversationTab(ConversationType.GROUP.tabText());
        page.waitForTimeout(800);
        if (!waitForConversationListReady(Duration.ofSeconds(20))) return;
        resetFriendListToTop();
        long deadline = System.nanoTime() + properties.getFriendScanTimeout().toNanos();
        int idleRounds = 0;
        while (System.nanoTime() < deadline) {
            int sizeBefore = conversations.size();
            for (ChatDom.Row row : dom.snapshot()) {
                String name = row.name();
                if (!name.isBlank()) {
                    conversations.add(name);
                    conversationTypes.compute(name, (key, type) ->
                            type == ConversationType.FRIEND ? type : ConversationType.GROUP);
                    String avatarUrl = row.avatar();
                    if (!avatarUrl.isBlank()) avatars.put(name, avatarUrl);
                }
            }
            if (friendListEndVisible()) break;
            FriendListScrollState scrollState = scrollFriendListWithState();
            if (!scrollState.containerFound() || !scrollState.moved()) break;
            idleRounds = conversations.size() > sizeBefore ? 0 : idleRounds + 1;
            if (idleRounds >= FRIEND_LIST_IDLE_ROUNDS) break;
            page.waitForTimeout(1200);
        }
    }

    private boolean waitForConversationListReady(Duration readyTimeout) {
        long deadline = System.nanoTime() + readyTimeout.toNanos();
        while (System.nanoTime() < deadline) {
            requireNoRiskVerification();
            if (firstFriendEntryVisible()) {
                return true;
            }
            page.waitForTimeout(300);
        }
        return false;
    }

    public SendReceiptVO sendAndConfirm(String message) {
        requireNoRiskVerification();
        String target = selectedTarget;
        selectedTarget = null;
        if (NATIVE_SPARK.equals(message)) {
            Locator spark = prepareSpark(target);
            return submitWithReceipt(() -> spark.click(new Locator.ClickOptions().setTimeout(2500)));
        }
        locateInput(target).click();
        Locator input = dom.focusedEditor();
        if (!dom.matches(input, target, selectedGroup) || !editorText(input).isEmpty()) {
            throw new IllegalStateException("聚焦输入框后会话已变化或已有草稿，停止发送");
        }
        typeMessage(input, message);
        if (!dom.matches(input, target, selectedGroup) || !editorText(input).equals(TextNormalizer.normalize(message))) {
            throw new IllegalStateException("会话标题或输入内容发生变化，停止发送");
        }
        log.info("已核对目标会话和输入内容，准备按 Enter");
        return submitWithReceipt(() -> input.press("Enter", new Locator.PressOptions().setTimeout(2000)));
    }

    private Locator prepareSpark(String target) {
        Locator spark = new SparkPicker(page).open(locateInput(target));
        requireNoRiskVerification();
        Locator input = dom.editor();
        if (spark.count() != 1 || input.count() != 1 || !dom.matches(input, target, selectedGroup) || !editorText(input).isEmpty()) {
            throw new IllegalStateException("表情面板打开后会话或输入框已变化，停止发送");
        }
        return spark;
    }

    public static final class RetryableRejection extends IllegalStateException {
        public RetryableRejection(String message) { super(message); }
    }

    private SendReceiptVO submitWithReceipt(Runnable submit) {
        Response response;
        var actionTimedOut = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            response = page.waitForResponse(
                    item -> "POST".equalsIgnoreCase(item.request().method())
                            && item.url().contains("/v1/message/send"),
                    () -> {
                        try {
                            submit.run();
                        } catch (com.microsoft.playwright.TimeoutError timeout) {
                            // 点击可能已经发出了请求。保留当前监听，不重复点击。
                            actionTimedOut.set(true);
                        }
                    });
        } catch (com.microsoft.playwright.TimeoutError error) {
            String reason = actionTimedOut.get() ? "发送操作超时且未收到抖音回执" : "等待抖音回执超时";
            log.warn("{}，发送结果未确认", reason);
            throw new IllegalStateException(reason + "，未写入成功记录", error);
        }
        SendReceiptVO receipt = receiptParser.parse(response);
        log.info("抖音发送回执 HTTP={}，接受={}", receipt.httpStatus(), receipt.accepted());
        if (!receipt.accepted()) {
            requireNoRiskVerification();
            String detail = "抖音未接受本次发送，HTTP " + receipt.httpStatus()
                    + (receipt.decision().isBlank() ? "" : "，" + receipt.decision());
            // 只对明确未发送的业务失败补发。无回执、权限拒绝和验证状态不自动重试。
            if (receipt.httpStatus() == 200 && (receipt.decision().equals("status_code=8610")
                    || receipt.decision().equals("success=false") || receipt.decision().equals("FAILED")
                    || receipt.decision().equals("FAIL"))) {
                throw new RetryableRejection(detail);
            }
            throw new IllegalStateException(detail);
        }
        return receipt;
    }

    // 调用方会等待工作区或会话列表。避免无关脚本阻塞 DOMContentLoaded。
    private void navigateForWorkspace() {
        var options = new Page.NavigateOptions().setWaitUntil(WaitUntilState.COMMIT)
                .setTimeout(properties.getNavigationTimeout().toMillis());
        try {
            page.navigate(CHAT_URL, options);
        } catch (com.microsoft.playwright.TimeoutError timeout) {
            requireNoRiskVerification();
            if (loginPromptVisible()) throw timeout;
            log.warn("私信首页导航超时，发送前重新打开一次");
            page.navigate(CHAT_URL, options);
        }
        GROUP_PAGES.remove(page);
    }

    private void navigateToChat() {
        page.navigate(CHAT_URL, new Page.NavigateOptions()
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                .setTimeout(properties.getNavigationTimeout().toMillis()));
        GROUP_PAGES.remove(page);
    }

    private ConversationType openConversationTab(String tabText) {
        return openConversationTab(tabText, null);
    }

    private ConversationType openConversationTab(String tabText, String groupTarget) {
        boolean group = ConversationType.GROUP.tabText().equals(tabText);
        boolean useDefault = ConversationType.DEFAULT.tabText().equals(tabText);
        // 默认会话没有对应标签，直接使用调用方的列表就绪等待。
        if (useDefault) return ConversationType.DEFAULT;
        long fallbackAt = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        long deadline = System.nanoTime() + CONVERSATION_TAB_READY_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (tryOpenConversationTab(tabText, groupTarget)) {
                    if (group) GROUP_PAGES.add(page);
                    else GROUP_PAGES.remove(page);
                    return group ? ConversationType.GROUP : ConversationType.FRIEND;
                }
            } catch (com.microsoft.playwright.TimeoutError timeout) {
                if (!group || System.nanoTime() >= deadline) throw timeout;
                // 标签可能仍被加载层遮挡，下轮重新定位，不强制点击。
                requireNoRiskVerification();
                log.info("群消息标签暂不可操作，等待页面就绪后重试");
            }
            if (!group && System.nanoTime() >= fallbackAt && firstFriendEntryVisible()) {
                log.info("使用当前会话列表，{}", dom.diagnostics());
                return ConversationType.DEFAULT;
            }
            page.waitForTimeout(300);
        }
        throw new IllegalStateException("找不到“" + tabText
                + "”标签页" + dom.diagnostics());
    }

    private boolean tryOpenConversationTab(String tabText, String groupTarget) {
        Locator tab = dom.tab(tabText);
        if (tab.count() != 1) return false;
        if (tab.and(page.locator("[aria-selected='true']")).count() == 1) return true;
        var before = groupTarget == null ? List.<String>of() : visibleNames();
        tab.click(new Locator.ClickOptions().setTimeout(2000));
        if (groupTarget == null) page.waitForTimeout(600);
        else waitForGroupRows(before, groupTarget);
        if (tab.count() != 1) return false;
        String selected = tab.getAttribute("aria-selected", new Locator.GetAttributeOptions().setTimeout(1500));
        return !"false".equals(selected);
    }

    private List<String> visibleNames() {
        return dom.snapshot().stream().map(ChatDom.Row::name).toList();
    }

    private void waitForGroupRows(List<String> before, String target) {
        long start = System.nanoTime();
        long deadline = start + Duration.ofMillis(1400).toNanos();
        List<String> previous = List.of();
        while (System.nanoTime() < deadline) {
            page.waitForTimeout(100);
            var names = friendListLoadingVisible() ? List.<String>of() : visibleNames();
            // 新列表连续两次稳定且已出现目标才提前结束，后续仍检查重名和会话标题。
            if (!names.equals(before) && names.equals(previous) && names.contains(target)) {
                log.info("群消息列表已就绪，等待 {}ms", Duration.ofNanos(System.nanoTime() - start).toMillis());
                return;
            }
            previous = names;
        }
    }

    private boolean firstFriendEntryVisible() {
        try {
            return friendEntries().count() > 0;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private Locator friendEntries() {
        return dom.entries();
    }

    private boolean scrollFriendList() {
        return scrollFriendListWithState().moved();
    }

    private FriendListScrollState scrollFriendListWithState() {
        return moveList(false);
    }

    private FriendListScrollState moveList(boolean reset) {
        Object result = friendEntries().evaluateAll("""
                (rows, reset) => {
                  for (let node = rows[0]?.parentElement; node; node = node.parentElement) {
                    if (node.clientHeight <= 0 || node.scrollHeight <= node.clientHeight + 1) continue;
                    if (node !== document.scrollingElement &&
                        !/^(auto|scroll|overlay|hidden)$/.test(getComputedStyle(node).overflowY)) continue;
                    const before = node.scrollTop;
                    node.scrollTo({top: reset ? 0 : before + Math.max(1, node.clientHeight * 0.85), behavior: 'instant'});
                    return {containerFound: true, moved: node.scrollTop !== before,
                            before, after: node.scrollTop, height: node.clientHeight, total: node.scrollHeight};
                  }
                  return {containerFound: false, moved: false};
                }
                """, reset);
        if (!(result instanceof java.util.Map<?, ?> values)) return new FriendListScrollState(false, false);
        log.info("会话列表{} {}", reset ? "回顶" : "滚动", values);
        return new FriendListScrollState(Boolean.TRUE.equals(values.get("containerFound")),
                Boolean.TRUE.equals(values.get("moved")));
    }

    private boolean friendListLoadingVisible() {
        return firstVisible(FRIEND_LIST_LOADING_SELECTOR);
    }

    private boolean friendListEndVisible() {
        return firstVisible(FRIEND_LIST_END_SELECTOR);
    }

    private boolean firstVisible(String selector) {
        try {
            Locator locator = page.locator(selector).first();
            return locator.count() > 0 && locator.isVisible();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private record FriendListScrollState(boolean containerFound, boolean moved) { }

    private void resetFriendListToTop() {
        if (moveList(true).moved()) page.waitForTimeout(800);
    }

    /** 仅核对接收方与编辑器，不聚焦、输入或提交消息。 */
    public void checkSelectedConversation() {
        requireNoRiskVerification();
        locateInput(selectedTarget);
    }

    public void checkSparkPicker() {
        requireNoRiskVerification();
        try {
            Locator spark = prepareSpark(selectedTarget);
            spark.click(new Locator.ClickOptions().setTrial(true).setTimeout(3000));
        } finally {
            new SparkPicker(page).dismissIfOpen();
        }
        log.info("原生续火花已唯一定位并通过可点击性检查，未发送");
    }

    private Locator locateInput(String target) {
        if (target == null) throw new IllegalStateException("未选择会话，停止发送");
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        String reason = "输入框尚未加载";
        while (System.nanoTime() < deadline) {
            Locator input = dom.editor();
            int count = input.count();
            if (count != 1) {
                reason = count == 0 ? "没有可见的私信输入框" : "存在多个候选输入框";
            } else if (!input.isEditable()) {
                reason = "私信输入框不可编辑";
            } else {
                String status = dom.checkTarget(input, target, selectedGroup);
                if ("matched".equals(status)) {
                    if (!editorText(input).isEmpty()) throw new IllegalStateException("输入框已有草稿，未发送");
                    return input;
                }
                reason = switch (status) {
                    case "different" -> "当前会话标题与目标昵称不一致";
                    case "ambiguous" -> "会话标题存在多个候选昵称";
                    default -> "未定位到输入框所在面板的会话标题";
                };
            }
            page.waitForTimeout(200);
        }
        requireNoRiskVerification();
        dom.logEditorFailure(reason, target);
        throw new IllegalStateException(reason + "，未发送" + dom.diagnostics());
    }

    private String editorText(Locator input) {
        Object value = input.evaluateAll("els => els.length === 1 ? (els[0].value ?? els[0].innerText) : null");
        if (!(value instanceof String text)) throw new IllegalStateException("输入框已变化，无法核对内容");
        return TextNormalizer.normalize(text);
    }

    private void typeMessage(Locator input, String message) {
        String[] lines = message.split("\\R", -1);
        for (int index = 0; index < lines.length; index++) {
            input.pressSequentially(lines[index],
                    new Locator.PressSequentiallyOptions().setDelay(35));
            if (index < lines.length - 1) input.press("Shift+Enter");
        }
    }
}
