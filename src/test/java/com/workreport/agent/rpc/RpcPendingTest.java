package com.workreport.agent.rpc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class RpcPendingTest {
    @Test
    void closesPendingAndRejectsNewRequests() {
        var pending = new RpcPending<String>();
        var first = pending.register("a");
        var second = pending.register("b");
        pending.close(new IOException("断连"));
        pending.close(new IOException("再次关闭"));
        assertTrue(pending.isClosed());
        for (var future : new CompletableFuture[]{first, second, pending.register("late")}) {
            assertEquals("断连", assertThrows(CompletionException.class, future::join).getCause().getMessage());
        }
        pending.complete("a", "迟到响应");
        assertTrue(first.isCompletedExceptionally());
    }

    @Test
    void responseBeforeCloseKeepsResult() {
        var pending = new RpcPending<String>();
        var future = pending.register("a");
        pending.complete("a", "真实响应");
        pending.complete("a", "重复响应");
        pending.close(new IOException("关闭"));
        assertEquals("真实响应", future.join());
    }

    @Test
    void duplicateRegistrationDoesNotReplaceOriginal() {
        var pending = new RpcPending<String>();
        var first = pending.register("a");
        assertThrows(CompletionException.class, () -> pending.register("a").join());
        pending.complete("a", "ok");
        assertEquals("ok", first.join());
    }

    @Test
    void closeHooksAreIsolatedAndLateRegistrationRunsOnce() {
        var pending = new RpcPending<String>();
        AtomicInteger count = new AtomicInteger();
        pending.addCloseHandler(() -> { throw new IllegalStateException("模拟关闭回调失败"); });
        pending.addCloseHandler(count::incrementAndGet);
        var future = pending.register("a");
        pending.close(new IOException("关闭"));
        pending.addCloseHandler(count::incrementAndGet);
        pending.close(new IOException("重复关闭"));
        assertEquals(2, count.get());
        assertTrue(future.isCompletedExceptionally());
    }

    @Test
    void registrationRacingCloseNeverLeaksFutureOrHook() throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 200; i++) {
                var pending = new RpcPending<String>();
                var barrier = new CyclicBarrier(2);
                AtomicInteger count = new AtomicInteger();
                var registration = executor.submit(() -> {
                    barrier.await();
                    var future = pending.register("a");
                    pending.addCloseHandler(count::incrementAndGet);
                    return future;
                });
                var close = executor.submit(() -> {
                    barrier.await();
                    pending.close(new IOException("关闭"));
                    return null;
                });
                var future = registration.get(); close.get();
                assertTrue(future.isCompletedExceptionally());
                assertEquals(1, count.get());
            }
        }
    }

    @Test
    void timedOutOrCancelledFutureIsRemovedFromRegistry() throws Exception {
        var pending = new RpcPending<String>();
        var timed = pending.register("expired").orTimeout(5, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThrows(CompletionException.class, timed::join);
        var requests = RpcPending.class.getDeclaredField("requests"); requests.setAccessible(true);
        // 完成回调可能尚在超时线程收尾，等待它完成后检查登记表。
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        while (true) {
            synchronized (pending) { if (((java.util.Map<?, ?>) requests.get(pending)).isEmpty()) { break; } }
            if (System.nanoTime() > deadline) { fail("超时请求仍留在等待表"); }
            Thread.sleep(1);
        }
        var cancelled = pending.register("cancelled"); cancelled.cancel(false);
        synchronized (pending) { assertTrue(((java.util.Map<?, ?>) requests.get(pending)).isEmpty()); }
        pending.complete("expired", "迟到响应"); assertTrue(timed.isCompletedExceptionally());
    }

    @Test
    void callbacksCanReenterWithoutHoldingRegistryLock() {
        var pending = new RpcPending<String>();
        AtomicInteger count = new AtomicInteger();
        pending.addCloseHandler(() -> pending.addCloseHandler(count::incrementAndGet));
        var future = pending.register("a");
        var callback = future.handle((value, error) -> pending.register("new").isCompletedExceptionally());
        pending.close(new IOException("关闭"));
        assertTrue(callback.join());
        assertEquals(1, count.get());
    }
}
