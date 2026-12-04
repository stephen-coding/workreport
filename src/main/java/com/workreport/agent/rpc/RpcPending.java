package com.workreport.agent.rpc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

// 连接关闭与请求登记共享一个临界区；回调始终在锁外执行。
final class RpcPending<T> {
    private final Map<String, CompletableFuture<T>> requests = new HashMap<>();
    private final List<Runnable> closeHandlers = new ArrayList<>();
    private IOException closeReason;

    synchronized CompletableFuture<T> register(String id) {
        if (closeReason != null) { return CompletableFuture.failedFuture(closeReason); }
        if (requests.containsKey(id)) {
            return CompletableFuture.failedFuture(new IOException("重复的 RPC 请求 ID"));
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        requests.put(id, future);
        future.whenComplete((value, error) -> { synchronized (this) { requests.remove(id, future); } });
        return future;
    }

    void complete(String id, T response) {
        CompletableFuture<T> future;
        synchronized (this) { future = requests.remove(id); }
        if (future != null) { future.complete(response); }
    }

    void addCloseHandler(Runnable handler) {
        synchronized (this) {
            if (closeReason == null) {
                closeHandlers.add(handler);
                return;
            }
        }
        runHandler(handler);
    }

    void close(IOException reason) {
        List<CompletableFuture<T>> futures;
        List<Runnable> handlers;
        synchronized (this) {
            if (closeReason != null) { return; }
            closeReason = reason;
            futures = List.copyOf(requests.values());
            handlers = List.copyOf(closeHandlers);
            requests.clear();
            closeHandlers.clear();
        }
        for (Runnable handler : handlers) { runHandler(handler); }
        for (CompletableFuture<T> future : futures) { future.completeExceptionally(reason); }
    }

    synchronized boolean isClosed() { return closeReason != null; }

    private static void runHandler(Runnable handler) {
        try { handler.run(); }
        catch (RuntimeException error) {
            System.getLogger(RpcPending.class.getName()).log(
                    System.Logger.Level.WARNING, "连接关闭处理失败，继续收尾其余请求。", error);
        }
    }
}
