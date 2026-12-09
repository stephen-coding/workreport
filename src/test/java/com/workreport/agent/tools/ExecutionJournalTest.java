package com.workreport.agent.tools;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// R03: the intent is a precondition, not just evidence. A Shell that cannot
// write it must refuse to launch, otherwise a crash leaves nothing to reconcile.
// 意图是前置条件而不是事后证据：写不进就必须拒绝启动，否则崩溃后无从核对。
class ExecutionJournalTest {
    @TempDir Path temp;

    private static ToolExecutionContext context() {
        return new ToolExecutionContext("s", "t", "agent", "inv1", 30, stage -> {});
    }

    @Test void intentIsVisibleBeforeAnyTerminalRecord() throws Exception {
        ExecutionJournal journal = new ExecutionJournal(temp);
        assertTrue(journal.intent(context(), new JsonObject()));
        List<ExecutionJournal.Entry> unresolved = journal.unresolved();
        assertEquals(1, unresolved.size());
        assertEquals("inv1", unresolved.get(0).invocationId());
        assertEquals(ExecutionJournal.DISPATCHED, unresolved.get(0).state());
        journal.settle(context(), "succeeded", 0, List.of());
        assertTrue(journal.unresolved().isEmpty());
    }

    @Test void anUnwritableJournalRefusesTheIntent() throws Exception {
        Path blocker = temp.resolve("blocked");
        Files.writeString(blocker, "not a directory");
        ExecutionJournal journal = new ExecutionJournal(blocker);
        assertFalse(journal.intent(context(), new JsonObject()));
        assertTrue(journal.unresolved().isEmpty());
    }

    @Test void aMissingContextIsNotAJournalFailure() {
        ExecutionJournal journal = new ExecutionJournal(temp);
        assertTrue(journal.intent(null, new JsonObject()));
    }
}
