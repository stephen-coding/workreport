package com.workreport.agent.tools;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** 单次工具执行的身份、阶段与取消令牌；不依赖聊天标签或 IDE 文档。 */
public final class ToolExecutionContext {
    private static final ThreadLocal<ToolExecutionContext> CURRENT = new ThreadLocal<>();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final CopyOnWriteArrayList<Runnable> cancellationHooks = new CopyOnWriteArrayList<>();
    private final Consumer<String> progress;
    private final long executionBudgetNanos;
    private volatile String stage = "queued";
    private volatile long phaseStarted = System.nanoTime();
    private volatile boolean committed;
    private volatile boolean started;
    public final String sessionId;
    public final String taskId;
    public final String agentId;
    public final String invocationId;
    public final String persistentId;
    public final String toolCallId;
    public final String fingerprint;
    public final java.util.List<String> changeRefs = new CopyOnWriteArrayList<>();

    public ToolExecutionContext(String sessionId, String taskId, String agentId, String invocationId,
                                double executionSeconds, Consumer<String> progress) {
        this(sessionId, taskId, agentId, invocationId, executionSeconds, progress, invocationId, invocationId, invocationId);
    }
    public ToolExecutionContext(String sessionId, String taskId, String agentId, String invocationId,
                                double executionSeconds, Consumer<String> progress, String persistentId, String toolCallId, String fingerprint) {
        this.sessionId = sessionId == null || sessionId.isEmpty() ? "legacy:" + taskId : sessionId;
        this.taskId = taskId == null || taskId.isEmpty() ? "legacy" : taskId;
        this.agentId = agentId == null || agentId.isEmpty() ? "legacy" : agentId;
        this.invocationId = invocationId;
        this.persistentId = persistentId;
        this.toolCallId = toolCallId;
        this.fingerprint = fingerprint;
        this.executionBudgetNanos = (long) (Math.max(1, Math.min(600, executionSeconds)) * 1_000_000_000L);
        this.progress = progress;
    }

    public static ToolExecutionContext current() { return CURRENT.get(); }
    static void bind(ToolExecutionContext context) { CURRENT.set(context); }
    static void unbind() { CURRENT.remove(); }
    public String stage() { return stage; }
    public boolean cancelled() { return cancelled.get(); }
    public boolean committed() { return committed; }
    public boolean started() { return started; }
    public void started(boolean value) { started = value; }
    public void markCommitted() { committed = true; }

    public static void checkCurrent() {
        ToolExecutionContext context = current();
        if (context != null) { context.check(); }
    }

    public static void runningCurrent() {
        ToolExecutionContext context = current();
        if (context != null) { context.running(); }
    }

    public static void committedCurrent() {
        ToolExecutionContext context = current();
        if (context != null) { context.markCommitted(); }
    }

    public void check() {
        if (cancelled()) { throw new Cancelled(); }
    }

    public void awaitingApproval() {
        check();
        transition("awaiting_approval");
    }

    public void running() {
        check();
        transition("running");
    }

    private synchronized void transition(String next) {
        if (stage.equals(next)) { return; }
        if (stage.equals("running")) { throw new IllegalStateException("执行阶段不能倒退"); }
        stage = next;
        phaseStarted = System.nanoTime();
        progress.accept(stage);
    }

    public void heartbeat() {
        long limit = switch (stage) {
            case "queued" -> 900_000_000_000L;
            case "awaiting_approval" -> 1_800_000_000_000L;
            default -> executionBudgetNanos;
        };
        if (System.nanoTime() - phaseStarted > limit) { cancel(); }
        progress.accept(stage);
    }

    public void cancel() {
        if (!cancelled.compareAndSet(false, true)) { return; }
        for (Runnable hook : cancellationHooks) { hook.run(); }
    }

    public AutoCloseable onCancel(Runnable hook) {
        AtomicBoolean fired = new AtomicBoolean();
        Runnable once = () -> {
            if (!fired.compareAndSet(false, true)) { return; }
            try { hook.run(); }
            catch (RuntimeException error) {
                System.getLogger(ToolExecutionContext.class.getName()).log(System.Logger.Level.WARNING,
                        "工具取消回调失败，继续撤回其余操作。", error);
            }
        };
        cancellationHooks.add(once);
        if (cancelled()) { once.run(); }
        return () -> cancellationHooks.remove(once);
    }

    public static final class Cancelled extends RuntimeException {
        public Cancelled() { super("工具已取消，未提交文件改动。"); }
    }
}
