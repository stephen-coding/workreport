package com.workreport.agent.ui.chat;

import com.intellij.ui.scale.JBUIScale;
import com.workreport.agent.AgentBundle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.swing.JComponent;
import javax.swing.SwingUtilities;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

// The tool window builds ChatView before any Core call succeeds. 3.7.1 read ScrollFollow from
// BackToBottom's constructor while field initializers still ran, threw NullPointerException and
// left the whole Agent panel blank. Construction itself must never throw.
// 工具窗口会在任何 Core 调用之前构造 ChatView。3.7.1 的 BackToBottom 构造期读取了尚未初始化的
// ScrollFollow 字段，抛空指针导致整个 Agent 面板空白。这里钉住「构造本身不抛异常」。
class ChatViewConstructionTest {

    // Same reason as AccessibleRowsTest: a plain JUnit run has no platform to precompute the
    // scale factor, so pin 100%.
    // 与 AccessibleRowsTest 相同：纯 JUnit 环境没人预计算缩放因子，这里固定为 100%。
    @BeforeAll
    static void pinUiScale() {
        JBUIScale.setSystemScaleFactor(1f);
        JBUIScale.setUserScaleFactorForTest(1f);
    }

    @Test
    void constructionSucceedsOnTheEventDispatchThread() throws Exception {
        AtomicReference<ChatView> view = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        SwingUtilities.invokeAndWait(() -> {
            try {
                view.set(new ChatView());
            } catch (Throwable t) {
                failure.set(t);
            }
        });

        if (failure.get() != null) {
            throw new AssertionError("ChatView 构造期不得抛异常", failure.get());
        }
        assertNotNull(view.get());
        // The badge inside the view is the reader that used to see a null ScrollFollow, so it
        // must already answer with the default label right after construction.
        // 视图内的角标就是当初读到 null ScrollFollow 的那个读取方，
        // 构造结束后它必须已经能用默认文案回答。
        Field badgeField = ChatView.class.getDeclaredField("backToBottom");
        badgeField.setAccessible(true);
        JComponent badge = (JComponent) badgeField.get(view.get());
        assertNotNull(badge);
        assertEquals(AgentBundle.message("ui.chat.backToBottom"),
                badge.getAccessibleContext().getAccessibleName());
    }
}
