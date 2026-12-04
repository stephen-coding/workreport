package com.workreport.agent.changes;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ChangeSyncTest {
    private ChangeSummary.Summary summary(int count) {
        List<ChangeSummary.FileRow> files = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            files.add(new ChangeSummary.FileRow("f" + i, "set", "src/" + i + ".txt", "modified", "pending", 1, null, null));
        }
        return new ChangeSummary.Summary(1, count == 0 ? List.of() : List.of(new ChangeSummary.SetRow("set", 1, false)), files);
    }
    private JsonObject ack(ChangeSummary.Page p) {
        JsonObject response = new JsonObject(), result = new JsonObject(); response.addProperty("ok", true);
        result.addProperty("received", true); result.addProperty("complete", p.last());
        if (p.last()) { result.addProperty("revision", p.revision()); }
        response.add("result", result); return response;
    }

    @Test void serializesExplicitNullCountsAndOnlyWhitelistFields() {
        var source = summary(205); List<JsonObject> frames = new CopyOnWriteArrayList<>();
        var sync = new ChangeSync(id -> CompletableFuture.completedFuture(source), p -> {
            frames.add(JsonParser.parseString(new GsonBuilder().serializeNulls().create().toJson(ChangeSync.params(p))).getAsJsonObject());
            return CompletableFuture.completedFuture(ack(p));
        }, () -> true);
        assertEquals(source, sync.sync("s").join()); assertEquals(3, frames.size());
        var row = frames.getFirst().getAsJsonArray("changes").get(0).getAsJsonObject();
        assertTrue(row.get("addedLines").isJsonNull()); assertTrue(row.get("deletedLines").isJsonNull());
        assertEquals(java.util.Set.of("id", "changeSetId", "path", "kind", "status", "revision", "addedLines", "deletedLines"), row.keySet());
        assertEquals(1, frames.stream().map(p -> p.get("snapshotId")).distinct().count());
        assertEquals(205, frames.stream().mapToInt(p -> p.getAsJsonArray("changes").size()).sum());
    }

    @Test void serializesOneSessionWithoutBlockingOthersAndWaitsForLastAck() throws Exception {
        var held = new CompletableFuture<JsonObject>(); var arrived = new CompletableFuture<ChangeSummary.Page>();
        List<ChangeSummary.Page> frames = new CopyOnWriteArrayList<>(); AtomicInteger reads = new AtomicInteger();
        var sync = new ChangeSync(id -> { reads.incrementAndGet(); return CompletableFuture.completedFuture(summary(101)); }, p -> {
            frames.add(p); if (frames.size() == 1) { arrived.complete(p); return held; }
            return CompletableFuture.completedFuture(ack(p));
        }, () -> true);
        var first = sync.sync("s"); var second = sync.sync("s");
        var p = arrived.get(2, TimeUnit.SECONDS); assertFalse(first.isDone()); assertEquals(1, reads.get());
        sync.sync("other").join(); assertFalse(first.isDone()); held.complete(ack(p)); first.join(); second.join();
        var own = frames.stream().filter(page -> page.sessionId().equals("s")).toList();
        assertEquals(List.of(0, 1, 0, 1), own.stream().map(ChangeSummary.Page::page).toList());
        assertNotEquals(own.getFirst().snapshotId(), own.get(2).snapshotId());
    }

    @Test void invalidAcknowledgementsAndTimeoutDoNotPoisonNextAttempt() {
        for (String mode : List.of("failed", "stale", "wrong-revision", "timeout", "throw")) {
            AtomicBoolean fail = new AtomicBoolean(true); List<String> ids = new CopyOnWriteArrayList<>();
            var sync = new ChangeSync(id -> CompletableFuture.completedFuture(summary(0)), p -> {
                ids.add(p.snapshotId()); if (!fail.get()) { return CompletableFuture.completedFuture(ack(p)); }
                if (mode.equals("throw")) { throw new IllegalStateException("断流"); }
                if (mode.equals("timeout")) { return new CompletableFuture<>(); }
                JsonObject a = ack(p);
                if (mode.equals("failed")) { a.addProperty("ok", false); }
                if (mode.equals("stale")) { a.getAsJsonObject("result").addProperty("received", false); }
                if (mode.equals("wrong-revision")) { a.getAsJsonObject("result").addProperty("revision", 99); }
                return CompletableFuture.completedFuture(a);
            }, () -> true, 10);
            assertThrows(CompletionException.class, () -> sync.sync("s").join()); fail.set(false);
            assertEquals(1, sync.sync("s").join().revision()); assertNotEquals(ids.getFirst(), ids.getLast());
        }
    }

    @Test void lateAckCannotAdvanceDisconnectedOwner() throws Exception {
        AtomicBoolean alive = new AtomicBoolean(true); var held = new CompletableFuture<JsonObject>();
        var arrived = new CompletableFuture<ChangeSummary.Page>(); AtomicInteger sent = new AtomicInteger();
        var sync = new ChangeSync(id -> CompletableFuture.completedFuture(summary(101)), p -> {
            sent.incrementAndGet(); arrived.complete(p); return held;
        }, alive::get);
        var pending = sync.sync("s"); var p = arrived.get(2, TimeUnit.SECONDS); alive.set(false); held.complete(ack(p));
        assertThrows(CompletionException.class, pending::join); assertEquals(1, sent.get());
        assertThrows(CompletionException.class, () -> sync.sync("s").join());
    }

    @Test void sourceFailureDoesNotSendEmptySnapshotAndPendingBlocksDeletion() {
        AtomicBoolean fail = new AtomicBoolean(true); AtomicInteger sent = new AtomicInteger();
        var sync = new ChangeSync(id -> fail.get() ? CompletableFuture.failedFuture(new IllegalStateException("损坏账本"))
                : CompletableFuture.completedFuture(summary(0)), p -> { sent.incrementAndGet(); return CompletableFuture.completedFuture(ack(p)); }, () -> true);
        assertThrows(CompletionException.class, () -> sync.sync("s").join()); assertEquals(0, sent.get());
        fail.set(false); sync.sync("s").join(); assertEquals(1, sent.get());
        assertTrue(ChangeSync.hasPending(summary(1))); assertFalse(ChangeSync.hasPending(summary(0)));
    }
}
