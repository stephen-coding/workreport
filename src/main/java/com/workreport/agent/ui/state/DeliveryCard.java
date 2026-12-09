package com.workreport.agent.ui.state;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

// The three delivery dimensions plus the unresolved count, each read from its own owner.
// 三个交付维度加未决数，各自由自己的事实源决定：
//
// execution comes from the terminal outcome, verification only from check records, review only
// from the ledger, and unresolved only from the runtime store. A green tick never stands for
// all three: a completed turn can be unverified, and kept files can carry stale checks.
// 执行看终态，验证只看检查记录，审阅只看账本，未决只看运行时记录。
// 一个绿勾不能代表三件事：正常结束的一轮可以是未验证的，已保留的文件也可能带着过期检查。
public final class DeliveryCard {

    public static final String LABEL_EXECUTION = "ui.delivery.exec";
    public static final String LABEL_VERIFICATION = "ui.delivery.verify";
    public static final String LABEL_REVIEW = "ui.delivery.review";
    public static final String LABEL_UNRESOLVED = "ui.delivery.unresolved";

    // One localisable fragment. Numbers are arguments, never baked into the key.
    // 一个可本地化的片段；数字作为参数，不写死进键名。
    public record Segment(String key, List<Integer> args) {
        public static Segment of(String key, int... args) {
            List<Integer> list = new ArrayList<>(args.length);
            for (int value : args) {
                list.add(value);
            }
            return new Segment(key, List.copyOf(list));
        }
    }

    public record Row(String labelKey, List<Segment> segments) {
        public Row {
            segments = List.copyOf(segments);
        }
    }

    public record Card(Row execution, Row verification, Row review, Row unresolved) {
    }

    private DeliveryCard() {
    }

    // A finish event without an outcome or a handoff card cannot describe how the turn ended.
    // 没有 outcome 也没有交接卡的结束事件，无法描述这一轮是怎么结束的。
    public static boolean present(JsonObject finish) {
        return finish != null && (hasText(finish, "outcome") || finish.has("handoff"));
    }

    public static Card of(JsonObject finish, List<String> reviewStatuses) {
        JsonObject handoff = object(finish, "handoff");
        List<Row> checks = checks(handoff);
        return new Card(
                new Row(LABEL_EXECUTION, execution(finish, checks)),
                new Row(LABEL_VERIFICATION, verification(finish, handoff, checks)),
                new Row(LABEL_REVIEW, review(reviewStatuses)),
                new Row(LABEL_UNRESOLVED, unresolved(finish, handoff)));
    }

    // ------------------------------------------------------------ execution

    private static List<Segment> execution(JsonObject finish, List<Row> checks) {
        List<Segment> segments = new ArrayList<>();
        String outcome = text(finish, "outcome");
        segments.add(Segment.of(switch (outcome) {
            case "completed" -> "ui.delivery.exec.completed";
            case "partial" -> "ui.delivery.exec.partial";
            case "failed" -> "ui.delivery.exec.failed";
            case "cancelled" -> "ui.delivery.exec.cancelled";
            case "interrupted" -> "ui.delivery.exec.interrupted";
            default -> outcome.isEmpty() ? "ui.delivery.exec.missing" : "ui.delivery.exec.unknown";
        }));
        // A failed required check keeps the turn from reading as a clean completion, even when the
        // loop itself stopped normally.
        // 必需检查失败时，即使循环正常收尾，也不能读成干净完成。
        for (Row check : checks) {
            if (hasSegment(check, "ui.delivery.verify.failed")) {
                segments.add(Segment.of("ui.delivery.exec.checksFailed"));
                break;
            }
        }
        return segments;
    }

    private static boolean hasSegment(Row row, String key) {
        for (Segment segment : row.segments()) {
            if (key.equals(segment.key())) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ verification

    private static List<Segment> verification(JsonObject finish, JsonObject handoff, List<Row> checks) {
        List<Segment> segments = new ArrayList<>();
        if (checks.isEmpty()) {
            int skipped = array(handoff, "skippedChecks").size();
            segments.add(skipped > 0
                    ? Segment.of("ui.delivery.verify.notRun", skipped)
                    : Segment.of("ui.delivery.verify.none"));
            return segments;
        }
        // Stale evidence is stated first: it once passed and no longer holds.
        // 过期证据最先说清楚：曾经通过，现在不再有效。
        if ("stale".equals(text(finish, "verification"))) {
            segments.add(Segment.of("ui.delivery.verify.stale"));
        }
        int passed = 0;
        int failed = 0;
        int stale = 0;
        int unknown = 0;
        for (Row check : checks) {
            for (Segment segment : check.segments()) {
                switch (segment.key()) {
                    case "ui.delivery.verify.passed" -> passed++;
                    case "ui.delivery.verify.failed" -> failed++;
                    case "ui.delivery.verify.stale" -> stale++;
                    default -> unknown++;
                }
            }
        }
        if (passed > 0) {
            segments.add(Segment.of("ui.delivery.verify.passed", passed));
        }
        if (failed > 0) {
            segments.add(Segment.of("ui.delivery.verify.failed", failed));
        }
        if (stale > 0) {
            segments.add(Segment.of("ui.delivery.verify.staleCount", stale));
        }
        if (unknown > 0) {
            segments.add(Segment.of("ui.delivery.verify.unknown", unknown));
        }
        return segments;
    }

    // Each check becomes its own row; counts are derived from these rows, so there is exactly one
    // place that decides what a status means.
    // 每条检查各成一行；统计从这些行推导，状态含义只在这里定义一次。
    private static List<Row> checks(JsonObject handoff) {
        List<Row> rows = new ArrayList<>();
        for (JsonElement element : array(handoff, "checks")) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject check = element.getAsJsonObject();
            String status = text(check, "status");
            String key = switch (status) {
                case "passed" -> "ui.delivery.verify.passed";
                case "failed" -> "ui.delivery.verify.failed";
                case "stale" -> "ui.delivery.verify.stale";
                default -> "ui.delivery.verify.unknown";
            };
            if (!text(check, "invalidation").isEmpty() && "passed".equals(status)) {
                // Evidence whose inputs changed during the run is not a pass.
                // 检查期间输入发生变化的证据不算通过。
                key = "ui.delivery.verify.stale";
            }
            rows.add(new Row(LABEL_VERIFICATION, List.of(Segment.of(key))));
        }
        return rows;
    }

    // ------------------------------------------------------------ review

    // The ledger is the only source: pending rows that happen to be visible are not the whole
    // story, and conflicts must stay visible even when nothing is pending.
    // 只认账本：当前可见的待处理行不代表全部，冲突即使没有待处理项也要显形。
    private static List<Segment> review(List<String> statuses) {
        if (statuses == null) {
            return List.of(Segment.of("ui.delivery.review.unknown"));
        }
        int pending = 0;
        int conflict = 0;
        int kept = 0;
        int undone = 0;
        for (String status : statuses) {
            switch (status == null ? "" : status) {
                case "pending", "prepared" -> pending++;
                case "conflict", "recovery_conflict" -> conflict++;
                case "kept" -> kept++;
                case "undone", "net_zero" -> undone++;
                default -> { }
            }
        }
        List<Segment> segments = new ArrayList<>();
        if (pending > 0) {
            segments.add(Segment.of("ui.delivery.review.pending", pending));
        }
        if (conflict > 0) {
            segments.add(Segment.of("ui.delivery.review.conflict", conflict));
        }
        if (kept > 0) {
            segments.add(Segment.of("ui.delivery.review.kept", kept));
        }
        if (undone > 0) {
            segments.add(Segment.of("ui.delivery.review.undone", undone));
        }
        if (segments.isEmpty()) {
            segments.add(Segment.of("ui.delivery.review.none"));
        }
        return List.copyOf(segments);
    }

    // ------------------------------------------------------------ unresolved

    private static List<Segment> unresolved(JsonObject finish, JsonObject handoff) {
        int count = array(finish, "unresolved").size();
        if (count == 0) {
            count = array(handoff, "unresolved").size();
        }
        if (count == 0) {
            return List.of(Segment.of("ui.delivery.unresolved.none"));
        }
        return List.of(
                Segment.of("ui.delivery.unresolved.count", count),
                Segment.of("ui.delivery.unresolved.hint"));
    }

    // ------------------------------------------------------------ json helpers

    private static boolean hasText(JsonObject source, String name) {
        return !text(source, name).isEmpty();
    }

    private static String text(JsonObject source, String name) {
        if (source == null || !source.has(name) || source.get(name).isJsonNull()
                || !source.get(name).isJsonPrimitive()) {
            return "";
        }
        return source.get(name).getAsString().trim();
    }

    private static JsonObject object(JsonObject source, String name) {
        if (source == null || !source.has(name) || !source.get(name).isJsonObject()) {
            return new JsonObject();
        }
        return source.getAsJsonObject(name);
    }

    private static JsonArray array(JsonObject source, String name) {
        if (source == null || !source.has(name) || !source.get(name).isJsonArray()) {
            return new JsonArray();
        }
        return source.getAsJsonArray(name);
    }
}
