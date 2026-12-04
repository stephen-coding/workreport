package com.workreport.agent.changes;

import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** 连接级摘要同步器：同会话分页串行，末页确认后才返回可启动版本。 */
public final class ChangeSync {
    private final Function<String, CompletableFuture<ChangeSummary.Summary>> source;
    private final Function<ChangeSummary.Page, CompletableFuture<JsonObject>> send;
    private final BooleanSupplier alive;
    private final long timeoutMillis;
    private final Map<String, CompletableFuture<ChangeSummary.Summary>> tails = new HashMap<>();

    public ChangeSync(Function<String, CompletableFuture<ChangeSummary.Summary>> source,
                      Function<ChangeSummary.Page, CompletableFuture<JsonObject>> send, BooleanSupplier alive) {
        this(source, send, alive, 10000);
    }
    ChangeSync(Function<String, CompletableFuture<ChangeSummary.Summary>> source,
               Function<ChangeSummary.Page, CompletableFuture<JsonObject>> send, BooleanSupplier alive, long timeoutMillis) {
        this.source = source; this.send = send; this.alive = alive; this.timeoutMillis = timeoutMillis;
    }

    public synchronized CompletableFuture<ChangeSummary.Summary> sync(String sessionId) {
        var prior = tails.getOrDefault(sessionId, CompletableFuture.completedFuture(null));
        // 异步衔接避免在同步锁中读取账本或调用传输层。
        var next = prior.handle((value, error) -> null).thenComposeAsync(ignored -> transfer(sessionId));
        tails.put(sessionId, next);
        next.whenComplete((value, error) -> { synchronized (this) { tails.remove(sessionId, next); } });
        return next;
    }

    private void check() {
        if (!alive.getAsBoolean()) {
            throw new CompletionException(new ChangeModel.ChangeException("REVIEW_DISCONNECTED", "摘要所属连接已失效，请重新核对账本。"));
        }
    }

    private CompletableFuture<ChangeSummary.Summary> transfer(String sessionId) {
        check();
        return source.apply(sessionId).thenCompose(summary -> {
            check();
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (var page : ChangeSummary.pages(summary, sessionId, UUID.randomUUID().toString())) {
                chain = chain.thenCompose(ignored -> {
                    check();
                    return send.apply(page).orTimeout(timeoutMillis, TimeUnit.MILLISECONDS).thenAccept(response -> {
                        check();
                        JsonObject ack = response.has("result") && response.get("result").isJsonObject() ? response.getAsJsonObject("result") : new JsonObject();
                        if (!bool(response, "ok", true) || !bool(ack, "received", true) || !bool(ack, "complete", page.last())
                                || (page.last() && (!ack.has("revision") || !ack.get("revision").equals(new com.google.gson.JsonPrimitive(summary.revision()))))) {
                            throw new CompletionException(new ChangeModel.ChangeException("REVIEW_SYNC_FAILED", "Core 未确认完整摘要，请重新同步；本地账本未受影响。"));
                        }
                    });
                });
            }
            return chain.thenApply(ignored -> summary);
        });
    }

    private static boolean bool(JsonObject object, String key, boolean expected) {
        return object.has(key) && object.get(key).isJsonPrimitive() && object.getAsJsonPrimitive(key).isBoolean()
                && object.get(key).getAsBoolean() == expected;
    }
    public static boolean hasPending(ChangeSummary.Summary summary) {
        return summary.changes().stream().anyMatch(c -> java.util.Set.of("pending", "conflict", "prepared", "recovery_conflict").contains(c.status()));
    }

    public static Map<String, Object> params(ChangeSummary.Page page) {
        // 使用带显式 null 的树，避免默认 Gson 省略未知行数破坏协议字段契约。
        JsonObject json = ChangeModel.JSON.toJsonTree(page).getAsJsonObject();
        Map<String, Object> params = new HashMap<>();
        json.entrySet().forEach(entry -> params.put(entry.getKey(), entry.getValue()));
        return params;
    }
}
