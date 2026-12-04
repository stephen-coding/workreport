package com.workreport.agent.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class CommandProcessTest {
    @TempDir Path temp;

    private static ProcessBuilder child(String... args) {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Child.class.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command);
    }
    private ToolExecutionContext context() {
        return new ToolExecutionContext("s", "t", "i", "a", 30, stage -> {});
    }

    @Test void capturesExitCodeWithoutConvertingFailureToSuccess() throws Exception {
        var ok = CommandProcess.run(child("ok"), 5, context());
        assertEquals(0, ok.exitCode()); assertTrue(ok.settled());
        assertEquals("hello", new String(ok.output()).trim());
        var failed = CommandProcess.run(child("fail"), 5, context());
        assertEquals(7, failed.exitCode()); assertFalse(failed.cancelled());
    }

    @Test void cancellationBeforeLaunchNeverStartsProcess() {
        var context = context(); context.cancel();
        assertThrows(ToolExecutionContext.Cancelled.class,
                () -> CommandProcess.run(new ProcessBuilder("nonexistent-test-command"), 5, context));
    }

    @Test void timeoutStopsProcessAndIsNotSuccess() throws Exception {
        var result = CommandProcess.run(child("sleep"), 1, context());
        assertTrue(result.timedOut()); assertTrue(result.settled());
        assertNotEquals(0, result.exitCode());
    }

    @Test void cancellationStopsParentAndChildBeforeReturning() throws Exception {
        Path pidFile = temp.resolve("child.pid");
        var context = context();
        var execution = CompletableFuture.supplyAsync(() -> {
            try { return CommandProcess.run(child("tree", pidFile.toString()), 10, context); }
            catch (Exception error) { throw new RuntimeException(error); }
        });
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Files.exists(pidFile) && System.nanoTime() < until) { Thread.sleep(20); }
            assertTrue(Files.exists(pidFile));
            long pid = Long.parseLong(Files.readString(pidFile));
            context.cancel();
            var result = execution.get(5, TimeUnit.SECONDS);
            assertTrue(result.cancelled()); assertTrue(result.settled());
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        } finally {
            context.cancel();
            execution.get(5, TimeUnit.SECONDS);
        }
    }

    public static class Child {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "ok" -> System.out.println("hello");
                case "fail" -> System.exit(7);
                case "sleep" -> Thread.sleep(30_000);
                case "tree" -> {
                    Process child = child("sleep").start();
                    Path ready = Path.of(args[1]), pending = ready.resolveSibling(ready.getFileName() + ".pending");
                    Files.writeString(pending, String.valueOf(child.pid()));
                    Files.move(pending, ready, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    child.waitFor();
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
        }
    }
}
