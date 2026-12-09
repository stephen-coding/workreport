package com.workreport.agent.ui.chat;

import com.intellij.ui.scale.JBUIScale;
import com.workreport.agent.ui.design.UiButton;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.accessibility.AccessibleAction;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.accessibility.AccessibleState;
import javax.swing.KeyStroke;
import java.beans.PropertyChangeListener;
import java.awt.event.KeyEvent;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Custom-painted rows are invisible to assistive technology unless they answer with a role, one
// spoken sentence and, for decisions, actions. These checks pin that contract, including the
// rule that a decided confirmation exposes no action at all.
// 自绘行对辅助技术默认不可见：必须给出角色、一句可朗读的话，决策卡还要给出可访问动作。
// 这里把这些约定钉住，包括「已决定的确认卡不再暴露动作」。
class AccessibleRowsTest {

    // The panel's components scale through JBUI; a plain JUnit run has no platform to precompute
    // the factor, so pin 100% here. Colours and fonts then resolve from the Swing defaults.
    // 面板组件经 JBUI 缩放；纯 JUnit 环境没人预计算缩放因子，这里固定为 100%，
    // 颜色与字体则从 Swing 默认值解析。
    @BeforeAll
    static void pinUiScale() {
        JBUIScale.setSystemScaleFactor(1f);
        JBUIScale.setUserScaleFactorForTest(1f);
    }

    @Test
    void aRowAnnouncesItsSentenceAndKeepsTheTooltipAsAHint() {
        Row row = new Row("第一步完成\n第二步完成");
        row.setToolTipText("步骤明细");

        AccessibleContext context = row.getAccessibleContext();

        assertEquals(AccessibleRole.TEXT, context.getAccessibleRole());
        assertEquals("第一步完成\n第二步完成", context.getAccessibleName());
        assertEquals("步骤明细", context.getAccessibleDescription());
        assertNull(context.getAccessibleAction(), "只读文本行不暴露动作");
    }

    @Test
    void aChangedSentenceIsAnnouncedWithoutRepaintingEveryToken() {
        Row row = new Row("旧内容");
        AtomicReference<String> announced = new AtomicReference<>();
        PropertyChangeListener listener = event -> {
            if (AccessibleContext.ACCESSIBLE_NAME_PROPERTY.equals(event.getPropertyName())) {
                announced.set(String.valueOf(event.getNewValue()));
            }
        };
        row.getAccessibleContext().addPropertyChangeListener(listener);

        row.setText("新内容");
        row.announce();

        assertEquals("新内容", announced.get());
    }

    @Test
    void anIconButtonIsNamedByItsTooltipAndClicksThroughAccessibility() {
        UiButton button = new UiButton("", UiButton.Kind.ICON);
        button.setToolTipText("查看更早的消息");
        AtomicInteger clicks = new AtomicInteger();
        button.addActionListener(event -> clicks.incrementAndGet());

        AccessibleContext context = button.getAccessibleContext();
        AccessibleAction action = context.getAccessibleAction();

        assertEquals(AccessibleRole.PUSH_BUTTON, context.getAccessibleRole());
        assertEquals("查看更早的消息", context.getAccessibleName());
        // The name already is the tooltip; repeating it as the description reads it twice.
        // 名称已取自提示文字；再当描述就是同一句读两遍。
        assertNotEquals(context.getAccessibleName(), context.getAccessibleDescription());
        assertNotNull(action);
        assertEquals(1, action.getAccessibleActionCount());
        assertNull(action.getAccessibleActionDescription(3), "越界索引不得拿名称当答复");
        assertTrue(action.doAccessibleAction(0));
        assertEquals(1, clicks.get());
    }

    @Test
    void aDisabledButtonOffersNoAction() {
        UiButton button = new UiButton("发送", UiButton.Kind.SOLID);
        button.setEnabled(false);

        AccessibleAction action = (AccessibleAction) button.getAccessibleContext();
        assertNull(button.getAccessibleContext().getAccessibleAction());
        assertEquals(0, action.getAccessibleActionCount());
        assertFalse(action.doAccessibleAction(0));
    }

    @Test
    void aSelectedButtonReportsItsToggleState() {
        UiButton button = new UiButton("写入后审阅", UiButton.Kind.GHOST);
        button.setSelected(true);

        assertTrue(button.getAccessibleContext().getAccessibleStateSet()
                .contains(AccessibleState.SELECTED));
    }

    @Test
    void aTextButtonKeepsItsShortcutHintAsTheDescription() {
        UiButton button = new UiButton("发送", UiButton.Kind.SOLID);
        button.setToolTipText("发送（Enter）");

        assertEquals("发送", button.getAccessibleContext().getAccessibleName());
        assertEquals("发送（Enter）", button.getAccessibleContext().getAccessibleDescription());
    }

    @Test
    void aPendingConfirmationExposesAllowAndDenyUntilItIsAnswered() {
        ToolCallCard card = new ToolCallCard("files", "read_text_file", "{\"path\":\"a.txt\"}");
        AtomicReference<Boolean> answer = new AtomicReference<>();
        card.setDecisionHandler(answer::set);

        AccessibleContext context = card.getAccessibleContext();
        AccessibleAction action = context.getAccessibleAction();

        assertEquals(AccessibleRole.PANEL, context.getAccessibleRole());
        assertTrue(context.getAccessibleName().contains("read_text_file"));
        assertNotNull(action);
        assertEquals(2, action.getAccessibleActionCount());
        assertTrue(action.doAccessibleAction(0));
        assertEquals(Boolean.TRUE, answer.get());
        assertTrue(card.isDecided());

        // Once answered, the card keeps its sentence but must not offer a second decision, and the
        // sentence shrinks to the verdict instead of re-reading the whole payload.
        // 答复后只留结论，不重新朗读整段参数；也不再提供第二个决定。
        assertNull(context.getAccessibleAction());
        assertEquals(0, ((AccessibleAction) context).getAccessibleActionCount());
        assertFalse(context.getAccessibleName().contains("a.txt"));
    }

    @Test
    void tabStaysAFocusTraversalKeyInsideAConfirmation() {
        ToolCallCard card = new ToolCallCard("files", "read_text_file", "{}");

        assertNull(card.getInputMap(javax.swing.JComponent.WHEN_FOCUSED)
                .get(KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0)),
                "Tab 必须保留焦点遍历含义");
        assertNotNull(card.getInputMap(javax.swing.JComponent.WHEN_FOCUSED)
                .get(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0)),
                "方向键负责选中按钮");
    }

    @Test
    void anOpenQuestionOffersOptionsAndActionsAndStopsOfferingThemOnceAnswered() {
        AskCard card = new AskCard()
                .question("", "选哪个？", List.of("A", "B"), List.of(), false, true)
                .finishQuestions();
        AtomicReference<AskCard.Answer> answer = new AtomicReference<>();
        card.setAnswerHandler(answer::set);

        AccessibleContext context = card.getAccessibleContext();
        AccessibleAction action = context.getAccessibleAction();

        assertEquals(AccessibleRole.PANEL, context.getAccessibleRole());
        assertNotNull(action);
        // Two options, one "other" row, submit and skip.
        assertEquals(5, action.getAccessibleActionCount());
        assertNull(action.getAccessibleActionDescription(9), "越界索引不得被当成拒绝");

        assertTrue(action.doAccessibleAction(0));
        assertTrue(context.getAccessibleName().contains("✓ A"), "勾选状态要进可朗读文本");

        assertTrue(action.doAccessibleAction(3));
        assertTrue(card.isAnswered());
        assertEquals(List.of(List.of("A")), answer.get().picked);
        assertNull(context.getAccessibleAction());
        assertEquals(0, ((AccessibleAction) context).getAccessibleActionCount());
        assertTrue(context.getAccessibleName().contains("已回答"));
    }

    // Test-local row: the base class supplies role and description, the subclass the sentence.
    // 测试用行：基类给角色与说明，子类给句子。
    private static final class Row extends ChatRowView {

        private String text;

        private Row(String text) {
            super(1d, false);
            this.text = text;
        }

        private void setText(String value) {
            text = value;
        }

        private void announce() {
            fireAccessibleTextChanged();
        }

        @Override
        protected String accessibleText() {
            return text;
        }

        @Override
        protected int computeHeight(int width) {
            return 20;
        }

        @Override
        protected void paintBlock(java.awt.Graphics2D g2, int width, int height) {
        }
    }
}
