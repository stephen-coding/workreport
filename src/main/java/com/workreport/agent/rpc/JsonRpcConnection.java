package com.workreport.agent.rpc;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

// JSON Lines RPC connection to the Agent Core (request/response + notifications).
// 与 Agent Core 的 JSON Lines RPC 连接（请求响应 + 通知）。
public final class JsonRpcConnection implements Disposable {

    private static final Logger LOG = Logger.getInstance(JsonRpcConnection.class);
    private static final Gson GSON = new com.google.gson.GsonBuilder().serializeNulls().create();

    private final CoreProcess process;
    private final RpcPending<JsonObject> pending = new RpcPending<>();
    private final CompletableFuture<JsonObject> hello = new CompletableFuture<>();
    private final List<Consumer<JsonObject>> notificationHandlers = new CopyOnWriteArrayList<>();

    private volatile boolean running = true;
    private Thread readerThread;

    public JsonRpcConnection(@NotNull CoreProcess process) {
        this.process = process;
    }

    public void addNotificationHandler(@NotNull Consumer<JsonObject> handler) {
        notificationHandlers.add(handler);
    }

    public void addCloseHandler(Runnable handler) { pending.addCloseHandler(handler); }

    private void closed() {
        running = false;
        pending.close(new IOException("Agent Core 连接已关闭"));
        hello.completeExceptionally(new IOException("Agent Core 连接已关闭"));
    }

    public void start() {
        readerThread = new Thread(this::readLoop, "agent-core-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void readLoop() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getStdout(), StandardCharsets.UTF_8))) {
            String line;
            while (running && (line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                JsonObject message;
                try {
                    message = JsonParser.parseString(trimmed).getAsJsonObject();
                } catch (Exception e) {
                    LOG.warn("drop invalid core frame: " + trimmed);
                    continue;
                }
                dispatch(message);
            }
        } catch (IOException e) {
            if (running) {
                LOG.warn("agent core stream closed", e);
            }
        } finally {
            closed();
        }
    }

    private void dispatch(@NotNull JsonObject message) {
        if (pending.isClosed()) { return; }
        if (message.has("method")) {
            if ("core/hello".equals(message.get("method").getAsString())) {
                hello.complete(message.has("params") && message.get("params").isJsonObject()
                        ? message.getAsJsonObject("params").deepCopy() : new JsonObject());
            }
            for (Consumer<JsonObject> handler : notificationHandlers) {
                try {
                    handler.accept(message);
                } catch (Exception e) {
                    LOG.warn("notification handler failed", e);
                }
            }
            return;
        }
        if (message.has("id")) {
            String id = message.get("id").getAsString();
            pending.complete(id, message);
        }
    }

    public CompletableFuture<JsonObject> coreHello() {
        if (!isAlive()) { return CompletableFuture.failedFuture(new IOException("Agent Core 连接已关闭")); }
        return hello.copy().orTimeout(10, java.util.concurrent.TimeUnit.SECONDS);
    }

    public CompletableFuture<JsonObject> request(@NotNull String method, @NotNull Map<String, Object> params) {
        String id = UUID.randomUUID().toString();
        Map<String, Object> payload = new HashMap<>();
        payload.put("id", id);
        payload.put("method", method);
        payload.put("params", params);
        String line;
        try { line = GSON.toJson(payload); }
        catch (RuntimeException error) { return CompletableFuture.failedFuture(error); }
        CompletableFuture<JsonObject> future = pending.register(id);
        if (!future.isDone()) { write(line); }
        return future;
    }

    public void notify(@NotNull String method, @NotNull Map<String, Object> params) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("method", method);
        payload.put("params", params);
        write(GSON.toJson(payload));
    }

    private void write(String line) {
        if (pending.isClosed()) { return; }
        if (!process.writeLine(line)) {
            closed();
            // 不在 RPC 回调线程等待进程退出；先撤回队列并结束等待请求。
            Thread cleanup = new Thread(process::dispose, "agent-core-write-failure");
            cleanup.setDaemon(true);
            cleanup.start();
        }
    }

    public boolean isAlive() {
        return running && !pending.isClosed() && process.isAlive();
    }

    @Override
    public void dispose() {
        closed();
        process.dispose();
        if (readerThread != null && readerThread != Thread.currentThread()) {
            try {
                readerThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
