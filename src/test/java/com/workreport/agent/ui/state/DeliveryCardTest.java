package com.workreport.agent.ui.state;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The delivery card must keep the three dimensions apart: a completed turn can be unverified,
// kept files can carry stale evidence, and unresolved calls never become a clean success.
// 交付卡必须把三个维度分开：正常结束可以是未验证的，已保留的文件可能带着过期证据，
// 未决调用永远不会变成干净的成功。
class DeliveryCardTest {

    @Test
    void aCompletedTurnWithoutChecksIsUnverifiedNotPassed() {
        JsonObject finish = finish("completed", "unverified");
        DeliveryCard.Card card = DeliveryCard.of(finish, List.of());
        assertEquals("ui.delivery.exec.completed", card.execution().segments().get(0).key());
        assertEquals(List.of("ui.delivery.verify.none"), keys(card.verification()));
        assertEquals(List.of("ui.delivery.review.none"), keys(card.review()));
        assertEquals(List.of("ui.delivery.unresolved.none"), keys(card.unresolved()));
    }

    @Test
    void aFailedCheckKeepsAPartialTurnFromReadingAsClean() {
        JsonObject finish = finish("partial", "failed");
        handoff(finish).add("checks", array(check("failed", "")));
        DeliveryCard.Card card = DeliveryCard.of(finish, List.of());
        assertEquals(List.of("ui.delivery.verify.failed"), keys(card.verification()));
        assertFalse(card.execution().segments().stream()
                        .anyMatch(segment -> "ui.delivery.exec.completed".equals(segment.key())),
                "执行维度不得读成完成");
        assertTrue(hasKey(card.execution(), "ui.delivery.exec.checksFailed"),
                "检查失败必须写在执行维度上");
    }

    @Test
    void keptFilesDoNotHideStaleEvidence() {
        JsonObject finish = finish("completed", "stale");
        handoff(finish).add("checks", array(check("stale", "inputs-changed-during-check")));
        DeliveryCard.Card card = DeliveryCard.of(finish, List.of("kept"));
        assertEquals(List.of("ui.delivery.review.kept"), keys(card.review()));
        assertTrue(keys(card.verification()).contains("ui.delivery.verify.stale"));
        assertTrue(keys(card.verification()).contains("ui.delivery.verify.staleCount"));
    }

    @Test
    void aCancelledTurnWithNewFilesStillShowsThemAsPending() {
        JsonObject finish = finish("cancelled", "unverified");
        DeliveryCard.Card card = DeliveryCard.of(finish, List.of("pending", "pending"));
        assertEquals("ui.delivery.exec.cancelled", card.execution().segments().get(0).key());
        assertEquals(List.of("ui.delivery.review.pending"), keys(card.review()));
        assertEquals(List.of(2), card.review().segments().get(0).args(), "取消不等于撤销");
    }

    @Test
    void unknownCallsCoexistWithSuccessfulFiles() {
        JsonObject finish = finish("interrupted", "unverified");
        finish.add("unresolved", strings("inv-1"));
        DeliveryCard.Card card = DeliveryCard.of(finish, List.of("kept", "conflict"));
        assertEquals(List.of("ui.delivery.review.conflict", "ui.delivery.review.kept"), keys(card.review()));
        assertEquals(List.of("ui.delivery.unresolved.count", "ui.delivery.unresolved.hint"),
                keys(card.unresolved()));
        assertEquals(List.of(1), card.unresolved().segments().get(0).args());
    }

    @Test
    void aFinishWithoutOutcomeCannotClaimAnything() {
        JsonObject finish = new JsonObject();
        assertFalse(DeliveryCard.present(finish), "缺字段的结束事件不能被当成有结论");
        DeliveryCard.Card card = DeliveryCard.of(finish, null);
        assertEquals(List.of("ui.delivery.exec.missing"), keys(card.execution()));
        assertEquals(List.of("ui.delivery.review.unknown"), keys(card.review()));
    }

    @Test
    void skippedChecksAreReportedWithTheirCount() {
        JsonObject finish = finish("completed", "unverified");
        JsonObject skipped = new JsonObject();
        skipped.addProperty("reason", "no profile");
        handoff(finish).add("skippedChecks", array(skipped));
        DeliveryCard.Card card = DeliveryCard.of(finish, List.of());
        assertEquals(List.of("ui.delivery.verify.notRun"), keys(card.verification()));
        assertEquals(List.of(1), card.verification().segments().get(0).args());
    }

    @Test
    void aPassWithInvalidatedInputsIsStaleNotPassed() {
        JsonObject finish = finish("completed", "passed");
        handoff(finish).add("checks", array(check("passed", "inputs-changed-during-check")));
        DeliveryCard.Card card = DeliveryCard.of(finish, List.of());
        assertEquals(List.of("ui.delivery.verify.staleCount"), keys(card.verification()));
    }

    @Test
    void everyEmittableKeyExistsInBothBundles() throws IOException {
        JsonObject finish = finish("partial", "failed");
        JsonArray checks = array(check("failed", ""), check("passed", ""), check("inconclusive", ""));
        handoff(finish).add("checks", checks);
        JsonObject skipped = new JsonObject();
        skipped.addProperty("reason", "none");
        handoff(finish).add("skippedChecks", array(skipped));
        finish.add("unresolved", strings("inv-1"));
        DeliveryCard.Card card = DeliveryCard.of(finish,
                List.of("pending", "conflict", "kept", "undone", "net_zero"));
        Set<String> keys = new HashSet<>();
        for (DeliveryCard.Row row : List.of(card.execution(), card.verification(),
                card.review(), card.unresolved())) {
            keys.add(row.labelKey());
            for (DeliveryCard.Segment segment : row.segments()) {
                keys.add(segment.key());
            }
        }
        // Keys the card can emit with other inputs, so the check covers the whole vocabulary.
        // 其他输入下会出现的键也一并检查，覆盖整套文案。
        keys.addAll(List.of("ui.delivery.exec.completed", "ui.delivery.exec.cancelled",
                "ui.delivery.exec.interrupted", "ui.delivery.exec.missing",
                "ui.delivery.exec.unknown", "ui.delivery.exec.checksFailed",
                "ui.delivery.verify.none", "ui.delivery.verify.notRun",
                "ui.delivery.verify.stale", "ui.delivery.verify.staleCount",
                "ui.delivery.verify.unknown", "ui.delivery.review.none",
                "ui.delivery.review.unknown", "ui.delivery.unresolved.none"));
        for (Properties bundle : new Properties[]{load("AgentBundle.properties"),
                load("AgentBundle_en.properties")}) {
            for (String key : keys) {
                String value = bundle.getProperty(key);
                assertFalse(value == null || value.isBlank(), "缺少 " + key);
            }
        }
    }

    private static Properties load(String name) throws IOException {
        Properties properties = new Properties();
        try (InputStream stream = DeliveryCardTest.class.getResourceAsStream("/messages/" + name)) {
            if (stream == null) {
                throw new IOException("missing resource " + name);
            }
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return properties;
    }

    private static List<String> keys(DeliveryCard.Row row) {
        return row.segments().stream().map(DeliveryCard.Segment::key).toList();
    }

    private static boolean hasKey(DeliveryCard.Row row, String key) {
        return keys(row).contains(key);
    }

    private static JsonObject finish(String outcome, String verification) {
        JsonObject finish = new JsonObject();
        finish.addProperty("outcome", outcome);
        finish.addProperty("verification", verification);
        finish.add("handoff", new JsonObject());
        return finish;
    }

    private static JsonObject handoff(JsonObject finish) {
        return finish.getAsJsonObject("handoff");
    }

    private static JsonObject check(String status, String invalidation) {
        JsonObject check = new JsonObject();
        check.addProperty("status", status);
        check.addProperty("invalidation", invalidation);
        return check;
    }

    private static JsonArray array(JsonObject... items) {
        JsonArray array = new JsonArray();
        for (JsonObject item : items) {
            array.add(item);
        }
        return array;
    }

    private static JsonArray strings(String... items) {
        JsonArray array = new JsonArray();
        for (String item : items) {
            array.add(item);
        }
        return array;
    }
}
