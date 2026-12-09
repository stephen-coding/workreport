package com.workreport.agent.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Shell-side durable record of command attempts: what was launched, and what
// the host observed. The Core knows what it *intended*; this journal is the only
// place that knows whether the process actually started and how it ended.
//
// The journal is append-only JSON Lines. A crash between the two records leaves
// an attempt with an intent and no terminal state, and that attempt is reported
// as ``unknown`` — never silently replayed. Records are written before crossing
// the effect boundary, so "no record" can never be read as "did not run".
// Shell 侧的命令尝试记录：启动了什么都记在这里，结束时补上观测结果。
// Core 只知道「打算执行」，进程是否真的起来、怎么结束的只有这里知道。
// 只追加的 JSON Lines；两次写入之间崩溃就留下「有意向、无终态」的记录，
// 该记录一律上报为 unknown，绝不自动重放。
public final class ExecutionJournal {

    private static final Logger LOG = Logger.getInstance(ExecutionJournal.class);

    // Beyond this the file is compacted down to the unresolved attempts; a long
    // session must not grow one JSONL file without bound.
    // 超过这个大小就压缩到只剩未决记录：长会话不能把单个文件写成无限大。
    private static final long MAX_BYTES = 4L * 1024 * 1024;

    public static final String DISPATCHED = "dispatched";
    public static final String UNKNOWN = "unknown";

    // One attempt as the reconciler sees it: identity plus the newest known state.
    // 核对器看到的单条尝试：身份加最新已知状态。
    public record Entry(String invocationId, String taskId, String sessionId, String state,
                        Integer exitCode, List<String> changeRefs, long at) {
    }

    private final Path file;
    private final Object lock = new Object();

    public ExecutionJournal(Path dataDir) {
        this.file = dataDir.resolve("executions-v1").resolve("journal.jsonl");
    }

    public Path file() {
        return file;
    }

    // Written before the process is spawned: from here on an interrupted attempt
    // is visible even if the Shell dies a moment later. Returns false when the
    // record could not be written, and the caller must then refuse to launch:
    // the intent is a precondition, not just evidence.
    // 在启动进程之前写入：此后即使 Shell 立刻崩溃，也能看到这条被中断的尝试。
    // 写不进时返回 false，调用方此时必须拒绝启动：意图是前置条件，不只是证据。
    public boolean intent(ToolExecutionContext context, JsonObject execution) {
        if (context == null) {
            return true;
        }
        JsonObject record = base(context);
        record.addProperty("kind", "intent");
        record.addProperty("state", DISPATCHED);
        if (execution != null) {
            copy(execution, record, "mode");
            copy(execution, record, "executable");
            copy(execution, record, "command");
            copy(execution, record, "cwd");
            copy(execution, record, "requestHash");
            copy(execution, record, "category");
            if (execution.has("args") && execution.get("args").isJsonArray()) {
                record.add("args", execution.getAsJsonArray("args").deepCopy());
            }
            if (execution.has("env") && execution.get("env").isJsonObject()) {
                // Values may carry secrets; only the variable names are recorded.
                // 取值可能含密钥，这里只记变量名。
                JsonArray names = new JsonArray();
                execution.getAsJsonObject("env").keySet().forEach(names::add);
                record.add("envKeys", names);
            }
        }
        return append(record);
    }

    // Terminal observation. ``state`` uses the same vocabulary as tool/result.
    // 终态观测；状态取值与 tool/result 一致。
    public void settle(ToolExecutionContext context, String state, Integer exitCode,
                       List<String> changeRefs) {
        if (context == null || state == null || state.isBlank()) {
            return;
        }
        JsonObject record = base(context);
        record.addProperty("kind", "terminal");
        record.addProperty("state", state);
        if (exitCode != null) {
            record.addProperty("exitCode", exitCode);
        }
        if (changeRefs != null && !changeRefs.isEmpty()) {
            JsonArray refs = new JsonArray();
            changeRefs.forEach(refs::add);
            record.add("changeRefs", refs);
        }
        append(record);
        compactIfNeeded();
    }

    // Attempts with an intent but no terminal record, newest first.
    // 有意向但无终态的记录，最新的在前。
    public List<Entry> unresolved() {
        List<Entry> entries = new ArrayList<>();
        for (Entry entry : readAll()) {
            if (DISPATCHED.equals(entry.state())) {
                entries.add(entry);
            }
        }
        return entries;
    }

    // Every attempt, newest first, for ``runtime/reconcile`` pages.
    // 全部尝试（最新在前），用于 runtime/reconcile 分页上报。
    public List<Entry> recent(int limit) {
        List<Entry> all = readAll();
        List<Entry> newest = new ArrayList<>(all.size());
        for (int index = all.size() - 1; index >= 0; index--) {
            newest.add(all.get(index));
            if (limit > 0 && newest.size() >= limit) {
                break;
            }
        }
        return newest;
    }

    // --------------------------------------------------------------- storage

    private List<Entry> readAll() {
        synchronized (lock) {
            if (!Files.isRegularFile(file)) {
                return List.of();
            }
            List<String> lines;
            try {
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (IOException error) {
                LOG.warn("执行日志读取失败，按空记录处理", error);
                return List.of();
            }
            // Insertion order keeps the first appearance of an attempt, while the
            // later terminal record only updates its state.
            // 保持首次出现顺序，后面的终态记录只更新状态。
            Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
            for (String line : lines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                try {
                    JsonObject record = JsonParser.parseString(line).getAsJsonObject();
                    String id = text(record, "invocationId");
                    if (id.isEmpty()) {
                        continue;
                    }
                    Map<String, Object> item = merged.computeIfAbsent(id, ignored -> {
                        Map<String, Object> created = new LinkedHashMap<>();
                        created.put("invocationId", id);
                        created.put("taskId", text(record, "taskId"));
                        created.put("sessionId", text(record, "sessionId"));
                        created.put("state", DISPATCHED);
                        created.put("exitCode", null);
                        created.put("changeRefs", new ArrayList<String>());
                        created.put("at", record.has("at") ? record.get("at").getAsLong() : 0L);
                        return created;
                    });
                    String state = text(record, "state");
                    if (!state.isEmpty()) {
                        item.put("state", state);
                    }
                    if (record.has("exitCode") && !record.get("exitCode").isJsonNull()) {
                        item.put("exitCode", record.get("exitCode").getAsInt());
                    }
                    if (record.has("changeRefs") && record.get("changeRefs").isJsonArray()) {
                        @SuppressWarnings("unchecked")
                        List<String> refs = (List<String>) item.get("changeRefs");
                        for (JsonElement ref : record.getAsJsonArray("changeRefs")) {
                            if (ref.isJsonPrimitive()) {
                                refs.add(ref.getAsString());
                            }
                        }
                    }
                    item.put("at", record.has("at") ? record.get("at").getAsLong() : item.get("at"));
                } catch (RuntimeException error) {
                    // A corrupt line must not hide the intact ones.
                    // 单行损坏不能让完好的记录一起消失。
                    LOG.debug("跳过损坏的执行日志行", error);
                }
            }
            List<Entry> entries = new ArrayList<>(merged.size());
            for (Map<String, Object> item : merged.values()) {
                @SuppressWarnings("unchecked")
                List<String> refs = (List<String>) item.get("changeRefs");
                entries.add(new Entry((String) item.get("invocationId"), (String) item.get("taskId"),
                        (String) item.get("sessionId"), (String) item.get("state"),
                        (Integer) item.get("exitCode"), List.copyOf(refs), (Long) item.get("at")));
            }
            return entries;
        }
    }

    private boolean append(JsonObject record) {
        synchronized (lock) {
            try {
                Files.createDirectories(file.getParent());
                String line = record.toString();
                Files.writeString(file, line + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return true;
            } catch (IOException error) {
                // R03: an intent that cannot be written means the attempt would be
                // invisible after a crash, so the caller must not start the command.
                // Terminal records stay quiet instead: the command already ran and
                // cannot be undone, and a silent miss becomes ``unknown`` by design.
                // 意图写不进就拒绝启动（否则崩溃后无从核对）；终态写不进只能静默——
                // 命令已经跑完无法撤回，漏写会按设计变成 unknown。
                LOG.warn("执行日志写入失败", error);
                return false;
            }
        }
    }

    // Keeps the newest unresolved attempt of each invocation and drops the rest.
    // 只保留每个调用最新的未决记录，其余丢弃。
    private void compactIfNeeded() {
        synchronized (lock) {
            try {
                if (!Files.isRegularFile(file) || Files.size(file) <= MAX_BYTES) {
                    return;
                }
                List<Entry> keep = unresolved();
                StringBuilder rebuilt = new StringBuilder();
                for (Entry entry : keep) {
                    JsonObject record = new JsonObject();
                    record.addProperty("invocationId", entry.invocationId());
                    record.addProperty("taskId", entry.taskId());
                    record.addProperty("sessionId", entry.sessionId());
                    record.addProperty("kind", "intent");
                    record.addProperty("state", DISPATCHED);
                    record.addProperty("at", entry.at());
                    rebuilt.append(record).append('\n');
                }
                Path temp = file.resolveSibling("journal.jsonl.tmp");
                Files.writeString(temp, rebuilt.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException error) {
                LOG.warn("执行日志压缩失败，保留原文件", error);
            }
        }
    }

    private static JsonObject base(ToolExecutionContext context) {
        JsonObject record = new JsonObject();
        record.addProperty("invocationId", context.invocationId);
        record.addProperty("persistentId", context.persistentId);
        record.addProperty("taskId", context.taskId);
        record.addProperty("sessionId", context.sessionId);
        record.addProperty("at", System.currentTimeMillis());
        return record;
    }

    private static void copy(JsonObject source, JsonObject target, String name) {
        if (source.has(name) && !source.get(name).isJsonNull()) {
            target.add(name, source.get(name).deepCopy());
        }
    }

    private static String text(JsonObject object, String name) {
        return object.has(name) && !object.get(name).isJsonNull() ? object.get(name).getAsString() : "";
    }
}
