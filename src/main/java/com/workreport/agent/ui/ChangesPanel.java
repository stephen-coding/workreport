package com.workreport.agent.ui;

import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;
import com.workreport.agent.AgentBundle;
import com.workreport.agent.changes.ChangeSummary;
import com.workreport.agent.ui.design.UiButton;
import com.workreport.agent.ui.design.UiMetrics;
import com.workreport.agent.ui.design.UiTheme;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

// Ledger strip under the transcript: one row per file the agent touched in this session.
// The panel is a pure view — the change ledger, revisions and safety checks all live in
// the Shell's ChangeExecutor/ChangeReview; this class only forwards clicks and renders the
// whitelisted summary that the Core-side sync hands back.
// 对话区下方的变更面板：每个被 Agent 改过的文件一行。这里只做展示与转发点击，
// 账本、版本号与安全检查都在 Shell 的 ChangeExecutor/ChangeReview 里。
public final class ChangesPanel extends JPanel {

    // Row-level intents; the owner (ChatSessionPanel) decides how to submit them.
    // 行级意图：由 ChatSessionPanel 决定怎么提交。
    public interface Listener {
        void onDiff(ChangeSummary.FileRow file);

        void onOpen(ChangeSummary.FileRow file);

        void onKeep(ChangeSummary.FileRow file);

        void onUndo(ChangeSummary.FileRow file);

        void onRelease(ChangeSummary.FileRow file);

        void onKeepAll();

        void onUndoAll();
    }

    // Anything above this count scrolls inside the strip instead of eating the transcript.
    // 超过这个行数就在条内滚动，避免把对话区挤没。
    private static final int MAX_ROWS = 5;
    // Statuses worth showing: kept/undone rows are settled and stay out of the way.
    // 需要展示的状态：kept/undone 已有结论，不再占用空间。
    private static final Set<String> OPEN = Set.of("pending", "conflict", "prepared", "recovery_conflict");

    private final JLabel title = new JLabel();
    // Why the ledger buttons are dead right now; visible text instead of a tooltip on a
    // disabled button.
    // 账本按钮此刻为什么不可用：写成可见文字，而不是挂在不可聚焦按钮上的 tooltip。
    private final JLabel lockReason = new JLabel();
    private final UiButton keepAll = new UiButton(AgentBundle.message("changes.keepAll"), UiButton.Kind.GHOST);
    private final UiButton undoAll = new UiButton(AgentBundle.message("changes.undoAll"), UiButton.Kind.GHOST);
    private final JPanel rows = new JPanel();
    private final JBScrollPane scroll = new JBScrollPane(rows);
    private final List<UiButton> actionable = new ArrayList<>();

    private Listener listener;
    private List<ChangeSummary.FileRow> files = List.of();
    // Null when the ledger actions are available; otherwise the AgentBundle key naming why not.
    // null 表示账本动作可用；否则是说明禁用原因的 AgentBundle 键。
    private String lockKey;

    public ChangesPanel() {
        super(new BorderLayout());
        setOpaque(false);
        setVisible(false);
        setBorder(new EmptyBorder(UiMetrics.xs(), 0, 0, 0));

        title.setFont(UiTheme.small());
        title.setForeground(UiTheme.muted());

        keepAll.setFont(UiTheme.small());
        keepAll.setPadding(6, 1);
        keepAll.addActionListener(event -> fireLedger(Listener::onKeepAll));
        undoAll.setFont(UiTheme.small());
        undoAll.setPadding(6, 1);
        undoAll.addActionListener(event -> fireLedger(Listener::onUndoAll));
        // Keep is a ledger record, not a Git commit and not a passing verification.
        // 保留只是账本记录，不等于 Git 提交，也不代表验证通过。
        keepAll.setToolTipText(AgentBundle.message("changes.keepAll.tip"));
        undoAll.setToolTipText(AgentBundle.message("changes.undoAll.tip"));

        lockReason.setFont(UiTheme.small());
        lockReason.setForeground(UiTheme.muted());
        lockReason.setBorder(new EmptyBorder(0, UiMetrics.l(), 0, UiMetrics.l()));
        lockReason.setVisible(false);

        JPanel header = new JPanel(new BorderLayout(UiMetrics.s(), 0));
        header.setOpaque(false);
        header.setBorder(new EmptyBorder(0, UiMetrics.l(), 0, UiMetrics.l()));
        JPanel headerActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, UiMetrics.xs(), 0));
        headerActions.setOpaque(false);
        headerActions.add(keepAll);
        headerActions.add(undoAll);
        header.add(title, BorderLayout.CENTER);
        header.add(headerActions, BorderLayout.EAST);
        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.add(header, BorderLayout.NORTH);
        top.add(lockReason, BorderLayout.CENTER);
        add(top, BorderLayout.NORTH);

        rows.setOpaque(false);
        rows.setBorder(new EmptyBorder(0, UiMetrics.l(), 0, UiMetrics.l()));
        rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
        scroll.setBorder(JBUI.Borders.empty());
        scroll.setOpaque(false);
        scroll.getViewport().setOpaque(false);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);
        add(scroll, BorderLayout.CENTER);
    }

    public void setListener(Listener value) {
        listener = value;
    }

    // Only unresolved rows are rendered; an empty result hides the whole strip.
    // 只渲染未解决的记录；没有内容时整条隐藏。
    public void setSummary(ChangeSummary.Summary summary) {
        List<ChangeSummary.FileRow> open = new ArrayList<>();
        if (summary != null) {
            for (ChangeSummary.FileRow file : summary.changes()) {
                if (OPEN.contains(file.status())) {
                    open.add(file);
                }
            }
        }
        files = List.copyOf(open);
        if (files.isEmpty()) {
            rows.removeAll();
            actionable.clear();
            setVisible(false);
            revalidate();
            repaint();
            return;
        }
        title.setText(AgentBundle.message("changes.title", files.size()));
        // The count says which files "all" covers: this session's set, nothing outside it.
        // 数量说明「全部」覆盖哪些文件：本会话这一个集合，不含其它集合。
        keepAll.setText(AgentBundle.message("changes.keepAll.count", files.size()));
        undoAll.setText(AgentBundle.message("changes.undoAll.count", files.size()));
        rows.removeAll();
        actionable.clear();
        int visible = Math.min(files.size(), MAX_ROWS);
        for (int index = 0; index < visible; index++) {
            rows.add(createRow(files.get(index)));
            rows.add(Box.createVerticalStrut(JBUI.scale(1)));
        }
        setVisible(true);
        applyLock();
        revalidate();
        repaint();
    }

    // Ledger actions are serialized by ChangeReview and refused while a turn runs, so the owner
    // pushes the blocking reason here; null unlocks. Diff and Open are never part of it.
    // 账本动作在 ChangeReview 里串行校验，运行期也会被拒；由所有者下发阻塞原因，null 表示解锁。
    // Diff 与打开不在此列。
    public void setLock(String reasonKey) {
        lockKey = reasonKey;
        applyLock();
    }

    private void applyLock() {
        boolean locked = lockKey != null;
        for (UiButton button : actionable) {
            button.setEnabled(!locked);
        }
        keepAll.setEnabled(!locked && !files.isEmpty());
        undoAll.setEnabled(!locked && !files.isEmpty());
        lockReason.setText(locked ? AgentBundle.message(lockKey) : "");
        lockReason.setVisible(locked && isVisible());
        revalidate();
        repaint();
    }

    private void fire(java.util.function.Consumer<Listener> intent) {
        if (listener != null) {
            intent.accept(listener);
        }
    }

    // Ledger intents are refused while the gate is closed; Diff and Open only read the ledger and
    // must keep working, which is why they never go through this method.
    // 门关着时拒绝账本意图；Diff 与打开只读账本，必须一直可用，所以它们不走这里。
    private void fireLedger(java.util.function.Consumer<Listener> intent) {
        if (listener != null && lockKey == null) {
            intent.accept(listener);
        }
    }

    // ---------------------------------------------------------------- rows

    private JComponent createRow(ChangeSummary.FileRow file) {
        JPanel row = new JPanel(new BorderLayout(UiMetrics.s(), 0));
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, rowHeight()));
        row.setBorder(new EmptyBorder(JBUI.scale(1), 0, JBUI.scale(1), 0));

        JLabel badge = new JLabel(kindLetter(file.kind()));
        badge.setFont(UiTheme.small());
        badge.setForeground(kindColor(file.kind()));
        badge.setVerticalAlignment(SwingConstants.CENTER);
        badge.setPreferredSize(new Dimension(JBUI.scale(16), badge.getPreferredSize().height));
        row.add(badge, BorderLayout.WEST);
        row.add(new PathLabel(file.path()), BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, UiMetrics.xs(), 0));
        actions.setOpaque(false);
        addCounts(actions, file);
        addStatus(actions, file);
        if ("conflict".equals(file.status())) {
            actions.add(button("changes.diff", false, () -> fire(view -> view.onDiff(file))));
            if (!"deleted".equals(file.kind())) {
                actions.add(button("changes.open", false, () -> fire(view -> view.onOpen(file))));
            }
            actions.add(button("changes.release", true, () -> fireLedger(view -> view.onRelease(file))));
        } else if ("pending".equals(file.status())) {
            actions.add(button("changes.diff", false, () -> fire(view -> view.onDiff(file))));
            actions.add(button("changes.keep", true, () -> fireLedger(view -> view.onKeep(file))));
            actions.add(button("changes.undo", true, () -> fireLedger(view -> view.onUndo(file))));
        } else {
            // Unsettled recovery rows have no ledger action yet: the next summary refresh either
            // settles them back to pending or turns them into a conflict.
            // 恢复待核对的记录暂时没有账本动作：下次摘要刷新后会退回待处理或变成冲突。
            actions.add(button("changes.diff", false, () -> fire(view -> view.onDiff(file))));
            if (!"deleted".equals(file.kind())) {
                actions.add(button("changes.open", false, () -> fire(view -> view.onOpen(file))));
            }
        }
        row.add(actions, BorderLayout.EAST);
        return row;
    }

    private UiButton button(String key, boolean ledgerAction, Runnable action) {
        UiButton button = new UiButton(AgentBundle.message(key), UiButton.Kind.GHOST);
        button.setFont(UiTheme.small());
        button.setPadding(5, 1);
        button.addActionListener(event -> action.run());
        if (ledgerAction) {
            actionable.add(button);
        }
        return button;
    }

    // +n/-m only when the Shell could compute them; deleted/created files have no pair.
    // 只有算得出时才显示 +n/-m；新增/删除文件没有成对的行数。
    private void addCounts(JPanel actions, ChangeSummary.FileRow file) {
        Long added = file.addedLines();
        Long deleted = file.deletedLines();
        if (added == null && deleted == null) {
            return;
        }
        String text = "+" + (added == null ? 0 : added) + " / -" + (deleted == null ? 0 : deleted);
        JLabel label = new JLabel(text);
        label.setFont(UiTheme.small());
        label.setForeground(UiTheme.muted());
        actions.add(label);
    }

    private void addStatus(JPanel actions, ChangeSummary.FileRow file) {
        String status = file.status();
        if ("pending".equals(status)) {
            return;
        }
        JLabel label = new JLabel(AgentBundle.message("changes.status." + status));
        label.setFont(UiTheme.small());
        label.setForeground("conflict".equals(status) ? UiTheme.ERROR : UiTheme.WARN);
        actions.add(label);
    }

    private static String kindLetter(String kind) {
        return switch (kind == null ? "" : kind) {
            case "created" -> "A";
            case "deleted" -> "D";
            default -> "M";
        };
    }

    private static Color kindColor(String kind) {
        return switch (kind == null ? "" : kind) {
            case "created" -> UiTheme.OK;
            case "deleted" -> UiTheme.ERROR;
            default -> UiTheme.ACCENT;
        };
    }

    // ---------------------------------------------------------------- sizing

    private int rowHeight() {
        return Math.max(UiMetrics.metrics(UiTheme.small()).getHeight(), JBUI.scale(20)) + JBUI.scale(4);
    }

    @Override
    public Dimension getPreferredSize() {
        if (!isVisible()) {
            return new Dimension(0, 0);
        }
        int width = getWidth() > 0 ? getWidth() : JBUI.scale(360);
        int headerHeight = JBUI.scale(18);
        int lockHeight = lockKey == null ? 0 : UiMetrics.metrics(UiTheme.small()).getHeight();
        int visible = Math.min(files.size(), MAX_ROWS);
        int height = headerHeight + lockHeight + visible * rowHeight() + UiMetrics.xs();
        Insets insets = getInsets();
        return new Dimension(width, height + insets.top + insets.bottom);
    }

    @Override
    public Dimension getMaximumSize() {
        return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
    }

    // trims a long repository path from the left so the file name stays readable.
    // 长路径从左侧截断，保住文件名。
    private static final class PathLabel extends JComponent {
        private final String text;

        private PathLabel(String text) {
            this.text = text == null ? "" : text;
            setFont(UiTheme.font());
            setToolTipText(this.text);
        }

        @Override
        public Dimension getPreferredSize() {
            FontMetrics metrics = UiMetrics.metrics(getFont());
            return new Dimension(metrics.stringWidth(text), metrics.getHeight());
        }

        @Override
        public Dimension getMinimumSize() {
            return new Dimension(0, getPreferredSize().height);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            FontMetrics metrics = UiMetrics.metrics(getFont());
            g2.setFont(getFont());
            g2.setColor(UiTheme.text());
            g2.drawString(ellipsize(metrics, getWidth()),
                    0, (getHeight() - metrics.getHeight()) / 2 + metrics.getAscent());
            g2.dispose();
        }

        private String ellipsize(FontMetrics metrics, int available) {
            if (available <= 0 || metrics.stringWidth(text) <= available) {
                return text;
            }
            String ellipsis = "…";
            int budget = available - metrics.stringWidth(ellipsis);
            for (int start = 1; start < text.length(); start++) {
                String candidate = text.substring(start);
                if (metrics.stringWidth(candidate) <= budget) {
                    return ellipsis + candidate;
                }
            }
            return ellipsis;
        }
    }
}
