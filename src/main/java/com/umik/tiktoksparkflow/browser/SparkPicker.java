package com.umik.tiktoksparkflow.browser;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 表情项点击即发送。这里只负责打开面板和查找，不能在探测时试点表情。 */
final class SparkPicker {
    private static final Logger log = LoggerFactory.getLogger(SparkPicker.class);
    private static final String ICON = ":is([aria-label*='表情'],[title*='表情'],[alt='表情'],"
            + "[data-e2e*='emoji' i],[data-testid*='emoji' i],[class*='emoji' i],"
            + "[class*='emotion' i],[class*='smile' i],[class*='sticker' i],[aria-label='Emoji' i],"
            + "[class*='expression' i],[class*='face-icon' i],[class*='icon-face' i])";
    private static final String PANEL = ":is([role=dialog],[role=grid],[role=listbox],[role=tooltip],"
            + "[class*='popover' i],[class*='popup' i],[class*='panel' i],[class*='picker' i],"
            + "[class*='emoji' i],[class*='emotion' i],[class*='sticker' i],[class*='expression' i])";
    private static final String SPARK = ":is([alt='续火花'],[alt='[续火花]'],[title='续火花'],"
            + "[title='[续火花]'],[aria-label='续火花'],[aria-label='[续火花]'],"
            + "[data-name='续火花'],[data-emoji='[续火花]'],[data-emoji='续火花'],"
            + "[alt='大火花'],[title='大火花'],[aria-label='大火花'])";
    private final Page page;

    SparkPicker(Page page) {
        this.page = page;
    }

    private Locator spark() {
        // 排除消息历史和会话预览。图片及父按钮都有标签时只取内层。
        Locator labelled = page.locator(PANEL + " " + SPARK + ":visible:not(:has(" + SPARK + "))"
                + ":not(:is([role=log],aside,header,[contenteditable],[class*='bubble' i],"
                + "[class*='message-item' i],[class*='box-item' i],[class*='item-desc' i],"
                + "[class*='message-list' i],[class*='messageList' i],[class*='history' i],"
                + "[data-direction],[data-is-self]) *)");
        // 新版把名称放在图片下方，图片本身没有 alt。只在表情网格内取同一格的唯一图片。
        Locator grid = page.locator(PANEL + ":visible:has(:text-is('比心'),:text-is('毁灭博士'),"
                + ":text-is('雷神'),:text-is('吃饺子'),:text-is('笑死'))");
        Locator byCaption = grid.getByText("续火花", new Locator.GetByTextOptions().setExact(true))
                .locator("xpath=ancestor-or-self::*[normalize-space(.)='续火花' and count(.//img)=1][1]")
                .locator("img:visible");
        return labelled.or(byCaption);
    }

    private Locator trigger(Locator editor) {
        Locator scope = editor;
        for (int level = 0; level < 6; level++) {
            scope = scope.locator("xpath=..");
            if (scope.count() != 1) break;
            // 新版输入区的笑脸没有 emoji 标签，和发送箭头同属一个 Input 容器。
            Locator adjacent = scope.locator("[class*='input' i] > svg[class*='input' i][class*='icon' i]"
                    + ":visible:not([class*='send' i]):has(+ svg[class*='send' i])");
            if (adjacent.count() == 1 && Boolean.TRUE.equals(adjacent.evaluate("""
                    icon => {
                      const send = icon.nextElementSibling;
                      const a = icon.getBoundingClientRect(), b = send.getBoundingClientRect();
                      return b.width > 0 && b.height > 0 && a.right <= b.left + 2 &&
                        b.left - a.right < 80 && Math.abs(a.top+a.height/2-b.top-b.height/2) < 16 &&
                        !icon.closest('aside,[role=log],[contenteditable=true]');
                    }
                    """))) return adjacent;
            if (scope.locator("[role=log], [class*='message-list' i], aside").count() > 0) break;
            Locator icons = scope.locator(ICON + ":visible:not(:has(" + ICON + "))"
                    + ":not(:is([contenteditable], [role=log], [class*='bubble' i]) *)"
                    + ":not(:is([role=grid],[role=listbox],[class*='emoji-panel' i],[class*='picker' i]) *)"
                    + ":not(:has([contenteditable],textarea))");
            if (icons.count() == 1) return icons;
        }
        log.warn("未找到唯一笑脸按钮，输入区控件={}", editor.evaluate("""
                input => {
                  const scope = input.parentElement?.parentElement?.parentElement || input.parentElement;
                  return [...scope.querySelectorAll('button,svg,[role=button],img')].slice(-15).map(el =>
                    [el.tagName, ...[el,el.parentElement].map(n => (n.getAttribute('class') || '')
                      .match(/emoji|icon|face|smile|emotion|sticker|tool|btn|button|send|input|expression/ig))]);
                }
                """));
        throw new IllegalStateException("未找到输入框旁唯一的表情按钮，未发送");
    }

    // 抖音的表情弹层可能忽略 Escape，透明遮罩会拦截下一次会话切换。
    // 只关闭包含唯一火花的表情弹层，绝不点击弹窗内的操作按钮。
    void dismissIfOpen() {
        Locator item = spark();
        if (item.count() != 1) return;
        page.mouse().move(2, 2);
        page.waitForTimeout(150);
        if (item.count() == 0) return;
        // 遮罩可能只覆盖私信区域，不能假设屏幕左上角也在遮罩内。
        Object blank = item.evaluate("""
                icon => {
                  const wrap = icon.closest('#pc-im-popup-container .semi-modal-wrap');
                  if (!wrap) return null;
                  const r = wrap.getBoundingClientRect();
                  for (const fx of [0.25, 0.5, 0.75, 0.05]) {
                    for (const fy of [0.5, 0.25, 0.75]) {
                      const x = Math.round(r.left + r.width * fx);
                      const y = Math.round(r.top + r.height * fy);
                      if (document.elementFromPoint(x, y) === wrap) return [x, y];
                    }
                  }
                  return null;
                }
                """);
        if (blank instanceof java.util.List<?> xy) {
            page.mouse().click(((Number) xy.get(0)).doubleValue(), ((Number) xy.get(1)).doubleValue());
        } else {
            page.keyboard().press("Escape");
        }
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(2).toNanos();
        while (item.count() != 0 && System.nanoTime() < deadline) page.waitForTimeout(100);
        if (item.count() != 0) {
            log.warn("表情面板仍可见，遮罩命中={}，弹层数量={}，表情位于弹层内={}", blank != null,
                    page.locator("#pc-im-popup-container .semi-modal-wrap:visible").count(),
                    item.first().evaluate("el => !!el.closest('.semi-modal-wrap')"));
            throw new IllegalStateException("表情面板未关闭，请手动关闭后再检查会话");
        }
    }

    Locator open(Locator editor) {
        Locator item = spark();
        if (item.count() != 0) throw new IllegalStateException("请先关闭已打开的表情面板，再检查会话");
        Locator button = trigger(editor);
        button.hover(new Locator.HoverOptions().setTimeout(2000));
        page.waitForTimeout(300);
        if (item.count() == 0 && !"true".equals(button.getAttribute("aria-expanded"))) {
            button.click(new Locator.ClickOptions().setTimeout(2000));
        }
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(4).toNanos();
        while (System.nanoTime() < deadline) {
            if (item.count() == 1) return item;
            page.waitForTimeout(150);
        }
        log.warn("原生火花匹配数={}，面板图片属性统计={}", item.count(),
                page.locator(PANEL + " img:visible").evaluateAll("""
                    imgs => ({total:imgs.length, labelled:imgs.filter(i=>i.alt || i.title).length,
                      fireLabels:imgs.filter(i=>/火/.test(i.alt + i.title)).length})
                    """));
        page.keyboard().press("Escape");
        throw new IllegalStateException("表情面板未找到唯一的原生续火花，未发送文字或其他表情");
    }
}
