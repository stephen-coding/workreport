package com.workreport.agent.tools;

import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import com.workreport.agent.changes.ChangeExecutor;
import com.workreport.agent.changes.ChangeJournal;
import com.workreport.agent.changes.ChangeStore;
import com.workreport.agent.changes.SafeFiles;
import static com.workreport.agent.changes.ChangeJournal.*;
import static com.workreport.agent.changes.ChangeModel.*;
import com.workreport.agent.ui.DiffConfirmCard;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.util.Locale;
import java.nio.file.Path;

// write_file / edit_file / delete_file / revert_file implementations.
// Every mutation captures a snapshot first so revert_file can undo it.
// write_file / edit_file / delete_file / revert_file 实现；
// 所有写操作先做快照，支持 revert_file 回退。
public final class EditTools {

    private final Project project;
    private final FileTools fileTools;
    private final Path dataDir;
    private ChangeExecutor<IdeChangeFiles.Ticket> changes;

    public EditTools(Project project, FileTools fileTools, Path dataDir) {
        this.project = project;
        this.fileTools = fileTools;
        this.dataDir = dataDir;
    }

    public synchronized ChangeExecutor<IdeChangeFiles.Ticket> changeService() throws IOException {
        if (changes == null) {
            Path root = fileTools.projectRoot();
            if (root == null) { throw new ChangeException("UNSAFE_PATH", "项目根目录无效。"); }
            SafeFiles files = new SafeFiles(root);
            String identity = files.root().toString();
            if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) { identity = identity.toLowerCase(Locale.ROOT); }
            changes = new ChangeExecutor<>(files, new ChangeJournal(new ChangeStore(dataDir, identity)), new IdeChangeFiles(project, files));
        }
        return changes;
    }

    public FileText.Decoded read(String path) throws IOException {
        var service = changeService(); var file = service.capture(path);
        if (file.version().bytes() == null) { throw new ChangeException("FILE_NOT_FOUND", "文件不存在。"); }
        FileText.Decoded decoded = FileText.decodeForEdit(file.version().bytes());
        ToolExecutionContext context = context(); context.check();
        service.remember(context.taskId, context.agentId, file);
        return decoded;
    }

    public ToolResult writeFile(JsonObject args, boolean needsApproval) {
        return changeFile("write_file", args, needsApproval);
    }

    public ToolResult editFile(JsonObject args, boolean needsApproval) {
        return changeFile("edit_file", args, needsApproval);
    }

    public ToolResult deleteFile(JsonObject args, boolean needsApproval) {
        return changeFile("delete_file", args, true);
    }

    public ToolResult revertFile(JsonObject args) {
        return changeFile("revert_file", args, false);
    }

    private ToolResult changeFile(String toolName, JsonObject args, boolean needsApproval) {
        ToolExecutionContext context = context();
        try {
            var service = changeService();
            EditOperation replay = service.replay(context.persistentId, context.fingerprint, context.sessionId,
                    operation -> record(operation, context));
            if (replay != null) { context.markCommitted(); return result(replay, context); }
            var captured = service.capture(required(args, "path"));
            FileVersion before = captured.version();
            FileText.Decoded original = before.bytes() == null ? null : FileText.decodeForEdit(before.bytes());
            if (original != null) {
                before = new FileVersion(before.bytes(), original.charsetName(), original.bomHex(), before.attributes());
                captured = new ChangeExecutor.Captured<>(captured.path(), before, captured.document());
            }
            EditRequest request = new EditRequest(context.persistentId, context.fingerprint, context.sessionId, context.agentId,
                    context.taskId, context.toolCallId, toolName, captured.path().path(), captured.path().pathKey());
            FileVersion after;
            if (toolName.equals("revert_file")) {
                var restore = service.restoreRequest(request, "revert", null, null);
                request = restore.request(); after = restore.after();
            } else {
                service.checkRead(context.taskId, context.agentId, captured, args.has("expected_hash") ? required(args, "expected_hash") : null);
                if (!toolName.equals("write_file") && original == null) { throw new ChangeException("FILE_NOT_FOUND", "文件不存在。"); }
                String oldContent = original == null ? "" : original.text();
                String content;
                if (toolName.equals("delete_file")) { content = ""; after = new FileVersion(null); }
                else {
                    if (toolName.equals("write_file")) { content = required(args, "content"); }
                    else {
                        String old = required(args, "old_string"), replacement = required(args, "new_string");
                        boolean all = args.has("replace_all") && args.get("replace_all").getAsBoolean();
                        int first = oldContent.indexOf(old);
                        if (old.isEmpty() || first < 0 || (!all && oldContent.indexOf(old, first + 1) >= 0)) {
                            throw new ChangeException("EDIT_MATCH_FAILED", "原文不存在或匹配多处，请重新读取并提供唯一上下文。");
                        }
                        content = all ? oldContent.replace(old, replacement) : oldContent.substring(0, first) + replacement + oldContent.substring(first + old.length());
                    }
                    after = new FileVersion(FileText.encodeForEdit(content, original), original == null ? "UTF-8" : original.charsetName(),
                            original == null ? "" : original.bomHex(), before.attributes());
                }
                if (needsApproval && !DiffConfirmCard.confirm(project, captured.path().absolute(), oldContent, content)) {
                    return ToolResult.fail("PERMISSION_DENIED", "not_executed", "用户拒绝，未写入文件。");
                }
            }
            context.running();
            EditOperation operation = service.apply(request, captured, after, new ChangeExecutor.Control() {
                public void check() { context.check(); }
                public void committed() { context.markCommitted(); }
                public void prepared(EditOperation operation) { record(operation, context); }
            });
            return result(operation, context);
        } catch (ChangeException error) {
            return ToolResult.fail(error.code, context.committed() || error.code.equals("TOOL_RESULT_UNKNOWN") ? "unknown" : "failed", error.getMessage());
        } catch (CharacterCodingException error) {
            return ToolResult.fail("UNENCODABLE_TEXT", "failed", "文本无法按原编码无损写入。");
        } catch (IOException error) {
            return ToolResult.fail(context.committed() ? "TOOL_RESULT_UNKNOWN" : "FILE_IO_ERROR", context.committed() ? "unknown" : "failed", error.getMessage());
        }
    }

    private void record(EditOperation operation, ToolExecutionContext context) {
        if (!context.changeRefs.contains(operation.changeId)) { context.changeRefs.add(operation.changeId); }
    }
    private ToolResult result(EditOperation operation, ToolExecutionContext context) {
        record(operation, context);
        return ToolResult.ok("已完成 " + operation.toolName + ": " + operation.path + "（已记录可恢复变更）");
    }
    private ToolExecutionContext context() {
        ToolExecutionContext context = ToolExecutionContext.current();
        if (context == null) { throw new IllegalStateException("文件操作必须通过项目执行队列。"); }
        return context;
    }
    private String required(JsonObject args, String name) throws ChangeException {
        if (!args.has(name) || !args.get(name).isJsonPrimitive() || !args.getAsJsonPrimitive(name).isString()) {
            throw new ChangeException("INVALID_ARGUMENT", "缺少文本参数 " + name);
        }
        return args.get(name).getAsString();
    }

}
