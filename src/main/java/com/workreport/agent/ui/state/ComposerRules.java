package com.workreport.agent.ui.state;

// What the composer is allowed to do, kept away from Swing so the rules can be tested without a
// display. Send and stop are separate controls: while a task runs the send button greys out, a
// plain Enter falls back to a newline, and only the stop button ends the task.
// 输入区允许做什么，与 Swing 分离，便于在无界面环境下验证。
// 发送与停止是两个独立控件：任务运行时发送钮置灰，普通回车退回换行，只有停止钮能结束任务。
public final class ComposerRules {

    // What a plain Enter means right now.
    // 普通回车的当前语义。
    public enum Enter {
        SEND,
        NEWLINE,
        // The IME candidate window owns the key; committing text must not also send it.
        // 这个键属于输入法候选窗；上屏文字不能被顺手当发送。
        IGNORE
    }

    private ComposerRules() {
    }

    public static boolean canSend(boolean busy, boolean hasText, boolean hasAttachment) {
        return !busy && (hasText || hasAttachment);
    }

    public static Enter enterAction(boolean busy, boolean composing) {
        if (composing) {
            return Enter.IGNORE;
        }
        return busy ? Enter.NEWLINE : Enter.SEND;
    }

    // The stop button exists only while a task runs; idle it would be a dead control.
    // 停止钮只在任务运行时出现，空闲时它只是一个死按钮。
    public static boolean stopVisible(boolean busy) {
        return busy;
    }

    // Resource key of the bottom-right shortcut hint; null hides it. While a task runs the hint
    // always states the rule in force, because that is when the rule differs from the default.
    // 右下角快捷键提示的资源键；为空表示不显示。运行中始终写明当前规则，
    // 因为那正是规则与默认状态不同的时刻。
    public static String keyHint(boolean busy, boolean hasText) {
        if (busy) {
            return "ui.composer.keys.running";
        }
        return hasText ? null : "ui.composer.keys";
    }

    // A failed draft is only put back when the user has not started a new one in the meantime;
    // restoring over fresh input would delete work the user did after the failure.
    // 只有在用户没有重新输入草稿时才还原；覆盖新输入等于删掉用户失败后写的内容。
    public static boolean canRestoreDraft(boolean inputEmpty, boolean hasAttachment) {
        return inputEmpty && !hasAttachment;
    }
}
