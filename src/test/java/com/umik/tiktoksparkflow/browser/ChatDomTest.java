package com.umik.tiktoksparkflow.browser;

import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.umik.tiktoksparkflow.config.TiktokSenderConfiguration;
import com.umik.tiktoksparkflow.dto.SendCommand;
import com.umik.tiktoksparkflow.entity.FriendListEntity;
import com.umik.tiktoksparkflow.mapper.FriendListMapper;
import com.umik.tiktoksparkflow.mapper.FriendSelectionMapper;
import com.umik.tiktoksparkflow.mapper.SendHistoryMapper;
import com.umik.tiktoksparkflow.service.RuntimeSettingsService;
import com.umik.tiktoksparkflow.service.impl.SendServiceImpl;
import com.umik.tiktoksparkflow.vo.RuntimeSettingsVO;
import com.umik.tiktoksparkflow.enums.ConversationType;
import com.umik.tiktoksparkflow.utils.SendReceiptParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named = "chat.dom.test", matches = "true")
class ChatDomTest {
    @Test
    void defaultListCanArriveLateWhileDeferredScriptBlocksDomReady() {
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.route("**/*", route -> {
                if (route.request().url().endsWith("/slow.js")) return;
                route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                        <script defer src="/slow.js"></script>
                        <button role="tab">群消息</button>
                        <header></header><textarea placeholder="消息"></textarea>
                        <ul hidden><li onclick="document.querySelector('header').innerText=this.innerText">
                        <img><span class="nickname">小明</span></li></ul>
                        <script>setTimeout(() => document.querySelector('ul').hidden=false, 17000)</script>
                        """));
            });
            var config = new TiktokSenderConfiguration();
            config.setNavigationTimeout(java.time.Duration.ofSeconds(2));
            var client = new TiktokCreatorClient(page, config, new SendReceiptParser());
            client.selectFriend("小明", ConversationType.DEFAULT);
            assertEquals("小明", page.locator("header").innerText());
        }
    }

    @Test
    void slowWorkspaceIsNotMistakenForExpiredLogin() {
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.route("**/*", route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("text/html; charset=utf-8").setBody("""
                            <main>正在加载</main>
                            <script>setTimeout(() => document.querySelector('main').innerHTML =
                              '<button role="tab">朋友私信</button><div class="sessionItem"><img><span class="displayName">测试好友甲</span></div>', 11000)</script>
                            """)));
            var config = new TiktokSenderConfiguration();
            var client = new TiktokCreatorClient(page, config, new SendReceiptParser());
            assertTrue(client.checkAuthentication());
            page.evaluate("window.syncPage = true");
            assertEquals(java.util.List.of("测试好友甲"), client.listFriends());
            assertEquals(true, page.evaluate("window.syncPage"));
            page.setContent("<main>加载失败</main>");
            config.setAuthenticationCheckTimeout(java.time.Duration.ofMillis(100));
            var error = assertThrows(IllegalStateException.class, client::requireAuthentication);
            assertTrue(error.getMessage().contains("加载超时"));
        }
    }

    @Test
    void pollingKeepsRedirectedLoginPageUntilWorkspaceAppears() {
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            var loads = new java.util.concurrent.atomic.AtomicInteger();
            page.route("**/*", route -> {
                loads.incrementAndGet();
                route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                        .setBody("<button role='tab'>好友</button><div class='login-img-code-wrapper'>"
                                + "<span>扫码登录</span><canvas width='150' height='150'></canvas></div>"));
            });
            page.navigate("https://login.invalid/redirect");
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            assertFalse(client.checkAuthentication());
            assertFalse(client.captureLoginQr().imageData().isBlank());
            page.locator("span").evaluate("el => el.textContent = '已扫码，请在手机上确认'");
            assertFalse(client.captureLoginQr().loggedIn());
            page.locator("canvas").evaluate("el => el.remove()");
            assertTimeout(java.time.Duration.ofSeconds(2), () -> {
                var waiting = client.captureLoginQr();
                assertFalse(waiting.loggedIn());
                assertTrue(waiting.imageData().isBlank());
            });
            page.setContent("<button role='tab'>群消息</button>");
            assertTrue(client.captureLoginQr().loggedIn());
            assertEquals(1, loads.get());
        }
    }

    @Test
    void opensUnlabelledSmileBesideSendArrowOnly() {
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setContent("""
                    <style>svg {width:28px;height:28px;vertical-align:middle}</style>
                    <div><div><svg class="Input_inputIcon" onclick="document.title='file'"></svg></div>
                      <div class="Input_input">
                        <div contenteditable="true"></div>
                        <svg class="Input_icon" onclick="picker.hidden=false"><circle r="14" cx="14" cy="14"/></svg>
                        <svg class="InputBtn_send_btn" onclick="document.title='send'"></svg>
                      </div>
                    </div>
                    <div class="emoji-panel" id="picker" hidden>
                      <button title="续火花" onclick="document.title='spark'">火</button>
                    </div>
                    """);
            var button = new SparkPicker(page).open(new ChatDom(page).editor());
            assertTrue(button.isVisible());
            assertEquals("", page.title());
        }
    }

    @Test
    void sparkCheckDoesNotSendAndDirectClickSendsExactlyOnce() {
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(3000);
            var posts = new java.util.concurrent.atomic.AtomicInteger();
            page.route("**/*", route -> {
                if (route.request().url().equals("https://chat.invalid/")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                        <button role="tab">朋友私信</button>
                        <aside><div class="sessionItem"><img><span class="displayName">小明</span></div></aside>
                        <main><header>小明</header>
                          <div role="log"><div><img><span>续火花</span></div></div>
                          <footer><textarea placeholder="输入消息"></textarea>
                            <button aria-label="表情" onclick="picker.hidden=false">笑脸</button>
                          </footer>
                        </main>
                        <div id="picker" class="emoji-panel" hidden>
                          <div onclick="fetch('/v1/message/send',{method:'POST'});picker.hidden=true">
                            <img style="width:40px;height:40px"><div>续火花</div>
                          </div>
                          <div><img><div>比心</div></div><div><img><div>雷神</div></div>
                        </div>
                        <script>
                          document.onkeydown = e => {
                            if(e.key==='Escape') picker.hidden=true;
                            if(e.key==='Enter') document.title='unexpected Enter';
                          };
                          document.oninput = () => document.title='unexpected text';
                        </script>
                        """));
                } else if (route.request().url().equals("https://chat.invalid/v1/message/send")) {
                    posts.incrementAndGet();
                    route.fulfill(new Route.FulfillOptions().setBody("{\"status_code\":0}"));
                } else route.abort();
            });
            page.navigate("https://chat.invalid/");
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            client.selectFriend("小明", ConversationType.FRIEND);
            client.checkSparkPicker();
            assertEquals(0, posts.get());
            assertTrue(client.sendAndConfirm(TiktokCreatorClient.NATIVE_SPARK).accepted());
            assertEquals(1, posts.get());
            assertEquals("", page.title());
            client.selectFriend("小明", ConversationType.FRIEND);
            page.locator("footer button").evaluate("el => el.addEventListener('click', () => document.querySelector('header').innerText='小红')");
            assertThrows(IllegalStateException.class, () -> client.sendAndConfirm(TiktokCreatorClient.NATIVE_SPARK));
            assertEquals(1, posts.get());

            // 群名后有成员数，打开表情面板后仍须确认接收方。全部请求由本地路由拦截。
            page.reload();
            page.locator("button[role=tab]").evaluate("el => el.textContent='群消息'");
            page.locator("header").evaluate("el => el.innerHTML='<div class=chat-title>小明（7）</div>'");
            var dom = new ChatDom(page);
            assertFalse(dom.matches(dom.editor(), "小明"));
            assertTrue(dom.matches(dom.editor(), "小明", true));
            assertFalse(dom.matches(dom.editor(), "小", true));
            assertFalse(new ChatDom(page, java.util.List.of("小明（7）")).matches(dom.editor(), "小明", true));
            client.selectFriend("小明", ConversationType.GROUP);
            client.checkSparkPicker();
            assertEquals(1, posts.get());
            page.locator(".chat-title").evaluate("el => el.textContent='小明 (8人)'");
            assertTrue(client.sendAndConfirm(TiktokCreatorClient.NATIVE_SPARK).accepted());
            assertEquals(2, posts.get());
            page.locator(".chat-title").evaluate("el => el.textContent='小明 (分群)'");
            assertFalse(dom.matches(dom.editor(), "小明", true));
            assertTrue(dom.matches(dom.editor(), "小明 (分群)", true));
        }
    }

    @Test
    void recordsOnlyAcceptedReceiptsEvenWithoutBubbles(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        try (var playwright = Playwright.create();
             var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(1500);
            page.route("**/*", route -> {
                if (route.request().url().equals("https://chat.invalid/")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <button role="tab">朋友私信</button>
                            <aside><div class="sessionItem"><img><span class="displayName">小明</span></div></aside>
                            <main><header>小明</header><textarea placeholder="输入消息"></textarea></main>
                            <script>
                              document.querySelector('textarea').onkeydown = function(event) {
                                if (event.key !== 'Enter') return;
                                event.preventDefault();
                                if (this.value !== 'timeout') fetch('/v1/message/send', {method:'POST',body:this.value});
                                this.value = '';
                              };
                            </script>
                            """));
                } else if (route.request().url().equals("https://chat.invalid/v1/message/send")) {
                    var result = new Route.FulfillOptions();
                    if ("error".equals(route.request().postData())) result.setStatus(503);
                    result.setBody("reject".equals(route.request().postData())
                            ? "{\"decision\":\"REJECT\"}" : "{\"status_code\":0}");
                    route.fulfill(result);
                } else route.abort();
            });
            page.navigate("https://chat.invalid/");
            var config = new TiktokSenderConfiguration();
            config.setSendHistoryDir(dir.toString());
            var history = new SendHistoryMapper(config, new tools.jackson.databind.ObjectMapper());
            var runtime = mock(BrowserRuntime.class);
            when(runtime.execute(any())).thenAnswer(call ->
                    call.<java.util.function.Function<com.microsoft.playwright.Page, ?>>getArgument(0).apply(page));
            var friends = mock(FriendListMapper.class);
            when(friends.load()).thenReturn(new FriendListEntity(java.util.List.of("小明"), java.util.Map.of(),
                    java.util.Map.of("小明", ConversationType.FRIEND), ""));
            var settings = mock(RuntimeSettingsService.class);
            var values = mock(RuntimeSettingsVO.class);
            when(settings.get()).thenReturn(values);
            when(values.allowRepeatedSend()).thenReturn(true);
            var service = new SendServiceImpl(config, new SendReceiptParser(), new SingleUserProfileGuard(),
                    runtime, mock(FriendSelectionMapper.class), friends, history, settings);
            assertFalse(service.send(new SendCommand("小明", "", false)).sent());
            for (String message : java.util.List.of("reject", "error", "timeout")) {
                var error = assertThrows(IllegalStateException.class,
                        () -> service.send(new SendCommand("小明", message, true)));
                if ("timeout".equals(message)) assertTrue(error.getMessage().contains("等待抖音回执超时"));
            }
            assertTrue(history.records(history.today()).isEmpty());
            var sent = service.send(new SendCommand("小明", "ok", true));
            assertTrue(sent.sent());
            assertTrue(sent.receipt().accepted());
            assertEquals(1, history.records(history.today()).size());
            assertEquals("ok", history.records(history.today()).get(0).message());
        }
    }

    @Test
    void submitsOnceWhenTypingRemovesPlaceholderAndSendingBlursEditor() {
        try (var playwright = Playwright.create();
             var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(2000);
            var posts = new java.util.concurrent.atomic.AtomicInteger();
            page.route("**/*", route -> {
                if (route.request().url().equals("https://chat.invalid/")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <button role="tab">朋友私信</button>
                            <aside><div class="sessionItem"><img><span class="displayName">小明</span></div></aside>
                            <main><header>小明</header>
                              <div contenteditable="true" data-placeholder="输入消息"></div>
                            </main>
                            <script>
                              const editor = document.querySelector('[contenteditable]');
                              editor.oninput = () => editor.removeAttribute('data-placeholder');
                              editor.onkeydown = async event => {
                                if (event.key !== 'Enter' || event.shiftKey) return;
                                event.preventDefault();
                                const text = editor.innerText;
                                await fetch('/v1/message/send', {method:'POST', body:text});
                                editor.blur();
                                editor.replaceChildren();
                                editor.dataset.placeholder = '输入消息';
                                const bubble = document.createElement('div');
                                bubble.dataset.direction = 'outgoing';
                                bubble.textContent = text;
                                document.querySelector('main').append(bubble);
                              };
                            </script>
                            """));
                } else if (route.request().url().equals("https://chat.invalid/v1/message/send")) {
                    posts.incrementAndGet();
                    route.fulfill(new Route.FulfillOptions().setBody("{}"));
                } else route.abort();
            });
            page.navigate("https://chat.invalid/");
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            client.selectFriend("小明", ConversationType.FRIEND);
            client.sendAndConfirm("续火花");
            assertEquals("续火花", page.locator("[data-direction=outgoing]").innerText());
            assertEquals(1, posts.get());
            assertFalse((boolean) page.locator("[contenteditable]").evaluate("el => el === document.activeElement"));

            client.selectFriend("小明", ConversationType.FRIEND);
            page.locator("[contenteditable]").evaluate("""
                    el => el.addEventListener('input', () => document.querySelector('header').innerText = '小红')
                    """);
            var error = assertThrows(IllegalStateException.class, () -> client.sendAndConfirm("停止测试"));
            assertTrue(error.getMessage().contains("会话标题或输入内容发生变化"));
            assertEquals(1, posts.get(), "输入过程中切换会话不能触发第二次提交");
        }
    }

    @Test
    void verifiesRecipientInEditorPanelWithoutTypingOrUsingMessageText() {
        try (var playwright = Playwright.create();
             var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setContent("""
                    <button role="tab">朋友私信</button>
                    <aside><div class="sessionItem"><img><span class="displayName">小明</span></div></aside>
                    <main>
                      <div class="imHeader-v2"><div class="user-info"><div class="userNickname">小明</div>
                          <span>关注中</span></div></div>
                      <div role="log" style="height:200px"><div>小明</div></div>
                      <div><div contenteditable="true" data-placeholder="输入消息"></div></div>
                    </main>
                    <script>
                      document.querySelector('[contenteditable]').addEventListener('input', () => document.title='typed');
                      document.querySelector('[contenteditable]').addEventListener('focus', () => document.title='focused');
                    </script>
                    """);
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            client.selectFriend("小明", ConversationType.FRIEND);
            client.checkSelectedConversation();
            assertEquals("", page.title());
            var dom = new ChatDom(page);
            var editor = dom.editor();
            page.locator(".userNickname").evaluate("el => el.textContent = '小红'");
            assertFalse(dom.matches(editor, "小明"));
            page.locator(".imHeader-v2").evaluate("el => el.remove()");
            assertFalse(dom.matches(editor, "小明"));
            page.locator("main").evaluate("el => el.insertAdjacentHTML('afterbegin', '<div><span>小明</span><button>更多</button></div>')");
            assertTrue(dom.matches(editor, "小明"));
            page.locator("[role=log]").evaluate("el => el.innerHTML = '<h3>小红</h3>'");
            assertFalse(dom.matches(editor, "小红"));
        }
    }

    @Test
    void readsOnlyDirectTitleTextFromCreatorRowsWithTagsAndTime() {
        try (var playwright = Playwright.create();
             var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            // 按实际日志中的匿名节点层级构造：标题右侧带徽标、数字、时间，下面是私信预览。
            String fixture = """
                    <button role="tab">朋友私信</button>
                    <div class="conversationList"><div>
                      <div></div>
                      <div id="rows"></div>
                    </div></div>
                    <main><header>未选择</header></main>
                    <script>
                    for (let i = 1; i <= 31; i++) {
                      const row = document.createElement('div');
                      row.className = 'conversationItem-a';
                      row.innerHTML = `
                        <div class="item-left">
                          ${i === 1 ? '<img src="//img.invalid/avatar/1">' :
                            '<div class="avatar"><span class="avatar-icon"><img src="//img.invalid/avatar/' + i + '"></span></div>'}
                        </div>
                        <div class="item-right">
                          <div class="item-title">
                            <div class="item-title-content">联系人${i}</div>
                            <div class="item-title-tag">
                              <div class="item-title-tag-icon"><div><img><div class="text">99</div></div></div>
                              <div class="item-title-tag-right"><div class="item-title-tag-time">昨天</div></div>
                            </div>
                          </div>
                          <div class="item-time-desc"><div class="item-desc"><div class="item-desc-body">
                            <pre class="item-text">联系人15</pre>
                          </div></div><div></div></div>
                        </div>`;
                      row.onclick = () => document.querySelector('header').innerText = '联系人' + i;
                      document.querySelector('#rows').append(row);
                    }
                    </script>
                    """;
            // 服务器新版将两种头像都包在 span 内，头像列也能命中旧版宽泛的行选择器。
            String wrapped = fixture + """
                    <style>.conversationItem-left {width:40px;height:40px}</style>
                    <script>
                      for (const left of document.querySelectorAll('.item-left')) {
                        left.className = 'conversationItem-left';
                        const span = document.createElement('span');
                        span.append(left.firstElementChild);
                        left.append(span);
                      }
                    </script>
                    """;
            String virtualList = wrapped.replace("<button role=\"tab\">朋友私信</button>", "") + """
                    <style>
                      .conversationList {height:892px; overflow-y:auto}
                      #rows {position:relative; height:2814px}
                      #rows > div {position:absolute; height:90px; overflow:hidden; width:300px}
                    </style>
                    <script>
                      const list = document.querySelector('.conversationList');
                      function updateRows() {
                        [...document.querySelector('#rows').children].forEach((row, i) => {
                          const offset = i * 90;
                          row.style.top = offset + 'px';
                          row.hidden = offset + 90 < list.scrollTop || offset > list.scrollTop + list.clientHeight;
                        });
                      }
                      list.addEventListener('scroll', updateRows);
                      updateRows();
                    </script>
                    """;
            page.route("**/*", route -> {
                if (route.request().isNavigationRequest()) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody(virtualList));
                } else {
                    route.abort();
                }
            });
            page.setContent(fixture);
            var dom = new ChatDom(page);
            var rows = dom.snapshot();
            assertEquals(31, rows.size());
            for (int i = 0; i < rows.size(); i++) {
                assertEquals("联系人" + (i + 1), rows.get(i).name());
                assertEquals("https://img.invalid/avatar/" + (i + 1), rows.get(i).avatar());
            }
            page.setContent(wrapped);
            assertEquals(31, page.locator(".conversationItem-left > span").count());
            assertEquals(rows.stream().map(ChatDom.Row::name).toList(),
                    dom.snapshot().stream().map(ChatDom.Row::name).toList());
            assertEquals(31, dom.entries().count());
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            client.selectFriend("联系人15", ConversationType.FRIEND);
            assertEquals("联系人15", page.locator("header").innerText());
            var synced = client.listFriendsWithAvatars();
            assertEquals(rows.stream().map(ChatDom.Row::name).toList(), synced.friends());
            assertEquals(31, synced.avatars().size());
            client.selectFriend("联系人15", ConversationType.DEFAULT);
            assertEquals("联系人15", page.locator("header").innerText());
        }
    }

    @Test
    void resolvesNestedNamesAndUsesOnlyVerifiedFieldsForUnlabelledRows() {
        try (var playwright = Playwright.create();
             var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setContent("""
                    <div class="semi-list-item-body"><div class="semi-list-item-body-main">
                      <div class="item-header-name-wrap"><span class="item-header-name-v2">小明</span></div>
                      <span class="preview">昨天的消息</span>
                    </div></div>
                    <div class="semi-list-item-body"><span class="item-header-name-x">小红</span>
                      <span class="item-header-name-tag">小红</span></div>
                    """);
            var dom = new ChatDom(page);
            assertEquals(3, dom.entries().count());
            assertEquals(java.util.List.of("小明", "小红"), dom.snapshot().stream().map(ChatDom.Row::name).toList());
            page.setContent("""
                    <button role="tab">朋友私信</button>
                    <div class="sessionItem"><img><div class="preview">小明</div></div>
                    <div class="sessionItem"><img><div><span>小明</span><time>12:00</time></div></div>
                    <div class="sessionItem"><img><div><span>小红</span><time>12:00</time></div></div>
                    <div class="sessionItem" onclick="document.querySelector('header').innerText='小林'">
                      <img><div><span>小林</span><time>12:00</time></div></div>
                    <header>未选择</header>
                    """);
            assertTrue(dom.snapshot().isEmpty());
            var known = java.util.List.of("小明", "小红");
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser(), known);
            var rows = new ChatDom(page, known).snapshot();
            assertEquals(java.util.List.of("小明", "小红", "小林"), rows.stream().map(ChatDom.Row::name).toList());
            client.selectFriend("小林", ConversationType.FRIEND);
            assertEquals("小林", page.locator("header").innerText());
        }
    }

    @Test
    void waitsForNewGroupRowsWithoutClickingSameNamedFriend() {
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setContent("""
                    <button role="tab" onclick="setTimeout(() => {
                      document.querySelector('ul').innerHTML = '<li><img><span class=nickname>同名</span></li>';
                      document.querySelector('li').onclick=()=>window.clicked='group';
                    }, 300)">群消息</button>
                    <ul><li onclick="window.clicked='friend'"><img><span class="nickname">同名</span></li>
                    <li><img><span class="nickname">其他</span></li></ul>
                    """);
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            client.selectFriend("同名", ConversationType.GROUP);
            assertEquals("group", page.evaluate("window.clicked"));
        }
    }

    @Test
    void scansPastAmbiguousTabsAndLoadsAnotherRowOnScroll() {
        try (var playwright = Playwright.create();
             var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.route("**/*", route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("text/html; charset=utf-8").setBody("""
                    <button>全部</button><button>全部消息</button>
                    <button role="tab" aria-selected="false" onclick="
                      this.setAttribute('aria-selected','true');
                      document.querySelectorAll('li:not(:nth-child(63))').forEach(row => row.remove())
                    ">群消息</button>
                    <style>ul{height:500px;overflow-y:auto}li{height:10px}</style>
                    <ul></ul><main><header>未选择</header></main>
                    <script>
                    const list=document.querySelector('ul');
                    const group = document.querySelector('button[role=tab]');
                    let blocked = false;
                    list.addEventListener('scroll', () => {
                      if (!blocked && list.scrollTop > 0 && list.scrollTop + list.clientHeight >= list.scrollHeight) {
                        blocked = true;
                        group.disabled = true;
                        setTimeout(() => group.disabled = false, 5600);
                      }
                    });
                    list.onscroll=()=>{
                      if (list.scrollTop>0 && list.children.length===63) {
                        list.insertAdjacentHTML('beforeend','<li><img><span class="nickname">滚动后加载</span></li>');
                      }
                    };
                    for(let i=1; i<=63; i++) {
                      const row=document.createElement('li');
                      row.innerHTML='<img><span class="nickname-wrap"><span class="nickname">会话'+i+'</span></span>';
                      row.onclick=()=>document.querySelector('header').innerText=row.innerText;
                      document.querySelector('ul').append(row);
                    }
                    </script>
                    """)));
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            var loads = new java.util.concurrent.atomic.AtomicInteger();
            page.onDOMContentLoaded(ignored -> loads.incrementAndGet());
            var snapshot = client.listFriendsWithAvatars();
            assertEquals(1, loads.get(), "切换群消息不应重新请求私信首页");
            assertEquals(64, snapshot.friends().size());
            assertTrue(snapshot.friends().contains("滚动后加载"));
            assertEquals(ConversationType.DEFAULT, snapshot.conversationTypes().get("会话1"));
            assertEquals(ConversationType.GROUP, snapshot.conversationTypes().get("会话63"));
            // 模拟群标签丢失选中属性，且群里有同名目标，不能在旧列表点击。
            page.evaluate("document.querySelector('[role=tab]').removeAttribute('aria-selected')");
            page.evaluate("document.querySelector('li .nickname').textContent='会话1'");
            client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            client.selectFriend("会话1", ConversationType.DEFAULT);
            assertEquals(2, loads.get(), "从群聊返回默认列表时必须先恢复私信首页");
            assertEquals("会话1", page.locator("header").innerText());
            page.evaluate("window.reuseProbe = true");
            // 定时任务为每个好友创建新客户端，但应复用原页面。
            client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            client.selectFriend("会话3", ConversationType.DEFAULT);
            assertEquals("会话3", page.locator("header").innerText());
            client.selectFriend("会话2", ConversationType.FRIEND);
            assertEquals(true, page.evaluate("window.reuseProbe"));
            assertEquals("会话2", page.locator("header").innerText());
            page.evaluate("document.querySelectorAll('li:not(:first-child)').forEach(row => row.remove())");
            long start = System.nanoTime();
            client.selectFriend("会话3", ConversationType.DEFAULT);
            assertTrue(System.nanoTime() - start < java.time.Duration.ofSeconds(12).toNanos());
            assertEquals(3, loads.get());
            assertEquals("会话3", page.locator("header").innerText());
        }
    }

    @Test
    void detectsLegacyAndSemanticMarkupAndRejectsWrongRecipient() {
        try (var playwright = Playwright.create();
             var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            var dom = new ChatDom(page);
            page.setContent("<button role='tab'>好友私信</button>");
            assertTrue(new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser()).checkAuthentication());
            page.setContent("""
                    <div id="sub-app"><span>朋友私信</span>
                    <div class="semi-list-item-body semi-list-item-body-flex-start">
                      <span class="item-header-name-abc">小明</span></div></div>
                    """);
            assertEquals(1, dom.tab("朋友私信").count());
            assertEquals("小明", dom.snapshot().get(0).name());
            page.setContent("""
                    <button role="tab">好友私信 (3)</button><button>群聊</button>
                    <aside role="list"><div><img><strong>小明</strong></div></aside>
                    <textarea placeholder="搜索消息"></textarea>
                    <main><header><h3>小红</h3></header>
                    <textarea placeholder="输入消息"></textarea></main>
                    """);
            assertEquals(1, dom.tab("朋友私信").count());
            assertEquals(1, dom.tab("群消息").count());
            assertEquals("小明", dom.snapshot().get(0).name());
            assertEquals(1, dom.editor().count());
            assertFalse(dom.matches(dom.editor(), "小明"));
            assertTrue(dom.matches(dom.editor(), "小红"));
            page.setContent("<main><textarea></textarea><textarea></textarea></main>");
            assertEquals(2, dom.editor().count());
            assertFalse(dom.matches(dom.editor().first(), "小明"));

            page.route("**/*", route -> {
                if (route.request().url().equals("https://chat.invalid/")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <button role="tab" aria-selected="true">好友私信</button>
                            <div role="list"><div class="sessionItem_213" onclick="document.querySelector('.imHeader').innerText='小明'">
                              <span class="avatar_244"></span><span class="displayName_124">小明</span>
                              <span>昨天的消息</span></div></div>
                            <main><div class="imHeader">小红</div><textarea placeholder="输入消息"></textarea></main>
                            <script>
                            document.querySelector('textarea').onkeydown = async function(e) {
                              if (e.key !== 'Enter') return;
                              e.preventDefault();
                              await fetch('/v1/message/send', {method:'POST'});
                              const row = document.createElement('div');
                              row.dataset.direction = 'outgoing';
                              row.textContent = this.value;
                              this.value = '';
                              document.querySelector('main').append(row);
                            };
                            </script>
                            """));
                } else if (route.request().url().equals("https://chat.invalid/v1/message/send")) {
                    route.fulfill(new Route.FulfillOptions().setBody("{}"));
                } else {
                    route.abort();
                }
            });
            page.navigate("https://chat.invalid/");
            var client = new TiktokCreatorClient(page, new TiktokSenderConfiguration(), new SendReceiptParser());
            client.selectFriend("小明", ConversationType.FRIEND);
            client.sendAndConfirm("测试");
            assertThrows(IllegalStateException.class, () -> client.sendAndConfirm("重复"));
        }
    }
}
