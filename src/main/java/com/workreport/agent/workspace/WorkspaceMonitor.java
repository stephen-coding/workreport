package com.workreport.agent.workspace;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.workreport.agent.rpc.AgentCoreService;
import com.workreport.agent.rpc.JsonRpcConnection;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

// Reports *which* project files changed to the Core, never their content.
//
// The Core keeps its own index current from these hints: an ignore file means the
// policy changed, any other path means earlier verification evidence is stale.
// Events are debounced, deduplicated and dropped when no Core is running — the
// next index refresh reconciles whatever was missed, so a hint is never a fact.
// 只向 Core 报告「哪些文件变了」，绝不传内容。
// Core 用这些提示保持索引最新：忽略文件变更意味着策略变化，其他路径意味着先前的
// 验证证据已过期。事件去抖、去重，且在没有 Core 进程时直接丢弃——下次索引刷新会
// 自行对账，提示本身从不被当成事实。
@Service(Service.Level.PROJECT)
public final class WorkspaceMonitor implements Disposable {

    private static final Logger LOG = Logger.getInstance(WorkspaceMonitor.class);

    // A build or a branch switch produces thousands of events; one batch per
    // pause keeps the notification channel calm.
    // 构建或切分支会瞬间产生上千个事件，按停顿合并成一批即可。
    private static final long DEBOUNCE_MS = 400;

    // Directories whose churn says nothing about project sources.
    // 这些目录的变化与项目源码无关。
    private static final Set<String> IGNORED = Set.of(".git", ".idea", ".gradle", ".venv", ".tox",
            "node_modules", "target", "build", "out", "dist", "__pycache__", ".mypy_cache",
            ".pytest_cache", ".ruff_cache");

    private final Project project;
    private final Object lock = new Object();
    // One entry per path since the last flush, insertion order kept for a stable wire order.
    // 上次上报以来每个路径一条，保持插入顺序让线上顺序稳定。
    private final Set<String> pending = new LinkedHashSet<>();
    private long revision;
    private ScheduledFuture<?> flush;

    public WorkspaceMonitor(@NotNull Project project) {
        this.project = project;
        project.getMessageBus().connect(this).subscribe(VirtualFileManager.VFS_CHANGES,
                new BulkFileListener() {
                    @Override
                    public void after(@NotNull List<? extends VFileEvent> events) {
                        record(events);
                    }
                });
    }

    public static WorkspaceMonitor getInstance(@NotNull Project project) {
        return project.getService(WorkspaceMonitor.class);
    }

    // ----------------------------------------------------------------- events

    private void record(@NotNull List<? extends VFileEvent> events) {
        // A restricted workspace has no index to keep fresh, and reporting paths
        // from it would hand the Core project metadata it is not allowed to read.
        // 受限工作区没有需要保持最新的索引，上报路径等于把不该读的元数据交给 Core。
        if (!AgentCoreService.getInstance(project).trust().isTrusted()) {
            return;
        }
        List<String> paths = new ArrayList<>();
        for (VFileEvent event : events) {
            String relative = relative(event.getPath());
            if (relative != null) {
                paths.add(relative);
            }
        }
        if (paths.isEmpty()) {
            return;
        }
        synchronized (lock) {
            pending.addAll(paths);
            // A flush is already scheduled; it will pick these up as well.
            // 已有一批在排队，它会顺带带上这些路径。
            if (flush == null || flush.isDone()) {
                flush = AppExecutorUtil.getAppScheduledExecutorService()
                        .schedule(this::flushLater, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void flushLater() {
        List<String> batch;
        long next;
        synchronized (lock) {
            if (pending.isEmpty()) {
                return;
            }
            batch = new ArrayList<>(pending);
            pending.clear();
            next = ++revision;
        }
        AgentCoreService service = AgentCoreService.getInstance(project);
        JsonRpcConnection connection = service.connectionOrNull();
        if (connection == null) {
            // Dropping is safe: the Core rescans on its next index refresh, and a
            // stale hint must never be replayed as if it were current.
            // 丢弃是安全的：Core 下次刷新索引会重新扫描，旧提示绝不能被当成现状重放。
            return;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("revision", next);
        List<Map<String, Object>> items = new ArrayList<>(batch.size());
        for (String path : batch) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", path);
            item.put("kind", "changed");
            items.add(item);
        }
        params.put("events", items);
        try {
            connection.notify("workspace/events", params);
        } catch (RuntimeException error) {
            LOG.debug("workspace events dropped", error);
        }
    }

    // Project-relative, forward-slashed, or null when the path is outside the
    // project or belongs to a directory whose churn is meaningless.
    // 转成项目相对路径与正斜杠；项目外或无关目录返回 null。
    @Nullable
    private String relative(@Nullable String path) {
        String base = project.getBasePath();
        if (base == null || path == null || path.isEmpty()) {
            return null;
        }
        String relative = FileUtil.getRelativePath(base.replace('\\', '/'), path.replace('\\', '/'), '/');
        if (relative == null || relative.isEmpty()) {
            return null;
        }
        String first = relative.contains("/") ? relative.substring(0, relative.indexOf('/')) : relative;
        if (IGNORED.contains(first) || IGNORED.contains(relative.toLowerCase(Locale.ROOT))) {
            return null;
        }
        return relative;
    }

    @Override
    public void dispose() {
        synchronized (lock) {
            if (flush != null) {
                flush.cancel(false);
                flush = null;
            }
            pending.clear();
        }
    }
}
