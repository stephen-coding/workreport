package com.workreport.agent.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.workreport.agent.rpc.JsonRpcConnection;
import com.workreport.agent.changes.ChangeReview;
import com.workreport.agent.changes.ChangeSummary;
import com.workreport.agent.changes.ChangeModel;
import com.workreport.agent.changes.ChangeModel.ChangeException;
import com.workreport.agent.changes.ChangeModel.FileChange;
import com.workreport.agent.changes.ChangeModel.Manifest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

// Routes tool/invoke notifications to the concrete tool implementations and
// answers the Core with a tool/result request.
// 将 tool/invoke 通知路由到具体工具实现，并把结果以 tool/result 请求回传 Core。
public final class ToolDispatcher {

    private static final Logger LOG = Logger.getInstance(ToolDispatcher.class);

    // Tools that mutate files; they take turns across parallel sessions.
    // 会改文件的工具；并行会话之间需要排队。
    private static final Set<String> WRITE_TOOLS =
            Set.of("write_file", "edit_file", "delete_file", "revert_file");
    // Writes that honour the edit review mode; deletes and reverts keep their own confirmation.
    // 受编辑模式控制的两个写工具；删除与回退各自保留确认。
    private static final Set<String> REVIEWABLE_WRITES = Set.of("write_file", "edit_file");

    private final ToolExecutionQueue executions = new ToolExecutionQueue();
    private volatile java.util.function.BiConsumer<String, JsonRpcConnection> reviewSync = (session, connection) -> {};
    public void setReviewSync(java.util.function.BiConsumer<String, JsonRpcConnection> sync) { reviewSync = sync; }
    // Until the Core's hello lists change-review-v1, writes stay in the preview path: an old Core
    // never records a reviewable change, so landing silently would leave nothing to undo.
    // 在 Core 的 hello 声明 change-review-v1 之前保持写入前预览：旧 Core 不记账本，
    // 静默落盘后就再无东西可撤销。
    private volatile boolean reviewSupported;
    public void setReviewSupported(boolean supported) { reviewSupported = supported; }
    public boolean isReviewSupported() { return reviewSupported; }
    public boolean hasPending(String sessionId) { return executions.hasPending(sessionId); }
    private static final Set<String> READ_ONLY = Set.of("read_file", "list_dir", "search_code",
            "git_log", "git_diff", "diagnostics", "code_navigation");
    private final FileTools fileTools;
    private final SearchTools searchTools;
    private final GitTools gitTools;
    private final EditTools editTools;
    private final CommandTools commandTools;
    private final DiagnosticsTools diagnosticsTools;
    private final NavigationTools navigationTools;

    public ToolDispatcher(Project project, java.nio.file.Path dataDir, ExecutionJournal journal) {
        this.fileTools = new FileTools(project);
        this.searchTools = new SearchTools(project, fileTools);
        this.gitTools = new GitTools(project);
        this.editTools = new EditTools(project, fileTools, dataDir);
        this.fileTools.setEditTools(editTools);
        this.commandTools = new CommandTools(project, fileTools, journal);
        this.diagnosticsTools = new DiagnosticsTools(project, fileTools);
        this.navigationTools = new NavigationTools(project, fileTools);
    }

    public void onToolInvoke(JsonObject params, JsonRpcConnection connection) {
        onToolInvoke(params, connection, "会话", null);
    }

    // sessionLabel identifies the owning chat tab, notice reports queueing to that tab.
    // sessionLabel 标识发起会话（用于排队提示），notice 把排队信息写回该会话的对话区。
    public void onToolInvoke(JsonObject params, JsonRpcConnection connection,
                             String sessionLabel, Consumer<String> notice) {
        String toolCallId = params.has("toolCallId") ? params.get("toolCallId").getAsString() : "";
        String toolName = params.has("toolName") ? params.get("toolName").getAsString() : "";
        String permission = params.has("permission") ? params.get("permission").getAsString() : "auto";
        JsonObject args = params.has("params") && params.get("params").isJsonObject()
                ? params.getAsJsonObject("params")
                : new JsonObject();

        // Tool execution is blocking -> run on the pooled thread, never on EDT.
        // 工具执行是阻塞操作 -> 放到后台线程池，绝不在 EDT 上执行。
        // The edit review mode decides who confirms a write: after_apply lands it and lets the
        // change ledger offer Diff/Keep/Undo, before_apply keeps the preview card. A Core that
        // does not advertise change-review-v1, or a deny verdict, always wins.
        // 写入确认由编辑审阅模式决定：after_apply 先落盘并由账本提供 Diff/保留/撤销，
        // before_apply 保留预览卡；Core 未声明该能力或权限被拒时一律以确认优先。
        String editReviewMode = text(params, "editReviewMode");
        boolean needsApproval = needsApproval(toolName, permission, editReviewMode);
        String label = sessionLabel == null || sessionLabel.isBlank() ? "会话" : sessionLabel;
        // Idea log side of the tool round trip: the Core writes the other half, so a call that
        // never returns can be traced to the side that dropped it.
        // 工具往返的 IDE 侧日志：Core 记另一半，调用没回来时能判断断在哪一侧。
        LOG.info("tool/invoke " + toolName + " id=" + toolCallId + " permission=" + permission
                + " approval=" + needsApproval + " session=" + label);
        String taskId = text(params, "taskId");
        String invocationId = text(params, "invocationId");
        String key = invocationId.isEmpty() ? toolCallId : invocationId;
        Map<String, Object> identity = new HashMap<>();
        identity.put("taskId", taskId);
        identity.put("toolCallId", toolCallId);
        if (!invocationId.isEmpty()) { identity.put("invocationId", invocationId); }
        if (key.isEmpty()) {
            identity.put("ok", false);
            identity.put("error", "缺少工具调用 ID");
            identity.put("state", "not_executed");
            identity.put("errorCode", "PROTOCOL_ERROR");
            send(connection, "tool/result", identity);
            return;
        }
        double seconds = params.has("executionTimeoutSec") ? params.get("executionTimeoutSec").getAsDouble()
                : ("run_command".equals(toolName) ? 120 : 30);
        if (!Double.isFinite(seconds)) { seconds = 30; }
        String requestFingerprint = fingerprint(params);
        ToolExecutionContext context = new ToolExecutionContext(text(params, "sessionId"), taskId,
                text(params, "agentId"), key, seconds, stage -> {
                    if (!invocationId.isEmpty()) {
                        Map<String, Object> progress = new HashMap<>(identity);
                        progress.put("stage", stage);
                        send(connection, "tool/progress", progress);
                    }
                }, invocationId.isEmpty() ? java.util.UUID.randomUUID().toString() : invocationId,
                toolCallId.isEmpty() ? key : toolCallId, requestFingerprint);
        JsonObject frozenArgs = args.deepCopy();
        // The Core's normalized command decision travels next to the model's own
        // arguments; it is what the policy approved, so it wins.
        // Core 归一化后的命令决定与模型原始参数并列下发；被批准的是前者，因此以它为准。
        JsonObject execution = params.has("execution") && params.get("execution").isJsonObject()
                ? params.getAsJsonObject("execution").deepCopy() : null;
        executions.submit(connection, requestFingerprint, context, READ_ONLY.contains(toolName), () -> {
            if ("deny".equals(permission)) {
                return ToolResult.fail("PERMISSION_DENIED", "not_executed", "操作被权限策略拒绝。");
            }
            return dispatch(toolName, frozenArgs, execution, needsApproval);
        }).thenAccept(outcome -> {
            ToolResult result = outcome.result();
            Map<String, Object> payload = new HashMap<>(identity);
            payload.put("ok", result.ok());
            payload.put("result", result.content());
            payload.put("error", result.error());
            payload.put("state", outcome.state());
            payload.put("errorCode", outcome.errorCode());
            payload.put("changeRefs", outcome.changeRefs());
            // Structured check facts only exist when the host observed the run;
            // prose never travels in this field.
            // 结构化检查事实只在宿主观测到运行时才存在；这个字段不携带叙述性描述。
            if (result.verification() != null) {
                payload.put("verification", result.verification());
            }
            send(connection, "tool/result", payload);
            if (WRITE_TOOLS.contains(toolName) && !text(params, "sessionId").isEmpty()) {
                reviewSync.accept(context.sessionId, connection);
            }
        });
    }

    public java.util.concurrent.CompletableFuture<ChangeSummary.Summary> reviewSummary(String sessionId) {
        return executions.submitLocal(() -> {
            var service = editTools.changeService();
            service.ready();
            // 摘要读取同时是恢复入口：只核对中断审阅动作已记录的提交，未开始的目标不续写。
            ChangeReview.reconcileInterrupted(service);
            return ChangeSummary.from(service.journal().store().load(), sessionId);
        });
    }

    public java.util.concurrent.CompletableFuture<ChangeReview.Result> reviewChanges(
            ChangeReview.Request request, java.util.function.Predicate<String> sessionBusy) {
        return reviewChanges(request, sessionBusy, path -> false);
    }
    public java.util.concurrent.CompletableFuture<ChangeReview.Result> reviewChanges(
            ChangeReview.Request request, java.util.function.Predicate<String> sessionBusy, ChangeReview.Confirmation confirmCurrent) {
        try {
            return new ChangeReview<>(editTools.changeService(), executions::submitLocal,
                    session -> executions.isClosed() || sessionBusy.test(session) || executions.hasPending(session), confirmCurrent).apply(request);
        } catch (java.io.IOException error) { return java.util.concurrent.CompletableFuture.failedFuture(error); }
    }

    // Read-only pair for the diff viewer; a conflict row also carries the file's current bytes so
    // the viewer can compare "agent wrote" against "what is on disk now".
    // 只读取的差异快照；冲突行额外带上当前文件字节，便于对比“Agent 写入”与“磁盘现状”。
    public record DiffSnapshots(String path, String kind, String status, byte[] before, byte[] after,
                                byte[] current) {}

    public java.util.concurrent.CompletableFuture<DiffSnapshots> changeDiff(String sessionId, String changeId) {
        return executions.submitLocal(() -> {
            var service = editTools.changeService();
            service.ready();
            var store = service.journal().store();
            Manifest manifest = store.load();
            FileChange change = manifest.changes.stream().filter(item -> item.id.equals(changeId))
                    .findFirst().orElseThrow(() -> new ChangeException("INVALID_ARGUMENT", "找不到该变更记录。"));
            // Session ownership is re-checked here: the change id comes from the webview/UI layer,
            // so a stale tab must not be able to read another session's blobs.
            // 会话归属在这里再校一次：changeId 来自 UI，旧标签页不得读到其它会话的快照。
            boolean owned = manifest.changeSets.stream()
                    .anyMatch(set -> set.id.equals(change.changeSetId) && set.sessionId.equals(sessionId));
            if (!owned) {
                throw new ChangeException("PERMISSION_DENIED", "该变更不属于当前会话。");
            }
            byte[] current = null;
            boolean uncertain = "conflict".equals(change.status) || manifest.operations.stream()
                    .anyMatch(op -> op.changeId.equals(change.id) && ChangeModel.unsettled(op));
            if (uncertain) {
                try {
                    current = service.capture(change.path).version().bytes();
                } catch (java.io.IOException | RuntimeException ignored) {
                    // File gone or unreadable: fall back to the recorded pair.
                    // 文件已丢失或读不到：退回已记录的前后快照。
                }
            }
            return new DiffSnapshots(change.path, change.kind, change.status,
                    store.bytes(change.before), store.bytes(change.after), current);
        });
    }

    public void cancel(JsonObject params, JsonRpcConnection connection) {
        executions.cancel(connection, text(params, "taskId"), text(params, "invocationId"));
    }

    public void disconnect(JsonRpcConnection connection) { executions.disconnect(connection); }
    public void dispose() { executions.close(); }

    private static String text(JsonObject object, String name) {
        return object.has(name) && !object.get(name).isJsonNull() ? object.get(name).getAsString() : "";
    }

    private static void send(JsonRpcConnection connection, String method, Map<String, Object> payload) {
        try {
            if ("tool/result".equals(method)) {
                // 旧 Core 仅处理带请求 ID 的工具结果；新 Core 同样支持该格式。
                connection.request(method, payload).exceptionally(error -> {
                    LOG.warn("工具结果确认失败", error);
                    return null;
                });
            } else { connection.notify(method, payload); }
        } catch (RuntimeException error) { LOG.warn("工具执行消息发送失败: " + method, error); }
    }

    private static String fingerprint(JsonObject request) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical(request).toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private static JsonElement canonical(JsonElement value) {
        if (value.isJsonObject()) {
            JsonObject sorted = new JsonObject();
            Map<String, JsonElement> members = new TreeMap<>();
            value.getAsJsonObject().entrySet().forEach(entry -> members.put(entry.getKey(), entry.getValue()));
            members.forEach((key, item) -> sorted.add(key, canonical(item)));
            return sorted;
        }
        if (value.isJsonArray()) {
            JsonArray array = new JsonArray();
            value.getAsJsonArray().forEach(item -> array.add(canonical(item)));
            return array;
        }
        return value;
    }

    private boolean needsApproval(String toolName, String permission, String editReviewMode) {
        if ("delete_file".equals(toolName) || !"auto".equals(permission)) {
            return true;
        }
        // after_apply only skips the card when the Core can record the change for Undo.
        // after_apply 只有在 Core 能记录可撤销的变更时才跳过预览卡。
        return REVIEWABLE_WRITES.contains(toolName)
                && !("after_apply".equals(editReviewMode) && reviewSupported);
    }

    private ToolResult dispatch(String toolName, JsonObject args, JsonObject execution,
                                boolean needsApproval) {
        switch (toolName) {
            case "read_file":
                return fileTools.readFile(args);
            case "list_dir":
                return fileTools.listDir(args);
            case "search_code":
                return searchTools.searchCode(args);
            case "code_navigation":
                return navigationTools.navigate(args);
            case "git_log":
                return gitTools.log(args);
            case "git_diff":
                return gitTools.diff(args);
            case "write_file":
                return editTools.writeFile(args, needsApproval);
            case "edit_file":
                return editTools.editFile(args, needsApproval);
            case "delete_file":
                return editTools.deleteFile(args, needsApproval);
            case "revert_file":
                return editTools.revertFile(args);
            case "run_command":
                return commandTools.runCommand(args, execution, needsApproval);
            case "diagnostics":
                return diagnosticsTools.diagnostics(args);
            default:
                LOG.warn("unknown tool requested by core: " + toolName);
                return ToolResult.fail("未知工具: " + toolName);
        }
    }
}
