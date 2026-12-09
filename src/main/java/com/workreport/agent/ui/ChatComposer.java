package com.workreport.agent.ui;

import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory;
import com.intellij.openapi.fileChooser.FileChooserFactory;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.workreport.agent.AgentBundle;
import com.workreport.agent.ui.design.UiAnim;
import com.workreport.agent.ui.design.UiButton;
import com.workreport.agent.ui.design.UiIcons;
import com.workreport.agent.ui.design.UiMetrics;
import com.workreport.agent.ui.design.UiTheme;
import com.workreport.agent.ui.state.ComposerRules;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.DefaultEditorKit;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.ActionEvent;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.InputMethodEvent;
import java.awt.event.InputMethodListener;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.RoundRectangle2D;
import java.io.File;
import java.nio.file.Path;
import java.text.AttributedCharacterIterator;
import java.util.ArrayList;
import java.util.List;

// Bottom composer: multi-line input, attachment chips and the action row.
// The whole block can be made taller by dragging the splitter divider above it; the input
// itself also grows with the text (up to a cap) and collapses again after sending.
// 底部输入区：多行输入框 + 附件条 + 操作栏。
// 拖动上方分隔条可整体加高；输入内容变多时输入框自动长高（有上限），发送后自动收起。
public final class ChatComposer extends JPanel {

    // Callbacks to the owning panel; keeps this component free of RPC knowledge.
    // 回调给上层面板，输入区本身不关心 RPC 细节。
    public interface Listener {
        void onSend(String text, List<Path> attachments);

        void onStop();

        void onOpenSettings();

        void onModelChanged(String modelName);

        // Edit review mode: selected means "review after write" (the default); unselected means
        // the per-write preview card. Deletes always ask in both modes.
        // 编辑审阅模式：选中 = 写入后审阅（默认），未选 = 写入前预览；两种模式删除都单独确认。
        void onEditReviewModeChanged(boolean afterApply);

        // A team was picked (empty name = switched off).
        // 用户选定了团队（空名表示关闭）。
        void onTeamChanged(String teamName);

        // The roster lives in the Core, so the panel fetches it and calls back with setTeams.
        // 团队名册在 Core 里，由面板拉取后再回填（setTeams）。
        void onTeamRequested();

        // Open the team blackboard (research/plan/impl/test/review/note).
        // 打开团队黑板（调研/计划/实现/测试/审查/备注）。
        void onArtifactsRequested();
    }

    // One roster entry as the Core describes it (``team/list``); no RPC types leak in here.
    // 名册的一项（来自 Core 的 ``team/list``），这里不引入任何 RPC 类型。
    public static final class TeamOption {
        public final String name;
        public final String description;
        public final int members;

        public TeamOption(String name, String description, int members) {
            this.name = name;
            this.description = description == null ? "" : description;
            this.members = members;
        }
    }

    // Height request sent to the owner; force=true means "collapse me now" (after sending).
    // 向上层提出高度诉求；force=true 表示发送后强制收回基础高度。
    public interface HeightSink {
        void onDesiredHeight(int desired, boolean force);
    }

    private static final int MIN_ROWS = 4;
    private static final int MAX_ROWS = 14;

    private final Project project;
    private final Listener listener;
    private final HeightSink heightSink;

    private final InputArea input = new InputArea();
    private final JBScrollPane inputScroll;
    private final JPanel attachmentStrip = new JPanel(new WrapLayout());
    private final List<Path> attachments = new ArrayList<>();

    private final UiButton attachButton;
    private final UiButton settingsButton;
    private final UiButton sendButton;
    private final UiButton stopButton;
    private final UiButton modelButton;
    private final UiButton editButton;
    private final UiButton teamButton;
    private final UiButton artifactsButton;
    private final ComposerBox box;
    private final JPanel toolbar;

    // Send and stop are two separate round buttons: an arrow sends, a square stops the running
    // task. Sharing one button made the first click of a double-click kill a long task, so the
    // stop used to need a one-second guard window; separate controls make that rule unnecessary.
    // 发送与停止是两个独立的圆形按钮：箭头发送，方块停止当前任务。
    // 共用一个按钮时，连点的第一下会杀掉长任务，只能靠一秒保护窗口兜底；拆开后这条隐式规则不再需要。
    private final Icon sendIcon = new ArrowIcon(JBUI.scale(14));
    private final Icon stopIcon = new StopIcon(JBUI.scale(9), UiTheme.ERROR);

    private List<String> models = List.of();
    private String activeModel = "";
    private List<TeamOption> teams = List.of();
    private String activeTeam = "";
    private boolean busy;
    private boolean collapseAfterSend;
    private int lastNotifiedHeight;
    // Typing coalescing: a full re-measure runs once the user pauses briefly.
    // 输入合并：用户短暂停顿后才做一次完整测量。
    private final Timer heightTimer = new Timer(60, event -> refreshHeight());

    public ChatComposer(Project project, Listener listener, HeightSink heightSink) {
        super(new BorderLayout(0, UiMetrics.s()));
        this.project = project;
        this.listener = listener;
        this.heightSink = heightSink;

        setOpaque(false);
        setBorder(new EmptyBorder(UiMetrics.s(), 0, JBUI.scale(2), 0));

        attachmentStrip.setOpaque(false);
        attachmentStrip.setVisible(false);

        inputScroll = new JBScrollPane(input);
        inputScroll.setBorder(BorderFactory.createEmptyBorder());
        inputScroll.setOpaque(false);
        inputScroll.getViewport().setOpaque(false);
        inputScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        inputScroll.getVerticalScrollBar().setUnitIncrement(JBUI.scale(16));

        attachButton = new UiButton(null, UiIcons.icon("attach"), UiButton.Kind.ICON);
        attachButton.setToolTipText(AgentBundle.message("composer.attach.tip"));
        attachButton.setPadding(5, 5);
        attachButton.addActionListener(e -> showAttachMenu());

        settingsButton = new UiButton(null, UiIcons.settings(), UiButton.Kind.ICON);
        settingsButton.setToolTipText(AgentBundle.message("composer.settings"));
        settingsButton.setPadding(5, 5);
        settingsButton.addActionListener(e -> listener.onOpenSettings());

        sendButton = new UiButton(null, sendIcon, UiButton.Kind.SOLID);
        sendButton.setCircular(true);
        sendButton.setPadding(7, 7);
        sendButton.setToolTipText(AgentBundle.message("ui.composer.send.tip"));
        sendButton.addActionListener(e -> triggerSend());

        stopButton = new UiButton(null, stopIcon, UiButton.Kind.OUTLINE);
        stopButton.setCircular(true);
        stopButton.setPadding(9, 9);
        stopButton.setToolTipText(AgentBundle.message("ui.composer.stop.tip"));
        stopButton.setVisible(false);
        stopButton.addActionListener(e -> listener.onStop());

        modelButton = new UiButton("", new ChevronIcon(JBUI.scale(9)), UiButton.Kind.GHOST);
        modelButton.setPadding(5, 3);
        modelButton.setToolTipText(AgentBundle.message("composer.model.tip"));
        modelButton.addActionListener(e -> showModelMenu());

        editButton = new UiButton(AgentBundle.message("composer.editMode.after"), UiButton.Kind.OUTLINE);
        editButton.setPadding(7, 3);
        editButton.setToolTipText(AgentBundle.message("composer.editMode.tip"));
        editButton.addActionListener(e -> {
            boolean next = !editButton.isSelected();
            applyEditMode(next);
            listener.onEditReviewModeChanged(next);
        });

        // Team switch: "no team" is a real choice, so the menu always has that first row.
        // 团队开关：「不启用」也是一个真实选项，菜单第一行总是它。
        teamButton = new UiButton(AgentBundle.message("ui.team.none"), new ChevronIcon(JBUI.scale(9)),
                UiButton.Kind.GHOST);
        teamButton.setPadding(5, 3);
        teamButton.setToolTipText(AgentBundle.message("ui.team.tip"));
        teamButton.addActionListener(e -> listener.onTeamRequested());

        artifactsButton = new UiButton(AgentBundle.message("ui.team.artifacts"), UiButton.Kind.GHOST);
        artifactsButton.setPadding(5, 3);
        artifactsButton.setToolTipText(AgentBundle.message("ui.team.artifacts.tip"));
        artifactsButton.setEnabled(false);
        artifactsButton.addActionListener(e -> listener.onArtifactsRequested());

        toolbar = buildToolbar();
        box = new ComposerBox(inputScroll);

        add(attachmentStrip, BorderLayout.NORTH);
        add(box, BorderLayout.CENTER);
        add(toolbar, BorderLayout.SOUTH);

        installInputBindings();
        installDropSupport();
        heightTimer.setRepeats(false);
        input.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                onInputChanged();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                onInputChanged();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                onInputChanged();
            }
        });
        addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                refreshHeight();
            }
        });
        refreshHeight();
        updateSendState();
    }

    // ------------------------------------------------------------------ public API

    // Model list changed: keep the compact button showing the active name.
    // 模型列表变化：紧凑按钮显示当前生效的模型名。
    public void setModels(List<String> names, String active) {
        models = names == null ? List.of() : List.copyOf(names);
        activeModel = active == null ? "" : active;
        modelButton.setText(activeModel.isEmpty()
                ? AgentBundle.message("ui.composer.model.pick")
                : activeModel);
        modelButton.setEnabled(!models.isEmpty());
        modelButton.revalidate();
        modelButton.repaint();
    }

    // Selected = review after write; the label states the mode instead of relying on the tint.
    // 选中 = 写入后审阅；文案直接说明模式，不只靠底色。
    public void setEditReviewMode(boolean afterApply) {
        applyEditMode(afterApply);
    }

    private void applyEditMode(boolean afterApply) {
        editButton.setSelected(afterApply);
        editButton.setText(AgentBundle.message(afterApply
                ? "composer.editMode.after" : "composer.editMode.before"));
        editButton.revalidate();
        editButton.repaint();
        if (toolbar != null) {
            toolbar.revalidate();
        }
    }

    // Roster arrived from the Core: show the active team (or the "none" label) and keep the list.
    // 名册已从 Core 返回：按钮显示当前团队（或「不启用」）并缓存列表。
    public void setTeams(List<TeamOption> options, String active) {
        teams = options == null ? List.of() : List.copyOf(options);
        activeTeam = active == null ? "" : active;
        // The roster is fetched on click, so "not loaded yet" must not disable the button:
        // on a cold IDE there is no roster yet and the very first click was swallowed.
        // 名册是点击时才去 Core 取的，因此「还没拿到名册」不能把按钮置灰，
        // 否则冷启动后第一次点击会被直接吞掉。
        teamButton.setText(activeTeam.isEmpty() ? AgentBundle.message("ui.team.none") : activeTeam);
        teamButton.setEnabled(!busy);
        teamButton.setToolTipText(activeTeam.isEmpty()
                ? AgentBundle.message("ui.team.tip")
                : AgentBundle.message("ui.team.active.tip", activeTeam));
        artifactsButton.setEnabled(!activeTeam.isEmpty());
        teamButton.revalidate();
        teamButton.repaint();
    }

    public String activeTeam() {
        return activeTeam;
    }

    // Dropdown under the team button; called on the EDT once the roster is known.
    // 团队按钮下的下拉菜单；名册就绪后在 EDT 上调。
    public void showTeamMenu() {
        if (teams.isEmpty() || busy) {
            return;
        }
        List<String> items = new ArrayList<>();
        items.add(AgentBundle.message("ui.team.none"));
        for (TeamOption team : teams) {
            items.add(labelOf(team));
        }
        String selected = items.get(0);
        for (int i = 0; i < teams.size(); i++) {
            if (teams.get(i).name.equals(activeTeam)) {
                selected = items.get(i + 1);
                break;
            }
        }
        JBPopupFactory.getInstance()
                .createPopupChooserBuilder(items)
                .setTitle(AgentBundle.message("ui.team.menu.title"))
                .setSelectedValue(selected, true)
                .setItemChosenCallback(chosen -> {
                    if (chosen == null) {
                        return;
                    }
                    // Row 0 is "off"; row i+1 maps to teams.get(i).
                    // 第 0 行是「不启用」，第 i+1 行对应 teams.get(i)。
                    int row = items.indexOf(chosen);
                    if (row < 0) {
                        return;
                    }
                    String name = row == 0 ? "" : teams.get(row - 1).name;
                    if (name.equals(activeTeam)) {
                        return;
                    }
                    activeTeam = name;
                    teamButton.setText(name.isEmpty() ? AgentBundle.message("ui.team.none") : name);
                    artifactsButton.setEnabled(!name.isEmpty());
                    listener.onTeamChanged(name);
                })
                .createPopup()
                .showUnderneathOf(teamButton);
    }

    private static String labelOf(TeamOption team) {
        return team.members > 0
                ? AgentBundle.message("ui.team.item", team.name, team.members)
                : team.name;
    }

    // Enable the blackboard button once a team is on (or an artifact already exists).
    // 有团队启用（或已有交付物）时点亮黑板按钮。
    public void setArtifactsAvailable(boolean available) {
        artifactsButton.setEnabled(available && !busy);
    }

    public void setBusy(boolean busy) {
        this.busy = busy;
        // The stop button only exists while a task runs; the send button greys out instead of
        // turning into a different control under the pointer.
        // 停止钮只在任务运行时出现；发送钮置灰，而不是在指针下变成另一个控件。
        stopButton.setVisible(ComposerRules.stopVisible(busy));
        if (toolbar != null) {
            toolbar.revalidate();
            toolbar.repaint();
        }
        // Switching teams mid-run would only confuse the next dispatch.
        // 运行中切团队只会让下一次派发混乱，因此直接置灰。
        // The roster being unknown is not a reason to grey it out: the click loads it.
        // 名册未知不该成为置灰理由——点击本身就会去拉名册。
        teamButton.setEnabled(!busy);
        artifactsButton.setEnabled(!busy && !activeTeam.isEmpty());
        updateSendState();
        box.repaint();
    }

    // Idle with an empty box and no attachment means nothing to send; a running task has nothing
    // to send either, so the stop button is the only exit.
    // 空闲、无输入也没有附件时无可发送内容；任务运行时同样发不出去，只有停止钮可用。
    private void updateSendState() {
        sendButton.setEnabled(ComposerRules.canSend(busy, !input.getText().trim().isEmpty(),
                !attachments.isEmpty()));
    }

    private void onInputChanged() {
        updateSendState();
        scheduleHeight();
    }

    public void setText(String text) {
        input.setText(text);
        input.requestFocusInWindow();
    }

    public void focusInput() {
        input.requestFocusInWindow();
    }

    // Send whatever is in the composer (used by the daily-report action).
    // 发送当前输入内容（供日报 action 复用）。
    public void triggerSend() {
        if (busy) {
            return;
        }
        String text = input.getText().trim();
        if (text.isEmpty() && attachments.isEmpty()) {
            return;
        }
        listener.onSend(text, List.copyOf(attachments));
    }

    // Clear text and attachments, then collapse back to the base height.
    // 清空输入与附件，并收回到基础高度。
    public void reset() {
        collapseAfterSend = true;
        input.setText("");
        // A composition that was cut off by sending must not keep Enter muted forever.
        // 发送打断的组字不能把回车永远吞掉。
        input.clearComposition();
        attachments.clear();
        refreshAttachments();
        refreshHeight();
        input.requestFocusInWindow();
    }

    // Put a failed draft back where it came from. Text the user typed while the request was in
    // flight wins: restoring over it would delete fresh work.
    // 发送失败时把草稿放回原处；用户在这期间重新输入的内容优先，不能被还原覆盖。
    public void restoreDraft(String text, List<Path> files) {
        if (!ComposerRules.canRestoreDraft(input.getText().isBlank(), !attachments.isEmpty())) {
            return;
        }
        if (text != null && !text.isEmpty()) {
            input.setText(text);
            input.setCaretPosition(input.getDocument().getLength());
        }
        if (files != null) {
            for (Path path : files) {
                if (path != null) {
                    addAttachment(path);
                }
            }
        }
        updateSendState();
    }

    // ------------------------------------------------------------------ attachments

    private void showAttachMenu() {
        JPopupMenu menu = new JPopupMenu();
        JMenuItem pick = new JMenuItem(AgentBundle.message("composer.pickFile"));
        pick.addActionListener(e -> pickFiles());
        JMenuItem current = new JMenuItem(AgentBundle.message("composer.currentFile"));
        current.addActionListener(e -> addCurrentEditorFile());
        menu.add(pick);
        menu.add(current);
        menu.show(attachButton, 0, attachButton.getHeight());
    }

    private void pickFiles() {
        if (attachments.size() >= ChatAttachment.MAX_FILES) {
            return;
        }
        FileChooserDescriptor descriptor = FileChooserDescriptorFactory
                .createMultipleFilesNoJarsDescriptor()
                .withTitle(AgentBundle.message("composer.add.title"))
                .withDescription(AgentBundle.message("composer.add.description"));
        VirtualFile[] files = FileChooserFactory.getInstance()
                .createFileChooser(descriptor, project, null)
                .choose(project);
        for (VirtualFile file : files) {
            addAttachment(Path.of(file.getPath()));
        }
    }

    private void addCurrentEditorFile() {
        VirtualFile[] files = FileEditorManager.getInstance(project).getSelectedFiles();
        if (files.length == 0) {
            return;
        }
        addAttachment(Path.of(files[0].getPath()));
    }

    // Files can also be dropped straight onto the input area (QQ/WeChat style).
    // 文件也可以直接拖进输入区（QQ/微信习惯）。
    private void installDropSupport() {
        TransferHandler handler = new TransferHandler() {
            @Override
            public boolean canImport(TransferSupport support) {
                return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }

            @Override
            public boolean importData(TransferSupport support) {
                if (!canImport(support)) {
                    return false;
                }
                try {
                    @SuppressWarnings("unchecked")
                    List<File> dropped = (List<File>) support.getTransferable()
                            .getTransferData(DataFlavor.javaFileListFlavor);
                    for (File file : dropped) {
                        addAttachment(file.toPath());
                    }
                    return !dropped.isEmpty();
                } catch (Exception e) {
                    return false;
                }
            }
        };
        input.setTransferHandler(handler);
        setTransferHandler(handler);
    }

    private void addAttachment(Path path) {
        if (attachments.size() >= ChatAttachment.MAX_FILES) {
            return;
        }
        Path normalized = path.toAbsolutePath().normalize();
        if (attachments.contains(normalized)) {
            return;
        }
        attachments.add(normalized);
        refreshAttachments();
    }

    private void refreshAttachments() {
        attachmentStrip.removeAll();
        for (Path path : attachments) {
            attachmentStrip.add(new ChipView(path, () -> {
                attachments.remove(path);
                refreshAttachments();
            }));
        }
        attachmentStrip.setVisible(!attachments.isEmpty());
        attachmentStrip.revalidate();
        attachmentStrip.repaint();
        refreshHeight();
        updateSendState();
    }

    // ------------------------------------------------------------------ layout helpers

    private static String shortName(Path path) {
        String name = path.getFileName() == null ? path.toString() : path.getFileName().toString();
        return name.length() <= 28 ? name : name.substring(0, 25) + "...";
    }

    private JPanel buildToolbar() {
        JPanel bar = new JPanel(new BorderLayout(UiMetrics.s(), 0));
        bar.setOpaque(false);
        bar.setBorder(new EmptyBorder(UiMetrics.xs(), 0, 0, 0));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, UiMetrics.xs(), 0));
        left.setOpaque(false);
        left.add(attachButton);
        left.add(toolbarDivider());
        left.add(modelButton);
        left.add(teamButton);
        left.add(artifactsButton);
        left.add(toolbarDivider());
        left.add(editButton);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, UiMetrics.xs(), 0));
        right.setOpaque(false);
        right.add(settingsButton);
        right.add(stopButton);
        right.add(sendButton);

        bar.add(left, BorderLayout.WEST);
        bar.add(right, BorderLayout.EAST);
        return bar;
    }

    // Hairline between toolbar groups, so five pill buttons do not read as one blob.
    // 工具栏分组之间的细竖线，五个胶囊按钮不再糊成一片。
    private static JComponent toolbarDivider() {
        return new JComponent() {
            @Override
            public Dimension getPreferredSize() {
                return new Dimension(JBUI.scale(5), JBUI.scale(16));
            }

            @Override
            protected void paintComponent(Graphics g) {
                g.setColor(UiTheme.BORDER);
                int x = getWidth() / 2;
                int height = JBUI.scale(13);
                int y = (getHeight() - height) / 2;
                g.drawLine(x, y, x, y + height);
            }
        };
    }

    // Compact model picker: a list popup under the button, no default combo chrome.
    // 紧凑模型选择：按钮下方弹出列表，不使用默认下拉框外观。
    private void showModelMenu() {
        if (models.isEmpty()) {
            return;
        }
        JBPopupFactory.getInstance()
                .createPopupChooserBuilder(new ArrayList<>(models))
                .setTitle(AgentBundle.message("composer.model"))
                .setSelectedValue(activeModel, true)
                .setItemChosenCallback(name -> {
                    if (name == null || name.equals(activeModel)) {
                        return;
                    }
                    activeModel = name;
                    modelButton.setText(name);
                    listener.onModelChanged(name);
                })
                .createPopup()
                .showUnderneathOf(modelButton);
    }

    // Enter sends, Shift+Enter breaks the line (Ctrl+Enter also sends).
    // Enter 发送、Shift+Enter 换行，Ctrl+Enter 同样发送。
    private void installInputBindings() {
        InputMap keys = input.getInputMap(JComponent.WHEN_FOCUSED);
        keys.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "chat-send");
        keys.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.CTRL_DOWN_MASK), "chat-send");
        // A plain JTextArea has no Shift+Enter binding at all, so the key used to do nothing:
        // no newline, no send. Point it back at the editor's own line break.
        // 原生 JTextArea 根本没绑 Shift+Enter，按下去既不发也不换行，这里接回编辑器自带的换行。
        keys.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK),
                DefaultEditorKit.insertBreakAction);
        input.getActionMap().put("chat-send", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                switch (ComposerRules.enterAction(busy, input.isComposingText())) {
                    case IGNORE:
                        // The Enter belongs to the IME candidate window; committing the text must
                        // not also send it.
                        // 这个回车属于输入法候选窗；上屏文字不能被顺手当发送。
                        return;
                    case NEWLINE:
                        // Nothing can go out while the agent is running, so fall back to a newline
                        // instead of swallowing the key.
                        // 任务在跑时发不出去，把回车让给换行，避免按键没反应。
                        input.replaceSelection("\n");
                        return;
                    default:
                        triggerSend();
                }
            }
        });
    }

    // Typing should not pay for a whole-document measure on every keystroke; the timer collapses
    // a burst of edits into one measurement after the user pauses for 60 ms.
    // 打字不必每次按键都整篇测量：定时器把一串连续编辑合并成停顿后的一次测量。
    private void scheduleHeight() {
        if (heightTimer.isRunning()) {
            heightTimer.restart();
        } else {
            heightTimer.start();
        }
    }

    private int lineHeight() {
        FontMetrics metrics = input.getFontMetrics(input.getFont());
        return metrics == null ? JBUI.scale(16) : metrics.getHeight();
    }

    private int chromeHeight() {
        Insets outer = getInsets();
        int strip = attachmentStrip.isVisible() ? attachmentStrip.getPreferredSize().height + UiMetrics.s() : 0;
        return outer.top + outer.bottom + strip + toolbar.getPreferredSize().height + UiMetrics.s()
                + JBUI.scale(18);
    }

    // Grow the input with its content and tell the owner how tall the composer wants to be.
    // 随内容长高输入区，并把期望高度告诉上层（由上层调整分隔条位置）。
    private void refreshHeight() {
        int width = input.getWidth();
        if (width <= 0) {
            width = Math.max(JBUI.scale(160), getWidth() - JBUI.scale(46));
        }
        input.setSize(width, Short.MAX_VALUE);
        int content = input.getPreferredSize().height;
        int min = lineHeight() * MIN_ROWS;
        int max = lineHeight() * MAX_ROWS;
        int visible = Math.max(min, Math.min(max, content));
        inputScroll.setPreferredSize(new Dimension(JBUI.scale(10), visible + JBUI.scale(4)));
        revalidate();
        boolean force = collapseAfterSend;
        collapseAfterSend = false;
        int desired = chromeHeight() + visible;
        // Only ask for room when the content actually grew (or after sending): asking on every
        // resize would fight the user dragging the divider.
        // 只在内容变多（或发送后）才提诉求；每次 resize 都提会和用户拖动分隔条打架。
        if (heightSink != null && (force || desired > lastNotifiedHeight + 4)) {
            lastNotifiedHeight = desired;
            heightSink.onDesiredHeight(desired, force);
        }
    }

    private static Font baseFont() {
        Font font = UIUtil.getLabelFont();
        return font != null ? font : new JLabel().getFont();
    }

    // ------------------------------------------------------------------ inner pieces

    // Floating card behind the text area: raised surface, 1 px border and a 2 px focus ring.
    // 输入框底板：抬高底色 + 1 px 描边，聚焦时加 2 px 焦点环。
    private final class ComposerBox extends JPanel {

        private float focus;

        ComposerBox(JComponent content) {
            super(new BorderLayout());
            setOpaque(false);
            setBorder(new EmptyBorder(UiMetrics.m(), UiMetrics.l(), UiMetrics.m(), UiMetrics.l()));
            add(content, BorderLayout.CENTER);
            input.addFocusListener(new FocusAdapter() {
                @Override
                public void focusGained(FocusEvent e) {
                    animateFocus(1f);
                }

                @Override
                public void focusLost(FocusEvent e) {
                    animateFocus(0f);
                }
            });
        }

        private void animateFocus(float target) {
            UiAnim.fade(focus, target, 120, value -> {
                focus = value;
                repaint();
            });
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int arc = UiMetrics.radiusInput();
            int width = getWidth();
            int height = getHeight();
            g2.setColor(UiTheme.RAISED);
            g2.fill(new RoundRectangle2D.Float(0, 0, width, height, arc, arc));
            g2.setColor(UiTheme.BORDER);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc));
            if (focus > 0.01f) {
                g2.setColor(UiTheme.withAlpha(UiTheme.ACCENT, Math.round(90 * focus)));
                g2.setStroke(new BasicStroke(JBUI.scale(2f)));
                g2.draw(new RoundRectangle2D.Float(1f, 1f, width - 2f, height - 2f, arc, arc));
            }
            paintKeyHint(g2);
            g2.dispose();
            super.paintComponent(g);
        }

        // Bottom-right shortcut reminder. While a task runs it always states the rule in force
        // (Enter breaks the line, the stop button ends the task); when idle it only shows up in
        // an empty box, where the tip cannot collide with what is being typed.
        // 右下角的快捷键提示。运行中始终写明当前规则（回车换行、停止钮结束任务）；
        // 空闲时只在空输入框里显示，免得和正在输入的文字打架。
        private void paintKeyHint(Graphics2D g2) {
            String key = ComposerRules.keyHint(busy, !input.getText().isEmpty());
            if (key == null) {
                return;
            }
            Font font = UiTheme.small();
            FontMetrics metrics = UiMetrics.metrics(font);
            String hint = AgentBundle.message(key);
            int x = getWidth() - getInsets().right - metrics.stringWidth(hint);
            int y = getHeight() - getInsets().bottom + metrics.getAscent() + JBUI.scale(1);
            if (x < getInsets().left || y > getHeight()) {
                return;
            }
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setFont(font);
            g2.setColor(UiTheme.muted());
            g2.drawString(hint, x, y);
        }
    }

    // FlowLayout never wraps in preferredLayoutSize (only in layoutContainer), so the strip
    // would report a single row of height and clip the second row of chips.
    // FlowLayout 计算偏好尺寸时假设单行（只有布局时才换行），会导致 chip 第二行被裁切，这里按宽度算行数。
    private static final class WrapLayout extends FlowLayout {
        WrapLayout() {
            super(FlowLayout.LEFT, UiMetrics.xs(), JBUI.scale(4));
        }

        @Override
        public Dimension preferredLayoutSize(Container target) {
            synchronized (target.getTreeLock()) {
                int maxWidth = target.getWidth();
                if (maxWidth <= 0 && target.getParent() != null) {
                    maxWidth = target.getParent().getWidth();
                }
                Insets insets = target.getInsets();
                int limit = maxWidth - insets.left - insets.right;
                int hgap = getHgap();
                int vgap = getVgap();
                int rowWidth = 0;
                int rowHeight = 0;
                int totalHeight = 0;
                for (Component child : target.getComponents()) {
                    if (!child.isVisible()) {
                        continue;
                    }
                    Dimension size = child.getPreferredSize();
                    if (rowWidth > 0 && limit > 0 && rowWidth + hgap + size.width > limit) {
                        totalHeight += rowHeight + vgap;
                        rowWidth = 0;
                        rowHeight = 0;
                    }
                    rowWidth += (rowWidth == 0 ? 0 : hgap) + size.width;
                    rowHeight = Math.max(rowHeight, size.height);
                }
                totalHeight += rowHeight;
                int width = maxWidth > 0 ? maxWidth : rowWidth;
                return new Dimension(width, totalHeight + insets.top + insets.bottom);
            }
        }
    }

    // Attachment chip: paperclip, elided file name and a close cross that only shows on hover.
    // 附件 chip：回形针 + 省略的文件名，关闭叉只在悬停时出现。
    private final class ChipView extends JComponent {

        private final Path path;
        private final Runnable onRemove;
        private final String label;
        private boolean hover;
        private boolean overClose;

        ChipView(Path path, Runnable onRemove) {
            this.path = path;
            this.onRemove = onRemove;
            this.label = shortName(path);
            setOpaque(false);
            setFont(UiTheme.small());
            setToolTipText(path.toString());
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    hover = true;
                    repaint();
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    hover = false;
                    overClose = false;
                    repaint();
                }

                @Override
                public void mouseClicked(MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e) && closeBounds().contains(e.getPoint())) {
                        onRemove.run();
                    }
                }
            });
            addMouseMotionListener(new MouseAdapter() {
                @Override
                public void mouseMoved(MouseEvent e) {
                    boolean next = closeBounds().contains(e.getPoint());
                    if (next != overClose) {
                        overClose = next;
                        repaint();
                    }
                }
            });
        }

        private Rectangle closeBounds() {
            int size = JBUI.scale(12);
            return new Rectangle(getWidth() - size - JBUI.scale(4),
                    (getHeight() - size) / 2, size, size);
        }

        @Override
        public Dimension getPreferredSize() {
            FontMetrics metrics = UiMetrics.metrics(getFont());
            int width = UiMetrics.m() + JBUI.scale(10) + JBUI.scale(5) + metrics.stringWidth(label)
                    + JBUI.scale(6) + JBUI.scale(12) + UiMetrics.xs();
            return new Dimension(width, Math.max(JBUI.scale(20), metrics.getHeight() + JBUI.scale(6)));
        }

        @Override
        public Dimension getMaximumSize() {
            return getPreferredSize();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int arc = UiMetrics.radiusChip();
            int width = getWidth();
            int height = getHeight();
            g2.setColor(hover ? UiTheme.HOVER : UiTheme.SUBTLE);
            g2.fill(new RoundRectangle2D.Float(0, 0, width, height, arc, arc));

            int left = UiMetrics.m();
            int glyph = JBUI.scale(10);
            UiIcons.paintPaperclip(g2, new Rectangle(left, (height - glyph) / 2, glyph, glyph),
                    UiTheme.muted());
            left += glyph + JBUI.scale(5);

            FontMetrics metrics = UiMetrics.metrics(getFont());
            g2.setFont(getFont());
            g2.setColor(UiTheme.text());
            int baseline = (height - metrics.getHeight()) / 2 + metrics.getAscent();
            g2.drawString(label, left, baseline);

            if (hover) {
                UiIcons.paintClose(g2, closeBounds(), overClose ? UiTheme.ERROR : UiTheme.muted());
            }
            g2.dispose();
        }
    }

    // Wrapping text area with a placeholder, since Swing has no built-in empty text for it.
    // 带占位提示的多行输入框：Swing 原生 JTextArea 没有空文本提示，这里自绘。
    private static final class InputArea extends JTextArea {

        private static final String HINT = AgentBundle.message("composer.hint");

        // True while the IME is still composing: Enter there belongs to the candidate window.
        // 输入法仍在组字时为真：这时的回车属于候选窗。
        private boolean composing;

        InputArea() {
            setLineWrap(true);
            setWrapStyleWord(true);
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder());
            setMargin(new Insets(0, 0, 0, 0));
            setFont(baseFont());
            setForeground(UIUtil.getLabelForeground());
            addInputMethodListener(new InputMethodListener() {
                @Override
                public void inputMethodTextChanged(InputMethodEvent event) {
                    // Committed characters are already text; anything beyond that is still being
                    // composed and must not be delivered as an Enter.
                    // 已上屏的字符就是正文；超出的部分仍在组字，不能被当成回车投递。
                    AttributedCharacterIterator text = event.getText();
                    int length = text == null ? 0 : text.getEndIndex() - text.getBeginIndex();
                    composing = length > event.getCommittedCharacterCount();
                }

                @Override
                public void caretPositionChanged(InputMethodEvent event) {
                }
            });
        }

        boolean isComposingText() {
            return composing;
        }

        void clearComposition() {
            composing = false;
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (getDocument().getLength() > 0) {
                return;
            }
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setFont(getFont());
            FontMetrics metrics = g2.getFontMetrics();
            int available = getWidth() - getInsets().left - getInsets().right;
            // Narrow tool windows cannot fit the full hint: fall back to shorter variants.
            // 工具窗口太窄时完整提示放不下，逐级降级为短文案。
            String hint = HINT;
            if (metrics.stringWidth(hint) > available) {
                hint = AgentBundle.message("composer.hint.short");
            }
            if (metrics.stringWidth(hint) > available) {
                hint = AgentBundle.message("composer.hint.tiny");
            }
            g2.setColor(UiTheme.muted());
            Insets insets = getInsets();
            g2.drawString(hint, insets.left, insets.top + metrics.getAscent());
            g2.dispose();
        }
    }

    // Up arrow inside the round send button.
    // 圆形发送按钮里的向上箭头。
    private static final class ArrowIcon implements Icon {

        private final int size;

        ArrowIcon(int size) {
            this.size = size;
        }

        @Override
        public int getIconWidth() {
            return size;
        }

        @Override
        public int getIconHeight() {
            return size;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.translate(x, y);
            UiIcons.paintUpArrow(g2, new Rectangle(0, 0, size, size), Color.WHITE);
            g2.dispose();
        }
    }

    // Rounded square of the stop button; the colour comes from the theme because the button is an
    // outline circle rather than a filled one.
    // 停止按钮里的圆角方块，颜色取自主题——按钮本身是描边圆，不是实心圆。
    private static final class StopIcon implements Icon {

        private final int size;
        private final Color color;

        StopIcon(int size, Color color) {
            this.size = size;
            this.color = color;
        }

        @Override
        public int getIconWidth() {
            return size;
        }

        @Override
        public int getIconHeight() {
            return size;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.translate(x, y);
            g2.setColor(color);
            g2.fill(new RoundRectangle2D.Float(0, 0, size, size,
                    JBUI.scale(2), JBUI.scale(2)));
            g2.dispose();
        }
    }

    // Down chevron that marks the compact model picker.
    // 紧凑模型选择按钮上的下拉折角。
    private static final class ChevronIcon implements Icon {

        private final int size;

        ChevronIcon(int size) {
            this.size = size;
        }

        @Override
        public int getIconWidth() {
            return size;
        }

        @Override
        public int getIconHeight() {
            return size;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.translate(x, y);
            UiIcons.paintChevron(g2, new Rectangle(0, 0, size, size), UiTheme.muted(), true);
            g2.dispose();
        }
    }
}
