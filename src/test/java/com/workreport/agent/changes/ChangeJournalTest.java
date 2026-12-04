package com.workreport.agent.changes;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static com.workreport.agent.changes.ChangeJournal.*;
import static com.workreport.agent.changes.ChangeModel.*;
import static org.junit.jupiter.api.Assertions.*;

class ChangeJournalTest {
    @TempDir Path temporary;
    private static final String ROOT = "fixture-root";
    private record Harness(ChangeStore store, ChangeJournal journal) {}
    private Harness harness(String name) { return harness(name, MAX_STORE_BYTES); }
    private Harness harness(String name, long quota) {
        ChangeStore store = new ChangeStore(temporary.resolve(name), ROOT, quota);
        return new Harness(store, new ChangeJournal(store));
    }
    private FileVersion version(String text) { return new FileVersion(text == null ? null : text.getBytes(StandardCharsets.UTF_8)); }
    private FileVersion hex(JsonElement value) { return new FileVersion(value.isJsonNull() ? null : HexFormat.of().parseHex(value.getAsString())); }
    private EditRequest request(String id) { return request(id, "src/中文.txt", "s", "task"); }
    private EditRequest request(String id, String path, String session, String task) {
        return new EditRequest(id, hash(id.getBytes(StandardCharsets.UTF_8)), session, "agent", task, "call_0", "write_file", path, path);
    }
    private String apply(Harness h, EditRequest r, String before, String after) throws IOException {
        Prepared prepared = h.journal.prepare(r, version(before), version(after));
        assertFalse(prepared.replay());
        assertEquals("applied", h.journal.settle(r.invocationId(), version(after)).status);
        return prepared.operation().changeId;
    }
    private EditRequest actionRequest(Harness h, String id, String action, String reverts) throws IOException {
        FileChange c = h.store.load().changes.stream().filter(item -> item.status.equals("pending")).findFirst().orElseThrow();
        EditRequest r = request(id, c.path, "s", "task");
        return new EditRequest(id, r.fingerprint(), "s", "agent", "task", "call_0", "review", c.path, c.pathKey,
                action, c.id, c.revision, reverts);
    }
    private void action(Harness h, String id, String action, String before, String after, String reverts) throws IOException {
        h.journal.prepare(actionRequest(h, id, action, reverts), version(before), version(after));
        h.journal.settle(id, version(after));
    }
    private void error(String code, Executable work) { assertEquals(code, assertThrows(ChangeException.class, work).code); }
    private JsonObject fixture() throws IOException {
        try (var input = getClass().getResourceAsStream("/change-ledger-v1.json")) {
            assertNotNull(input); return JsonParser.parseString(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    @TestFactory List<DynamicTest> sharedSnapshotContract() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonElement value : fixture().getAsJsonArray("snapshots")) {
            JsonObject item = value.getAsJsonObject(); String name = item.get("name").getAsString();
            tests.add(DynamicTest.dynamicTest(name, () -> {
                Harness h = harness(name);
                FileVersion after = new FileVersion(hex(item.get("hex")).bytes(), item.get("charset").isJsonNull() ? null : item.get("charset").getAsString(),
                        item.get("bom").getAsString(), Map.of("mode", "420"));
                FileState state = h.journal.prepare(request(name), version(null), after).operation().after;
                assertEquals(!item.get("hex").isJsonNull(), state.exists);
                if (item.has("sha256")) { assertEquals(item.get("sha256").isJsonNull() ? null : item.get("sha256").getAsString(), state.sha256); }
                ChangeStore reopened = new ChangeStore(h.store.directory().getParent(), ROOT);
                assertArrayEquals(after.bytes(), reopened.bytes(state));
                assertEquals(JSON.toJson(h.store.load()), JSON.toJson(reopened.load()));
                assertEquals(item.get("bom").getAsString(), state.bom);
                if (state.exists) { assertEquals(Map.of("mode", "420"), state.attributes); assertEquals(after.charset(), state.charset); }
            }));
        }
        return tests;
    }

    @TestFactory List<DynamicTest> sharedRecoveryContract() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonElement value : fixture().getAsJsonArray("recoveries")) {
            JsonObject item = value.getAsJsonObject(); String name = item.get("name").getAsString();
            tests.add(DynamicTest.dynamicTest(name, () -> {
                Harness h = harness(name);
                h.journal.prepare(request(name), hex(item.get("before")), hex(item.get("after")));
                ChangeJournal reopened = new ChangeJournal(new ChangeStore(h.store.directory().getParent(), ROOT));
                List<EditOperation> outcomes = reopened.recover(path -> { assertEquals("src/中文.txt", path); return hex(item.get("current")); });
                assertEquals(item.get("status").getAsString(), outcomes.getFirst().status);
                assertTrue(reopened.recover(path -> { fail("不重放终态"); return null; }).isEmpty());
                if (outcomes.getFirst().status.equals("recovery_conflict")) {
                    assertArrayEquals(hex(item.get("current")).bytes(), h.store.bytes(outcomes.getFirst().observed));
                    error("TOOL_RESULT_UNKNOWN", () -> h.journal.prepare(request("retry"), hex(item.get("current")), version("x")));
                }
            }));
        }
        return tests;
    }

    @TestFactory List<DynamicTest> sharedSummaryContract() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonElement value : fixture().getAsJsonArray("summaryCases")) {
            JsonObject sample = value.getAsJsonObject(); String name = sample.get("name").getAsString();
            tests.add(DynamicTest.dynamicTest(name, () -> {
                Harness h = harness("summary-" + name);
                h.journal.prepare(request("edit"), version("before"), version("AI"));
                if (!name.equals("prepared")) {
                    String observed = List.of("conflict", "keep_current").contains(name) ? "manual" : name.equals("aborted") ? "before" : "AI";
                    h.journal.settle("edit", version(observed));
                }
                if (List.of("keep", "undo").contains(name)) {
                    action(h, name, name, "AI", name.equals("undo") ? "before" : "AI", null);
                } else if (name.equals("keep_current")) {
                    FileChange c = h.store.load().changes.getFirst();
                    h.journal.acceptCurrent(new EditRequest("accept", hash(new byte[0]), "s", "user", "task", "call", "review",
                            c.path, c.pathKey, "keep_current", c.id, c.revision, null), version("manual"));
                }
                Manifest m = h.store.load(); FileChange c = m.changes.getFirst();
                long revision = sample.get("revision").getAsLong();
                var result = ChangeSummary.from(m, "s");
                assertEquals(new ChangeSummary.Summary(revision,
                        List.of(new ChangeSummary.SetRow(c.changeSetId, revision, sample.get("closed").getAsBoolean())),
                        List.of(new ChangeSummary.FileRow(c.id, c.changeSetId, c.path, "modified", sample.get("status").getAsString(),
                                revision, null, null))), result);
                assertEquals(new ChangeSummary.Summary(revision, List.of(), List.of()), ChangeSummary.from(m, "other"));
                var row = JSON.toJsonTree(result).getAsJsonObject().getAsJsonArray("changes").get(0).getAsJsonObject();
                assertEquals(java.util.Set.of("id", "changeSetId", "path", "kind", "status", "revision", "addedLines", "deletedLines"), row.keySet());
                assertTrue(row.get("addedLines").isJsonNull()); assertTrue(row.get("deletedLines").isJsonNull());
                c.path = "mutated"; assertEquals("src/中文.txt", result.changes().getFirst().path());
            }));
        }
        return tests;
    }

    @TestFactory List<DynamicTest> sharedSummaryPages() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonElement value : fixture().getAsJsonArray("summaryPageSizes")) {
            int count = value.getAsInt();
            tests.add(DynamicTest.dynamicTest("pages-" + count, () -> {
                var sets = count == 0 ? List.<ChangeSummary.SetRow>of() : List.of(new ChangeSummary.SetRow("set", 9, false));
                List<ChangeSummary.FileRow> changes = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    changes.add(new ChangeSummary.FileRow("file-" + i, "set", "src/" + i + ".txt", "modified", "pending", 9, null, null));
                }
                var pages = ChangeSummary.pages(new ChangeSummary.Summary(9, sets, changes), "s", "snapshot");
                assertEquals(Math.max(1, (count + sets.size() + 99) / 100), pages.size());
                assertEquals(sets, pages.stream().flatMap(p -> p.changeSets().stream()).toList());
                assertEquals(changes, pages.stream().flatMap(p -> p.changes().stream()).toList());
                for (int i = 0; i < pages.size(); i++) {
                    var p = pages.get(i); assertEquals(i, p.page()); assertEquals(i == pages.size() - 1, p.last());
                    assertTrue(p.changes().size() + p.changeSets().size() <= 100);
                    assertEquals("s", p.sessionId()); assertEquals("snapshot", p.snapshotId());
                }
                changes.clear(); assertEquals(count, pages.stream().mapToInt(p -> p.changes().size()).sum());
                assertThrows(UnsupportedOperationException.class, () -> pages.getFirst().changes().clear());
            }));
        }
        return tests;
    }

    private Manifest reviewedManifest(Harness h) throws IOException {
        apply(h, request("edit"), null, "AI");
        Manifest initial = h.store.load(); FileChange c = initial.changes.getFirst();
        action(h, "keep", "keep", "AI", "AI", null);
        Manifest m = h.store.load(); EditOperation op = m.operations.getLast();
        ReviewAction a = new ReviewAction(); a.actionId = "review"; a.fingerprint = op.fingerprint;
        a.sessionId = "s"; a.changeSetId = c.changeSetId; a.revision = initial.changeSets.getFirst().revision;
        a.action = "keep"; a.changeId = c.id; a.createdAt = op.preparedAt; a.completedAt = op.committedAt;
        ReviewItem item = new ReviewItem(); item.changeId = c.id; item.revision = c.revision;
        item.invocationId = op.invocationId; item.state = "succeeded"; a.items.add(item); m.reviewActions.add(a);
        return m;
    }
    @TestFactory List<DynamicTest> sharedReviewContract() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonElement value : fixture().getAsJsonArray("reviewContracts")) {
            JsonObject sample = value.getAsJsonObject(); String name = sample.get("name").getAsString();
            tests.add(DynamicTest.dynamicTest(name, () -> {
                Harness h = harness(name); JsonObject m = JSON.toJsonTree(reviewedManifest(h)).getAsJsonObject();
                var actions = m.getAsJsonArray("reviewActions"); var a = actions.get(0).getAsJsonObject();
                var items = a.getAsJsonArray("items"); var item = items.get(0).getAsJsonObject();
                if (sample.has("action")) { sample.getAsJsonObject("action").entrySet().forEach(e -> a.add(e.getKey(), e.getValue().deepCopy())); }
                if (sample.has("item")) { sample.getAsJsonObject("item").entrySet().forEach(e -> item.add(e.getKey(), e.getValue().deepCopy())); }
                if (sample.has("duplicateTarget")) { items.add(item.deepCopy()); }
                if (sample.has("duplicateAction") || sample.has("shareInvocation")) {
                    JsonObject duplicate = a.deepCopy(); if (sample.has("shareInvocation")) { duplicate.addProperty("actionId", "another"); }
                    actions.add(duplicate);
                }
                if (sample.has("omitActions")) { m.remove("reviewActions"); }
                if (sample.get("valid").getAsBoolean()) { parse(m.toString(), ROOT); }
                else { error("CORRUPT_MANIFEST", () -> parse(m.toString(), ROOT)); }
            }));
        }
        return tests;
    }
    @Test void interruptedReviewProtectsClosedSetUntilResultIsPersisted() throws IOException {
        Harness h = harness("review-retention"); Manifest m = reviewedManifest(h);
        m.reviewActions.getFirst().completedAt = null; m.reviewActions.getFirst().items.getFirst().state = "waiting";
        m.revision++; h.store.save(m); long future = System.currentTimeMillis() + RETENTION_MS + 1;
        Manifest kept = h.store.compact(future); assertEquals(1, kept.changes.size()); assertEquals(1, kept.reviewActions.size());
        kept.reviewActions.getFirst().completedAt = System.currentTimeMillis(); kept.reviewActions.getFirst().items.getFirst().state = "succeeded";
        kept.revision++; h.store.save(kept); Manifest compacted = h.store.compact(future);
        assertTrue(compacted.changes.isEmpty()); assertTrue(compacted.operations.isEmpty()); assertTrue(compacted.reviewActions.isEmpty());
    }
    @Test void preservesFirstBaselineAcrossRoundsAndFailedWrites() throws IOException {
        Harness h = harness("merge");
        String id = apply(h, request("a"), "用户未提交内容", "first");
        apply(h, request("b", "src/中文.txt", "s", "next-task"), "first", "second");
        h.journal.prepare(request("failed"), version("second"), version("not-written"));
        assertEquals("aborted", h.journal.settle("failed", version("second")).status);
        Manifest m = h.store.load();
        assertEquals(1, m.changes.size()); assertEquals(id, m.changes.getFirst().id);
        assertArrayEquals(version("用户未提交内容").bytes(), h.store.bytes(m.changes.getFirst().before));
        assertArrayEquals(version("second").bytes(), h.store.bytes(m.changes.getFirst().after));
        assertEquals(List.of("task", "next-task"), m.changes.getFirst().taskIds);
        action(h, "undo", "undo", "second", "用户未提交内容", null);
        m = h.store.load(); assertEquals("undone", m.changes.getFirst().status); assertNotNull(m.changeSets.getFirst().closedAt);
    }

    @Test void keepStartsNewBaselineAndCannotBeReverted() throws IOException {
        Harness h = harness("keep");
        String first = apply(h, request("a"), "original", "accepted");
        action(h, "keep", "keep", "accepted", "accepted", null);
        Manifest m = h.store.load(); assertEquals("kept", m.changes.getFirst().status);
        EditRequest bad = new EditRequest("bad", hash(new byte[0]), "s", "agent", "task", "call", "revert_file", "src/中文.txt", "src/中文.txt",
                "revert", first, m.changes.getFirst().revision, "a");
        error("STALE_REVISION", () -> h.journal.prepare(bad, version("accepted"), version("original")));
        String next = apply(h, request("b"), "accepted", "next");
        assertNotEquals(first, next); assertEquals(2, h.store.load().changeSets.size());
        assertArrayEquals(version("accepted").bytes(), h.store.bytes(h.store.load().changes.get(1).before));
    }

    @Test void revertPopsLastSuccessfulEditAndUndoRestoresFullBaseline() throws IOException {
        Harness h = harness("revert");
        apply(h, request("a"), "original", "first"); apply(h, request("b"), "first", "second");
        action(h, "revert-b", "revert", "second", "first", "b");
        Manifest m = h.store.load(); assertEquals("a", h.journal.lastEdit(m, m.changes.getFirst().id).invocationId);
        action(h, "undo", "undo", "first", "original", null);
    }

    @Test void existenceNetZeroAndDeleteRecreateRemainDistinct() throws IOException {
        Harness h = harness("existence"); assertFalse(sameContent(snapshot(null), snapshot(new byte[0])));
        apply(h, request("create"), null, ""); apply(h, request("delete"), "", null);
        assertEquals("net_zero", h.store.load().changes.getFirst().status);
        apply(h, request("modify", "b", "s", "task"), "before", "after");
        apply(h, request("delete-b", "b", "s", "task"), "after", null);
        apply(h, request("recreate", "b", "s", "task"), null, "recreated");
        FileChange c = h.store.load().changes.get(1); assertEquals("modified", c.kind);
        assertArrayEquals(version("before").bytes(), h.store.bytes(c.before));
    }

    @Test void otherSessionAndManualChangesCannotTakeOverPendingPath() throws IOException {
        Harness h = harness("owner"); apply(h, request("a"), "before", "after");
        error("PENDING_CHANGE_OWNED_BY_OTHER_SESSION", () -> h.journal.prepare(request("other", "src/中文.txt", "other", "task"), version("after"), version("next")));
        apply(h, request("other-file", "other", "other", "task"), null, "allowed");
        error("FILE_CHANGED", () -> h.journal.prepare(request("manual"), version("user-change"), version("next")));
        FileChange c = h.store.load().changes.getFirst(); assertEquals("conflict", c.status);
        assertArrayEquals(version("before").bytes(), h.store.bytes(c.before));
    }

    @Test void idempotencySurvivesRestartAndLateResults() throws IOException {
        Harness h = harness("replay"); EditRequest r = request("a");
        h.journal.prepare(r, version(null), version("after"));
        ChangeJournal reopened = new ChangeJournal(new ChangeStore(h.store.directory().getParent(), ROOT));
        assertTrue(reopened.prepare(r, version(null), version("after")).replay());
        error("TOOL_RESULT_UNKNOWN", () -> reopened.prepare(request("b"), version(null), version("other")));
        reopened.settle("a", version("after"));
        assertEquals("applied", reopened.prepare(r, version(null), version("after")).operation().status);
        EditRequest changed = new EditRequest("a", hash(new byte[0]), "s", "agent", "task", "call_0", "write_file", r.path(), r.pathKey());
        error("PROTOCOL_ERROR", () -> reopened.prepare(changed, version(null), version("after")));
        long revision = h.store.load().revision; reopened.settle("a", version("late")); assertEquals(revision, h.store.load().revision);
    }

    @Test void quotasRejectBeforeWriteWithoutReplacingOldManifest() throws IOException {
        Harness h = harness("quota", 3); apply(h, request("a"), null, "abc");
        Path file = h.store.directory().resolve("manifest.json"); byte[] original = Files.readAllBytes(file);
        error("STORE_QUOTA_EXCEEDED", () -> h.journal.prepare(request("b"), version("abc"), version("def")));
        assertArrayEquals(original, Files.readAllBytes(file));
        error("SNAPSHOT_TOO_LARGE", () -> h.journal.prepare(request("huge", "large", "s", "task"), version(null), new FileVersion(new byte[MAX_SNAPSHOT_BYTES + 1])));
    }

    @Test void corruptManifestAndMissingBlobsFailWithoutClearingRecords() throws IOException {
        Harness h = harness("corrupt"); apply(h, request("a"), null, "abc");
        Path file = h.store.directory().resolve("manifest.json"); String original = Files.readString(file);
        for (String corrupt : List.of("{", "{\"schemaVersion\":99}", original.replaceFirst("\"revision\":2", "\"revision\":\"2\""))) {
            Files.writeString(file, corrupt); error("CORRUPT_MANIFEST", h.store::load); assertEquals(corrupt, Files.readString(file));
        }
        Files.writeString(file, original);
        Files.delete(h.store.directory().resolve("blobs").resolve(hash(version("abc").bytes())));
        error("CORRUPT_BLOB", h.store::load); assertEquals(original, Files.readString(file));
    }

    @Test void retentionOnlyRemovesExpiredClosedRecords() throws IOException {
        Harness h = harness("retention"); apply(h, request("old", "old", "s", "task"), null, "old");
        action(h, "keep", "keep", "old", "old", null);
        apply(h, request("pending", "pending", "s", "task"), null, "pending");
        Manifest m = h.store.compact(System.currentTimeMillis() + RETENTION_MS + 1);
        assertEquals(1, m.changes.size()); assertEquals("pending", m.changes.getFirst().path);
        assertArrayEquals(version("pending").bytes(), h.store.bytes(m.changes.getFirst().after));
        assertFalse(Files.exists(h.store.directory().resolve("blobs").resolve(hash(version("old").bytes()))));
    }

    @Test void staleRevisionAndIoFailureDoNotReplaceSuccessfulLog() throws IOException {
        Harness h = harness("io"); apply(h, request("a"), "before", "after"); Manifest m = h.store.load();
        error("STALE_REVISION", () -> h.store.save(m));
        Files.createDirectory(h.store.directory().resolve("blobs").resolve(hash(version("blocked").bytes())));
        error("CORRUPT_STORE_FILE", () -> h.journal.prepare(request("blocked"), version("after"), version("blocked")));
        assertEquals(JSON.toJson(m), JSON.toJson(h.store.load()));
    }
}
