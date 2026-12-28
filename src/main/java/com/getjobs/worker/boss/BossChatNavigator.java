package com.getjobs.worker.boss;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 岗位详情 → 已沟通确认框 → 聊天页。不在此处输入或发送消息。 */
@Slf4j
final class BossChatNavigator implements AutoCloseable {
    static final String INPUT = "div#chat-input.chat-input[contenteditable='true'], textarea.input-area";
    // 2026-10-21 从真实 Boss 页面 DOM 采集确认：两个沟通入口都可能出现此通知框。
    static final String GREET_CONFIRM = ".greet-boss-dialog:visible .greet-boss-footer a.sure-btn";
    /**
     * 2026-11-17 实测：当天沟通到 120 位 BOSS 后，点【立即沟通】不再跳转，
     * 而是弹出底部提示“您今天已与120位BOSS沟通，还剩30次沟通机会哦”
     * （Boss 使用 jQuery 的 #toast / .toast-con 组件，点击可关闭，超时自动消失）。
     * 必须关掉提示并重新点击，否则会白等 20s 并丢掉这个岗位。
     */
    static final String QUOTA_TOAST = "#toast .toast-con";
    /** 标准弹窗：Boss 的 $.dialog 结构 .dialog-wrap &gt; .dialog-container &gt; .dialog-title/.dialog-con */
    static final String QUOTA_DIALOG = "div.dialog-wrap:visible";
    private static final Pattern QUOTA_REMAIN = Pattern.compile("还剩\\s*(\\d+)\\s*次");
    private static final Pattern QUOTA_HINT = Pattern.compile("位BOSS沟通|沟通机会|沟通次数|已达上限|明天再来");

    /** 今日打招呼次数用尽，交由上层立即停止任务。 */
    static final class GreetingQuotaException extends RuntimeException {
        GreetingQuotaException(String message) {
            super(message);
        }
    }
    // 先定位可见的“留在此页”，再取同时包含两个按钮的最近共同祖先。
    // 排除 body/html，不能退化为全页面点击同名的岗位按钮。
    static final String STAY = ":text-is('留在此页'):visible";
    static final String CONFIRM_CONTAINER =
            "xpath=ancestor::*[not(self::body or self::html) and .//*[normalize-space(.)='继续沟通']][1]";

    record Chat(Page page, Locator input, boolean repeat) {}

    private final Page origin;
    private final List<Page> popups = new ArrayList<>();
    private final Consumer<Page> popupListener = popups::add;

    BossChatNavigator(Page origin) {
        this.origin = origin;
        origin.onPopup(popupListener);
    }

    Chat open(Locator button, boolean repeat, boolean allowRepeat, Supplier<Boolean> stop, long timeoutMs) {
        if (stop != null && Boolean.TRUE.equals(stop.get())) return null;
        if (repeat && !allowRepeat) return null;
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        String entryUrl = origin.url();
        try {
            button.click(new Locator.ClickOptions().setTimeout(Math.min(timeoutMs, 5_000)));
        } catch (PlaywrightException navigationError) {
            log.debug("点击岗位按钮时发生页面切换，继续检查聊天入口：{}", navigationError.getMessage());
        }
        // 先处理“今日沟通次数”提示：出现提示时聊天页不会跳转，点【确定】/【关闭】关掉后需要重新点一次
        Integer remaining = waitQuotaPopup(2_000);
        if (remaining != null) {
            ensureQuotaAvailable(remaining);
            log.info("已关闭 Boss 沟通次数提示，今日剩余 {} 次，重新发起沟通", remaining < 0 ? "未知" : remaining);
            try {
                button.click(new Locator.ClickOptions().setTimeout(Math.min(timeoutMs, 5_000)));
            } catch (PlaywrightException clickError) {
                log.debug("重新点击沟通按钮时页面已切换：{}", clickError.getMessage());
            }
            Integer again = waitQuotaPopup(1_500);
            if (again != null) {
                ensureQuotaAvailable(again);
                log.warn("沟通次数提示重复出现，继续等待聊天页是否打开");
            }
        }
        // 弹框只在点击后的1秒内检测；聊天页面加载仍使用独立的总超时。
        long confirmationDeadline = Math.min(deadline, System.nanoTime() + 1_000_000_000L);
        Page confirmationPage = null;
        String confirmationUrl = null;
        boolean confirmed = false;
        while (System.nanoTime() < deadline) {
            if (stop != null && Boolean.TRUE.equals(stop.get())) return null;
            List<Page> candidates = new ArrayList<>(popups);
            if (candidates.stream().allMatch(Page::isClosed)) candidates.add(origin);
            for (Page candidate : candidates) {
                if (candidate.isClosed()) continue;
                try {
                    Locator confirmation = !confirmed && System.nanoTime() < confirmationDeadline
                            ? findConfirmation(candidate) : null;
                    if (confirmation != null) {
                        // “已向BOSS发送消息”也是首次打招呼的结果通知，不能据此改成旧会话。
                        if (!confirmed) {
                            confirmationPage = candidate;
                            confirmationUrl = candidate.url();
                            // 每次只点击一次；弹框仍在或跳转未完成时继续等待，不能发送。
                            confirmed = true;
                            long remainingMs = (confirmationDeadline - System.nanoTime()) / 1_000_000L;
                            if (remainingMs <= 0) continue;
                            try {
                                confirmation.click(new Locator.ClickOptions().setTimeout(remainingMs));
                            } catch (PlaywrightException clickError) {
                                log.warn("弹框确认未在1秒检测窗口内完成，跳过当前岗位");
                                return null;
                            }
                            log.info("已点击已沟通确认框内的【继续沟通】，等待聊天页跳转");
                        }
                        continue;
                    }
                    if (confirmed && candidate == confirmationPage && candidate.url().equals(confirmationUrl)) {
                        continue;
                    }
                    if (repeat && candidate == origin && candidate.url().equals(entryUrl)) continue;
                    // 每轮新建定位器，避免导航后继续使用旧 frame 的输入框。
                    Locator input = candidate.locator(INPUT).first();
                    if (input.isVisible() && input.isEditable(new Locator.IsEditableOptions().setTimeout(500))) {
                        return new Chat(candidate, input, repeat);
                    }
                } catch (PlaywrightException navigationError) {
                    log.debug("聊天页正在切换，继续等待：{}", navigationError.getMessage());
                }
            }
            Page pump = !origin.isClosed() ? origin : popups.stream().filter(p -> !p.isClosed()).findFirst().orElse(null);
            if (pump == null) return null;
            try {
                pump.waitForTimeout(100);
            } catch (PlaywrightException navigationError) {
                log.debug("等待聊天页时页面已切换：{}", navigationError.getMessage());
            }
        }
        log.warn("等待聊天页超时，未发送消息；请检查是否存在未识别的弹框");
        return null;
    }

    /**
     * 等待最多 budgetMs 检测“今日沟通次数”提示（弹窗或 toast），命中后点【确定】/【关闭】把它关掉。
     *
     * @return null 表示没有出现提示（或聊天页已直接打开）；-1 表示出现提示但没解析出剩余次数；
     * 其余为剩余可沟通次数
     */
    private Integer waitQuotaPopup(long budgetMs) {
        long deadline = System.nanoTime() + budgetMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (chatReady()) return null;
            for (Page page : pages()) {
                try {
                    Integer dialogResult = handleQuotaDialog(page);
                    if (dialogResult != null) return dialogResult;
                    Integer toastResult = handleQuotaToast(page);
                    if (toastResult != null) return toastResult;
                } catch (PlaywrightException ignore) {
                    // 页面正在跳转，下一轮再看
                }
            }
            Page pump = !origin.isClosed() ? origin : popups.stream().filter(p -> !p.isClosed()).findFirst().orElse(null);
            if (pump == null) return null;
            try {
                pump.waitForTimeout(120);
            } catch (PlaywrightException ignore) {
            }
        }
        return null;
    }

    /**
     * 处理标准弹窗（Boss 的 $.dialog：.dialog-wrap &gt; .dialog-container &gt; .dialog-title/.dialog-con/.dialog-footer）。
     * 命中后优先点【确定】/【关闭】按钮，没有按钮就点右上角 X，最后兜底点弹窗本体。
     */
    private Integer handleQuotaDialog(Page page) {
        Locator dialogs = page.locator(QUOTA_DIALOG);
        int count = dialogs.count();
        for (int i = 0; i < count; i++) {
            Locator dialog = dialogs.nth(i);
            String text = normalize(dialog.innerText());
            if (text.isEmpty() || !QUOTA_HINT.matcher(text).find()) continue;
            log.warn("Boss 弹出沟通次数提示弹窗：{}", text);
            if (clickDismissButton(dialog)) {
                log.info("已点击弹窗的确定/关闭按钮，准备重新发起沟通");
            } else {
                log.warn("未找到确定的关闭按钮，已尝试点击弹窗本体");
            }
            return parseRemaining(text);
        }
        return null;
    }

    /** 处理轻量 toast：#toast &gt; .toast-con（点击自身即关闭）。 */
    private Integer handleQuotaToast(Page page) {
        Locator toast = page.locator(QUOTA_TOAST).first();
        if (toast.count() == 0 || !toast.isVisible()) return null;
        String text = normalize(toast.innerText());
        if (!QUOTA_HINT.matcher(text).find()) return null;
        log.warn("Boss 弹出沟通次数提示：{}", text);
        try {
            toast.click(new Locator.ClickOptions().setTimeout(1_000));
            log.info("已点击提示关闭，准备重新发起沟通");
        } catch (PlaywrightException clickError) {
            log.debug("关闭沟通次数提示失败：{}", clickError.getMessage());
        }
        return parseRemaining(text);
    }

    /**
     * 依次尝试：文字为"确定/我知道了/知道了/好的/关闭"的按钮 → 右上角 X → 页脚第一个按钮 → 弹窗本体。
     */
    private boolean clickDismissButton(Locator dialog) {
        String[] labels = {"确定", "我知道了", "知道了", "好的", "关闭"};
        for (String label : labels) {
            Locator confirm = dialog.getByText(label, new Locator.GetByTextOptions().setExact(true)).first();
            if (clickIfClickable(confirm)) {
                log.info("已点击弹窗按钮【{}】", label);
                if (waitClosed(dialog)) return true;
            }
        }
        String[] selectors = {"a.close:visible", ".dialog-title .icon-close:visible", ".icon-close:visible",
                ".dialog-footer .btns a:visible", ".dialog-footer .btns button:visible"};
        for (String selector : selectors) {
            Locator close = dialog.locator(selector).first();
            if (clickIfClickable(close)) {
                log.info("已点击弹窗关闭入口：{}", selector);
                if (waitClosed(dialog)) return true;
            }
        }
        try {
            dialog.click(new Locator.ClickOptions().setTimeout(1_000));
        } catch (PlaywrightException ignore) {
        }
        return waitClosed(dialog);
    }

    private boolean clickIfClickable(Locator locator) {
        try {
            if (locator.count() == 0 || !locator.isVisible()) return false;
            locator.click(new Locator.ClickOptions().setTimeout(1_500));
            return true;
        } catch (PlaywrightException clickError) {
            log.debug("点击弹窗按钮失败：{}", clickError.getMessage());
            return false;
        }
    }

    /** 点击后给弹窗 600ms 消失时间，仍在则继续尝试其它关闭入口。 */
    private boolean waitClosed(Locator dialog) {
        long deadline = System.nanoTime() + 600_000_000L;
        while (System.nanoTime() < deadline) {
            try {
                if (dialog.count() == 0 || !dialog.isVisible()) return true;
                dialog.page().waitForTimeout(100);
            } catch (PlaywrightException ignore) {
                return true;
            }
        }
        return false;
    }

    private Integer parseRemaining(String text) {
        Matcher matcher = QUOTA_REMAIN.matcher(text);
        if (matcher.find()) return Integer.parseInt(matcher.group(1));
        // “沟通次数已达上限 / 明天再来” 等价于剩余 0 次
        return text.contains("上限") || text.contains("明天再来") ? 0 : -1;
    }

    private static String normalize(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private void ensureQuotaAvailable(int remaining) {
        if (remaining == 0) {
            throw new GreetingQuotaException("今日打招呼次数已达上限，Boss 不再允许发起新的沟通");
        }
    }

    private boolean chatReady() {
        for (Page page : pages()) {
            try {
                if (!page.isClosed() && page.locator(INPUT).first().isVisible()) return true;
            } catch (PlaywrightException ignore) {
            }
        }
        return false;
    }

    private List<Page> pages() {
        List<Page> list = new ArrayList<>(popups);
        list.add(origin);
        return list;
    }

    private Locator findConfirmation(Page page) {
        Locator greetConfirm = page.locator(GREET_CONFIRM);
        if (greetConfirm.count() == 1 && greetConfirm.isVisible()
                && "继续沟通".equals(greetConfirm.textContent().trim())) return greetConfirm;
        Locator stays = page.locator(STAY);
        for (int i = 0; i < stays.count(); i++) {
            Locator container = stays.nth(i).locator(CONFIRM_CONTAINER);
            Locator confirm = container.getByText("继续沟通", new Locator.GetByTextOptions().setExact(true));
            if (confirm.count() == 1 && confirm.isVisible()) return confirm;
        }
        return null;
    }

    @Override
    public void close() {
        origin.offPopup(popupListener);
        // 只清理由当前岗位点击产生的新窗口，不影响其他招聘平台标签页。
        for (Page popup : popups) closePage(popup);
        closePage(origin);
    }

    private void closePage(Page page) {
        try {
            if (!page.isClosed()) page.close();
        } catch (PlaywrightException error) {
            log.debug("关闭本轮聊天页失败：{}", error.getMessage());
        }
    }
}
