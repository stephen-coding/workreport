package com.workreport.agent.tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 可取消的命令进程；取消回调只发信号，终止与有界收尾在执行线程完成。 */
final class CommandProcess {
    private static final int MAX_CAPTURE_BYTES = 2 * 1024 * 1024;
    record Result(byte[] output, int exitCode, boolean cancelled, boolean timedOut, boolean settled) {}

    static Result run(ProcessBuilder builder, int timeoutSec, ToolExecutionContext context) throws IOException {
        if (context != null) { context.running(); }
        Process process = builder.redirectErrorStream(true).start();
        AtomicBoolean cancelled = new AtomicBoolean();
        AutoCloseable hook = context == null ? () -> {} : context.onCancel(() -> cancelled.set(true));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> drain(process.getInputStream(), output), "agent-command-reader");
        reader.setDaemon(true);
        reader.start();
        Set<ProcessHandle> descendants = new LinkedHashSet<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        boolean timedOut = false;
        boolean interrupted = false;
        boolean settled = true;
        try {
            while (true) {
                process.descendants().forEach(descendants::add);
                timedOut = System.nanoTime() >= deadline;
                if (cancelled.get() || timedOut) {
                    settled = stop(process, descendants);
                    break;
                }
                if (process.waitFor(50, TimeUnit.MILLISECONDS)) { break; }
            }
        } catch (InterruptedException error) {
            interrupted = true;
            cancelled.set(true);
            settled = stop(process, descendants);
        } catch (RuntimeException error) {
            settled = stop(process, descendants);
            if (!settled) {
                return new Result(output.toByteArray(), -1, cancelled.get(), timedOut, false);
            }
            throw error;
        } finally {
            try { hook.close(); } catch (Exception ignored) { }
            try {
                reader.join(500);
                if (reader.isAlive()) { process.getInputStream().close(); }
            } catch (InterruptedException error) {
                interrupted = true;
            } catch (IOException ignored) { }
            if (interrupted) { Thread.currentThread().interrupt(); }
        }
        return new Result(output.toByteArray(), process.isAlive() ? -1 : process.exitValue(),
                cancelled.get(), timedOut, settled);
    }

    private static boolean stop(Process process, Set<ProcessHandle> descendants) {
        try {
            process.descendants().forEach(descendants::add);
            // Windows 用系统进程树终止补足子进程采样之间的窗口。
            if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                    && process.isAlive()) {
                Process killer = new ProcessBuilder("taskkill", "/pid", String.valueOf(process.pid()), "/T", "/F")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (!killer.waitFor(800, TimeUnit.MILLISECONDS)) { killer.destroyForcibly(); }
            }
        } catch (IOException | RuntimeException ignored) {
            // 系统工具不可用时仍逐个终止已采样的进程。
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        try {
            process.destroyForcibly();
            for (ProcessHandle child : descendants) { if (child.isAlive()) { child.destroyForcibly(); } }
        } catch (RuntimeException ignored) { }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (process.isAlive() || descendants.stream().anyMatch(ProcessHandle::isAlive)) {
            if (System.nanoTime() >= until) { return false; }
            try { Thread.sleep(20); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); return false; }
        }
        return true;
    }

    private static void drain(InputStream stream, ByteArrayOutputStream output) {
        byte[] buffer = new byte[8192];
        try (InputStream input = stream) {
            int count;
            while ((count = input.read(buffer)) >= 0) {
                synchronized (output) {
                    int remaining = MAX_CAPTURE_BYTES - output.size();
                    if (remaining > 0) { output.write(buffer, 0, Math.min(count, remaining)); }
                }
            }
        } catch (IOException ignored) { }
    }
}
