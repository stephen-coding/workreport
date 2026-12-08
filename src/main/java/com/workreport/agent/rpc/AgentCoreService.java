package com.workreport.agent.rpc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.DynamicBundle;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationAction;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.workreport.agent.AgentBundle;
import com.workreport.agent.tools.ExecutionJournal;
import com.workreport.agent.tools.ToolDispatcher;
import com.workreport.agent.trust.WorkspaceTrust;
import com.workreport.agent.workspace.WorkspaceMonitor;
import com.workreport.agent.changes.ChangeReview;
import com.workreport.agent.changes.ChangeSummary;
import com.workreport.agent.changes.ChangeSync;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import com.workreport.plugin.settings.ModelEndpoints;
import com.workreport.plugin.settings.ModelProfile;
import com.workreport.plugin.settings.ModelProfiles;
import com.workreport.plugin.settings.ReportSettingsState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

// Project-scoped owner of the Agent Core process and its RPC connection.
// The chat panel and the editor ghost-text provider share this one process.
// 项目级 Agent Core 会话：聊天面板与编辑器补全共用同一个 Core 进程与 RPC 连接。
@Service(Service.Level.PROJECT)
public final class AgentCoreService implements Disposable {

    private static final Logger LOG = Logger.getInstance(AgentCoreService.class);
    private static final com.google.gson.Gson GSON = new com.google.gson.Gson();

    // Capabilities this Shell implements. Advertised in ide/hello so a Core can
    // gate the corresponding behaviour instead of guessing from a version.
    // 本 Shell 实现的能力。在 ide/hello 里声明，Core 据此开启对应行为，而不是猜版本号。
    public static final String TRUST_CAPABILITY = "workspace-trust-v1";
    public static final String NAVIGATION_CAPABILITY = "code-navigation-v1";
    public static final String VERIFICATION_CAPABILITY = "verification-evidence-v1";

    private final Project project;
    private final Object lock = new Object();
    private final ToolDispatcher toolDispatcher;
    // Durable record of command attempts; survives a Core restart and is what
    // //runtime/reconcile// compares the Core's intents against.
    // 命令尝试的持久记录：Core 重启后仍在，runtime/reconcile 用它比对 Core 的意图。
    private final ExecutionJournal journal;
    private final WorkspaceTrust trust;
    private final Map<JsonRpcConnection, ChangeSync> reviewSyncs = new ConcurrentHashMap<>();

    private CoreProcess coreProcess;
    private volatile JsonRpcConnection connection;
    private volatile Consumer<JsonObject> messageHandler;
    // Pushed to the chat tab after every write sync so the pending-changes strip stays current
    // without the UI having to poll the ledger.
    // 每次写入同步后推给会话标签，待处理变更条因此不用自己轮询账本。
    private volatile java.util.function.BiConsumer<String, ChangeSummary.Summary> reviewListener;
    private volatile boolean disposed;

    public AgentCoreService(Project project) {
        this.project = project;
        this.journal = new ExecutionJournal(dataDir());
        this.trust = WorkspaceTrust.getInstance(project);
        this.toolDispatcher = new ToolDispatcher(project, dataDir(), journal);
        this.toolDispatcher.setReviewSync((session, owner) -> refreshReview(owner, session));
        // Start watching now: a file edited while no Core is running still has to
        // make the next index refresh honest about being out of date.
        // 现在就开始监听：没有 Core 进程时的文件修改，也要让下次索引刷新知道数据已陈旧。
        WorkspaceMonitor.getInstance(project);
    }

    public static AgentCoreService getInstance(@NotNull Project project) {
        return project.getService(AgentCoreService.class);
    }

    public @NotNull String sessionId() {
        return project.getLocationHash();
    }

    public @NotNull Path dataDir() {
        return Paths.get(System.getProperty("user.home"), ".agent", "data", sessionId());
    }

    public @NotNull WorkspaceTrust trust() {
        return trust;
    }

    // Register the single notification sink (the chat panel); null detaches it.
    // 注册通知接收者（聊天面板）；传 null 表示解绑。
    public void setMessageHandler(@Nullable Consumer<JsonObject> handler) {
        this.messageHandler = handler;
    }

    // The chat panel registers here so a write sync can refresh its pending-changes strip.
    // 会话面板在此注册：写入同步完成后刷新待处理变更条。
    public void setReviewListener(
            @Nullable java.util.function.BiConsumer<String, ChangeSummary.Summary> listener) {
        this.reviewListener = listener;
    }

    public @Nullable JsonRpcConnection connectionOrNull() {
        JsonRpcConnection current = connection;
        return current != null && current.isAlive() ? current : null;
    }

    // Start the Core on first use: packaged executable first, Python as fallback.
    // 首次使用时启动 Core：优先打包的可执行文件，找不到才回退 Python 模式。
    public @NotNull JsonRpcConnection connection() throws IOException {
        synchronized (lock) {
            if (disposed) {
                throw new IOException("Agent Core 已释放");
            }
            if (connection != null && connection.isAlive()) {
                return connection;
            }
            if (connection != null) {
                toolDispatcher.disconnect(connection);
                connection.dispose();
                connection = null;
            }
            ReportSettingsState state = ReportSettingsState.getInstance();
            Path coreExe = PythonLocator.locateCoreExe(state.coreExePath);
            coreProcess = new CoreProcess();
            if (coreExe != null) {
                coreProcess.startExecutable(coreExe, sessionId(), dataDir());
            } else {
                String python = PythonLocator.locatePython(state.pythonPath);
                if (python == null) {
                    throw new IOException("未找到 Agent Core：插件未内置可执行文件，且未找到 Python 3.9+。"
                            + "请在设置页填写 Core 可执行文件，或设置 AGENT_CORE_EXE / AGENT_PYTHON 环境变量");
                }
                Path coreHome = PythonLocator.locateCoreHome(state.coreHomePath);
                if (coreHome == null) {
                    throw new IOException("未找到 core 目录。请设置 AGENT_CORE_EXE 或 AGENT_CORE_HOME 环境变量");
                }
                coreProcess.start(python, coreHome, sessionId(), dataDir());
            }
            connection = new JsonRpcConnection(coreProcess);
            JsonRpcConnection owner = connection;
            connection.addNotificationHandler(message -> dispatch(owner, message));
            connection.addCloseHandler(() -> {
                toolDispatcher.disconnect(owner);
                // The capability belongs to the process that just died: until the next hello the
                // write path must fall back to the preview confirmation.
                // 能力属于刚退出的进程：下次 hello 之前写入退回预览确认。
                toolDispatcher.setReviewSupported(false);
                reviewSyncs.remove(owner);
                JsonObject event = new JsonObject();
                event.addProperty("method", "core/disconnected");
                dispatch(owner, event);
            });
            sendIdeHello(connection);
            // Trust before any work: the Core refuses to start a task in a
            // restricted workspace, and it must know the host's answer first.
            // 先交信任结论再开工：受限工作区里 Core 拒绝启动任务。
            sendTrust(connection);
            pushSettings(connection);
            connection.start();
            return connection;
        }
    }

    // Drop the current process so the next request picks up edited settings.
    // 丢弃当前进程，使下一次请求重建 Core 并应用新的配置。
    public void restart() {
        synchronized (lock) {
            if (connection != null) {
                toolDispatcher.disconnect(connection);
                toolDispatcher.setReviewSupported(false);
                connection.dispose();
                connection = null;
            }
            coreProcess = null;
        }
    }

    // Tell the Core what the host decided about this workspace, including the
    // epoch so an older frame cannot revive a revoked one.
    // 把宿主对本工作区的信任结论交给 Core：带上 epoch，旧帧因此无法复活已撤销的授权。
    public void sendTrust(@NotNull JsonRpcConnection conn) {
        try {
            conn.notify("workspace/trust", trust.payload());
        } catch (RuntimeException error) {
            LOG.warn("工作区信任下发失败", error);
        }
    }

    // Re-publish the trust decision and, when it became restricted, drop the
    // process so no half-configured Core keeps working against it.
    // 重新发布信任结论；一旦变为受限，就丢掉当前进程，避免旧进程带着旧授权继续工作。
    public @NotNull Map<String, Object> applyTrust(@NotNull String state) {
        Map<String, Object> payload = trust.setState(state);
        JsonRpcConnection current = connectionOrNull();
        if (current != null) {
            sendTrust(current);
        }
        dispatchTrustState(payload);
        return payload;
    }

    private void dispatchTrustState(Map<String, Object> payload) {
        JsonObject event = new JsonObject();
        event.addProperty("method", "workspace/trustState");
        JsonObject params = new JsonObject();
        params.add("trust", GSON.toJsonTree(payload));
        event.add("params", params);
        Consumer<JsonObject> handler = messageHandler;
        if (handler != null) {
            try {
                handler.accept(event);
            } catch (RuntimeException error) {
                LOG.warn("trust state listener failed", error);
            }
        }
    }

    // Ask the user to trust this project. The card explains what becomes
    // possible and what stays blocked, so consent is informed rather than a
    // silent default.
    // 请用户决定是否信任本项目；卡片说清楚信任后会放开什么、什么仍然受限。
    public void requestTrust() {
        ApplicationManager.getApplication().invokeLater(() -> {
            String root = trust.root();
            StringBuilder body = new StringBuilder();
            body.append(AgentBundle.message("trust.request.body", root));
            Notification notification = NotificationGroupManager.getInstance()
                    .getNotificationGroup("WorkReport")
                    .createNotification(AgentBundle.message("trust.request.title"), body.toString(),
                            NotificationType.WARNING);
            notification.addAction(NotificationAction.createSimple(
                    AgentBundle.message("trust.request.grant"), () -> {
                        applyTrust(WorkspaceTrust.TRUSTED);
                        notification.expire();
                    }));
            notification.notify(project);
        });
    }

    public void pushSettings() {
        JsonRpcConnection current = connectionOrNull();
        if (current != null) {
            pushSettings(current);
        }
    }

    // Push the active model profile to the Core (provider/model/endpoint/key + MCP + embedding).
    // 将当前选中的模型配置下发给 Core（提供商/模型/端点/Key + MCP + embedding 模型）。
    public void pushSettings(@NotNull JsonRpcConnection conn) {
        ReportSettingsState state = ReportSettingsState.getInstance();
        ModelProfile profile = ModelProfiles.active(state);
        Map<String, Object> settings = new HashMap<>();
        // Endpoint shape wins over the typed provider: a gateway on an OpenAI endpoint
        // must still receive the bearer token even when "ollama" was selected.
        // 端点形状优先于「类型」：OpenAI 形状的网关即使类型选了 ollama，也必须带上 Key。
        settings.put("provider", ModelEndpoints.detect(profile.provider, profile.baseUrl));
        settings.put("base_url", profile.baseUrl);
        settings.put("model", profile.model);
        settings.put("embedding_model", state.embeddingModel);
        // Round budget: a doc/multi-file audit needs far more than the historical 15.
        // 单条消息的轮次预算：文档/多文件审计远超历史上的 15 轮。
        settings.put("max_iterations", state.maxIterations);
        // The Shell must not own agent policy, but it does own the user's knobs:
        // push every one of them so both shells configure the Core identically.
        // Shell 不决定 Agent 策略，但负责把用户配置完整下发，两端因此行为一致。
        settings.put("context_window", state.contextWindow);
        settings.put("tool_concurrency", state.toolConcurrency);
        settings.put("subagent_concurrency", state.subagentConcurrency);
        settings.put("temperature", state.temperature);
        settings.put("max_tokens", state.maxTokens);
        // Team switch: empty string means "no team", which the Core treats as the 3.3.0 default.
        // 团队开关：空串表示不启用，也是 Core 3.3.0 的默认值。
        settings.put("active_team", state.activeTeam == null ? "" : state.activeTeam);
        // Edit review mode: the Core mirrors it in every tool/invoke so the Shell can decide
        // between previewing a write and landing it into the change ledger.
        // 编辑审阅模式：Core 在每次 tool/invoke 里回传，Shell 据此决定预览还是落盘记账。
        settings.put("edit_review_mode", state.editReviewMode);
        // Answer language: auto follows the user's wording and falls back to the IDE locale, so
        // one rule keeps the main agent, every subagent and every team member in one language.
        // 回答语言：auto 跟随用户措辞并以 IDE 语言兜底；主代理/子代理/团队成员因此使用同一种语言。
        settings.put("response_language", state.responseLanguage);
        settings.put("ui_locale", uiLocale());
        // Empty allowlist means "use the Core's built-in defaults".
        // 白名单留空时下空数组，Core 会回退到内置默认值。
        settings.put("command_allowlist", splitAllowlist(state.commandAllowlist));
        // 3.7 knobs: verification mode, root token budget and indexing limits.
        // They are pushed rather than read by the Core so both shells configure
        // one implementation identically.
        // 3.7 开关：验证模式、根任务 token 预算与索引上限；由 Shell 下发，两端行为一致。
        settings.put("verification_mode", state.verificationMode);
        settings.put("root_token_budget", state.rootTokenBudget);
        settings.put("index_max_files", state.indexMaxFiles);
        Object profiles = parseVerificationProfiles(state.verificationProfilesJson);
        if (profiles != null) {
            settings.put("verification_profiles", profiles);
        }
        String apiKey = ModelProfiles.apiKey(profile.name);
        if (apiKey != null && !apiKey.isEmpty()) {
            settings.put("api_key", apiKey);
        }
        Object mcpServers = parseMcpServers(state.mcpServersJson);
        if (mcpServers != null) {
            settings.put("mcp_servers", mcpServers);
        }
        conn.notify("settings/update", settings);
    }

    public CompletableFuture<ChangeSummary.Summary> syncReview(JsonRpcConnection owner, String session) {
        return owner.coreHello().thenComposeAsync(hello -> {
            checkOwner(owner);
            boolean supported = hello.has("capabilities") && hello.get("capabilities").isJsonArray()
                    && hello.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive(ChangeSummary.CAPABILITY));
            toolDispatcher.setReviewSupported(supported);
            if (!supported) {
                return toolDispatcher.reviewSummary(session).thenApply(summary -> { checkOwner(owner); return summary; });
            }
            ChangeSync sync = reviewSyncs.computeIfAbsent(owner, conn -> new ChangeSync(toolDispatcher::reviewSummary,
                    page -> conn.request("changes/snapshot", ChangeSync.params(page)),
                    () -> !disposed && connection == conn && conn.isAlive()));
            return sync.sync(session);
        });
    }

    public CompletableFuture<Void> checkHistoryDeletion(JsonRpcConnection owner, String session) {
        if (toolDispatcher.hasPending(session)) { return CompletableFuture.failedFuture(new IOException("会话工具尚未结束，不能删除。")); }
        return syncReview(owner, session).thenAccept(summary -> {
            checkOwner(owner);
            if (toolDispatcher.hasPending(session) || ChangeSync.hasPending(summary)) {
                throw new CompletionException(new IOException("会话有待处理或待核对的文件变更，请先处理；本地快照仍保留。"));
            }
        });
    }

    private void checkOwner(JsonRpcConnection owner) {
        if (disposed || connection != owner || !owner.isAlive()) {
            throw new CompletionException(new IOException("摘要所属连接已失效，请重新核对。"));
        }
    }

    // Summary of one chat session's ledger, for the pending-changes strip. A live connection
    // negotiates the paged sync; without one the local snapshot is read directly.
    // 单个会话的账本摘要，供待处理变更条使用；有连接走分页同步，无连接直接读本地快照。
    public CompletableFuture<ChangeSummary.Summary> reviewSummary(String session) {
        JsonRpcConnection current = connectionOrNull();
        return current == null ? toolDispatcher.reviewSummary(session) : syncReview(current, session);
    }

    public CompletableFuture<ChangeReview.Result> reviewChanges(ChangeReview.Request request,
                                                               java.util.function.Predicate<String> sessionBusy,
                                                               ChangeReview.Confirmation confirmCurrent) {
        return toolDispatcher.reviewChanges(request, sessionBusy, confirmCurrent);
    }

    public CompletableFuture<ToolDispatcher.DiffSnapshots> changeDiff(String sessionId, String changeId) {
        return toolDispatcher.changeDiff(sessionId, changeId);
    }

    // Whether the current Core advertised change-review-v1; after_apply must not write silently
    // when it did not, otherwise nothing is left to undo.
    // 当前 Core 是否声明了 change-review-v1：没有声明时 after_apply 不能静默落盘。
    public boolean isReviewSupported() {
        return toolDispatcher.isReviewSupported();
    }

    private void refreshReview(JsonRpcConnection owner, String session) {
        syncReview(owner, session).thenAccept(summary -> {
            // A stale connection's summary must not reach the UI, but that is not an error worth
            // a changes/error notice, so the owner check is repeated inline instead of throwing.
            // 旧连接的摘要不能进 UI，但这不算错误，因此这里内联判断而不抛异常。
            if (disposed || connection != owner || !owner.isAlive()) { return; }
            java.util.function.BiConsumer<String, ChangeSummary.Summary> listener = reviewListener;
            if (listener != null) { listener.accept(session, summary); }
        }).exceptionally(error -> {
            LOG.warn("变更摘要同步失败；本地快照仍保留", error);
            JsonObject event = new JsonObject(), params = new JsonObject();
            params.addProperty("sessionId", session);
            params.addProperty("message", "变更摘要核对失败：" + error.getMessage() + "；下次发送前将重新核对，本地快照仍保留。");
            event.addProperty("method", "changes/error"); event.add("params", params);
            dispatch(owner, event);
            return null;
        });
    }

    public void cancelTools(String taskId) {
        JsonRpcConnection current = connectionOrNull();
        if (current == null) { return; }
        cancelTools(current, taskId);
    }

    public void cancelTools(JsonRpcConnection owner, String taskId) {
        JsonObject params = new JsonObject();
        params.addProperty("taskId", taskId);
        toolDispatcher.cancel(params, owner);
    }

    private void dispatch(JsonRpcConnection owner, @NotNull JsonObject message) {
        if (connection != owner || disposed) { return; }
        String method = message.has("method") ? message.get("method").getAsString() : "";
        JsonObject params = message.has("params") && message.get("params").isJsonObject()
                ? message.getAsJsonObject("params") : new JsonObject();
        if ("core/hello".equals(method)) {
            // Startup order: trust, then ledger and runtime reconciliation, then
            // ordinary work. A new Core process knows nothing about this host.
            // 启动顺序：先交信任，再核对账本与运行时记录，最后才是正常工作。
            sendTrust(owner);
            refreshReview(owner, sessionId());
            reconcileExecutions(owner);
        }
        if ("tool/invoke".equals(method)) {
            toolDispatcher.onToolInvoke(params, owner);
            return;
        }
        if ("tool/cancel".equals(method)) {
            toolDispatcher.cancel(params, owner);
            return;
        }
        Consumer<JsonObject> handler = messageHandler;
        if (handler == null) {
            return;
        }
        try {
            handler.accept(message);
        } catch (Exception e) {
            LOG.warn("agent core message handler failed", e);
        }
    }

    private void sendIdeHello(@NotNull JsonRpcConnection conn) {
        Map<String, Object> hello = new HashMap<>();
        hello.put("protocolVersion", "1.0");
        hello.put("ide", "intellij");
        // Optional notifications this shell can actually render. The Core only sends
        // ask/user when "ask-user" is listed, so an older shell never waits for an answer
        // that has no UI. "team" gates the team pre-approval card: without it the Core falls
        // back to one diff confirmation per write instead of one card per phase.
        // 本 Shell 能渲染的可选通知；列出 "ask-user" 后 Core 才会发提问。
        // "team" 决定预审卡：不声明时 Core 退化为每次写入单独确认，而不是每阶段一张卡。
        hello.put("capabilities", List.of("ask-user", "team", "tool-lifecycle-v2", ChangeSummary.CAPABILITY,
                TRUST_CAPABILITY, NAVIGATION_CAPABILITY, VERIFICATION_CAPABILITY));
        conn.notify("ide/hello", hello);
    }

    // Report every durable command attempt in pages of the contract's size. The
    // Core merges them with its own intents: a terminal record is imported, a
    // bare intent stays unknown, and nothing is ever replayed.
    // 按契约的页大小上报所有持久命令尝试；Core 与之合并：有终态就导入，
    // 只有意图则保持未知，任何情况都不重放。
    private void reconcileExecutions(@NotNull JsonRpcConnection owner) {
        List<ExecutionJournal.Entry> entries;
        try {
            entries = journal.recent(0);
        } catch (RuntimeException error) {
            LOG.warn("执行日志读取失败，跳过运行时核对", error);
            return;
        }
        String snapshotId = java.util.UUID.randomUUID().toString();
        int pageSize = 100;
        int pages = Math.max(1, (entries.size() + pageSize - 1) / pageSize);
        for (int page = 0; page < pages; page++) {
            Map<String, Object> params = new HashMap<>();
            params.put("snapshotId", snapshotId);
            params.put("page", page);
            params.put("pages", pages);
            params.put("complete", true);
            List<Map<String, Object>> chunk = new ArrayList<>();
            for (int index = page * pageSize; index < Math.min(entries.size(), (page + 1) * pageSize); index++) {
                ExecutionJournal.Entry entry = entries.get(index);
                Map<String, Object> item = new HashMap<>();
                item.put("invocationId", entry.invocationId());
                item.put("taskId", entry.taskId());
                item.put("state", entry.state());
                if (entry.exitCode() != null) {
                    item.put("exitCode", entry.exitCode());
                }
                if (!entry.changeRefs().isEmpty()) {
                    item.put("changeRefs", entry.changeRefs());
                }
                chunk.add(item);
            }
            params.put("entries", chunk);
            final int currentPage = page;
            final int totalPages = pages;
            owner.request("runtime/reconcile", params).thenAccept(response -> {
                if (!response.has("ok") || !response.get("ok").getAsBoolean()) {
                    return;
                }
                JsonElement result = response.get("result");
                if (currentPage == totalPages - 1 && result != null && result.isJsonObject()) {
                    notifyReconciled(result.getAsJsonObject());
                }
            }).exceptionally(error -> {
                LOG.warn("运行时核对失败；未决执行记录保持未知", error);
                return null;
            });
        }
    }

    private void notifyReconciled(JsonObject result) {
        JsonObject event = new JsonObject();
        event.addProperty("method", "runtime/reconciled");
        JsonObject params = new JsonObject();
        params.add("result", result.deepCopy());
        event.add("params", params);
        Consumer<JsonObject> handler = messageHandler;
        if (handler != null) {
            try {
                handler.accept(event);
            } catch (RuntimeException error) {
                LOG.warn("reconcile listener failed", error);
            }
        }
    }

    // IDE message locale (language packs), falling back to the JVM default on older builds.
    // 界面语言取自 IDE 的消息语言（语言包），旧版本回退到 JVM 默认值。
    private static String uiLocale() {
        try {
            Locale locale = DynamicBundle.getLocale();
            if (locale != null) {
                return locale.toLanguageTag();
            }
        } catch (Throwable ignored) {
            // No message-locale API on this IDE; the JVM default is close enough.
            // 该 IDE 没有消息语言 API，使用 JVM 默认值即可。
        }
        return Locale.getDefault().toLanguageTag();
    }

    private static List<String> splitAllowlist(String text) {
        List<String> entries = new ArrayList<>();
        if (text == null) {
            return entries;
        }
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                entries.add(trimmed);
            }
        }
        return entries;
    }

    // Parse the verification profiles typed in the settings page (JSON array).
    // 解析设置页填写的验证档案（JSON 数组）。
    private static Object parseVerificationProfiles(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonElement element = JsonParser.parseString(json);
            if (element.isJsonArray()) {
                return element;
            }
        } catch (RuntimeException e) {
            LOG.warn("ignored invalid verification profile JSON", e);
        }
        return null;
    }

    // Parse the MCP server JSON typed in the settings page (array or name map).
    // 解析设置页填写的 MCP 服务 JSON（数组或 name 映射两种形态）。
    private static Object parseMcpServers(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonElement element = JsonParser.parseString(json);
            if (element.isJsonArray() || element.isJsonObject()) {
                return element;
            }
        } catch (RuntimeException e) {
            LOG.warn("ignored invalid MCP config JSON", e);
        }
        return null;
    }

    @Override
    public void dispose() {
        disposed = true;
        messageHandler = null;
        reviewListener = null;
        restart();
        toolDispatcher.dispose();
    }
}
