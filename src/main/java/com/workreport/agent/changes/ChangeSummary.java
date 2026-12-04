package com.workreport.agent.changes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.workreport.agent.changes.ChangeModel.*;

/** 只传白名单摘要；原始字节、blob、哈希与文件属性始终留在 Shell。 */
public final class ChangeSummary {
    public static final String CAPABILITY = "change-review-v1";
    public static final int MAX_ITEMS = 10000, PAGE_SIZE = 100;
    private ChangeSummary() {}

    public record SetRow(String id, long revision, boolean closed) {}
    public record FileRow(String id, String changeSetId, String path, String kind, String status,
                          long revision, Long addedLines, Long deletedLines) {}
    public record Summary(long revision, List<SetRow> changeSets, List<FileRow> changes) {}
    public record Page(String sessionId, String snapshotId, long revision, int page, boolean last,
                       List<SetRow> changeSets, List<FileRow> changes) {}

    public static Summary from(Manifest manifest, String sessionId) throws ChangeException {
        validate(manifest, manifest.projectRootIdentity);
        List<SetRow> sets = manifest.changeSets.stream().filter(s -> s.sessionId.equals(sessionId))
                .map(s -> new SetRow(s.id, s.revision, s.closedAt != null))
                .sorted(Comparator.comparing(SetRow::id)).toList();
        var ids = sets.stream().map(SetRow::id).collect(Collectors.toSet());
        Map<String, String> uncertain = new HashMap<>();
        for (EditOperation op : manifest.operations) {
            if (ids.contains(op.changeSetId) && unsettled(op)
                    && (op.status.equals("prepared") || !uncertain.containsKey(op.changeId))) {
                uncertain.put(op.changeId, op.status);
            }
        }
        List<FileRow> changes = manifest.changes.stream().filter(c -> ids.contains(c.changeSetId))
                .map(c -> new FileRow(c.id, c.changeSetId, c.path, c.kind,
                        uncertain.getOrDefault(c.id, c.status), c.revision, c.addedLines, c.deletedLines))
                .sorted(Comparator.comparing(FileRow::id)).toList();
        if (sets.size() + changes.size() > MAX_ITEMS) {
            throw new ChangeException("REVIEW_SUMMARY_TOO_LARGE", "变更摘要超过同步上限，请处理旧记录后重试。");
        }
        return new Summary(manifest.revision, sets, changes);
    }

    public static List<Page> pages(Summary summary, String sessionId, String snapshotId) {
        List<Page> pages = new ArrayList<>();
        int s = 0, c = 0;
        do {
            var sets = List.copyOf(summary.changeSets.subList(s, Math.min(s + PAGE_SIZE, summary.changeSets.size())));
            s += sets.size();
            var changes = List.copyOf(summary.changes.subList(c, Math.min(c + PAGE_SIZE - sets.size(), summary.changes.size())));
            c += changes.size();
            pages.add(new Page(sessionId, snapshotId, summary.revision, pages.size(),
                    s == summary.changeSets.size() && c == summary.changes.size(), sets, changes));
        } while (s < summary.changeSets.size() || c < summary.changes.size());
        return List.copyOf(pages);
    }
}
