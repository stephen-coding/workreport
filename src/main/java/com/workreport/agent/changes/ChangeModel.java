package com.workreport.agent.changes;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 与 TypeScript 共用 changes-v1 JSON 契约，不依赖 IDE。 */
public final class ChangeModel {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024;
    public static final long MAX_STORE_BYTES = 256L * 1024 * 1024;
    public static final long RETENTION_MS = 14L * 24 * 60 * 60 * 1000;
    static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private ChangeModel() {}

    public static final class ChangeException extends IOException {
        public final String code;
        public ChangeException(String code, String message) { super(code + ": " + message); this.code = code; }
    }
    public static final class FileState {
        public boolean exists;
        public String sha256, blobRef, charset;
        public long byteLength;
        public String bom = "";
        public Map<String, String> attributes = new LinkedHashMap<>();
    }
    public static final class ChangeSet {
        public int schemaVersion = SCHEMA_VERSION;
        public String id, sessionId, projectRootIdentity;
        public long revision, createdAt, updatedAt;
        public Long closedAt;
    }
    public static final class FileChange {
        public String id, changeSetId, path, pathKey, kind, status, lastTaskId, conflictReason;
        public FileState before, after;
        public List<String> operationIds = new ArrayList<>(), taskIds = new ArrayList<>(), agentIds = new ArrayList<>();
        public Long addedLines, deletedLines;
        public long revision, updatedAt;
    }
    public static final class EditOperation {
        public String invocationId, fingerprint, changeId, changeSetId, path, pathKey;
        public String agentId, toolCallId, toolName, taskId, action, revertsOperationId, status, resolvedBy;
        public FileState before, after, observed;
        public long preparedAt;
        public Long committedAt;
    }
    public static final class ReviewItem {
        public String changeId, invocationId, state, errorCode;
        public long revision;
    }
    public static final class ReviewAction {
        public String actionId, fingerprint, sessionId, changeSetId, action, changeId;
        public long revision, createdAt;
        public Long completedAt;
        public List<ReviewItem> items = new ArrayList<>();
    }
    public static final class Manifest {
        public int schemaVersion = SCHEMA_VERSION;
        public String projectRootIdentity;
        public long revision;
        public List<ChangeSet> changeSets = new ArrayList<>();
        public List<FileChange> changes = new ArrayList<>();
        public List<EditOperation> operations = new ArrayList<>();
        public List<ReviewAction> reviewActions = new ArrayList<>();
    }

    public static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    public static FileState snapshot(byte[] bytes) throws ChangeException { return snapshot(bytes, null, "", Map.of()); }
    public static FileState snapshot(byte[] bytes, String charset, String bom, Map<String, String> attributes) throws ChangeException {
        if (bytes != null && bytes.length > MAX_SNAPSHOT_BYTES) {
            throw new ChangeException("SNAPSHOT_TOO_LARGE", "文件快照超过 4 MiB，未执行写入。");
        }
        FileState state = new FileState();
        state.exists = bytes != null;
        if (bytes != null) {
            state.sha256 = hash(bytes); state.blobRef = state.sha256; state.byteLength = bytes.length;
            state.charset = charset; state.bom = bom; state.attributes = new LinkedHashMap<>(attributes);
        }
        return state;
    }
    public static boolean sameContent(FileState a, FileState b) {
        return a.exists == b.exists && Objects.equals(a.sha256, b.sha256) && a.byteLength == b.byteLength;
    }
    public static boolean unresolved(FileChange change) { return Set.of("pending", "conflict").contains(change.status); }
    public static boolean unsettled(EditOperation op) {
        return op.status.equals("prepared") || (op.status.equals("recovery_conflict") && op.resolvedBy == null);
    }
    public static List<FileState> allStates(Manifest manifest) {
        List<FileState> states = new ArrayList<>();
        for (FileChange c : manifest.changes) { states.add(c.before); states.add(c.after); }
        for (EditOperation op : manifest.operations) {
            states.add(op.before); states.add(op.after);
            if (op.observed != null) { states.add(op.observed); }
        }
        return states;
    }
    public static Manifest emptyManifest(String root) {
        Manifest manifest = new Manifest(); manifest.projectRootIdentity = root; return manifest;
    }
    public static Manifest copy(Manifest manifest) { return JSON.fromJson(JSON.toJson(manifest), Manifest.class); }
    public static Manifest parse(String json, String root) throws ChangeException {
        try {
            JsonElement element = JsonParser.parseString(json);
            validateShape(element);
            Manifest manifest = JSON.fromJson(element, Manifest.class);
            validate(manifest, root);
            return manifest;
        } catch (RuntimeException error) { throw corrupt(); }
    }
    public static void validate(Manifest m, String root) throws ChangeException {
        try {
            validateShape(JSON.toJsonTree(m));
            require(m.schemaVersion == SCHEMA_VERSION && Objects.equals(m.projectRootIdentity, root) && !root.isEmpty());
            Map<String, ChangeSet> sets = new HashMap<>();
            Set<String> sessions = new HashSet<>();
            for (ChangeSet s : m.changeSets) {
                require(s.schemaVersion == SCHEMA_VERSION && Objects.equals(s.projectRootIdentity, root)
                        && !sets.containsKey(s.id) && s.revision <= m.revision && s.updatedAt >= s.createdAt
                        && (s.closedAt == null || s.closedAt >= s.createdAt));
                if (s.closedAt == null) { require(sessions.add(s.sessionId)); }
                sets.put(s.id, s);
            }
            Map<String, FileChange> changes = new HashMap<>();
            Set<String> owners = new HashSet<>();
            for (FileChange c : m.changes) {
                require(!changes.containsKey(c.id) && sets.containsKey(c.changeSetId)
                        && validPath(c.path) && validPath(c.pathKey) && c.revision <= m.revision
                        && Set.of("created", "modified", "deleted").contains(c.kind)
                        && Set.of("pending", "kept", "undone", "conflict", "net_zero").contains(c.status));
                validateState(c.before); validateState(c.after);
                if (unresolved(c)) { require(owners.add(c.pathKey) && sets.get(c.changeSetId).closedAt == null); }
                changes.put(c.id, c);
            }
            Map<String, EditOperation> operations = new HashMap<>();
            for (EditOperation op : m.operations) {
                FileChange c = changes.get(op.changeId);
                require(!operations.containsKey(op.invocationId) && op.fingerprint.matches("[a-f0-9]{64}") && c != null
                        && c.changeSetId.equals(op.changeSetId) && c.path.equals(op.path) && c.pathKey.equals(op.pathKey)
                        && Set.of("edit", "undo", "revert", "keep", "keep_current").contains(op.action)
                        && Set.of("prepared", "applied", "aborted", "recovery_conflict").contains(op.status)
                        && (op.committedAt == null || op.committedAt >= op.preparedAt)
                        && (!op.status.equals("applied") || op.committedAt != null));
                validateState(op.before); validateState(op.after);
                if (op.observed != null) { validateState(op.observed); }
                if (unsettled(op)) { require(sets.get(op.changeSetId).closedAt == null); }
                if (op.action.equals("keep_current")) { require(op.status.equals("applied") && sameContent(op.before, op.after)); }
                operations.put(op.invocationId, op);
            }
            for (FileChange c : m.changes) {
                for (String id : c.operationIds) { require(operations.containsKey(id) && operations.get(id).changeId.equals(c.id)); }
            }
            Set<String> actionIds = new HashSet<>(), reviewInvocations = new HashSet<>();
            for (ReviewAction action : m.reviewActions) {
                ChangeSet set = sets.get(action.changeSetId);
                require(actionIds.add(action.actionId) && action.fingerprint.matches("[a-f0-9]{64}") && set != null
                        && set.sessionId.equals(action.sessionId) && action.revision <= m.revision
                        && Set.of("keep", "undo", "keep_current").contains(action.action) && !action.items.isEmpty()
                        && (action.completedAt == null || action.completedAt >= action.createdAt));
                Set<String> targets = new HashSet<>();
                for (ReviewItem item : action.items) {
                    FileChange change = changes.get(item.changeId);
                    require(change != null && change.changeSetId.equals(action.changeSetId) && targets.add(item.changeId)
                            && item.revision <= action.revision && reviewInvocations.add(item.invocationId)
                            && Set.of("waiting", "succeeded", "conflict", "failed").contains(item.state)
                            && (Set.of("waiting", "succeeded").contains(item.state) ? item.errorCode == null : item.errorCode != null)
                            && (action.completedAt == null || !item.state.equals("waiting")));
                    EditOperation op = operations.get(item.invocationId);
                    require(op == null || (op.changeId.equals(item.changeId) && op.action.equals(action.action) && op.fingerprint.equals(action.fingerprint)));
                    require(!item.state.equals("succeeded") || (op != null && op.status.equals("applied")));
                }
                require(!action.action.equals("keep_current") || action.changeId != null);
                require(action.changeId == null || (action.items.size() == 1 && action.items.getFirst().changeId.equals(action.changeId)));
            }
            for (EditOperation op : m.operations) {
                if (op.resolvedBy != null) {
                    EditOperation resolution = operations.get(op.resolvedBy);
                    require(op.status.equals("recovery_conflict") && resolution != null && resolution.action.equals("keep_current")
                            && resolution.status.equals("applied") && resolution.changeId.equals(op.changeId) && changes.get(op.changeId).status.equals("kept"));
                }
                require(changes.get(op.changeId).operationIds.contains(op.invocationId));
                if (op.revertsOperationId != null) {
                    EditOperation target = operations.get(op.revertsOperationId);
                    require(target != null && target.changeId.equals(op.changeId) && target.status.equals("applied"));
                }
            }
        } catch (RuntimeException error) { throw corrupt(); }
    }
    private static void validateState(FileState s) throws ChangeException {
        require(s.byteLength <= MAX_SNAPSHOT_BYTES);
        if (s.exists) { require(s.sha256 != null && s.sha256.matches("[a-f0-9]{64}") && s.sha256.equals(s.blobRef)); }
        else { require(s.sha256 == null && s.blobRef == null && s.byteLength == 0 && s.charset == null && s.bom.isEmpty() && s.attributes.isEmpty()); }
    }
    public static boolean validPath(String path) {
        if (path == null || path.isEmpty() || path.contains("\\") || path.matches(".*[\\x00-\\x1f:].*")) { return false; }
        for (String part : path.split("/", -1)) { if (part.isEmpty() || part.equals(".") || part.equals("..")) { return false; } }
        return true;
    }

    // 在反序列化之前检查字段存在性和 JSON 类型，防止 Gson 将缺失数值默认为 0。
    private static void validateShape(JsonElement element) throws ChangeException {
        require(element != null && element.isJsonObject());
        JsonObject m = element.getAsJsonObject();
        numbers(m, false, "schemaVersion", "revision"); strings(m, false, false, "projectRootIdentity");
        for (JsonElement item : array(m, "changeSets")) {
            JsonObject s = obj(item);
            numbers(s, false, "schemaVersion", "revision", "createdAt", "updatedAt"); numbers(s, true, "closedAt");
            strings(s, false, false, "id", "sessionId", "projectRootIdentity");
        }
        for (JsonElement item : array(m, "changes")) {
            JsonObject c = obj(item);
            strings(c, false, false, "id", "changeSetId", "path", "pathKey", "kind", "status");
            strings(c, false, true, "lastTaskId"); strings(c, true, false, "conflictReason");
            numbers(c, false, "revision", "updatedAt"); numbers(c, true, "addedLines", "deletedLines");
            stringArray(c, "operationIds"); stringArray(c, "taskIds"); stringArray(c, "agentIds");
            stateShape(c.get("before")); stateShape(c.get("after"));
        }
        for (JsonElement item : array(m, "operations")) {
            JsonObject op = obj(item);
            strings(op, false, false, "invocationId", "fingerprint", "changeId", "changeSetId", "path", "pathKey",
                    "agentId", "toolName", "taskId", "action", "status");
            strings(op, false, true, "toolCallId"); strings(op, true, false, "revertsOperationId");
            if (op.has("resolvedBy")) { strings(op, true, false, "resolvedBy"); }
            numbers(op, false, "preparedAt"); numbers(op, true, "committedAt");
            stateShape(op.get("before")); stateShape(op.get("after"));
            require(op.has("observed"));
            if (!op.get("observed").isJsonNull()) { stateShape(op.get("observed")); }
        }
        if (m.has("reviewActions")) {
            for (JsonElement item : array(m, "reviewActions")) {
                JsonObject action = obj(item);
                strings(action, false, false, "actionId", "fingerprint", "sessionId", "changeSetId", "action");
                strings(action, true, false, "changeId"); numbers(action, false, "revision", "createdAt");
                numbers(action, true, "completedAt");
                for (JsonElement target : array(action, "items")) {
                    JsonObject entry = obj(target);
                    strings(entry, false, false, "changeId", "invocationId", "state");
                    strings(entry, true, false, "errorCode"); numbers(entry, false, "revision");
                }
            }
        }
    }
    private static void stateShape(JsonElement element) throws ChangeException {
        JsonObject s = obj(element);
        require(s.has("exists") && s.get("exists").isJsonPrimitive() && s.getAsJsonPrimitive("exists").isBoolean());
        strings(s, true, false, "sha256", "blobRef", "charset"); strings(s, false, true, "bom");
        numbers(s, false, "byteLength");
        JsonObject attrs = obj(s.get("attributes"));
        for (String key : attrs.keySet()) { strings(attrs, false, true, key); }
    }
    private static JsonObject obj(JsonElement value) throws ChangeException {
        require(value != null && value.isJsonObject()); return value.getAsJsonObject();
    }
    private static Iterable<JsonElement> array(JsonObject obj, String name) throws ChangeException {
        require(obj.has(name) && obj.get(name).isJsonArray()); return obj.getAsJsonArray(name);
    }
    private static void stringArray(JsonObject obj, String name) throws ChangeException {
        Set<String> found = new HashSet<>();
        for (JsonElement item : array(obj, name)) {
            require(item.isJsonPrimitive() && item.getAsJsonPrimitive().isString() && !item.getAsString().isEmpty()
                    && found.add(item.getAsString()));
        }
    }
    private static void strings(JsonObject obj, boolean nullable, boolean empty, String... names) throws ChangeException {
        for (String name : names) {
            JsonElement value = obj.get(name);
            require(value != null);
            if (nullable && value.isJsonNull()) { continue; }
            require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() && (empty || !value.getAsString().isEmpty()));
        }
    }
    private static void numbers(JsonObject obj, boolean nullable, String... names) throws ChangeException {
        for (String name : names) {
            JsonElement value = obj.get(name);
            require(value != null);
            if (nullable && value.isJsonNull()) { continue; }
            require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber());
            double n = value.getAsDouble();
            require(Double.isFinite(n) && n >= 0 && n <= 9007199254740991L && n == Math.floor(n));
        }
    }
    private static void require(boolean condition) throws ChangeException { if (!condition) { throw corrupt(); } }
    private static ChangeException corrupt() { return new ChangeException("CORRUPT_MANIFEST", "变更账本结构或引用无效，请保留数据并核对。"); }
}
