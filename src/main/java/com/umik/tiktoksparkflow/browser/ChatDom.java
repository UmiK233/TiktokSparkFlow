package com.umik.tiktoksparkflow.browser;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.umik.tiktoksparkflow.utils.TextNormalizer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 聊天页的定位策略。所有候选均重新查询，避免缓存虚拟列表已回收的节点。 */
final class ChatDom {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ChatDom.class);
    private static final String READ_ROWS = loadScript("chat-rows.js");
    private static final String CHECK_TARGET = loadScript("chat-target.js");
    private final Page page;
    private final Set<String> knownNames;
    private boolean structureLogged;
    private static final String NAME = "[class*='item-header-name'], [data-e2e*='nickname'], "
            + "[data-testid*='conversation-name'], [class*='nickname' i], [class*='user-name' i], "
            + "[class*='conversation-name' i], [class*='session-name' i], [class*='item-title' i]";
    private static final List<String> ROWS = List.of(
            // 标题与头像分属两个直接子列。限制层级，避免把虚拟列表的外层容器也计作会话。
            // 头像可能直接放在左列，也可能包在 span 内。优先匹配整行，避免把头像列当成会话。
            "div[class*='item' i]:visible:has(> div > div[class*='avatar' i], > div > img,"
                    + " > div > span > div[class*='avatar' i], > div > span > img)"
                    + ":has(> div > div[class*='title' i] > div[class*='title' i])",
            "[class*='semi-list-item-body']:visible:has([class*='item-header-name'])",
            ":is([data-e2e*='conversation-item'], [data-testid*='conversation-item'], "
                    + "[class*='conversation-item' i], [class*='session-item' i], "
                    + "[class*='chat-list-item' i]):visible:has(" + NAME + ")",
            ":is(li, [role='listitem'], [role='option'], .semi-list-item-body):visible"
                    + ":has(img, [class*='avatar' i]):has(" + NAME + ")",
            ":is([role='list'], [role='listbox'], [class*='conversation-list' i], "
                    + "[class*='session-list' i], [class*='chat-list' i]) > "
                    + ":is(div,li):visible:has(img):has(:is(strong,h3,h4,[role='heading']))",
            ":is([class*='conversationItem' i], [class*='sessionItem' i], [class*='chatItem' i], "
                    + "[class*='conversation-item' i], [class*='session-item' i], .semi-list-item, "
                    + "[role='listbox'] > [role='option'], [class*='conversationList' i] > div, "
                    + "[class*='session-list' i] > div):visible:has(img, [class*='avatar' i])");
    ChatDom(Page page) {
        this(page, List.of());
    }

    ChatDom(Page page, List<String> knownNames) {
        this.page = page;
        this.knownNames = Set.copyOf(knownNames);
    }

    private static String loadScript(String filename) {
        try (var stream = ChatDom.class.getResourceAsStream("/browser/" + filename)) {
            if (stream == null) throw new IllegalStateException("缺少会话解析脚本 " + filename);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    Locator tab(String label) {
        String labels = switch (label) {
            case "朋友私信" -> "朋友私信|好友私信|朋友消息|好友消息|朋友|好友|互关朋友|互关好友|朋友聊天";
            case "默认会话" -> "全部|全部消息|全部会话|全部私信";
            case "群消息" -> "群消息|群聊消息|群聊";
            default -> throw new IllegalArgumentException("未知会话标签");
        };
        Pattern text = Pattern.compile("^(?:" + labels + ")\\s*(?:[（(]?\\d+\\+?[）)]?)?$");
        Locator controls = page.locator(":is([role='tab'],button,[class*='tab' i], [role='menuitem']):visible")
                .filter(new Locator.FilterOptions().setHasText(text));
        if (controls.count() == 1) return controls;
        return page.getByText(text).and(page.locator(":visible"));
    }

    record Row(int index, String name, String avatar) {}

    // 一次读取同一帧的昵称和头像，避免每滚动一屏都逐项跨进程查询。
    List<Row> snapshot() {
        Locator entries = entries();
        if (!(entries.evaluateAll(READ_ROWS, NAME) instanceof List<?> items)) {
            throw new IllegalStateException("会话解析脚本返回结果异常");
        }
        // 不把缓存名单传入网页。至少两个不同的已知昵称出现在相同位置，才推断新昵称。
        Map<String, Set<String>> anchors = new HashMap<>();
        for (Object item : items) {
            Map<?, ?> data = (Map<?, ?>) item;
            String candidate = (String) data.get("candidate");
            if (!candidate.isBlank() && knownNames.contains(candidate)) {
                anchors.computeIfAbsent((String) data.get("path"), key -> new HashSet<>()).add(candidate);
            }
        }
        var rows = new ArrayList<Row>();
        int fallback = 0;
        for (Object item : items) {
            Map<?, ?> data = (Map<?, ?>) item;
            String name = (String) data.get("name");
            if (name.isBlank()) {
                String candidate = (String) data.get("candidate");
                Set<String> matches = anchors.get(data.get("path"));
                if (candidate.isBlank() || matches == null
                        || (matches.size() < 2 && !matches.contains(candidate))) continue;
                name = candidate;
                fallback++;
            }
            String avatar = (String) data.get("avatar");
            rows.add(new Row(((Number) data.get("index")).intValue(), TextNormalizer.normalize(name),
                    avatar.startsWith("//") ? "https:" + avatar : avatar));
        }
        log.info("会话解析：去重后行数={}，识别昵称={}，其中结构匹配={}", items.size(), rows.size(), fallback);
        if (!structureLogged && rows.isEmpty() && !items.isEmpty()) {
            structureLogged = true;
            // 仅记录节点层级、通用样式标记和文本是否存在，排查时不输出私信、昵称或链接。
            Object shape = entries.evaluateAll("""
                    rows => rows.slice(0, 2).map(row => {
                      const tags = ['item','body','header','title','name','avatar','time','text','label',
                                    'content','message','desc','preview','summary','badge','tag','user'];
                      return [row, ...row.querySelectorAll('*')].slice(0, 35).map(el => {
                        let depth = 0;
                        for (let n = el; n && n !== row; n = n.parentElement) depth++;
                        const css = (el.getAttribute('class') || '').toLowerCase();
                        const hints = tags.filter(tag => css.includes(tag));
                        if (el.hasAttribute('title')) hints.push('@title');
                        if (el.hasAttribute('aria-label')) hints.push('@aria-label');
                        if ([...el.childNodes].some(n => n.nodeType === 3 && n.nodeValue.trim())) hints.push('#text');
                        return depth + ':' + el.tagName + '.' + hints.join('.');
                      });
                    })
                    """);
            log.warn("未识别昵称，匿名会话节点结构={}", shape);
        }
        return rows;
    }

    Locator entries() {
        for (String selector : ROWS) {
            Locator rows = page.locator(selector);
            if (rows.count() > 0) return rows;
        }
        return page.locator(ROWS.get(0));
    }

    private static final String EDITABLE = ":is(textarea, input[type='text'], [contenteditable='true'], "
            + "[contenteditable='plaintext-only']):visible:not([role='searchbox']):not([data-placeholder*='搜索'])"
            + ":not([placeholder*='搜索']):not([aria-label*='搜索'])";

    Locator editor() {
        Locator named = page.locator(EDITABLE + ":is([placeholder*='消息'], [data-placeholder*='消息'], "
                + "[aria-label*='消息'])");
        if (named.count() > 0) return named;
        return page.locator(EDITABLE + ":not(input)");
    }

    // 富文本编辑器有内容时会移除占位属性。聚焦后不可继续沿用占位属性定位。
    Locator focusedEditor() {
        return page.locator(EDITABLE + ":focus");
    }

    // 仅在输入框所在面板核对标题，不允许左侧列表或消息正文充当会话标题。
    boolean matches(Locator editor, String target) {
        return matches(editor, target, false);
    }

    boolean matches(Locator editor, String target, boolean group) {
        return "matched".equals(checkTarget(editor, target, group));
    }

    String checkTarget(Locator editor, String target, boolean group) {
        if (target == null || target.isBlank()) return "missing";
        String result = (String) editor.evaluateAll("(nodes, target) => nodes.length === 1 ? ("
                + CHECK_TARGET + ")(nodes[0], target) : 'missing'", TextNormalizer.normalize(target));
        if (!result.startsWith("memberCount:")) return result;
        if (!group) return "different";
        String fullTitle = result.substring("memberCount:".length());
        return knownNames.contains(fullTitle) ? "ambiguous" : "matched";
    }

    void logEditorFailure(String reason, String target) {
        // 只保留元素类型、通用样式标记和相对层级，不记录昵称、正文或链接。
        Object structure = editor().evaluateAll("""
                (inputs, target) => {
                  const tokens = ['chat','panel','title','head','name','editor','input','header','info',
                    'container','box','message','item','content','top','list','tag','body','detail'];
                  function path(node) {
                    const parts = [];
                    while (node && parts.length < 10) {
                      const css = (node.getAttribute('class') || '').toLowerCase();
                      parts.push(node.tagName + '.' + tokens.filter(t => css.includes(t)).join('.'));
                      node = node.parentElement;
                    }
                    return parts.join(' > ');
                  }
                  const labels = [...document.querySelectorAll('div,span,h1,h2,h3,strong,b,header')]
                    .filter(el => el.getClientRects().length && [...el.childNodes]
                      .some(n => n.nodeType === 3 && n.nodeValue.trim() === target));
                  return {editors: inputs.slice(0,3).map(path), labels: labels.slice(0,5).map(path)};
                }
                """, target);
        log.warn("发送前检查失败，原因={}，匿名输入区和标题结构={}", reason, structure);
    }

    String diagnostics() {
        return "（朋友标签=" + tab("朋友私信").count() + "，群标签=" + tab("群消息").count()
                + "，可见会话项=" + entries().count() + "，候选输入框=" + editor().count() + "）";
    }
}
