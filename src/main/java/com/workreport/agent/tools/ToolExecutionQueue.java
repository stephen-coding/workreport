package com.workreport.agent.tools;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 项目级 FIFO 副作用队列；确认期间不持有文件锁，只读操作独立执行。 */
public final class ToolExecutionQueue implements AutoCloseable {
    public record Outcome(ToolResult result, String state, String errorCode, java.util.List<String> changeRefs) {
        public Outcome(ToolResult result, String state, String errorCode) { this(result, state, errorCode, java.util.List.of()); }
    }
    private static final class Entry {
        final String fingerprint;
        final ToolExecutionContext context;
        final CompletableFuture<Outcome> result = new CompletableFuture<>();
        Entry(String fingerprint, ToolExecutionContext context) {
            this.fingerprint = fingerprint;
            this.context = context;
        }
    }
    private static final class ConnectionState {
        final Map<String, Entry> entries = new HashMap<>();
        final Set<String> cancelledTasks = new HashSet<>();
        final Set<String> cancelledInvocations = new HashSet<>();
        boolean closed;
    }
    private final Map<Object, ConnectionState> connections = new IdentityHashMap<>();
    private final ExecutorService writes = executor("agent-write-queue", true);
    private final ExecutorService reads = executor("agent-read-tools", false);
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "agent-tool-heartbeat"));
    private volatile boolean closed;
    private final Set<ToolExecutionContext> pending = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public synchronized <T> CompletableFuture<T> submitLocal(java.util.concurrent.Callable<T> work) {
        if (closed) { return CompletableFuture.failedFuture(new IllegalStateException("项目执行队列已关闭。")); }
        CompletableFuture<T> result = new CompletableFuture<>();
        writes.execute(() -> {
            try {
                if (closed) { throw new IllegalStateException("项目执行队列已关闭。"); }
                result.complete(work.call());
            }
            catch (Exception error) { result.completeExceptionally(error); }
        });
        return result;
    }
    public boolean isClosed() { return closed; }
    public boolean hasPending(String sessionId) {
        return pending.stream().anyMatch(context -> context.sessionId.equals(sessionId));
    }

    private static Thread daemon(Runnable action, String name) {
        Thread thread = new Thread(action, name);
        thread.setDaemon(true);
        return thread;
    }
    private static ExecutorService executor(String name, boolean single) {
        return single ? Executors.newSingleThreadExecutor(r -> daemon(r, name))
                : Executors.newCachedThreadPool(r -> daemon(r, name));
    }

    public synchronized CompletableFuture<Outcome> submit(Object connection, String fingerprint,
            ToolExecutionContext context, boolean readOnly, Supplier<ToolResult> operation) {
        ConnectionState state = connections.computeIfAbsent(connection, ignored -> new ConnectionState());
        String key = context.invocationId;
        Entry previous = state.entries.get(key);
        if (previous != null) {
            return previous.fingerprint.equals(fingerprint) ? previous.result : CompletableFuture.completedFuture(
                    new Outcome(ToolResult.fail("同一调用 ID 的参数发生变化。"), "not_executed", "PROTOCOL_ERROR"));
        }
        Entry entry = new Entry(fingerprint, context);
        state.entries.put(key, entry);
        pending.add(context);
        entry.result.whenComplete((value, error) -> pending.remove(context));
        context.onCancel(() -> {
            synchronized (entry) {
                if (!context.started()) { entry.result.complete(cancelled()); }
            }
        });
        if (closed || state.closed || state.cancelledTasks.contains(context.taskId)
                || state.cancelledInvocations.contains(key)) { context.cancel(); }
        if (entry.result.isDone()) { return entry.result; }
        var ticker = heartbeat.scheduleAtFixedRate(context::heartbeat, 0, 5, TimeUnit.SECONDS);
        entry.result.whenComplete((outcome, error) -> ticker.cancel(false));
        (readOnly ? reads : writes).execute(() -> {
            synchronized (entry) {
                if (entry.result.isDone()) { return; }
                context.started(true);
            }
            ToolExecutionContext.bind(context);
            try {
                context.check();
                if (readOnly) { context.running(); }
                ToolResult result = operation.get();
                if (!context.committed() && result.state() == null) { context.check(); }
                entry.result.complete(new Outcome(result,
                        result.state() != null ? result.state() : result.ok() ? "succeeded" : "failed",
                        result.errorCode() != null ? result.errorCode() : result.ok() ? null : "TOOL_FAILED", java.util.List.copyOf(context.changeRefs)));
            } catch (ToolExecutionContext.Cancelled ignored) {
                entry.result.complete(context.committed() ? new Outcome(ToolResult.fail("提交期间收到取消，请核对变更记录。"),
                        "unknown", "TOOL_RESULT_UNKNOWN", java.util.List.copyOf(context.changeRefs))
                        : new Outcome(ToolResult.fail("工具已取消，未提交文件改动。"), "not_executed", "CANCELLED", java.util.List.copyOf(context.changeRefs)));
            } catch (Exception error) {
                entry.result.complete(new Outcome(ToolResult.fail(error.getMessage() == null
                        ? error.toString() : error.getMessage()), context.committed() ? "unknown" : "failed",
                        context.committed() ? "TOOL_RESULT_UNKNOWN" : "TOOL_FAILED", java.util.List.copyOf(context.changeRefs)));
            } finally {
                ToolExecutionContext.unbind();
            }
        });
        return entry.result;
    }

    private static Outcome cancelled() {
        return new Outcome(ToolResult.fail("工具已取消，未提交文件改动。"), "not_executed", "CANCELLED");
    }

    public synchronized void cancel(Object connection, String taskId, String invocationId) {
        if (taskId == null || taskId.isEmpty()) { return; }
        ConnectionState state = connections.computeIfAbsent(connection, ignored -> new ConnectionState());
        if (invocationId == null || invocationId.isEmpty()) { state.cancelledTasks.add(taskId); }
        else { state.cancelledInvocations.add(invocationId); }
        for (Entry entry : state.entries.values()) {
            if (entry.context.taskId.equals(taskId) && (invocationId == null || invocationId.isEmpty()
                    || entry.context.invocationId.equals(invocationId)) && !entry.result.isDone()) {
                entry.context.cancel();
            }
        }
    }

    public synchronized void disconnect(Object connection) {
        ConnectionState state = connections.computeIfAbsent(connection, ignored -> new ConnectionState());
        state.closed = true;
        for (Entry entry : state.entries.values()) {
            if (!entry.result.isDone()) { entry.context.cancel(); }
        }
        state.entries.clear();
    }

    @Override public synchronized void close() {
        closed = true;
        for (Object connection : Set.copyOf(connections.keySet())) { disconnect(connection); }
        writes.shutdown();
        reads.shutdown();
        heartbeat.shutdownNow();
    }
}
