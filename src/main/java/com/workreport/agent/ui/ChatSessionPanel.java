package com.workreport.agent.ui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.contents.DiffContent;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.OnePixelSplitter;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.workreport.agent.AgentBundle;
import com.workreport.agent.changes.ChangeModel;
import com.workreport.agent.changes.ChangeReview;
import com.workreport.agent.changes.ChangeSummary;
import com.workreport.agent.rpc.AgentCoreService;
import com.workreport.agent.rpc.JsonRpcConnection;
import com.workreport.agent.tools.FileText;
import com.workreport.agent.tools.ToolDispatcher;
import com.workreport.agent.ui.chat.AskCard;
import com.workreport.agent.ui.chat.ChatRowView;
import com.workreport.agent.ui.chat.BlockListLayout;
import com.workreport.agent.ui.chat.ToolCallCard;
import com.workreport.agent.ui.design.UiMetrics;
import com.workreport.agent.ui.design.UiTheme;
import com.workreport.agent.ui.state.DeliveryCard;
import com.workreport.agent.ui.state.ExecutionState;
import com.workreport.agent.ui.state.LedgerGuard;
import com.workreport.agent.ui.state.TurnEnd;
import com.workreport.plugin.settings.ModelProfile;
import com.workreport.plugin.settings.ModelProfiles;
import com.workreport.plugin.settings.ReportSettingsState;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

// One chat session: transcript + draggable divider + composer.
// Each session owns its own Core sessionId and taskId, so several of them can run at once.
// 单个会话：对话区 + 可拖动分隔条 + 输入区。
// 每个会话在 Core 里有独立的 sessionId 与 taskId，多个会话可以同时运行。
public final class ChatSessionPanel extends JPanel {

    // Hooks back to the tab container (session list, tab strip, settings dialog).
    // 回传给标签容器的钩子（会话列表、标签条、设置窗口）。
    // The status line lives in this panel, so the container no longer needs a setStatus hook.
    // 状态行已经下移到本面板，容器不再需要 setStatus 钩子。
    public interface Owner {
        void onTaskBound(ChatSessionPanel session, String taskId);

        void onTaskCleared(ChatSessionPanel session);

        void onBusyChanged(ChatSessionPanel session);

        void onTitleChanged(ChatSessionPanel session);

        void openSettings();
    }

    private static final Logger LOG = Logger.getInstance(ChatSessionPanel.class);

    private final Project project;
    private final String sessionId;
    private final String defaultTitle;
    private final Owner owner;
    private final AgentCoreService coreService;

    private final ChatTranscript transcript = new ChatTranscript();
    private final TodoStrip todoStrip = new TodoStrip();
    // Pending-changes strip: one row per file this session touched, with Diff/Keep/Undo.
    // 待处理变更条：本会话改过的文件逐行展示，提供 Diff / 保留 / 撤销。
    private final ChangesPanel changesPanel = new ChangesPanel();
    private final StatusRow statusRow = new StatusRow();
    private final OnePixelSplitter conversationSplit;
    private final ChatComposer composer;

    private volatile String currentTaskId;
    private final Object taskLock = new Object();
    // Execution dimension only; authorization and ledger facts stay in their own fields.
    // 这里只装执行维度；授权与账本事实各用自己的字段，不用一个 busy 兼管。
    private volatile ExecutionState sendState = ExecutionState.IDLE;
    // Calls that ended without an end event. Written only on the EDT, read when the turn closes.
    // 没有结束事件的调用数；只在 EDT 上写，收尾时读。
    private int unsettledCalls;
    private volatile boolean disposed;
    private volatile JsonRpcConnection taskConnection;
    private final Map<String, DialogWrapper> interactionDialogs = new HashMap<>();
    // Confirmation cards still waiting for an answer, keyed by confirmId.
    // 还在等用户答复的确认卡片，键是 confirmId。
    private final Map<String, ToolCallCard> pendingConfirms = new HashMap<>();
    // Questions the Core is currently blocked on, keyed by askId.
    // Core 正在等待回答的提问，按 askId 索引。
    private final Map<String, AskCard> pendingAsks = new HashMap<>();
    // In-flight tool calls: the timeline needs the tool name and a start time, and "still running"
    // must stay true while any of several parallel calls is unfinished.
    // 正在执行的工具：时间线要名字与起始时间；并行调用时只要还有一个没完，就仍算“在跑”。
    private final Map<String, ToolTrace> toolTraces = new HashMap<>();
    private int activeSteps;
    // Keys for tool calls that arrived without an invocation id; beginTool needs a unique key.
    // 没有 invocationId 的调用需要一个唯一键，步骤组才能定位到条目。
    private int stepSeq;
    // Latest ledger summary of this session; review requests need its set revision.
    // 本会话最新的账本摘要：提交审阅动作时需要它的集合版本号。
    private ChangeSummary.Summary review;
    private boolean reviewActionPending;
    // The finish event of the current turn and whether its delivery card is already mounted.
    // 本轮结束事件，以及它的交付卡是否已经挂到对话区；账本晚到时只更新这一张卡。
    private JsonObject lastFinish;
    private boolean deliveryShown;
    private boolean composerSized;
    private String autoTitle;
    // The draft handed to ``chat/start``; it is put back into the composer only if that request
    // never got going, so a failed send does not eat what the user wrote.
    // 交给 ``chat/start`` 的草稿；只有这次请求根本没跑起来时才放回输入框，
    // 发送失败不能吞掉用户写的内容。
    private String pendingDraftText;
    private List<Path> pendingDraftAttachments = List.of();
    private String modelLabel = "";
    private long turnStartMs;
    // Wall-clock of the last finished turn, frozen for the chip once the ticker stops.
    // 上一轮已结束任务的耗时；计时器停下后由它把时间定住。
    private long turnElapsedMs;
    private long turnIn;
    private long turnOut;
    // Counts the turn clock up once a second while it runs, so the chip never freezes between events.
    // 运行期间每秒刷新一次本轮耗时，事件之间 chip 不会停住不动。
    private final Timer metaTicker = new Timer(1000, event -> refreshMeta());

    public ChatSessionPanel(Project project, String sessionId, String defaultTitle, Owner owner) {
        super(new BorderLayout());
        this.project = project;
        this.sessionId = sessionId;
        this.defaultTitle = defaultTitle;
        this.owner = owner;
        this.coreService = AgentCoreService.getInstance(project);
        this.conversationSplit = new OnePixelSplitter(true, 0.70f);
        this.composer = new ChatComposer(project, new ComposerListener(), this::applyComposerHeight);
        setOpaque(false);
        initUI();
    }

    private void initUI() {
        // One short line under the empty-state cards; the long explanation that used to greet
        // every new tab is gone, the suggestion cards carry it now.
        // 空态卡片下方只留一行提示；过去那段长说明由建议卡取代。
        transcript.addHint(AgentBundle.message("ui.session.hint"));
        // Clicking a suggestion card drops its prompt into the composer instead of sending it.
        // 点建议卡只是把提示词填进输入框，不直接发送。
        transcript.setSuggestionSink(composer::setText);

        // Transcript above, composer below; the divider is draggable so the input can grow.
        // 上方对话、下方输入区；中间分隔条可拖动，用来放大输入区。
        transcript.setMinimumSize(new Dimension(160, 120));
        composer.setMinimumSize(new Dimension(160, 100));
        // The checklist sits above the transcript, inside the top half, so the divider
        // still only resizes transcript vs composer.
        // 清单放在对话区上方（仍在上半区），分隔条依旧只调整对话区与输入区。
        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.setMinimumSize(new Dimension(160, 120));
        top.add(todoStrip, BorderLayout.NORTH);
        top.add(transcript, BorderLayout.CENTER);
        // The pending-changes strip sits between the transcript and the status line, so it is
        // visible while the agent is still writing.
        // 待处理变更条夹在对话区与状态行之间，Agent 还在写时就能看到。
        changesPanel.setListener(new ChangesListener());
        top.add(changesPanel, BorderLayout.SOUTH);

        // The status line moved out of the tool-window header and sits right above the input.
        // 状态行从工具窗口顶部下移到输入区上方。
        JPanel bottom = new JPanel(new BorderLayout(0, UiMetrics.xs()));
        bottom.setOpaque(false);
        bottom.setMinimumSize(new Dimension(160, 110));
        bottom.add(statusRow, BorderLayout.NORTH);
        bottom.add(composer, BorderLayout.CENTER);

        conversationSplit.setFirstComponent(top);
        conversationSplit.setSecondComponent(bottom);
        conversationSplit.setHonorComponentsMinimumSize(true);
        add(conversationSplit, BorderLayout.CENTER);

        setStatus(AgentBundle.message("status.ready"));
        refreshModelCombo();
        refreshTeamButton();
        ReportSettingsState state = ReportSettingsState.getInstance();
        composer.setEditReviewMode(state.isAfterApply());
        // Users who had the old "auto run" flag migrated to after_apply get one explanation of
        // what changed and how to switch back; the flag makes it once per profile.
        // 旧的「自动执行」迁移为 after_apply 后只说一次：发生了什么、怎么切回。
        if (state.autoAcceptEdits && !state.editReviewNoticeShown) {
            state.editReviewNoticeShown = true;
            setStatus(AgentBundle.message("session.editMode.migrated"));
        }
    }

    // Status text and the meta chip are owned by this panel now.
    // 状态文本与右侧 chip 改由本面板维护。
    public void setStatus(String text) {
        statusRow.setText(text);
    }

    // Right-hand chip: model name, this turn's tokens and its wall-clock time.
    // 右侧 chip：模型名 + 本轮用量 + 耗时。
    private void refreshMeta() {
        StringBuilder meta = new StringBuilder(modelLabel);
        if (turnIn > 0 || turnOut > 0) {
            if (meta.length() > 0) {
                meta.append(" · ");
            }
            meta.append(formatTokens(turnIn)).append('/').append(formatTokens(turnOut));
        }
        long elapsed = turnStartMs > 0 ? System.currentTimeMillis() - turnStartMs : turnElapsedMs;
        if (elapsed > 0) {
            if (meta.length() > 0) {
                meta.append(" · ");
            }
            meta.append(String.format(java.util.Locale.ROOT, "%.1fs", elapsed / 1000.0));
        }
        statusRow.setMeta(meta.toString());
    }

    // ------------------------------------------------------------------ identity

    // Unique per tab, so the Core keeps one message history per session.
    // 每个标签唯一，Core 按它隔离各自的对话历史。
    public String sessionId() {
        return sessionId;
    }

    public String displayTitle() {
        return autoTitle != null ? autoTitle : defaultTitle;
    }

    public boolean isBusy() {
        return sendState != ExecutionState.IDLE;
    }

    // Ledger actions stay disabled while a turn runs, a stop is unconfirmed or a review decision
    // is in flight; the strip states the reason instead of leaving a dead button.
    // 本轮执行中、停止未确认、审阅决定未返回时禁用账本动作；原因写在变更条里，而不是留一个死按钮。
    private void syncLedgerLock() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::syncLedgerLock);
            return;
        }
        changesPanel.setLock(LedgerGuard.lockReason(sendState, reviewActionPending, !toolTraces.isEmpty()));
    }

    public String taskId() {
        return currentTaskId;
    }

    // Put the caret in this session's input (called when its tab becomes visible).
    // 标签切过来时把焦点放到本会话的输入框。
    public void focusInput() {
        SwingUtilities.invokeLater(composer::focusInput);
    }

    // Take the first words of the first message as the tab title.
    // 用第一条消息的开头作为标签标题。
    private void updateTitleFrom(String text) {
        if (autoTitle != null || text == null) {
            return;
        }
        String flat = shorten(text);
        if (flat.isEmpty()) {
            return;
        }
        autoTitle = flat;
        owner.onTitleChanged(this);
    }

    private static String shorten(String text) {
        String flat = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (flat.isEmpty()) {
            return "";
        }
        return flat.length() <= 14 ? flat : flat.substring(0, 14) + "…";
    }

    // ------------------------------------------------------------------ history

    // One replayed line: the Core's history store only returns user / assistant text.
    // 历史回放的一行：Core 的历史接口只返回用户与助手的正文，不含工具流水。
    public static final class HistoryMessage {
        public final boolean user;
        public final String text;

        public HistoryMessage(boolean user, String text) {
            this.user = user;
            this.text = text;
        }
    }

    // Fill this session with a stored conversation; sending again continues it,
    // because the Core keys the history by this panel's sessionId.
    // 用 Core 里的历史记录填充本会话；之后再发送会接着这段历史继续。
    public void applyHistory(String title, List<HistoryMessage> messages,
                             List<TodoStrip.Item> todos) {
        String flat = shorten(title);
        if (!flat.isEmpty()) {
            autoTitle = flat;
            owner.onTitleChanged(this);
        }
        // The checklist is part of the session, so replay it with the transcript.
        // 清单属于会话的一部分，和聊天一起回放。
        todoStrip.setItems(todos);
        if (messages == null || messages.isEmpty()) {
            return;
        }
        transcript.clear();
        // The replayed history has no delivery card of its own; a new turn builds a new one.
        // 回放的历史没有自己的交付卡；新的一轮再建一张。
        lastFinish = null;
        deliveryShown = false;
        for (HistoryMessage message : messages) {
            if (message.user) {
                transcript.addUserMessage(message.text);
            } else {
                transcript.appendAssistantToken(message.text);
                transcript.finishAssistant();
            }
        }
        transcript.addHint(AgentBundle.message("ui.history.replay"));
        // A reopened session must show the files it still owes; the container has already synced.
        // 重新打开的历史会话要显示它还没结清的文件；容器此时已完成同步。
        refreshChanges();
    }

    // ------------------------------------------------------------------ models

    // Fill the composer combo with the configured profiles, keeping the active one selected.
    // 用已配置的模型填充输入区的下拉框，并选中当前生效的那个。
    public void refreshModelCombo() {
        ReportSettingsState state = ReportSettingsState.getInstance();
        List<String> names = new ArrayList<>();
        for (ModelProfile profile : ModelProfiles.resolve(state)) {
            names.add(profile.name);
        }
        String active = ModelProfiles.activeName(state);
        composer.setModels(names, active);
        composer.setEditReviewMode(state.isAfterApply());
        modelLabel = active == null ? "" : active;
        refreshMeta();
    }

    private void switchModel(String name) {
        ReportSettingsState state = ReportSettingsState.getInstance();
        state.activeProfile = name;
        ModelProfile profile = ModelProfiles.active(state);
        modelLabel = profile.name;
        refreshMeta();
        setStatus(AgentBundle.message("session.modelSwitched", profile.name, profile.model));
        coreService.pushSettings();
    }

    // Edit mode is a user knob like the model choice: persist it, say what changed, and let the
    // Core mirror it back on every tool/invoke.
    // 编辑模式与模型选择一样属于用户配置：持久化、提示后果，并由 Core 在每次调用里回传。
    private void setEditReviewMode(boolean afterApply) {
        ReportSettingsState state = ReportSettingsState.getInstance();
        state.editReviewMode = afterApply ? ReportSettingsState.AFTER_APPLY : ReportSettingsState.BEFORE_APPLY;
        setStatus(AgentBundle.message(afterApply ? "session.editMode.after" : "session.editMode.before"));
    }

    // ------------------------------------------------------------------ team

    // The roster lives in the Core. Until it answers (or while no Core is up) the button shows
    // the persisted choice and stays clickable: the click itself starts the Core.
    // 名册在 Core 里；Core 未启动或未答复前显示上次保存的选择，按钮保持可点——
    // 点击本身就是「启动 Core + 拉名册」的入口。
    void refreshTeamButton() {
        JsonRpcConnection conn = coreService.connectionOrNull();
        if (conn == null) {
            composer.setTeams(List.of(), ReportSettingsState.getInstance().activeTeam);
            return;
        }
        conn.request("team/list", new HashMap<>()).thenAccept(this::applyTeams).exceptionally(ex -> {
            LOG.warn("team/list failed", ex);
            return null;
        });
    }

    // Start the Core if needed, then read the roster; "thenShowMenu" opens the dropdown once
    // the button knows its items.
    // 需要时先启动 Core 再读名册；thenShowMenu 表示拿到名册后直接弹出下拉。
    private void requestTeams(boolean thenShowMenu) {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                ensureStarted();
                JsonRpcConnection conn = coreService.connectionOrNull();
                if (conn == null) {
                    return;
                }
                JsonObject response = conn.request("team/list", new HashMap<>()).get(8, TimeUnit.SECONDS);
                boolean loaded = applyTeams(response);
                if (thenShowMenu) {
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (loaded) {
                            composer.showTeamMenu();
                        } else {
                            // An empty roster used to open nothing at all, which reads as
                            // "the click did nothing" - say it out loud instead.
                            // 名册为空时过去是「静默不弹」，看起来就是点击没反应，这里明说一句。
                            transcript.addNotice(AgentBundle.message("ui.team.unavailable"));
                        }
                    });
                }
            } catch (Exception ex) {
                LOG.warn("team/list failed", ex);
                ApplicationManager.getApplication().invokeLater(() ->
                        transcript.addNotice(AgentBundle.message("ui.team.unavailable")));
            }
        });
    }

    private boolean applyTeams(@Nullable JsonObject response) {
        if (response == null || !response.has("ok") || !response.get("ok").getAsBoolean()
                || !response.has("result") || !response.get("result").isJsonObject()) {
            return false;
        }
        JsonObject result = response.getAsJsonObject("result");
        List<ChatComposer.TeamOption> options = new ArrayList<>();
        String active = "";
        if (result.has("teams") && result.get("teams").isJsonArray()) {
            for (JsonElement element : result.getAsJsonArray("teams")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject team = element.getAsJsonObject();
                String name = textOf(team, "name");
                if (name.isEmpty()) {
                    continue;
                }
                int members = team.has("members") && team.get("members").isJsonArray()
                        ? team.getAsJsonArray("members").size() : 0;
                options.add(new ChatComposer.TeamOption(name, textOf(team, "description"), members));
                if (team.has("active") && team.get("active").getAsBoolean()) {
                    active = name;
                }
            }
        }
        String activeTeam = active;
        ApplicationManager.getApplication().invokeLater(() -> {
            composer.setTeams(options, activeTeam);
            composer.setArtifactsAvailable(!activeTeam.isEmpty());
        });
        return !options.isEmpty();
    }

    // The switch itself is a user knob, so it is persisted and pushed like the model choice.
    // 团队开关属于用户配置：与模型选择一样持久化并下发。
    private void switchTeam(String name) {
        ReportSettingsState state = ReportSettingsState.getInstance();
        state.activeTeam = name == null ? "" : name;
        coreService.pushSettings();
        boolean off = state.activeTeam.isEmpty();
        setStatus(off ? AgentBundle.message("ui.team.status.off")
                : AgentBundle.message("ui.team.status.on", state.activeTeam));
        transcript.addNotice(off ? AgentBundle.message("ui.team.off")
                : AgentBundle.message("ui.team.on", state.activeTeam));
    }

    // Blackboard drawer: list every artifact of this session by kind, show the chosen one.
    // 黑板抽屉：按类别列出本会话的全部交付物，选中后展示全文。
    private void showArtifacts() {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                ensureStarted();
                JsonRpcConnection conn = coreService.connectionOrNull();
                if (conn == null) {
                    return;
                }
                Map<String, Object> params = new HashMap<>();
                params.put("sessionId", sessionId);
                JsonObject response = conn.request("team/artifacts", params).get(8, TimeUnit.SECONDS);
                List<JsonObject> items = new ArrayList<>();
                if (response != null && response.has("ok") && response.get("ok").getAsBoolean()
                        && response.has("result") && response.get("result").isJsonObject()) {
                    JsonObject result = response.getAsJsonObject("result");
                    if (result.has("artifacts") && result.get("artifacts").isJsonArray()) {
                        for (JsonElement element : result.getAsJsonArray("artifacts")) {
                            if (element.isJsonObject()) {
                                items.add(element.getAsJsonObject());
                            }
                        }
                    }
                }
                ApplicationManager.getApplication().invokeLater(() -> openArtifactsPopup(items));
            } catch (Exception ex) {
                LOG.warn("team/artifacts failed", ex);
                ApplicationManager.getApplication().invokeLater(() ->
                        transcript.addNotice(AgentBundle.message("ui.team.artifacts.empty")));
            }
        });
    }

    private void openArtifactsPopup(List<JsonObject> items) {
        if (items.isEmpty()) {
            transcript.addNotice(AgentBundle.message("ui.team.artifacts.empty"));
            return;
        }
        List<String> labels = new ArrayList<>();
        for (JsonObject item : items) {
            String author = textOf(item, "authorRole");
            labels.add(AgentBundle.message("ui.team.artifacts.item", textOf(item, "kind"),
                    textOf(item, "title"), author.isEmpty() ? "-" : author));
        }
        JBPopupFactory.getInstance()
                .createPopupChooserBuilder(labels)
                .setTitle(AgentBundle.message("ui.team.artifacts"))
                .setItemChosenCallback(chosen -> {
                    int index = labels.indexOf(chosen);
                    if (index < 0) {
                        return;
                    }
                    JsonObject item = items.get(index);
                    showArtifactDialog(textOf(item, "kind"), textOf(item, "title"), textOf(item, "body"));
                })
                .createPopup()
                .showInFocusCenter();
    }

    // Read-only viewer: plans/diffs/patch notes are multi-line, which a notice row cannot show.
    // 只读查看窗：计划与 diff 是多行文本，提示条渲染不了。
    private void showArtifactDialog(String kind, String title, String body) {
        ApplicationManager.getApplication().invokeLater(() -> {
            DialogWrapper dialog = new DialogWrapper(project, false) {
                private final JBTextArea area = new JBTextArea(body.isEmpty()
                        ? AgentBundle.message("ui.emptyBody") : body);

                {
                    init();
                    setTitle(AgentBundle.message("ui.team.artifacts.window", kind,
                            title.isEmpty() ? "-" : title));
                }

                @Override
                protected @Nullable JComponent createCenterPanel() {
                    area.setEditable(false);
                    area.setLineWrap(true);
                    area.setFont(UiTheme.mono());
                    JBScrollPane scroll = new JBScrollPane(area);
                    scroll.setPreferredSize(new Dimension(760, 460));
                    return scroll;
                }
            };
            dialog.show();
        });
    }

    // ------------------------------------------------------------------ messaging

    // Pre-fill the input and send immediately (e.g. the daily-report action).
    // 预填输入框并直接发送（例如日报 action）。
    public void sendPresetMessage(String text) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed || isBusy()) {
                transcript.addNotice(AgentBundle.message("session.busyNotice"));
                return;
            }
            composer.setText(text);
            composer.triggerSend();
        });
    }

    // Send the typed text together with the attached files to the Core.
    // 把输入文本与附件一并发送给 Core；附件正文拼进 message，路径写入 contextSnapshot。
    private void sendMessage(String text, List<Path> attachments) {
        if (disposed || isBusy()) {
            transcript.addNotice(AgentBundle.message("session.busyNotice"));
            return;
        }
        if (text == null) {
            text = "";
        }
        text = text.trim();
        if (text.isEmpty() && attachments.isEmpty()) {
            return;
        }
        synchronized (taskLock) { sendState = ExecutionState.STARTING; }
        syncLedgerLock();
        // A new turn owns a new delivery card; the previous one stays as history.
        // 新的一轮拥有新的交付卡；上一张留在历史里。
        lastFinish = null;
        deliveryShown = false;
        String projectRoot = project.getBasePath();
        List<String> names = new ArrayList<>();
        for (Path path : attachments) {
            names.add(ChatAttachment.displayName(path, projectRoot));
        }
        transcript.addUserMessage(text.isEmpty() ? AgentBundle.message("ui.attachmentOnly") : text, names);
        // Keep the draft until the Core confirms the task started; the error paths restore it.
        // 在 Core 确认任务开始前保留草稿，失败分支才能把它放回去。
        pendingDraftText = text;
        pendingDraftAttachments = List.copyOf(attachments);
        composer.reset();
        updateTitleFrom(text);
        // Start the clock and reset the counters for the meta chip of this turn.
        // 开始本轮计时并清零用量，供右侧 chip 展示。
        turnStartMs = System.currentTimeMillis();
        turnElapsedMs = 0;
        turnIn = 0;
        turnOut = 0;
        toolTraces.clear();
        unsettledCalls = 0;
        activeSteps = 0;
        refreshMeta();
        setBusy(true);
        setStatus(AgentBundle.message("status.thinking"));

        String userText = text;
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                ensureStarted();
                JsonRpcConnection conn = coreService.connectionOrNull();
                if (conn == null) {
                    throw new IOException(AgentBundle.message("ui.coreNotReady"));
                }
                // Re-push settings so model/MCP edits apply without restarting the Core.
                // 重新下发设置，使模型/MCP 修改无需重启 Core 即可生效。
                coreService.pushSettings(conn);
                Map<String, Object> params = new HashMap<>();
                params.put("sessionId", sessionId);
                params.put("message", ChatAttachment.buildPrompt(userText, attachments, projectRoot));
                params.put("contextSnapshot", buildContextSnapshot(attachments));
                var summary = coreService.syncReview(conn, sessionId).get(120, TimeUnit.SECONDS);
                params.put("reviewRevision", summary.revision());
                synchronized (taskLock) {
                    if (disposed || sendState == ExecutionState.STOPPING) {
                        finishTask();
                        return;
                    }
                    taskConnection = conn;
                }
                conn.request("chat/start", params).thenAccept(response -> {
                    boolean ok = response.has("ok") && response.get("ok").getAsBoolean();
                    if (ok) {
                        String taskId = response.getAsJsonObject("result").get("taskId").getAsString();
                        // The task exists, so the draft is no longer owed back to the user.
                        // 任务已经开起来了，草稿不再需要还原。
                        pendingDraftText = null;
                        pendingDraftAttachments = List.of();
                        boolean cancel;
                        synchronized (taskLock) {
                            currentTaskId = taskId;
                            cancel = disposed || sendState == ExecutionState.STOPPING || !conn.isAlive();
                            if (!cancel) { sendState = ExecutionState.RUNNING; }
                            // Index the task before any token can arrive so the container can route it.
                            // 先登记 taskId，容器后续才能把属于本会话的事件路由过来。
                            if (!disposed) { owner.onTaskBound(this, taskId); }
                        }
                        if (cancel) { cancelTask(conn, taskId, "start-completed-after-stop"); }
                        syncLedgerLock();
                    } else {
                        onChatErrorJson(response);
                    }
                }).exceptionally(ex -> {
                    transcript.addErrorMessage(AgentBundle.message("ui.error.prefix") + " " + ex.getMessage());
                    finishTask();
                    restoreDraft();
                    applyTurnEnd(true);
                    return null;
                });
            } catch (Exception e) {
                LOG.warn("send failed", e);
                transcript.addErrorMessage(AgentBundle.message("ui.error.prefix") + " " + e.getMessage());
                finishTask();
                restoreDraft();
                applyTurnEnd(true);
            }
        });
    }

    private void ensureStarted() throws IOException {
        coreService.connection();
    }

    // Cancel only this session's task; other sessions keep running.
    // 只取消本会话的任务，不影响其它会话。
    public void onStop() {
        onStop("stop-button");
    }

    // ``source`` names the trigger: the same cancel arrives from the stop button, a
    // closed tab and the panel disposal, and a long task killed by mistake needs that
    // distinction in the log.
    // 记录触发来源：停止按钮、关闭标签、面板释放都走同一条取消路径。
    public void onStop(String source) {
        String taskId;
        JsonRpcConnection conn;
        synchronized (taskLock) {
            if (sendState == ExecutionState.IDLE) { return; }
            sendState = ExecutionState.STOPPING;
            taskId = currentTaskId;
            conn = taskConnection;
        }
        syncLedgerLock();
        withdrawInteractions();
        if (conn != null && taskId != null) { cancelTask(conn, taskId, source); }
    }

    private void cancelTask(JsonRpcConnection conn, String taskId, String source) {
        LOG.info("chat/cancel from " + source + " task=" + taskId);
        coreService.cancelTools(conn, taskId);
        if (conn.isAlive()) { conn.notify("chat/cancel", Map.of("taskId", taskId)); }
    }

    private Map<String, Object> buildContextSnapshot(List<Path> attachments) {
        Map<String, Object> snapshot = new HashMap<>();
        String basePath = project.getBasePath();
        if (basePath != null) {
            snapshot.put("project_root", basePath);
        }
        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        if (editor != null) {
            VirtualFile file = FileDocumentManager.getInstance().getFile(editor.getDocument());
            if (file != null) {
                snapshot.put("current_file", file.getPath());
            }
        }
        if (!attachments.isEmpty()) {
            List<String> paths = new ArrayList<>();
            for (Path path : attachments) {
                paths.add(path.toString());
            }
            snapshot.put("open_files", paths);
        }
        return snapshot;
    }

    // ------------------------------------------------------------------ core events

    // Deliver one Core notification that the container routed to this session.
    // 处理容器按 taskId 路由给本会话的一条 Core 通知。
    void onCoreMessage(String method, JsonObject params) {
        if (disposed) { return; }
        String taskId = textOf(params, "taskId");
        if (!taskId.isEmpty() && !taskId.equals(currentTaskId)) { return; }
        // Core notifications arrive on the RPC reader thread. Everything except stream tokens is
        // cheap, so hop to the EDT once and keep Swing state single-threaded; tokens are batched
        // inside the transcript instead of posting one task per token.
        // Core 通知来自 RPC 读线程：除流式 token 外都切到 EDT 执行，避免跨线程改 Swing；
        // token 在对话区内部合批，而不是每条投递一个任务。
        if (!SwingUtilities.isEventDispatchThread()) {
            if ("chat/token".equals(method)) {
                String delta = params.has("delta") ? params.get("delta").getAsString() : "";
                transcript.appendAssistantToken(delta);
            } else if ("chat/reasoning".equals(method)) {
                String delta = params.has("delta") ? params.get("delta").getAsString() : "";
                transcript.appendReasoningToken(delta);
            } else {
                SwingUtilities.invokeLater(() -> onCoreMessage(method, params));
            }
            return;
        }
        switch (method) {
            case "changes/error": {
                transcript.addNotice(textOf(params, "message"));
                break;
            }
            case "chat/token": {
                String delta = params.has("delta") ? params.get("delta").getAsString() : "";
                transcript.appendAssistantToken(delta);
                break;
            }
            case "chat/reasoning": {
                String delta = params.has("delta") ? params.get("delta").getAsString() : "";
                transcript.appendReasoningToken(delta);
                break;
            }
            case "chat/toolStart": {
                String toolName = textOf(params, "toolName");
                JsonObject args = params.has("args") && params.get("args").isJsonObject()
                        ? params.getAsJsonObject("args") : null;
                emitToolStart(toolName, invocationKey(params), args);
                break;
            }
            case "chat/toolProgress": {
                // The stage arrives without the tool name, so the label comes from the start event.
                // 阶段事件不带工具名，文案取自开始事件。
                emitToolProgress(invocationKey(params), textOf(params, "stage"));
                break;
            }
            case "chat/toolEnd": {
                boolean ok = params.has("ok") && params.get("ok").getAsBoolean();
                String summary = params.has("summary") ? params.get("summary").getAsString() : "";
                emitToolEnd(invocationKey(params), ok, textOf(params, "state"),
                        textOf(params, "errorCode"), summary);
                break;
            }
            case "chat/subagent": {
                String kind = params.has("kind") ? params.get("kind").getAsString() : "";
                String subagentId = params.has("subagentId") ? params.get("subagentId").getAsString() : "?";
                // A team member carries an alias and its capability, so the timeline reads
                // "code-reviewer · qwen3 [review]" instead of the bare role id.
                // 团队成员会带别名与能力，时间线因此能显示「code-reviewer · qwen3 [review]」。
                String actor = params.has("actor") ? params.get("actor").getAsString() : "";
                String capability = params.has("capability") ? params.get("capability").getAsString() : "";
                // A role may run on its own model, so show it next to the task id.
                // 角色可能跑在独立模型上，提示里带上模型名便于核实。
                String model = params.has("model") ? params.get("model").getAsString() : "";
                String who = actor.isEmpty() ? subagentId : actor;
                String label = model.isEmpty() ? who : who + " · " + model;
                if (!capability.isEmpty()) {
                    label = label + " [" + capability + "]";
                }
                if ("start".equals(kind)) {
                    String goal = params.has("goal") ? params.get("goal").getAsString() : "";
                    activeSteps++;
                    String line = AgentBundle.message("ui.agent.start", label)
                            + (goal.isBlank() ? "" : " · " + shorten(goal, 72));
                    transcript.addToolLine(line, true, false);
                } else if ("end".equals(kind)) {
                    boolean ok = params.has("ok") && params.get("ok").getAsBoolean();
                    long durationMs = params.has("durationMs") ? params.get("durationMs").getAsLong() : 0L;
                    String summary = params.has("summary") ? params.get("summary").getAsString() : "";
                    activeSteps = Math.max(0, activeSteps - 1);
                    StringBuilder line = new StringBuilder(AgentBundle.message(
                            ok ? "ui.agent.done" : "ui.agent.failed", label));
                    if (durationMs > 0) {
                        line.append(" · ").append(seconds(durationMs));
                    }
                    if (!summary.isBlank()) {
                        line.append(" · ").append(shorten(summary, 120));
                    }
                    transcript.addToolLine(line.toString(), activeSteps > 0, !ok);
                }
                transcript.setStepsRunning(activeSteps > 0);
                break;
            }
            case "chat/artifact": {
                // Blackboard post: one line in the timeline, full text behind the drawer.
                // 黑板投稿：时间线一行，全文在「交付物」里看。
                String author = textOf(params, "authorRole");
                transcript.addNotice(AgentBundle.message("ui.team.artifact.posted",
                        textOf(params, "kind"),
                        textOf(params, "title").isEmpty() ? "-" : textOf(params, "title"),
                        author.isEmpty() ? "-" : author));
                composer.setArtifactsAvailable(true);
                break;
            }
            case "chat/notice": {
                String text = params.has("text") ? params.get("text").getAsString() : "";
                if (!text.isEmpty()) {
                    transcript.addNotice(text);
                }
                break;
            }
            case "chat/todos":
                todoStrip.setItems(parseTodos(params));
                break;
            case "agent/confirm":
                if (sendState != ExecutionState.STOPPING) { handleConfirm(params); }
                break;
            case "agent/confirmWithdraw": {
                String id = textOf(params, "confirmId");
                ToolCallCard card = pendingConfirms.remove(id);
                if (card != null) { card.withdraw(); }
                closeInteraction(id);
                break;
            }
            case "ask/user":
                if (sendState != ExecutionState.STOPPING) { handleAsk(params); }
                break;
            case "ask/withdraw": {
                String askId = params.has("askId") ? params.get("askId").getAsString() : "";
                AskCard card = pendingAsks.remove(askId);
                if (card != null) {
                    card.withdraw();
                }
                closeInteraction(askId);
                break;
            }
            case "chat/finish":
                transcript.finishAssistant();
                appendUsage(params);
                finishTask();
                renderDelivery(params);
                break;
            case "chat/error": {
                JsonObject error = params.has("error") && params.get("error").isJsonObject()
                        ? params.getAsJsonObject("error")
                        : new JsonObject();
                String code = error.has("code") ? error.get("code").getAsString() : "UNKNOWN";
                String text = error.has("message") ? error.get("message").getAsString() : "";
                transcript.addErrorMessage(AgentBundle.message("ui.error.code", code) + " " + text);
                offerTrust(code);
                finishTask();
                applyTurnEnd(true);
                break;
            }
            default:
                break;
        }
    }

    // Extract a todo list from a chat/todos payload or a session/get result;
    // both carry the same {"todos": [{"content", "status"}]} shape.
    // 从 chat/todos 负载或 session/get 结果里取清单，两者字段一致。
    public static List<TodoStrip.Item> parseTodos(JsonObject container) {
        List<TodoStrip.Item> items = new ArrayList<>();
        if (container == null || !container.has("todos") || !container.get("todos").isJsonArray()) {
            return items;
        }
        for (JsonElement element : container.getAsJsonArray("todos")) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject todo = element.getAsJsonObject();
            String content = todo.has("content") && !todo.get("content").isJsonNull()
                    ? todo.get("content").getAsString() : "";
            if (content.isBlank()) {
                continue;
            }
            String status = todo.has("status") && !todo.get("status").isJsonNull()
                    ? todo.get("status").getAsString() : "pending";
            items.add(new TodoStrip.Item(content, status));
        }
        return items;
    }

    // Ask the user to approve a Core-initiated sensitive action (e.g. an MCP tool call).
    // The card lives in the transcript, so the context that led to the call stays visible and
    // Enter/Esc answer it; the modal dialog is only the fallback for when this session is not on
    // screen (another tab is active, or the tool window is collapsed).
    // 向用户确认 Core 发起的敏感操作（例如 MCP 工具调用）。
    // 卡片留在对话区里，调用前的上下文不被遮挡，Enter/Esc 即可答复；
    // 只有本会话不在屏幕上（切到了别的标签、工具窗口收起）时才退回模态对话框。
    private void handleConfirm(JsonObject params) {
        String confirmId = params.has("confirmId") ? params.get("confirmId").getAsString() : "";
        if (confirmId.isEmpty()) {
            return;
        }
        String kind = params.has("kind") ? params.get("kind").getAsString() : "";
        if ("preapprove".equals(kind)) {
            handlePreapprove(confirmId, params);
            return;
        }
        String server = params.has("server") ? params.get("server").getAsString() : "MCP";
        String tool = params.has("tool") ? params.get("tool").getAsString() : "";
        String args = params.has("args") && params.get("args").isJsonObject()
                ? params.getAsJsonObject("args").toString() : "{}";
        // The card clips the JSON for reading and expands on click; truncating here would
        // delete the full payload before the user could ever inspect it.
        // 卡片默认少显示几行、点击展开；在这里截断会让完整参数永远看不到。
        ToolCallCard card = new ToolCallCard(server, tool, args);
        presentConfirm(confirmId, card, AgentBundle.message("ui.confirm.title"));
    }

    // One card per phase: the plan, the files it touches and the first diff. Allowing it turns
    // this phase's writes into "auto"; deletes and dangerous commands still stop for an answer.
    // 每个阶段一张卡：计划 + 涉及文件 + 首个 diff。允许后本阶段的写入转为自动，删除与危险命令仍会拦。
    private void handlePreapprove(String confirmId, JsonObject params) {
        String team = composer.activeTeam().isEmpty()
                ? AgentBundle.message("ui.team.none") : composer.activeTeam();
        String plan = params.has("plan") ? params.get("plan").getAsString() : "";
        String diff = params.has("firstDiff") ? params.get("firstDiff").getAsString() : "";
        List<String> files = new ArrayList<>();
        if (params.has("files") && params.get("files").isJsonArray()) {
            for (JsonElement element : params.getAsJsonArray("files")) {
                if (!element.isJsonNull()) {
                    String path = element.getAsString().trim();
                    if (!path.isEmpty()) {
                        files.add(path);
                    }
                }
            }
        }
        StringBuilder detail = new StringBuilder();
        if (!plan.isEmpty()) {
            detail.append(AgentBundle.message("ui.preapprove.plan")).append('\n')
                    .append(plan).append("\n\n");
        }
        if (!files.isEmpty()) {
            detail.append(AgentBundle.message("ui.preapprove.files")).append('\n');
            for (String path : files) {
                detail.append("- ").append(path).append('\n');
            }
            detail.append('\n');
        }
        if (!diff.isEmpty()) {
            detail.append(AgentBundle.message("ui.preapprove.diff")).append('\n').append(diff);
        }
        String body = detail.length() == 0 ? AgentBundle.message("ui.preapprove.empty") : detail.toString();
        presentConfirm(confirmId, ToolCallCard.preapprove(team, body),
                AgentBundle.message("ui.preapprove.title"));
    }

    // Fallback path: a dialog is the only option when no transcript is on screen.
    // 保底路径：对话区不在屏幕上时只能用弹框。
    private void presentConfirm(String id, ToolCallCard card, String title) {
        if (disposed || sendState == ExecutionState.STOPPING || pendingConfirms.containsKey(id)) { return; }
        pendingConfirms.put(id, card);
        card.setDecisionHandler(approved -> {
            if (pendingConfirms.remove(id) != card) { return; }
            closeInteraction(id);
            sendConfirmResult(id, approved);
            setStatus(AgentBundle.message("status.thinking"));
        });
        setStatus(AgentBundle.message("ui.confirm.status"));
        showInteraction(id, card, title, () -> card.decide(false));
    }

    private void showInteraction(String id, ChatRowView card, String title, Runnable dismiss) {
        if (transcript.isShowing() && transcript.addCard(card)) { return; }
        DialogWrapper dialog = new DialogWrapper(project, false) {
            { init(); setTitle(title); setModal(false); }
            @Override protected JComponent createCenterPanel() {
                JPanel content = new JPanel(new BlockListLayout(0)) {
                    @Override public Dimension getPreferredSize() {
                        int width = getParent() == null ? 620 : Math.max(160, getParent().getWidth());
                        return new Dimension(width, card.heightFor(width));
                    }
                };
                content.add(card);
                JBScrollPane scroll = new JBScrollPane(content);
                scroll.setPreferredSize(new Dimension(640, 420));
                return scroll;
            }
            @Override protected Action[] createActions() { return new Action[]{getCancelAction()}; }
            @Override public void doCancelAction() { dismiss.run(); super.doCancelAction(); }
        };
        interactionDialogs.put(id, dialog);
        dialog.show();
    }

    private void closeInteraction(String id) {
        DialogWrapper dialog = interactionDialogs.remove(id);
        if (dialog != null) { dialog.close(DialogWrapper.CANCEL_EXIT_CODE); }
    }

    private void withdrawInteractions() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::withdrawInteractions);
            return;
        }
        for (ToolCallCard card : pendingConfirms.values()) { card.withdraw(); }
        for (AskCard card : pendingAsks.values()) { card.withdraw(); }
        pendingConfirms.clear();
        pendingAsks.clear();
        for (String id : new ArrayList<>(interactionDialogs.keySet())) { closeInteraction(id); }
    }

    private void sendConfirmResult(String confirmId, boolean approved) {
        Map<String, Object> result = new HashMap<>();
        result.put("confirmId", confirmId);
        result.put("approved", approved);
        JsonRpcConnection conn = coreService.connectionOrNull();
        if (conn != null) {
            conn.request("agent/confirmResult", result).exceptionally(ex -> {
                LOG.warn("failed to send confirm result", ex);
                return null;
            });
        }
    }

    // The agent asked a question (``ask_user``) and is blocked until we answer.
    // Same routing as a confirmation: an in-place card first, a dialog only when this
    // session is not on screen. Skipping is explicit, so the model continues with
    // assumptions instead of waiting for an answer that never comes.
    // Agent 提问（``ask_user``）并停在这一轮等我们回答。
    // 与确认走同一套路由：优先对话区内的卡片，本会话不可见时才用对话框兵底；
    // 「跳过」是显式动作，模型会带着假设继续，不会干等。
    private void handleAsk(JsonObject params) {
        String askId = params.has("askId") ? params.get("askId").getAsString() : "";
        if (askId.isEmpty() || !params.has("questions") || !params.get("questions").isJsonArray()) {
            return;
        }
        if (pendingAsks.containsKey(askId)) { return; }
        AskCard card = buildAskCard(params);
        if (card.isEmpty()) {
            AskCard.Answer skipped = new AskCard.Answer();
            skipped.skipped = true;
            sendAskResult(askId, skipped);
            return;
        }
        pendingAsks.put(askId, card);
        card.setAnswerHandler(answer -> {
            if (pendingAsks.remove(askId) != card) { return; }
            closeInteraction(askId);
            sendAskResult(askId, answer);
            setStatus(AgentBundle.message("status.thinking"));
        });
        setStatus(AgentBundle.message("ui.ask.status"));
        showInteraction(askId, card, AgentBundle.message("ui.ask.dialog.title"), card::skip);
    }

    private static AskCard buildAskCard(JsonObject params) {
        AskCard card = new AskCard();
        for (JsonElement element : params.getAsJsonArray("questions")) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject question = element.getAsJsonObject();
            String text = textOf(question, "question");
            List<String> labels = new ArrayList<>();
            List<String> descriptions = new ArrayList<>();
            if (question.has("options") && question.get("options").isJsonArray()) {
                for (JsonElement optionElement : question.getAsJsonArray("options")) {
                    if (!optionElement.isJsonObject()) {
                        continue;
                    }
                    JsonObject option = optionElement.getAsJsonObject();
                    String label = textOf(option, "label");
                    if (label.isEmpty()) {
                        continue;
                    }
                    labels.add(label);
                    descriptions.add(textOf(option, "description"));
                }
            }
            boolean multi = question.has("multiSelect") && question.get("multiSelect").getAsBoolean();
            boolean allowCustom = !question.has("allowCustom")
                    || question.get("allowCustom").getAsBoolean();
            card.question(textOf(question, "header"), text, labels, descriptions, multi, allowCustom);
        }
        return card.finishQuestions();
    }

    private static String invocationKey(JsonObject params) {
        String id = textOf(params, "invocationId");
        return id.isEmpty() ? textOf(params, "toolCallId") : id;
    }

    private static String textOf(JsonObject object, String field) {
        if (!object.has(field) || object.get(field).isJsonNull()) {
            return "";
        }
        return object.get(field).getAsString().trim();
    }

    // ------------------------------------------------------------------ tool trace

    // Tool progress reads like a developer log on purpose: tool names, paths and durations stay
    // English, because wrapping Latin identifiers in Chinese sentences makes the timeline harder
    // to scan than either language alone.
    // 工具进度刻意按开发者日志的风格写：工具名、路径、耗时一律英文。
    // 用中文句式包住拉丁标识，比两种语言任一单独使用都更难扫读。
    private void emitToolStart(String toolName, String key, JsonObject args) {
        String label = toolLine(toolName, args);
        // The step group is keyed per invocation; calls without an id still need a unique key.
        // 步骤组按调用实例定位；没有 id 的调用也要一个唯一键。
        String stepKey = key.isEmpty() ? "call:" + (++stepSeq) : key;
        toolTraces.put(stepKey, new ToolTrace(toolName, label));
        activeSteps++;
        transcript.beginTool(stepKey, label);
        transcript.setStepsRunning(activeSteps > 0);
    }

    private void emitToolProgress(String key, String stage) {
        if (key.isEmpty() || stage.isEmpty()) {
            return;
        }
        ToolTrace trace = toolTraces.get(key);
        transcript.updateTool(key, trace == null ? "" : trace.label, stage);
    }

    private void emitToolEnd(String key, boolean ok, String state, String errorCode, String summary) {
        ToolTrace trace = key.isEmpty() ? null : toolTraces.remove(key);
        activeSteps = Math.max(0, activeSteps - 1);
        String name = trace == null || trace.name.isEmpty() ? "tool" : trace.name;
        StringBuilder line = new StringBuilder(trace == null || trace.label.isEmpty() ? name : trace.label);
        if (trace != null) {
            line.append(" · ").append(seconds(System.currentTimeMillis() - trace.startedAt));
        }
        if (!summary.isBlank()) {
            line.append(" · ").append(shorten(summary, 120));
        }
        if (!ok && !errorCode.isBlank()) {
            line.append(" · ").append(errorCode);
        }
        transcript.updateTool(key, line.toString(), state.isEmpty() ? (ok ? "succeeded" : "failed") : state);
        transcript.setStepsRunning(activeSteps > 0);
    }

    // `read_file · src/main/java/App.java`: the tool name plus its most telling argument.
    // 工具名 + 最能说明问题的一个参数。
    private static String toolLine(String toolName, JsonObject args) {
        String name = toolName == null || toolName.isEmpty() ? "tool" : toolName;
        String preview = primaryArg(args);
        return preview.isEmpty() ? name : name + " · " + preview;
    }

    private static final String[] ARG_HINTS = {
            "path", "file", "filePath", "command", "cmd", "query",
            "pattern", "url", "type", "name", "goal"};

    private static String primaryArg(JsonObject args) {
        if (args == null) {
            return "";
        }
        for (String hint : ARG_HINTS) {
            String value = primitive(args, hint);
            if (!value.isEmpty()) {
                return shorten(value, 72);
            }
        }
        for (Map.Entry<String, JsonElement> entry : args.entrySet()) {
            if (!entry.getValue().isJsonPrimitive()
                    || !entry.getValue().getAsJsonPrimitive().isString()) {
                continue;
            }
            String value = entry.getValue().getAsString().trim();
            if (!value.isEmpty()) {
                return shorten(value, 72);
            }
        }
        return "";
    }

    private static String primitive(JsonObject object, String field) {
        if (!object.has(field) || object.get(field).isJsonNull()
                || !object.get(field).isJsonPrimitive()) {
            return "";
        }
        return object.get(field).getAsString().trim();
    }

    // One line only: tool summaries can carry newlines and megabytes from a command's output.
    // 只留一行：工具摘要可能带换行，命令输也可能很长。
    private static String shorten(String value, int limit) {
        String flat = value.replaceAll("\\s+", " ").trim();
        return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
    }

    private static String seconds(long millis) {
        return String.format(java.util.Locale.ROOT, "%.1fs", millis / 1000.0);
    }

    // Name, first-line label and start time of a tool call that is still running.
    // 还在跑的工具调用：名字、首行文案与起始时间。
    private static final class ToolTrace {
        final String name;
        final String label;
        final long startedAt;

        ToolTrace(String name, String label) {
            this.name = name == null ? "" : name;
            this.label = label == null ? "" : label;
            this.startedAt = System.currentTimeMillis();
        }
    }

    // Fallback path: one dialog per question. Multi-select degrades to single choice.
    // 兵底路径：逐题弹框；多选在对话框里降为单选。
    private void sendAskResult(String askId, AskCard.Answer answer) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < answer.picked.size(); i++) {
            Map<String, Object> item = new HashMap<>();
            item.put("index", i);
            item.put("picked", answer.picked.get(i));
            item.put("custom", answer.custom.get(i));
            items.add(item);
        }
        Map<String, Object> result = new HashMap<>();
        result.put("askId", askId);
        result.put("skipped", answer.skipped);
        result.put("answers", items);
        JsonRpcConnection conn = coreService.connectionOrNull();
        if (conn != null) {
            conn.request("ask/userAnswer", result).exceptionally(ex -> {
                LOG.warn("failed to send ask answer", ex);
                return null;
            });
        }
    }

    private void onChatErrorJson(JsonObject response) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> onChatErrorJson(response));
            return;
        }
        JsonObject error = response.has("error") && response.get("error").isJsonObject()
                ? response.getAsJsonObject("error")
                : new JsonObject();
        String text = error.has("message") ? error.get("message").getAsString()
                : AgentBundle.message("ui.requestFailed");
        transcript.addErrorMessage(AgentBundle.message("ui.error.prefix") + " " + text);
        offerTrust(error.has("code") ? error.get("code").getAsString() : "");
        finishTask();
        restoreDraft();
        applyTurnEnd(true);
    }

    // Hand the saved draft back to the composer. The composer refuses when the user has typed
    // something in the meantime, so this never overwrites fresh work.
    // 把保存的草稿交回输入框；若用户在这期间已重新输入，输入框会拒收，不会覆盖新内容。
    private void restoreDraft() {
        if (pendingDraftText == null && pendingDraftAttachments.isEmpty()) {
            return;
        }
        String text = pendingDraftText;
        List<Path> files = pendingDraftAttachments;
        pendingDraftText = null;
        pendingDraftAttachments = List.of();
        composer.restoreDraft(text == null ? "" : text, files);
    }

    // The workspace is restricted, so nothing that runs code or reads project assets is allowed.
    // Trust is a project-level decision, and the settings page cannot make it, so the offer shows up
    // right where the failure happened instead of pointing the user at a page that cannot help.
    // 工作区受限时执行与项目资产读取都被禁止。信任是项目级决定，设置页做不了，
    // 因此在失败发生的位置给出入口，而不是把用户指向一个帮不上忙的设置页。
    private void offerTrust(String code) {
        if ("TRUST_REQUIRED".equals(code)) {
            coreService.requestTrust();
        }
    }

    private void finishTask() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::finishTask);
            return;
        }
        synchronized (taskLock) {
            currentTaskId = null;
            taskConnection = null;
            sendState = ExecutionState.IDLE;
        }
        withdrawInteractions();
        // A cancelled or failed call never sends its end event, so its row would keep spinning.
        // The record only proves we never heard back: the effect may already have landed, so the
        // row becomes "unknown" rather than "cancelled", and the turn cannot report plain success.
        // 被取消或失败的调用收不到结束事件，那一行会一直转圈。
        // 记录只能证明我们没收到回音（副作用可能已落盘），所以标「结果未知」而不是「已取消」，
        // 本轮也不能报成单纯成功。
        unsettledCalls = 0;
        for (Map.Entry<String, ToolTrace> entry : new ArrayList<>(toolTraces.entrySet())) {
            ToolTrace trace = entry.getValue();
            transcript.updateTool(entry.getKey(),
                    trace.label + " · " + AgentBundle.message("step.unknown"), "unknown");
            unsettledCalls++;
        }
        toolTraces.clear();
        activeSteps = 0;
        transcript.setStepsRunning(false);
        // Freeze the turn clock so a later repaint (model switch, usage event) does not keep
        // counting past the end of the task.
        // 把本轮耗时定住，避免之后的重绘（换模型、用量事件）把时间继续往后算。
        if (turnStartMs > 0) {
            turnElapsedMs = System.currentTimeMillis() - turnStartMs;
            turnStartMs = 0;
        }
        setBusy(false);
        syncLedgerLock();
        refreshMeta();
        owner.onTaskCleared(this);
        // The ledger may have changed without a write sync (cancel, undo from another tab).
        // 账本可能在没有写入同步的情况下变了（取消、另一标签页撤销），这里再拉一次。
        refreshChanges();
    }

    // The visible verdict of a finished turn: calls that never reported back keep it from reading
    // as plain success, and an error is never softened by whatever arrives later.
    // 一轮结束后的可见结论：没有回报的调用会让它不能说成成功；出错的一轮不会被迟到的事件抹平。
    private void applyTurnEnd(boolean failed) {
        switch (TurnEnd.of(unsettledCalls, failed)) {
            case ERROR:
                setStatus(AgentBundle.message("status.error"));
                if (unsettledCalls > 0) {
                    transcript.addNotice(AgentBundle.message("ui.turnUnsettled", unsettledCalls));
                }
                break;
            case ENDED_UNKNOWN:
                setStatus(AgentBundle.message("status.turnEndedUnknown", unsettledCalls));
                break;
            default:
                setStatus(AgentBundle.message("status.ready"));
                break;
        }
    }

    // The delivery card is this turn's visible verdict: three dimensions plus unresolved, each
    // read from its own record. A finish without those fields may only say the turn ended.
    // 交付卡是本轮的可见结论：三维加未决，各由自己的记录决定；缺字段的结束事件只能说明「已结束」。
    private void renderDelivery(JsonObject finish) {
        if (!DeliveryCard.present(finish)) {
            lastFinish = null;
            transcript.addNotice(AgentBundle.message("ui.delivery.exec.missing"));
            // Unaccounted calls stay the more actionable fact when both are true.
            // 两者同时成立时，未收尾的调用是更需要处置的事实。
            if (unsettledCalls > 0) {
                setStatus(AgentBundle.message("status.turnEndedUnknown", unsettledCalls));
                transcript.addNotice(AgentBundle.message("ui.turnUnsettled", unsettledCalls));
            } else {
                setStatus(AgentBundle.message("ui.delivery.exec.missing"));
            }
            return;
        }
        lastFinish = finish;
        refreshDelivery();
        applyTurnEnd(false);
    }

    // Mount the card once, then rewrite it in place whenever the ledger moves on.
    // 首次挂卡；之后账本变化只改写这一张。
    private void refreshDelivery() {
        if (lastFinish == null) {
            return;
        }
        DeliveryCard.Card card = DeliveryCard.of(lastFinish, reviewedStatuses());
        String evidence = deliveryEvidence(lastFinish);
        if (deliveryShown) {
            transcript.updateDelivery(card, evidence);
        } else {
            deliveryShown = true;
            transcript.showDelivery(card, evidence);
        }
    }

    // Ledger statuses of this session, or null when the summary never arrived: "not read yet"
    // is a different statement from "no changes".
    // 本会话账本里每个文件的状态；摘要还没到时返回 null——「尚未读取」和「没有变更」不是一回事。
    private List<String> reviewedStatuses() {
        ChangeSummary.Summary summary = review;
        if (summary == null) {
            return null;
        }
        List<String> statuses = new ArrayList<>();
        for (ChangeSummary.FileRow file : summary.changes()) {
            statuses.add(file.status());
        }
        return statuses;
    }

    // Failed checks and unresolved calls are the evidence behind the card; naming them here keeps
    // the next step from requiring a log hunt.
    // 失败的检查与未决调用是卡片的证据；直接点名，下一步不需要翻日志。
    private static String deliveryEvidence(JsonObject finish) {
        List<String> parts = new ArrayList<>();
        if (finish.has("handoff") && finish.get("handoff").isJsonObject()) {
            JsonObject handoff = finish.getAsJsonObject("handoff");
            if (handoff.has("checks") && handoff.get("checks").isJsonArray()) {
                for (JsonElement element : handoff.getAsJsonArray("checks")) {
                    if (!element.isJsonObject()) {
                        continue;
                    }
                    JsonObject check = element.getAsJsonObject();
                    if (!"failed".equals(textOf(check, "status"))) {
                        continue;
                    }
                    String label = textOf(check, "label");
                    if (label.isEmpty()) {
                        label = textOf(check, "profileId");
                    }
                    if (label.isEmpty()) {
                        label = textOf(check, "verificationId");
                    }
                    String exit = check.has("exitCode") && !check.get("exitCode").isJsonNull()
                            ? check.get("exitCode").getAsString() : "";
                    parts.add(exit.isEmpty() ? label : label + " (" + exit + ")");
                }
            }
        }
        if (finish.has("unresolved") && finish.get("unresolved").isJsonArray()) {
            for (JsonElement element : finish.getAsJsonArray("unresolved")) {
                if (!element.isJsonNull()) {
                    parts.add(element.getAsString());
                }
            }
        }
        return String.join(" · ", parts);
    }

    // ------------------------------------------------------------------ change review

    // The container pushes the summary after every write sync and on core/hello, so the strip
    // never polls; an explicit refresh covers the cases that change the ledger on our side.
    // 容器在每次写入同步与 core/hello 后推送摘要，变更条不需要轮询；
    // 主动刷新只用于账本因本端动作而变化的场景。
    void applyReviewSummary(ChangeSummary.Summary summary) {
        if (disposed) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed) {
                return;
            }
            review = summary;
            changesPanel.setSummary(summary);
            // Keep/Undo moves the review dimension of the finished turn; the evidence row stays.
            // 保留/撤销会移动已结束那轮的审阅维度，证据行保持不变。
            refreshDelivery();
            // Re-rows reset every button, so the lock has to be restated after each refresh.
            // 重建行会把按钮全部重置，每次刷新后都要把锁定原因重新写回去。
            syncLedgerLock();
            revalidate();
        });
    }

    void refreshChanges() {
        if (disposed) {
            return;
        }
        coreService.reviewSummary(sessionId).thenAccept(this::applyReviewSummary).exceptionally(error -> {
            LOG.warn("review summary failed", error);
            ApplicationManager.getApplication().invokeLater(() -> {
                if (!disposed) {
                    transcript.addNotice(AgentBundle.message("changes.loadFailed", messageOf(error)));
                }
            });
            return null;
        });
        // A Core without change-review-v1 silently falls back to the preview confirmation; say so
        // once the user picks review-after-write, otherwise the missing panel looks like a bug.
        // Core 不支持变更审阅时会退回写入前预览；用户选了写入后审阅时要说明原因。
        if (coreService.connectionOrNull() != null
                && ReportSettingsState.getInstance().isAfterApply()
                && !coreService.isReviewSupported()) {
            setStatus(AgentBundle.message("session.editMode.compat"));
        }
    }

    // One ledger action at a time: ChangeReview validates the set revision, so two overlapping
    // clicks would only produce STALE_REVISION errors. A row action always names its own file;
    // only the "keep all / undo all" buttons pass no row and act on the whole set.
    // 账本动作一次一个：ChangeReview 按集合版本校验，重叠提交只会换来过期版本错误。
    // 行级动作始终点名自己的文件；只有「全部保留/全部撤销」不传文件，作用到整个集合。
    private void submitReview(ChangeSummary.FileRow file, String action) {
        // Same gate the strip renders: running, stopping or a decision already on its way would
        // only come back as SESSION_BUSY / STALE_REVISION, so refuse here and say why.
        // 与变更条上显示的门限一致：执行中、停止未确认、上一个决定未返回时提交只会换回
        // SESSION_BUSY / STALE_REVISION，这里直接挡住并说明原因。
        String lock = LedgerGuard.lockReason(sendState, reviewActionPending, !toolTraces.isEmpty());
        if (disposed || lock != null) {
            if (!disposed && lock != null) {
                setStatus(AgentBundle.message(lock));
            }
            return;
        }
        ChangeSummary.SetRow set = file == null ? openSet() : setOf(file);
        if (set == null) {
            refreshChanges();
            return;
        }
        boolean keepCurrent = "keep_current".equals(action);
        reviewActionPending = true;
        syncLedgerLock();
        String actionId = UUID.randomUUID().toString();
        ChangeReview.Request request = file == null
                ? ChangeReview.setAction(actionId, sessionId, set, action)
                : ChangeReview.rowAction(actionId, sessionId, set, action, file);
        coreService.reviewChanges(request, session -> isBusy(), path -> keepCurrent && confirmRelease(path))
                .thenAccept(result -> ApplicationManager.getApplication().invokeLater(() -> {
                    reviewActionPending = false;
                    syncLedgerLock();
                    reportReview(result);
                    refreshChanges();
                }))
                .exceptionally(error -> {
                    ApplicationManager.getApplication().invokeLater(() -> {
                        reviewActionPending = false;
                        syncLedgerLock();
                        transcript.addNotice(AgentBundle.message("changes.failed", messageOf(error)));
                        refreshChanges();
                    });
                    return null;
                });
    }

    private void reportReview(ChangeReview.Result result) {
        List<String> parts = new ArrayList<>();
        if (result.succeeded() > 0) {
            parts.add(AgentBundle.message("changes.result.ok", result.succeeded()));
        }
        if (result.conflicts() > 0) {
            parts.add(AgentBundle.message("changes.result.conflict", result.conflicts()));
        }
        if (result.failed() > 0) {
            parts.add(AgentBundle.message("changes.result.failed", result.failed()));
        }
        if (parts.isEmpty()) {
            return;
        }
        transcript.addNotice(String.join(" · ", parts));
        for (ChangeModel.ReviewItem item : result.items()) {
            String code = item.errorCode;
            if (code == null || code.isBlank()) {
                continue;
            }
            transcript.addNotice(AgentBundle.message("changes.result.item", pathOf(item.changeId), code));
        }
    }

    private String pathOf(String changeId) {
        ChangeSummary.Summary summary = review;
        if (summary != null) {
            for (ChangeSummary.FileRow file : summary.changes()) {
                if (file.id().equals(changeId)) {
                    return file.path();
                }
            }
        }
        return changeId;
    }

    private ChangeSummary.SetRow openSet() {
        ChangeSummary.Summary summary = review;
        if (summary != null) {
            for (ChangeSummary.SetRow set : summary.changeSets()) {
                if (!set.closed()) {
                    return set;
                }
            }
        }
        return null;
    }

    private ChangeSummary.SetRow setOf(ChangeSummary.FileRow file) {
        ChangeSummary.Summary summary = review;
        if (summary != null) {
            for (ChangeSummary.SetRow set : summary.changeSets()) {
                if (set.id().equals(file.changeSetId())) {
                    return set;
                }
            }
        }
        return null;
    }

    // The viewer reads snapshots only; the ledger keeps the bytes. A conflict row compares what
    // the agent wrote against the file as it is now.
    // 查看器只读快照，字节仍在账本里；冲突行对比「Agent 写入」与「当前文件」。
    private void showDiff(ChangeSummary.FileRow file) {
        coreService.changeDiff(sessionId, file.id())
                .thenAccept(snapshot -> ApplicationManager.getApplication().invokeLater(
                        () -> openDiff(file, snapshot)))
                .exceptionally(error -> {
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (!disposed) {
                            transcript.addNotice(AgentBundle.message("changes.failed", messageOf(error)));
                        }
                    });
                    return null;
                });
    }

    private void openDiff(ChangeSummary.FileRow file, ToolDispatcher.DiffSnapshots snapshot) {
        if (disposed) {
            return;
        }
        boolean againstCurrent = snapshot.current() != null;
        String path = snapshot.path() == null ? file.path() : snapshot.path();
        DiffContent left = textContent(againstCurrent ? snapshot.after() : snapshot.before());
        DiffContent right = textContent(againstCurrent ? snapshot.current() : snapshot.after());
        SimpleDiffRequest request = new SimpleDiffRequest(
                AgentBundle.message(againstCurrent ? "changes.diff.current.title" : "changes.diff.title", path),
                left, right,
                AgentBundle.message("changes.diff.before"),
                AgentBundle.message(againstCurrent ? "changes.diff.current" : "changes.diff.after"));
        DiffManager.getInstance().showDiff(project, request);
    }

    // Files keep their own encoding; decoding here matches what the editor will show.
    // 文件保留自己的编码；这里与编辑器看到的内容一致。
    private static DiffContent textContent(byte[] bytes) {
        return DiffContentFactory.getInstance().create(FileText.decode(bytes == null ? new byte[0] : bytes).text());
    }

    private void openChange(ChangeSummary.FileRow file) {
        String base = project.getBasePath();
        VirtualFile target = base == null ? null
                : LocalFileSystem.getInstance().findFileByPath(base + "/" + file.path());
        if (target == null) {
            transcript.addNotice(AgentBundle.message("changes.openMissing", file.path()));
            return;
        }
        try {
            FileEditorManager.getInstance(project).openFile(target, true);
            setStatus(AgentBundle.message("changes.opened", file.path()));
        } catch (RuntimeException error) {
            LOG.warn("open change failed", error);
            transcript.addNotice(AgentBundle.message("changes.openFailed", messageOf(error)));
        }
    }

    // keep_current runs on the project queue thread: the question has to be asked on the EDT and
    // answered before the queue continues, otherwise the ledger would settle without an answer.
    // keep_current 在项目队列线程里执行；询问必须在 EDT 上完成并等回答案，否则账本会未经确认就结清。
    private boolean confirmRelease(String path) {
        if (SwingUtilities.isEventDispatchThread()) {
            return askRelease(path);
        }
        AtomicBoolean approved = new AtomicBoolean();
        try {
            SwingUtilities.invokeAndWait(() -> approved.set(askRelease(path)));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        } catch (InvocationTargetException error) {
            LOG.warn("release confirmation failed", error);
            return false;
        }
        return approved.get();
    }

    private boolean askRelease(String path) {
        return Messages.showYesNoDialog(project, AgentBundle.message("changes.release.message", path),
                AgentBundle.message("changes.release.title"), Messages.getQuestionIcon()) == Messages.YES;
    }

    private static String messageOf(Throwable error) {
        Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                ? error.getCause() : error;
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }

    // Show the turn's summed token usage; hidden when the endpoint reports none.
    // 展示本轮累计用量；端点不报用量时不显示。
    private void appendUsage(JsonObject params) {
        if (!params.has("usageTotal") || !params.get("usageTotal").isJsonObject()) {
            return;
        }
        JsonObject usage = params.getAsJsonObject("usageTotal");
        long in = usage.has("in") && !usage.get("in").isJsonNull() ? usage.get("in").getAsLong() : 0;
        long out = usage.has("out") && !usage.get("out").isJsonNull() ? usage.get("out").getAsLong() : 0;
        turnIn = in;
        turnOut = out;
        refreshMeta();
        if (in == 0 && out == 0) {
            return;
        }
        transcript.addNotice(AgentBundle.message("ui.usage.turn",
                formatTokens(in), formatTokens(out)));
    }

    private static String formatTokens(long value) {
        if (value < 1000) {
            return String.valueOf(value);
        }
        return String.format(java.util.Locale.ROOT, "%.1fk", value / 1000.0);
    }

    // ------------------------------------------------------------------ ui helpers

    private void setBusy(boolean busy) {
        ApplicationManager.getApplication().invokeLater(() -> {
            composer.setBusy(busy);
            statusRow.setBusy(busy);
            if (busy) {
                metaTicker.start();
            } else {
                metaTicker.stop();
            }
            owner.onBusyChanged(this);
        });
    }

    // Resize the splitter for the composer: grow when the text needs more room, collapse after send.
    // 根据输入区的期望高度调整分隔条：内容变多时长高，发送后（force）收回到基础高度。
    // Manual drags are never undone, because only "taller than now" and "forced" requests apply.
    // 手动拖动过的尺寸不会被覆盖，因为只在“需要更高”或“强制收回”时才调整。
    private void applyComposerHeight(int desired, boolean force) {
        int total = conversationSplit.getHeight();
        if (total <= 0) {
            return;
        }
        // First layout: snap the composer to its base height instead of the 30% default.
        // 首次布局：把输入区收到基础高度，而不是分隔条的默认比例。
        boolean first = !composerSized;
        composerSized = true;
        int current = composer.getHeight();
        if (!force && !first && desired <= current + 4) {
            return;
        }
        double share = Math.max(0.12, Math.min(0.80, (double) desired / total));
        float proportion = (float) (1.0 - share);
        // Apply outside the layout pass: resizing the splitter while it lays out loops.
        // 延后到布局之后应用，避免在布局过程中改分隔条比例导致反复重排。
        ApplicationManager.getApplication().invokeLater(() -> conversationSplit.setProportion(proportion));
    }

    // Bridges composer callbacks back to this session.
    // 把输入区的回调转接到本会话。
    private final class ComposerListener implements ChatComposer.Listener {
        @Override
        public void onSend(String text, List<Path> attachments) {
            sendMessage(text, attachments);
        }

        @Override
        public void onStop() {
            ChatSessionPanel.this.onStop("stop-button");
        }

        @Override
        public void onOpenSettings() {
            owner.openSettings();
        }

        @Override
        public void onModelChanged(String modelName) {
            switchModel(modelName);
        }

        @Override
        public void onEditReviewModeChanged(boolean afterApply) {
            setEditReviewMode(afterApply);
        }

        @Override
        public void onTeamChanged(String teamName) {
            switchTeam(teamName);
        }

        @Override
        public void onTeamRequested() {
            requestTeams(true);
        }

        @Override
        public void onArtifactsRequested() {
            showArtifacts();
        }
    }

    // Bridges the pending-changes strip back to this session.
    // 把待处理变更条的点击转接到本会话。
    private final class ChangesListener implements ChangesPanel.Listener {
        @Override
        public void onDiff(ChangeSummary.FileRow file) {
            showDiff(file);
        }

        @Override
        public void onOpen(ChangeSummary.FileRow file) {
            openChange(file);
        }

        @Override
        public void onKeep(ChangeSummary.FileRow file) {
            submitReview(file, "keep");
        }

        @Override
        public void onUndo(ChangeSummary.FileRow file) {
            submitReview(file, "undo");
        }

        @Override
        public void onRelease(ChangeSummary.FileRow file) {
            submitReview(file, "keep_current");
        }

        @Override
        public void onKeepAll() {
            submitReview(null, "keep");
        }

        @Override
        public void onUndoAll() {
            submitReview(null, "undo");
        }
    }

    // Cancel the running task (if any) and release UI resources when the tab closes.
    // Closing is a real decision point, so it is settled here, by the controller: confirmations
    // are denied and questions skipped before the task is cancelled. Unmounting the components
    // themselves never answers anything.
    // 关闭标签时取消仍在跑的任务并释放界面资源。
    // 关闭是真决定点，由控制器统一结清：确认按拒绝、提问按跳过，然后取消任务；
    // 组件卸载本身不作答。
    public void dispose() {
        LOG.info("dispose session " + sessionId + " task=" + currentTaskId);
        synchronized (taskLock) { disposed = true; }
        for (ToolCallCard card : new ArrayList<>(pendingConfirms.values())) {
            card.decide(false);
        }
        pendingConfirms.clear();
        for (AskCard card : new ArrayList<>(pendingAsks.values())) {
            card.skip();
        }
        pendingAsks.clear();
        onStop("dispose");
        metaTicker.stop();
        transcript.dispose();
    }
}
