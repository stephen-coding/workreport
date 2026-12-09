package com.workreport.agent.ui.chat;

import com.workreport.agent.AgentBundle;
import com.workreport.agent.ui.design.UiMetrics;
import com.workreport.agent.ui.design.UiTheme;
import com.workreport.agent.ui.markdown.InlineSpan;
import com.workreport.agent.ui.state.DeliveryCard;

import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.util.ArrayList;
import java.util.List;

// The delivery card: execution, verification, review and unresolved, each on its own line.
// Nothing here is a verdict the card invents; every value was decided by its own owner and the
// card only lays the four facts side by side, so a completed turn cannot borrow a green tick.
// 交付卡：执行、验证、审阅、未决各占一行。
// 卡片自己不发明结论，每个值都由对应的事实源决定；它只把四件事并排摆出，
// 因此「正常结束」借不到任何一个绿勾。
public class DeliveryView extends ChatRowView {

    // Order matters: execution first, then what was checked, then what a human must accept.
    // 顺序固定：先说执行，再说验证，再说必须由人接受的审阅，最后是未决。
    private static final String[] LABELS = {
            DeliveryCard.LABEL_EXECUTION,
            DeliveryCard.LABEL_VERIFICATION,
            DeliveryCard.LABEL_REVIEW,
            DeliveryCard.LABEL_UNRESOLVED
    };

    private final int pad = UiMetrics.l();
    private final int gap = UiMetrics.s();
    private final int rowGap = UiMetrics.xs();

    private DeliveryCard.Card card;
    private InlineLayout title;
    private final List<InlineLayout> values = new ArrayList<>();
    private InlineLayout evidence;
    private int labelColumn;

    public DeliveryView(DeliveryCard.Card card, String evidenceText) {
        super(1d, false);
        setOpaque(false);
        setCard(card, evidenceText);
    }

    // Swap the facts in place: the review line changes when the ledger summary arrives after the
    // turn ended, and a second card would make the transcript look like two deliveries.
    // 原地换上新事实：账本摘要可能晚于本轮结束到达，多挂一张卡会让对话像交付了两次。
    public final void setCard(DeliveryCard.Card card, String evidenceText) {
        this.card = card;
        this.title = new InlineLayout(List.of(InlineSpan.plain(AgentBundle.message("ui.delivery.title"))),
                UiTheme.bold(), false);
        values.clear();
        for (DeliveryCard.Row row : List.of(card.execution(), card.verification(),
                card.review(), card.unresolved())) {
            values.add(new InlineLayout(List.of(InlineSpan.plain(lineText(row))), UiTheme.small(), false));
        }
        String evidenceText2 = evidenceText == null ? "" : evidenceText.trim();
        this.evidence = evidenceText2.isEmpty() ? null
                : new InlineLayout(List.of(InlineSpan.plain(
                        AgentBundle.message("ui.delivery.evidence") + "：" + evidenceText2)),
                UiTheme.small(), true);
        contentChanged();
    }

    public DeliveryCard.Card card() {
        return card;
    }

    // One row as one sentence: segments are joined in a locale that supplies its own separator.
    // 一行拼成一句话：片段用当前语言自己的分隔符连接。
    public static String lineText(DeliveryCard.Row row) {
        String separator = AgentBundle.message("ui.delivery.separator");
        List<String> parts = new ArrayList<>();
        for (DeliveryCard.Segment segment : row.segments()) {
            parts.add(AgentBundle.message(segment.key(), segment.args().toArray()));
        }
        return String.join(separator, parts);
    }

    // The whole card as selectable text, for copying into a report or an issue.
    // 整张卡的可复制文本，便于贴进周报或缺陷单。
    public String plainText() {
        StringBuilder text = new StringBuilder(AgentBundle.message("ui.delivery.title"));
        for (int i = 0; i < values.size(); i++) {
            text.append('\n').append(AgentBundle.message(LABELS[i])).append("：")
                    .append(values.get(i).plainText());
        }
        if (evidence != null) {
            text.append('\n').append(evidence.plainText());
        }
        return text.toString();
    }

    // The screen reader gets exactly the lines the card paints, evidence included.
    // 读屏得到的正是卡片画出的那几行，包含证据行。
    @Override
    protected String accessibleText() {
        return plainText();
    }

    private int labelWidth() {
        FontMetrics metrics = UiMetrics.metrics(UiTheme.small());
        int width = 0;
        for (String label : LABELS) {
            width = Math.max(width, metrics.stringWidth(AgentBundle.message(label)));
        }
        return width;
    }

    @Override
    protected int computeHeight(int width) {
        labelColumn = Math.min(labelWidth() + gap, Math.max(UiMetrics.scale(48), width / 2));
        int textWidth = Math.max(UiMetrics.scale(60), width - pad * 2 - labelColumn);
        int height = pad + title.measure(textWidth) + gap;
        for (InlineLayout value : values) {
            height += Math.max(UiMetrics.lineHeight(UiTheme.small()), value.measure(textWidth)) + rowGap;
        }
        if (evidence != null) {
            height += evidence.measure(width - pad * 2) + rowGap;
        }
        return height + pad - rowGap;
    }

    @Override
    protected void paintBlock(Graphics2D g2, int width, int height) {
        int arc = UiMetrics.radiusCard();
        g2.setColor(UiTheme.withAlpha(UiTheme.SUBTLE, 220));
        g2.fill(new RoundRectangle2D.Float(0, 0, width, height, arc, arc));
        g2.setColor(UiTheme.BORDER);
        g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc));

        int textWidth = Math.max(UiMetrics.scale(60), width - pad * 2 - labelColumn);
        int y = pad;
        y = title.paint(g2, pad, y) + gap;

        Font labelFont = UiTheme.small();
        FontMetrics metrics = UiMetrics.metrics(labelFont);
        g2.setFont(labelFont);
        for (int i = 0; i < values.size(); i++) {
            String label = AgentBundle.message(LABELS[i]);
            int baseline = y + metrics.getAscent();
            g2.setColor(UiTheme.muted());
            g2.drawString(label, pad, baseline);
            int valueHeight = Math.max(UiMetrics.lineHeight(labelFont),
                    values.get(i).measure(textWidth));
            values.get(i).paint(g2, pad + labelColumn, y);
            y += valueHeight + rowGap;
        }
        if (evidence != null) {
            evidence.paint(g2, pad, y);
        }
    }
}
