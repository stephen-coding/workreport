package com.workreport.agent.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ToolExecutionQueueTest {
    private static ToolExecutionContext context(String task, String id) {
        return new ToolExecutionContext("session", task, "agent", id, 30, stage -> {});
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(3, TimeUnit.SECONDS), "等待执行检查点超时"); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
    }
    private static ToolExecutionQueue.Outcome get(CompletableFuture<ToolExecutionQueue.Outcome> future) throws Exception {
        return future.get(4, TimeUnit.SECONDS);
    }

    @Test void writesAreFifoWhileReadsDoNotWaitForApproval() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            Object connection = new Object();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            List<String> order = Collections.synchronizedList(new ArrayList<>());
            var first = queue.submit(connection, "a", context("task", "a"), false, () -> {
                ToolExecutionContext.current().awaitingApproval();
                entered.countDown(); await(release); order.add("a"); return ToolResult.ok("a");
            });
            await(entered);
            var second = queue.submit(connection, "b", context("task", "b"), false,
                    () -> { order.add("b"); return ToolResult.ok("b"); });
            var third = queue.submit(connection, "c", context("task", "c"), false,
                    () -> { order.add("c"); return ToolResult.ok("c"); });
            var read = queue.submit(connection, "r", context("task", "r"), true,
                    () -> ToolResult.ok(ToolExecutionContext.current().stage()));
            assertEquals("running", get(read).result().content());
            assertFalse(second.isDone());
            release.countDown();
            assertTrue(get(first).result().ok()); get(second); get(third);
            assertEquals(List.of("a", "b", "c"), order);
        }
    }

    @Test void localReviewSharesFifoAndLocalFailureDoesNotPoisonQueue() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            List<String> order = Collections.synchronizedList(new ArrayList<>());
            var first = queue.submit(new Object(), "first", context("t", "first"), false, () -> {
                entered.countDown(); await(release); order.add("first"); return ToolResult.ok("ok");
            });
            await(entered); assertTrue(queue.hasPending("session")); assertFalse(queue.hasPending("other"));
            var review = queue.submitLocal(() -> { order.add("review"); throw new IllegalStateException("模拟失败"); });
            var last = queue.submit(new Object(), "last", context("t", "last"), false, () -> {
                order.add("last"); return ToolResult.ok("ok");
            });
            assertFalse(review.isDone()); release.countDown(); get(first);
            assertThrows(java.util.concurrent.ExecutionException.class, () -> review.get(4, TimeUnit.SECONDS)); get(last);
            queue.submitLocal(() -> null).get(4, TimeUnit.SECONDS);
            assertEquals(List.of("first", "review", "last"), order); assertFalse(queue.hasPending("session"));
        }
    }
    @Test void closingQueueRejectsWaitingLocalReviewAndKeepsActiveToolPendingUntilSettled() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            var first = queue.submit(new Object(), "first", context("t", "first"), false, () -> {
                entered.countDown(); await(release); return ToolResult.ok("ok");
            });
            await(entered);
            var review = queue.submitLocal(() -> { fail("关闭项目后不能执行审阅"); return null; });
            queue.close(); assertTrue(queue.isClosed()); assertTrue(queue.hasPending("session")); release.countDown();
            assertEquals("not_executed", get(first).state());
            assertThrows(java.util.concurrent.ExecutionException.class, () -> review.get(4, TimeUnit.SECONDS));
            assertFalse(queue.hasPending("session"));
            assertThrows(java.util.concurrent.ExecutionException.class, () -> queue.submitLocal(() -> null).get());
        }
    }
    @Test void duplicatesSharePendingAndCompletedResults() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            Object connection = new Object();
            AtomicInteger count = new AtomicInteger();
            var first = queue.submit(connection, "same", context("t", "id"), false,
                    () -> ToolResult.ok(String.valueOf(count.incrementAndGet())));
            var duplicate = queue.submit(connection, "same", context("t", "id"), false,
                    () -> { fail("重复调用不应执行"); return null; });
            assertSame(first, duplicate);
            assertEquals("1", get(first).result().content());
            assertSame(first, queue.submit(connection, "same", context("t", "id"), false, () -> null));
            assertEquals("PROTOCOL_ERROR", get(queue.submit(connection, "different", context("t", "id"),
                    false, () -> null)).errorCode());
            assertEquals(1, count.get());
        }
    }

    @Test void cancelRemovesQueuedCallImmediatelyAndClosesApproval() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            Object connection = new Object();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var firstContext = context("t", "a");
            var first = queue.submit(connection, "a", firstContext, false, () -> {
                firstContext.awaitingApproval();
                firstContext.onCancel(release::countDown);
                entered.countDown(); await(release); firstContext.check();
                fail("取消确认后不得提交"); return null;
            });
            await(entered);
            var second = queue.submit(connection, "b", context("t", "b"), false,
                    () -> { fail("取消排队后不得执行"); return null; });
            queue.cancel(connection, "t", "b");
            assertEquals("not_executed", get(second).state());
            queue.cancel(connection, "t", null);
            assertEquals("not_executed", get(first).state());
            assertTrue(firstContext.cancelled());
            assertEquals("CANCELLED", get(queue.submit(connection, "c", context("t", "c"), false,
                    () -> { fail("任务取消记录不能遗漏"); return null; })).errorCode());
        }
    }

    @Test void committedResultSurvivesConcurrentCancellation() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            var context = context("t", "id");
            var result = queue.submit(new Object(), "id", context, false, () -> {
                context.running(); context.markCommitted(); context.cancel(); return ToolResult.ok("written");
            });
            assertEquals("succeeded", get(result).state());
            assertEquals("written", get(result).result().content());
        }
    }

    @Test void committedErrorIsUnknownAndStoppedCommandIsNotUnexecuted() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            Object connection = new Object();
            var unknown = queue.submit(connection, "a", context("t", "a"), false, () -> {
                ToolExecutionContext.committedCurrent(); throw new IllegalStateException("核对失败");
            });
            assertEquals("unknown", get(unknown).state());
            var stopped = queue.submit(connection, "b", context("t", "b"), false, () -> {
                ToolExecutionContext.current().cancel();
                return ToolResult.fail("CANCELLED", "cancelled", "已停止命令");
            });
            assertEquals("cancelled", get(stopped).state());
        }
    }

    @Test void disconnectCancelsOnlyItsConnectionAndNewConnectionStillQueues() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            Object old = new Object(), next = new Object();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var first = queue.submit(old, "a", context("t", "id"), false, () -> {
                entered.countDown(); await(release); return ToolResult.ok("old");
            });
            await(entered);
            queue.disconnect(old);
            var second = queue.submit(next, "a", context("t", "id"), false, () -> ToolResult.ok("new"));
            assertFalse(second.isDone());
            release.countDown();
            assertEquals("not_executed", get(first).state());
            assertEquals("new", get(second).result().content());
            assertEquals("not_executed", get(queue.submit(old, "late", context("t", "late"),
                    false, () -> null)).state());
        }
    }

    @Test void cancellationHooksAreIdempotentAndFailureIsIsolated() throws Exception {
        var context = context("t", "id");
        AtomicInteger count = new AtomicInteger();
        context.onCancel(() -> { throw new IllegalStateException("模拟回调失败"); });
        context.onCancel(count::incrementAndGet);
        var removed = context.onCancel(() -> fail("已解绑回调不应触发")); removed.close();
        context.cancel(); context.cancel();
        context.onCancel(count::incrementAndGet);
        assertEquals(2, count.get());
        assertThrows(ToolExecutionContext.Cancelled.class, context::running);
    }

    @Test void preparedReferencesSurviveFailureAndCancellation() throws Exception {
        try (var queue = new ToolExecutionQueue()) {
            for (boolean cancelled : List.of(false, true)) {
                var context = context("t", String.valueOf(cancelled));
                var result = queue.submit(new Object(), "id", context, false, () -> {
                    context.changeRefs.add("prepared-change");
                    if (cancelled) { context.cancel(); context.check(); }
                    throw new IllegalStateException("提交失败");
                });
                assertEquals(List.of("prepared-change"), get(result).changeRefs());
                assertEquals(cancelled ? "not_executed" : "failed", get(result).state());
            }
        }
    }

    @Test void stagesCannotRegress() {
        var context = context("t", "id");
        context.awaitingApproval(); context.running(); context.running();
        assertThrows(IllegalStateException.class, context::awaitingApproval);
    }
}
