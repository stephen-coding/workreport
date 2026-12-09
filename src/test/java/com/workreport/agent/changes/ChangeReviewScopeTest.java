package com.workreport.agent.changes;

import com.workreport.agent.tools.ToolExecutionQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.workreport.agent.changes.ChangeJournal.EditRequest;
import static com.workreport.agent.changes.ChangeJournal.FileVersion;
import static com.workreport.agent.changes.ChangeModel.*;
import static org.junit.jupiter.api.Assertions.*;

// UI-S01: a row button must only ever touch the row it was clicked on. A null changeId widens
// the action to every unresolved file in the set, so that scope belongs to the "keep all /
// undo all" buttons alone. These tests take the rows from the same ChangeSummary the panel
// renders, then go through ChangeReview exactly like ChatSessionPanel.submitReview does.
// UI-S01：行按钮只能作用于被点击的那一行；changeId 为 null 会放大到集合内全部未决文件，
// 因此集合范围只属于「全部」按钮。这里取面板同源的 ChangeSummary 行，
// 并像 ChatSessionPanel.submitReview 一样走 ChangeReview。
class ChangeReviewScopeTest {
    @TempDir Path directory;

    private static final ChangeExecutor.Control IDLE = new ChangeExecutor.Control() {
        public void check() {}
        public void committed() {}
    };

    private static final class Disk implements ChangeExecutor.Adapter<Long> {
        int writes;
        public Long capture(SafeFiles.SafePath path) { return 0L; }
        public void check(SafeFiles.SafePath path, Long ticket) {}
        public void commit(ChangeExecutor.Captured<Long> file, FileVersion after, Runnable cancelled) throws IOException {
            cancelled.run(); writes++;
            if (after.bytes() == null) { Files.deleteIfExists(file.path().absolute()); }
            else { Files.write(file.path().absolute(), after.bytes()); }
        }
        public void checkAfter(ChangeExecutor.Captured<Long> file, FileVersion after) {}
    }

    private record Harness(Path root, ChangeStore store, ChangeExecutor<Long> executor, Disk disk) {}

    private Harness harness(String name) throws IOException {
        Path root = Files.createDirectories(directory.resolve(name).resolve("project"));
        ChangeStore store = new ChangeStore(directory.resolve(name).resolve("data"), root.toString(), MAX_STORE_BYTES);
        Disk disk = new Disk();
        return new Harness(root, store, new ChangeExecutor<>(new SafeFiles(root), new ChangeJournal(store), disk), disk);
    }

    private void write(Harness h, String id, String path, String text) throws IOException {
        h.executor.apply(new EditRequest(id, hash(id.getBytes(StandardCharsets.UTF_8)), "s", "a", "t", "call_" + id,
                "write_file", path, path), h.executor.capture(path),
                new FileVersion(text == null ? null : text.getBytes(StandardCharsets.UTF_8)), IDLE);
    }

    /** Two agent-edited files in one open set, described by the summary the strip renders. */
    private ChangeSummary.Summary summary(Harness h) throws IOException {
        return ChangeSummary.from(h.store.load(), "s");
    }

    private static ChangeSummary.SetRow open(ChangeSummary.Summary summary) {
        return summary.changeSets().stream().filter(s -> !s.closed()).findFirst().orElseThrow();
    }

    private static ChangeSummary.FileRow row(ChangeSummary.Summary summary, String path) {
        return summary.changes().stream().filter(c -> c.path().equals(path)).findFirst().orElseThrow();
    }

    private static String status(Harness h, String changeId) throws IOException {
        return h.store.load().changes.stream().filter(c -> c.id.equals(changeId)).findFirst().orElseThrow().status;
    }

    private static List<String> unresolvedPaths(Harness h) throws IOException {
        return h.store.load().changes.stream().filter(ChangeModel::unresolved).map(c -> c.path).sorted().toList();
    }

    // Same wiring as ChatSessionPanel.submitReview: rows come from the rendered summary and the
    // confirmation stands in for the user's "end tracking" approval.
    private ChangeReview.Result review(Harness h, ChangeReview.Request request) throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            var review = new ChangeReview<>(h.executor, queue::submitLocal, session -> false, path -> true);
            return review.apply(request).get(5, TimeUnit.SECONDS);
        }
    }

    @Test void aRowUndoRestoresOnlyItsOwnFile() throws Exception {
        Harness h = harness("row-undo");
        Files.writeString(h.root.resolve("a"), "before-a");
        Files.writeString(h.root.resolve("b"), "before-b");
        write(h, "wa", "a", "AI-a");
        write(h, "wb", "b", "AI-b");
        ChangeSummary.Summary summary = summary(h);
        ChangeSummary.FileRow a = row(summary, "a");

        ChangeReview.Request request = ChangeReview.rowAction("row-undo", "s", open(summary), "undo", a);
        assertEquals(a.id(), request.changeId(), "行级动作必须点名目标文件");
        ChangeReview.Result result = review(h, request);

        assertEquals(1, result.succeeded());
        assertEquals(List.of(a.id()), result.items().stream().map(i -> i.changeId).toList());
        assertEquals("before-a", Files.readString(h.root.resolve("a")));
        assertEquals("AI-b", Files.readString(h.root.resolve("b")), "未点击的文件不能被撤销");
        assertEquals(List.of("b"), unresolvedPaths(h));
        assertEquals(3, h.disk.writes);
    }

    @Test void aRowKeepLeavesTheOtherFilePending() throws Exception {
        Harness h = harness("row-keep");
        Files.writeString(h.root.resolve("a"), "before-a");
        Files.writeString(h.root.resolve("b"), "before-b");
        write(h, "wa", "a", "AI-a");
        write(h, "wb", "b", "AI-b");
        ChangeSummary.Summary summary = summary(h);
        ChangeSummary.FileRow a = row(summary, "a");

        assertEquals(1, review(h, ChangeReview.rowAction("row-keep", "s", open(summary), "keep", a)).succeeded());

        assertEquals("kept", status(h, a.id()));
        assertEquals(List.of("b"), unresolvedPaths(h));
        assertEquals("AI-b", Files.readString(h.root.resolve("b")));
        assertEquals(2, h.disk.writes, "保留不需要写盘");
    }

    @Test void aRowReleaseOnlyEndsTrackingOfItsOwnFile() throws Exception {
        Harness h = harness("row-release");
        Files.writeString(h.root.resolve("a"), "before-a");
        Files.writeString(h.root.resolve("b"), "before-b");
        write(h, "wa", "a", "AI-a");
        write(h, "wb", "b", "AI-b");
        ChangeSummary.Summary summary = summary(h);
        ChangeSummary.FileRow a = row(summary, "a");

        assertEquals(1, review(h, ChangeReview.rowAction("release-a", "s", open(summary), "keep_current", a)).succeeded());

        assertEquals(List.of("b"), unresolvedPaths(h));
        assertEquals("AI-b", Files.readString(h.root.resolve("b")));
    }

    @Test void onlyTheSetActionCoversEveryFile() throws Exception {
        Harness h = harness("set-scope");
        Files.writeString(h.root.resolve("a"), "before-a");
        Files.writeString(h.root.resolve("b"), "before-b");
        write(h, "wa", "a", "AI-a");
        write(h, "wb", "b", "AI-b");
        ChangeSummary.Summary summary = summary(h);

        ChangeReview.Request request = ChangeReview.setAction("keep-all", "s", open(summary), "keep");
        assertNull(request.changeId());
        assertEquals(2, review(h, request).succeeded());
        assertEquals(List.of(), unresolvedPaths(h));
    }

    @Test void aRowActionWithoutATargetIsRefusedInsteadOfWidening() {
        ChangeSummary.SetRow set = new ChangeSummary.SetRow("set", 1, false);
        assertThrows(IllegalArgumentException.class, () -> ChangeReview.rowAction("id", "s", set, "keep", null));
        assertThrows(IllegalArgumentException.class, () -> ChangeReview.rowAction("id", "s", set, "undo",
                new ChangeSummary.FileRow("", "set", "a", "modified", "pending", 1, 1L, 0L)));
    }
}
