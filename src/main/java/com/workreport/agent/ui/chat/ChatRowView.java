package com.workreport.agent.ui.chat;

import com.workreport.agent.ui.design.UiMetrics;

import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.*;

// Base class for every transcript row (user bubble, agent card, step group, notice).
// It only answers the layout's two questions: how wide do I want to be, and do I hug the right edge.
// Custom painting hides the text from assistive technology, so each row also exposes one spoken
// sentence; subclasses supply it, the base class supplies the role.
// 对话区每一行的基类（用户气泡、助手卡片、步骤组、提示行）。
// 它只回答布局的两个问题：想要多宽、是否贴右边。
// 自绘文字对辅助技术默认不可见，所以每行还要给出一句可朗读的文本：子类提供句子，基类提供角色。
public abstract class ChatRowView extends MeasuredComponent {

    private final double ratio;
    private final boolean rightAligned;

    protected ChatRowView(double ratio, boolean rightAligned) {
        this.ratio = ratio <= 0d ? 1d : ratio;
        this.rightAligned = rightAligned;
        setOpaque(false);
    }

    // Upper bound of the row width, as a share of the available width.
    // 行宽上限，按可用宽度的比例计算。
    protected final int maxWidth(int availableWidth) {
        return Math.max(UiMetrics.scale(140), Math.round(availableWidth * (float) ratio));
    }

    // Natural width of the content; rows that paint a full-width card just return the cap.
    // 内容的自然宽度；铺满整行的卡片直接返回上限即可。
    protected int contentWidth(int maxWidth) {
        return maxWidth;
    }

    @Override
    public final int preferredWidth(int availableWidth) {
        int cap = maxWidth(availableWidth);
        int wanted = contentWidth(cap);
        return Math.min(cap, Math.max(UiMetrics.scale(80), wanted));
    }

    @Override
    public final boolean alignRight() {
        return rightAligned;
    }

    // Called by the host when the row's content changed shape (streaming, expand, toggle).
    // 内容形状变化（流式、展开、折叠）时由宿主调用。
    public void contentChanged() {
        invalidateHeight();
        revalidate();
        repaint();
    }

    // The sentence a screen reader announces for this row; empty rows fall back to the role word.
    // 读屏为这一行朗读的句子；返回空串时退回角色词。
    protected String accessibleText() {
        return "";
    }

    // Rows are read-only text: no selection model, no children to wander into.
    // 行是只读文本：没有选择模型，也没有需要继续钻取的子节点。
    @Override
    public AccessibleContext getAccessibleContext() {
        if (accessibleContext == null) {
            accessibleContext = new AccessibleChatRow();
        }
        return accessibleContext;
    }

    // Tell assistive technology the sentence changed without re-announcing every streamed token.
    // 让辅助技术知道句子变了，但不在每个流式 token 上都发通知。
    protected final void fireAccessibleTextChanged() {
        if (accessibleContext != null) {
            accessibleContext.firePropertyChange(AccessibleContext.ACCESSIBLE_NAME_PROPERTY,
                    null, accessibleText());
        }
    }

    protected class AccessibleChatRow extends AccessibleJComponent {

        @Override
        public AccessibleRole getAccessibleRole() {
            return AccessibleRole.TEXT;
        }

        @Override
        public String getAccessibleName() {
            String text = accessibleText();
            return text.isEmpty() ? super.getAccessibleName() : text;
        }

        @Override
        public String getAccessibleDescription() {
            String tip = ChatRowView.this.getToolTipText();
            return tip == null ? super.getAccessibleDescription() : tip;
        }
    }
}
