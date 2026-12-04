package com.workreport.agent.changes;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.workreport.agent.tools.FileText;
import com.workreport.agent.tools.ToolExecutionQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.workreport.agent.changes.ChangeJournal.*;
import static com.workreport.agent.changes.ChangeModel.*;
import static org.junit.jupiter.api.Assertions.*;

class ChangeExecutorTest {
    @TempDir Path directory;
    private FileVersion version(String text) { return new FileVersion(text == null ? null : text.getBytes(StandardCharsets.UTF_8)); }
    private EditRequest request(String id, String path) { return new EditRequest(id, hash(id.getBytes(StandardCharsets.UTF_8)), "s", "a", "t", "call_0", "write_file", path, path); }
    private static class Control implements ChangeExecutor.Control {
        boolean committed; String changeId; int checks, cancelAt = Integer.MAX_VALUE;
        public void prepared(EditOperation operation) { changeId = operation.changeId; }
        public void check() { if (++checks >= cancelAt) { throw new IllegalStateException("cancelled"); } }
        public void committed() { committed = true; }
    }
    private static class DiskAdapter implements ChangeExecutor.Adapter<Long> {
        int writes; long stamp; boolean dirty, failWrite, changeDocument, corruptDisk;
        Path blockManifest;
        final Set<String> dirtyPaths = new HashSet<>();
        public Long capture(SafeFiles.SafePath path) throws IOException { check(path, stamp); return stamp; }
        public void check(SafeFiles.SafePath path, Long ticket) throws IOException {
            if (dirty || dirtyPaths.contains(path.path())) { throw new ChangeException("DIRTY_DOCUMENT", "未保存文档"); }
            if (ticket != stamp) { throw new ChangeException("FILE_CHANGED", "文档版本改变"); }
        }
        public void commit(ChangeExecutor.Captured<Long> file, FileVersion after, Runnable cancelled) throws IOException {
            cancelled.run(); check(file.path(), file.document());
            if (failWrite) { throw new IOException("模拟 IO 失败"); }
            writes++;
            if (after.bytes() == null) { Files.deleteIfExists(file.path().absolute()); }
            else { Files.createDirectories(file.path().absolute().getParent()); Files.write(file.path().absolute(), after.bytes()); }
            if (changeDocument) { stamp++; dirty = true; }
            if (corruptDisk) { Files.writeString(file.path().absolute(), "external"); }
            if (blockManifest != null) {
                Files.move(blockManifest, blockManifest.resolveSibling("saved-manifest")); Files.createDirectory(blockManifest);
            }
        }
        public void checkAfter(ChangeExecutor.Captured<Long> file, FileVersion after) throws IOException {
            if (dirty) { throw new ChangeException("DOCUMENT_CHANGED", "提交期间手工编辑"); }
        }
    }
    private record Harness(Path root, ChangeStore store, ChangeExecutor<Long> executor, DiskAdapter adapter) {}
    private Harness harness(String name, long quota) throws IOException {
        Path root = Files.createDirectories(directory.resolve(name).resolve("project"));
        ChangeStore store = new ChangeStore(directory.resolve(name).resolve("data"), root.toString(), quota);
        DiskAdapter adapter = new DiskAdapter();
        return new Harness(root, store, new ChangeExecutor<>(new SafeFiles(root), new ChangeJournal(store), adapter), adapter);
    }
    private Harness harness(String name) throws IOException { return harness(name, MAX_STORE_BYTES); }
    private EditOperation write(Harness h, String id, String path, String text) throws IOException {
        return h.executor.apply(request(id, path), h.executor.capture(path), version(text), new Control());
    }
    private EditOperation restore(Harness h, String id, String path, String action) throws IOException {
        var restore = h.executor.restoreRequest(request(id, path), action, null, null);
        return h.executor.apply(restore.request(), h.executor.capture(path), restore.after(), new Control());
    }
    private void error(String code, org.junit.jupiter.api.function.Executable work) {
        assertEquals(code, assertThrows(ChangeException.class, work).code);
    }

    @TestFactory List<DynamicTest> encodingsRestoreOriginalBytes() throws IOException {
        JsonObject fixture;
        try (var input = getClass().getResourceAsStream("/change-ledger-v1.json")) {
            assertNotNull(input); fixture = JsonParser.parseString(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonElement value : fixture.getAsJsonArray("snapshots")) {
            JsonObject item = value.getAsJsonObject(); if (item.get("hex").isJsonNull()) { continue; }
            String name = item.get("name").getAsString();
            tests.add(DynamicTest.dynamicTest(name, () -> {
                Harness h = harness(name); byte[] bytes = HexFormat.of().parseHex(item.get("hex").getAsString());
                Files.write(h.root.resolve("a"), bytes);
                FileText.Decoded decoded = FileText.decodeForEdit(bytes);
                var captured = h.executor.capture("a");
                FileVersion before = new FileVersion(bytes, decoded.charsetName(), decoded.bomHex(), captured.version().attributes());
                var op = h.executor.apply(request("write", "a"), new ChangeExecutor.Captured<>(captured.path(), before, captured.document()),
                        new FileVersion(FileText.encode("新文本\r\n", decoded), decoded.charsetName(), decoded.bomHex(), before.attributes()), new Control());
                assertEquals("applied", op.status);
                assertEquals(decoded.charsetName(), FileText.decodeForEdit(Files.readAllBytes(h.root.resolve("a"))).charsetName());
                var reopen = new ChangeExecutor<>(new SafeFiles(h.root), new ChangeJournal(new ChangeStore(h.store.directory().getParent(), h.root.toString())), h.adapter);
                var r = reopen.restoreRequest(request("revert", "a"), "revert", null, null);
                reopen.apply(r.request(), reopen.capture("a"), r.after(), new Control());
                assertArrayEquals(bytes, Files.readAllBytes(h.root.resolve("a")));
            }));
        }
        return tests;
    }
    @Test void createModifyDeleteAndRestoreUseDiskAndPreserveBaseline() throws IOException {
        Harness h = harness("three"); Files.writeString(h.root.resolve("b"), "用户原有改动"); Files.writeString(h.root.resolve("c"), "remove");
        write(h, "a", "a", ""); write(h, "b", "b", "AI"); write(h, "c", "c", null);
        assertEquals(List.of("created", "modified", "deleted"), h.store.load().changes.stream().map(c -> c.kind).toList());
        restore(h, "undo-a", "a", "undo"); restore(h, "undo-b", "b", "undo"); restore(h, "undo-c", "c", "undo");
        assertFalse(Files.exists(h.root.resolve("a"))); assertEquals("用户原有改动", Files.readString(h.root.resolve("b")));
        assertEquals("remove", Files.readString(h.root.resolve("c")));
    }
    @Test void persistedReplayDoesNotWriteOrRequireNewRead() throws IOException {
        Harness h = harness("replay"); write(h, "a", "a", "AI");
        var reopen = new ChangeExecutor<>(new SafeFiles(h.root), new ChangeJournal(new ChangeStore(h.store.directory().getParent(), h.root.toString())), h.adapter);
        assertEquals("applied", reopen.replay("a", request("a", "a").fingerprint(), "s").status);
        error("PROTOCOL_ERROR", () -> reopen.replay("a", hash(new byte[0]), "s"));
        assertEquals(1, h.adapter.writes);
    }
    @Test void dirtyAndChangedDocumentsFailBeforePrepare() throws IOException {
        Harness h = harness("documents"); Files.writeString(h.root.resolve("a"), "original");
        var file = h.executor.capture("a"); h.adapter.stamp++;
        error("FILE_CHANGED", () -> h.executor.apply(request("a", "a"), file, version("new"), new Control()));
        h.adapter.dirty = true; error("DIRTY_DOCUMENT", () -> h.executor.capture("a"));
        assertEquals(0, h.adapter.writes); assertTrue(h.store.load().operations.isEmpty());
    }
    @Test void failedWriteDoesNotReplacePreviousBaseline() throws IOException {
        Harness h = harness("io"); Files.writeString(h.root.resolve("a"), "original"); write(h, "first", "a", "first");
        h.adapter.failWrite = true; assertThrows(IOException.class, () -> write(h, "second", "a", "second"));
        assertEquals("aborted", h.store.load().operations.getLast().status);
        h.adapter.failWrite = false; restore(h, "revert", "a", "revert");
        assertEquals("original", Files.readString(h.root.resolve("a")));
    }
    @Test void postCommitDocumentConflictPreservesEvidence() throws IOException {
        Harness h = harness("conflict"); Files.writeString(h.root.resolve("a"), "before"); h.adapter.changeDocument = true;
        error("DOCUMENT_CHANGED", () -> write(h, "write", "a", "AI"));
        var m = h.store.load(); assertEquals("recovery_conflict", m.operations.getFirst().status);
        assertEquals("conflict", m.changes.getFirst().status); assertEquals("AI", Files.readString(h.root.resolve("a")));
        assertArrayEquals(version("AI").bytes(), h.store.bytes(m.operations.getFirst().observed));
    }
    @Test void externalWriteAfterCommitIsNotReportedAsSuccess() throws IOException {
        Harness h = harness("external"); h.adapter.corruptDisk = true;
        error("FILE_CHANGED", () -> write(h, "write", "a", "AI"));
        assertEquals("external", Files.readString(h.root.resolve("a"))); assertEquals("conflict", h.store.load().changes.getFirst().status);
    }
    @Test void manifestFailureAfterWriteRecoversWithoutReplaying() throws IOException {
        Harness h = harness("manifest"); h.adapter.blockManifest = h.store.directory().resolve("manifest.json");
        error("TOOL_RESULT_UNKNOWN", () -> write(h, "write", "a", "AI"));
        Files.delete(h.adapter.blockManifest); Files.move(h.adapter.blockManifest.resolveSibling("saved-manifest"), h.adapter.blockManifest);
        assertEquals("prepared", h.store.load().operations.getFirst().status);
        var reopen = new ChangeExecutor<>(new SafeFiles(h.root), new ChangeJournal(h.store), h.adapter);
        assertEquals("applied", reopen.replay("write", request("write", "a").fingerprint(), "s").status);
        assertEquals(1, h.adapter.writes);
    }
    @Test void cancellationAfterPrepareAbortsButLateCancellationDoesNotUndo() throws IOException {
        Harness h = harness("cancel"); Control control = new Control(); control.cancelAt = 3;
        assertThrows(IllegalStateException.class, () -> h.executor.apply(request("cancel", "a"), h.executor.capture("a"), version("x"), control));
        assertEquals(0, h.adapter.writes); assertEquals("aborted", h.store.load().operations.getFirst().status);
        assertEquals(h.store.load().changes.getFirst().id, control.changeId);
        List<String> replayRefs = new ArrayList<>();
        error("OPERATION_ABORTED", () -> h.executor.replay("cancel", request("cancel", "a").fingerprint(), "s", op -> replayRefs.add(op.changeId)));
        assertEquals(List.of(control.changeId), replayRefs);
        Control late = new Control() { @Override public void check() { if (committed) { throw new IllegalStateException("late cancel"); } } };
        assertEquals("applied", h.executor.apply(request("late", "a"), h.executor.capture("a"), version("x"), late).status);
        assertTrue(late.committed);
    }
    @Test void snapshotQuotaFailureDoesNotWriteProject() throws IOException {
        Harness h = harness("quota", 0); error("STORE_QUOTA_EXCEEDED", () -> write(h, "a", "a", "x"));
        assertEquals(0, h.adapter.writes); assertFalse(Files.exists(h.root.resolve("a")));
    }
    private ChangeReview.Request reviewRequest(Harness h, String id, String action, String changeId) throws IOException {
        var set = h.store.load().changeSets.stream().filter(s -> s.sessionId.equals("s") && s.closedAt == null).findFirst().orElseThrow();
        return new ChangeReview.Request(id, "s", set.id, set.revision, action, changeId);
    }
    private ChangeReview.Result reviewed(CompletableFuture<ChangeReview.Result> result) throws Exception {
        return result.get(5, TimeUnit.SECONDS);
    }
    private void reviewError(String code, CompletableFuture<ChangeReview.Result> result) {
        var thrown = assertThrows(ExecutionException.class, () -> reviewed(result));
        assertEquals(code, assertInstanceOf(ChangeException.class, thrown.getCause()).code);
    }
    @Test void bulkUndoSkipsManualAndDirtyConflictsAndPreservesOtherSession() throws Exception {
        Harness h = harness("bulk");
        for (String path : List.of("a", "b", "c", "dirty")) {
            Files.writeString(h.root.resolve(path), "before-" + path); write(h, path, path, "AI-" + path);
        }
        h.executor.apply(new EditRequest("other", hash(new byte[0]), "other", "agent", "task", "call", "write_file", "other", "other"),
                h.executor.capture("other"), version("other-AI"), new Control());
        Files.writeString(h.root.resolve("b"), "manual"); h.adapter.dirtyPaths.add("dirty");
        var request = reviewRequest(h, "bulk", "undo", null);
        try (var queue = new ToolExecutionQueue()) {
            var review = new ChangeReview<>(h.executor, queue::submitLocal, session -> false);
            var result = reviewed(review.apply(request));
            assertEquals(2, result.succeeded()); assertEquals(2, result.conflicts()); assertEquals(0, result.failed());
            assertEquals("before-a", Files.readString(h.root.resolve("a"))); assertEquals("before-c", Files.readString(h.root.resolve("c")));
            assertEquals("manual", Files.readString(h.root.resolve("b"))); assertEquals("AI-dirty", Files.readString(h.root.resolve("dirty")));
            assertEquals("other-AI", Files.readString(h.root.resolve("other")));
            var reopen = new ChangeExecutor<>(new SafeFiles(h.root), new ChangeJournal(h.store), h.adapter);
            var restarted = new ChangeReview<>(reopen, queue::submitLocal, session -> false);
            assertEquals(JSON.toJson(result), JSON.toJson(reviewed(restarted.apply(request)))); assertEquals(7, h.adapter.writes);
            reviewError("PROTOCOL_ERROR", restarted.apply(new ChangeReview.Request(request.actionId(), "s", request.changeSetId(), request.revision(), "keep", null)));
        }
    }
    @Test void duplicateKeepIsPersistentAndNextEditUsesNewBaseline() throws Exception {
        Harness h = harness("keep-action"); var original = write(h, "first", "a", "first");
        var request = reviewRequest(h, "keep", "keep", original.changeId);
        try (var queue = new ToolExecutionQueue()) {
            var review = new ChangeReview<>(h.executor, queue::submitLocal, session -> false);
            var first = review.apply(request); var duplicate = review.apply(request);
            assertEquals(JSON.toJson(reviewed(first)), JSON.toJson(reviewed(duplicate))); assertEquals(1, h.adapter.writes);
            assertEquals("kept", h.store.load().changes.getFirst().status);
            var next = write(h, "next", "a", "second"); assertNotEquals(original.changeId, next.changeId);
            assertEquals(1, reviewed(review.apply(reviewRequest(h, "undo-next", "undo", next.changeId))).succeeded());
            assertEquals("first", Files.readString(h.root.resolve("a")));
        }
    }
    @Test void reviewRejectsStaleForgedOtherSessionAndBusyRequests() throws Exception {
        Harness h = harness("arguments"); write(h, "a", "a", "AI");
        var r = reviewRequest(h, "stale", "undo", null);
        try (var queue = new ToolExecutionQueue()) {
            var review = new ChangeReview<>(h.executor, queue::submitLocal, session -> false);
            reviewError("STALE_REVISION", review.apply(new ChangeReview.Request("old", "s", r.changeSetId(), r.revision() - 1, "undo", null)));
            reviewError("STALE_REVISION", review.apply(new ChangeReview.Request("forged", "s", r.changeSetId(), r.revision(), "undo", "forged")));
            reviewError("STALE_REVISION", review.apply(new ChangeReview.Request("owner", "other", r.changeSetId(), r.revision(), "undo", null)));
            reviewError("SESSION_BUSY", new ChangeReview<>(h.executor, queue::submitLocal, session -> true).apply(r));
            assertTrue(h.store.load().reviewActions.isEmpty()); assertEquals(1, h.adapter.writes);
        }
    }
    @Test void interruptedActionOnlyReconcilesAndNeverContinuesUnstartedFiles() throws Exception {
        Harness h = harness("interrupted"); write(h, "a", "a", "AI-a"); write(h, "b", "b", "AI-b");
        var r = reviewRequest(h, "interrupted", "undo", null);
        try (var queue = new ToolExecutionQueue()) {
            AtomicInteger checks = new AtomicInteger();
            reviewError("SESSION_BUSY", new ChangeReview<>(h.executor, queue::submitLocal, session -> checks.incrementAndGet() == 2).apply(r));
            Manifest m = h.store.load(); ReviewAction action = m.reviewActions.getFirst();
            assertTrue(action.items.stream().allMatch(i -> i.state.equals("waiting")));
            ReviewItem first = action.items.getFirst(); FileChange change = m.changes.getFirst();
            var restore = h.executor.restoreRequest(new EditRequest(first.invocationId, action.fingerprint, "s", "user", "review:" + r.actionId(),
                    "", "user_undo", change.path, change.pathKey), "undo", change.id, first.revision);
            h.executor.apply(restore.request(), h.executor.capture(change.path), restore.after(), new Control());
            var reopen = new ChangeExecutor<>(new SafeFiles(h.root), new ChangeJournal(h.store), h.adapter);
            var review = new ChangeReview<>(reopen, queue::submitLocal, session -> false);
            var result = reviewed(review.apply(r));
            assertEquals(1, result.succeeded()); assertEquals(1, result.failed()); assertEquals(0, result.conflicts());
            assertEquals("ACTION_INTERRUPTED", result.items().getLast().errorCode);
            assertFalse(Files.exists(h.root.resolve("a"))); assertEquals("AI-b", Files.readString(h.root.resolve("b")));
            assertEquals(JSON.toJson(result), JSON.toJson(reviewed(review.apply(r)))); assertEquals(3, h.adapter.writes);
        }
    }
    @Test void summaryReadReconcilesInterruptedActionWithoutRetryingAndSurvivesPersistenceFailure() throws Exception {
        Harness h = harness("recover-entry"); write(h, "a", "a", "AI-a"); write(h, "b", "b", "AI-b");
        var r = reviewRequest(h, "orphaned", "undo", null);
        try (var queue = new ToolExecutionQueue()) {
            AtomicInteger checks = new AtomicInteger();
            reviewError("SESSION_BUSY", new ChangeReview<>(h.executor, queue::submitLocal, session -> checks.incrementAndGet() == 2).apply(r));
            Manifest m = h.store.load(); ReviewAction action = m.reviewActions.getFirst();
            ReviewItem first = action.items.getFirst(); FileChange change = m.changes.getFirst();
            // 模拟首项已提交后进程中断：第二项从未开始。
            var restore = h.executor.restoreRequest(new EditRequest(first.invocationId, action.fingerprint, "s", "user", "review:" + r.actionId(),
                    "", "user_undo", change.path, change.pathKey), "undo", change.id, first.revision);
            h.executor.apply(restore.request(), h.executor.capture(change.path), restore.after(), new Control());
            var reopened = new ChangeExecutor<>(new SafeFiles(h.root), new ChangeJournal(h.store), h.adapter);
            Path manifest = h.store.directory().resolve("manifest.json");
            Files.move(manifest, manifest.resolveSibling("saved-manifest")); Files.createDirectory(manifest);
            assertThrows(Exception.class, () -> ChangeReview.reconcileInterrupted(reopened));
            Files.delete(manifest); Files.move(manifest.resolveSibling("saved-manifest"), manifest);
            // 保存失败时磁盘上的动作仍未完成，不能被当作已核对或进入过期清理。
            ReviewAction unpersisted = h.store.load().reviewActions.getFirst();
            assertNull(unpersisted.completedAt);
            assertTrue(unpersisted.items.stream().allMatch(i -> i.state.equals("waiting")));
            List<ChangeReview.Result> results = ChangeReview.reconcileInterrupted(reopened);
            assertEquals(1, results.size()); assertEquals(1, results.getFirst().succeeded()); assertEquals(1, results.getFirst().failed());
            assertEquals("ACTION_INTERRUPTED", results.getFirst().items().getLast().errorCode);
            Manifest recovered = h.store.load(); ReviewAction done = recovered.reviewActions.getFirst();
            assertNotNull(done.completedAt); assertTrue(done.items.stream().noneMatch(i -> i.state.equals("waiting")));
            assertFalse(Files.exists(h.root.resolve("a"))); assertEquals("AI-b", Files.readString(h.root.resolve("b")));
            assertEquals(3, h.adapter.writes);
            // 重复读取不再改动账本；用户重试相同 actionId 只返回已持久化的结果。
            assertTrue(ChangeReview.reconcileInterrupted(reopened).isEmpty()); assertEquals(recovered.revision, h.store.load().revision);
            var review = new ChangeReview<>(reopened, queue::submitLocal, session -> false);
            assertEquals(JSON.toJson(results.getFirst()), JSON.toJson(reviewed(review.apply(r)))); assertEquals(3, h.adapter.writes);
            assertTrue(review.recover().get(5, TimeUnit.SECONDS).isEmpty());
        }
    }
    @Test void cancelledPreparedKeepRemainsPendingInsteadOfAccepted() throws IOException {
        Harness h = harness("keep-cancel"); write(h, "a", "a", "AI");
        var restore = h.executor.restoreRequest(request("keep", "a"), "keep", null, null);
        Control control = new Control(); control.cancelAt = 3;
        assertThrows(IllegalStateException.class, () -> h.executor.apply(restore.request(), h.executor.capture("a"), restore.after(), control));
        assertEquals("pending", h.store.load().changes.getFirst().status);
        assertEquals("aborted", h.store.load().operations.getLast().status); assertEquals(1, h.adapter.writes);
    }
    @Test void explicitAcceptancePreservesEvidenceAndUnblocksNewBaselineWithoutWriting() throws Exception {
        Harness h = harness("accept"); Files.writeString(h.root.resolve("a"), "before"); h.adapter.corruptDisk = true;
        error("FILE_CHANGED", () -> write(h, "write", "a", "AI")); h.adapter.corruptDisk = false;
        Manifest original = h.store.load(); FileChange change = original.changes.getFirst();
        var request = reviewRequest(h, "accept", "keep_current", change.id); AtomicInteger confirmations = new AtomicInteger();
        try (var queue = new ToolExecutionQueue()) {
            var review = new ChangeReview<>(h.executor, queue::submitLocal, session -> false, path -> {
                assertEquals("a", path); confirmations.incrementAndGet(); return true;
            });
            var result = reviewed(review.apply(request)); assertEquals(1, result.succeeded()); assertEquals(1, h.adapter.writes);
            Manifest accepted = h.store.load(); assertEquals("external", Files.readString(h.root.resolve("a")));
            assertEquals("kept", accepted.changes.getFirst().status); assertNotNull(accepted.changeSets.getFirst().closedAt);
            assertEquals(JSON.toJson(change.before), JSON.toJson(accepted.changes.getFirst().before));
            assertEquals(JSON.toJson(change.after), JSON.toJson(accepted.changes.getFirst().after));
            assertEquals(JSON.toJson(original.operations.getFirst().observed), JSON.toJson(accepted.operations.getFirst().observed));
            assertEquals("recovery_conflict", accepted.operations.getFirst().status);
            assertEquals(accepted.operations.getLast().invocationId, accepted.operations.getFirst().resolvedBy);
            var reopen = new ChangeExecutor<>(new SafeFiles(h.root), new ChangeJournal(h.store), h.adapter);
            var restarted = new ChangeReview<>(reopen, queue::submitLocal, session -> false, path -> { fail("不得重复确认"); return false; });
            assertEquals(JSON.toJson(result), JSON.toJson(reviewed(restarted.apply(request)))); assertEquals(1, confirmations.get());
            var next = write(h, "next", "a", "next"); assertNotEquals(change.id, next.changeId);
            assertArrayEquals(version("external").bytes(), h.store.bytes(h.store.load().changes.getLast().before));
            Manifest compacted = h.store.compact(System.currentTimeMillis() + RETENTION_MS + 1);
            assertEquals(1, compacted.changes.size()); assertEquals(next.changeId, compacted.changes.getFirst().id);
        }
    }
    @Test void acceptanceRequiresSingleTargetConfirmationAndStableCleanDocument() throws Exception {
        Harness h = harness("accept-checks"); var op = write(h, "a", "a", "AI");
        try (var queue = new ToolExecutionQueue()) {
            var defaultReview = new ChangeReview<>(h.executor, queue::submitLocal, session -> false);
            var r = reviewRequest(h, "deny", "keep_current", op.changeId);
            assertEquals("PERMISSION_DENIED", reviewed(defaultReview.apply(r)).items().getFirst().errorCode);
            reviewError("INVALID_ARGUMENT", defaultReview.apply(reviewRequest(h, "all", "keep_current", null)));
            h.adapter.dirty = true;
            assertEquals("DIRTY_DOCUMENT", reviewed(defaultReview.apply(reviewRequest(h, "dirty", "keep_current", op.changeId))).items().getFirst().errorCode);
            h.adapter.dirty = false;
            var raced = new ChangeReview<>(h.executor, queue::submitLocal, session -> false, path -> {
                Files.writeString(h.root.resolve(path), "manual"); return true;
            });
            var result = reviewed(raced.apply(reviewRequest(h, "race", "keep_current", op.changeId)));
            assertEquals(1, result.conflicts()); assertEquals("FILE_CHANGED", result.items().getFirst().errorCode);
            assertEquals("pending", h.store.load().changes.getFirst().status); assertEquals(1, h.adapter.writes);
        }
    }
    @Test void acceptanceQuotaFailureKeepsTrackingAndDoesNotModifyFile() throws Exception {
        Harness h = harness("accept-quota", 2); var op = write(h, "a", "a", "AI"); Files.writeString(h.root.resolve("a"), "manual");
        try (var queue = new ToolExecutionQueue()) {
            var review = new ChangeReview<>(h.executor, queue::submitLocal, session -> false, path -> true);
            var result = reviewed(review.apply(reviewRequest(h, "accept", "keep_current", op.changeId)));
            assertEquals(1, result.failed()); assertEquals("STORE_QUOTA_EXCEEDED", result.items().getFirst().errorCode);
            assertEquals("pending", h.store.load().changes.getFirst().status); assertEquals("manual", Files.readString(h.root.resolve("a")));
            assertEquals(1, h.adapter.writes); assertEquals(1, h.store.load().operations.size());
        }
    }
    @Test void keepDoesNotWriteAndUndoCannotOverwriteManualChanges() throws IOException {
        Harness h = harness("keep"); write(h, "a", "a", "AI"); restore(h, "keep", "a", "keep");
        assertEquals(1, h.adapter.writes); assertEquals("kept", h.store.load().changes.getFirst().status);
        write(h, "next", "a", "next"); Files.writeString(h.root.resolve("a"), "manual");
        error("FILE_CHANGED", () -> restore(h, "undo", "a", "undo"));
        assertEquals("manual", Files.readString(h.root.resolve("a")));
    }
}
