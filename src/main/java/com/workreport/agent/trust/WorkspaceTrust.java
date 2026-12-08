package com.workreport.agent.trust;

import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

// Host authority over "may this project run code?".
// The platform already asks the user to trust unfamiliar projects, so that
// answer is reused when it is available; when the platform cannot answer, an
// explicit local consent recorded in IDE settings replaces it. A project file
// can never grant trust, and every decision bumps a monotonic epoch so a stale
// frame cannot revive a revoked workspace.
// 宿主对「这个项目能不能跑代码」的权威判断：优先复用 IDE 的平台信任结论；
// 平台无法回答时，用 IDE 配置里记录的显式同意替代。项目文件永远不能授予信任，
// 每次决定都会递增 epoch，旧世代的消息无法复活已撤销的工作区。
@Service(Service.Level.PROJECT)
public final class WorkspaceTrust {

    private static final Logger LOG = Logger.getInstance(WorkspaceTrust.class);

    public static final String RESTRICTED = "restricted";
    public static final String TRUSTED = "trusted";
    public static final String REVOKED = "revoked";

    private final Project project;
    // Serialises reads and writes of the shared app-level map.
    // 串行化对应用级共享映射的读写。
    private final Object lock = new Object();

    public WorkspaceTrust(@NotNull Project project) {
        this.project = project;
    }

    public static WorkspaceTrust getInstance(@NotNull Project project) {
        return project.getService(WorkspaceTrust.class);
    }

    // ------------------------------------------------------------ inspection

    public @NotNull String root() {
        String base = project.getBasePath();
        if (base == null || base.isBlank()) {
            return "";
        }
        return normalize(base);
    }

    public boolean isTrusted() {
        return TRUSTED.equals(state());
    }

    public @NotNull String state() {
        synchronized (lock) {
            String consent = TrustDecisions.getInstance().consent.get(root());
            if (TRUSTED.equals(consent) || REVOKED.equals(consent)) {
                return consent;
            }
            String platform = platformState();
            return platform == null ? RESTRICTED : platform;
        }
    }

    // Where the current answer comes from, for the settings card caption.
    // 当前结论的来源，用于设置卡片的说明文字。
    public @NotNull String source() {
        synchronized (lock) {
            String consent = TrustDecisions.getInstance().consent.get(root());
            if (TRUSTED.equals(consent) || REVOKED.equals(consent)) {
                return "local";
            }
            return platformState() == null ? "default" : "platform";
        }
    }

    // Effective trust plus its epoch; the Core stores the epoch with every task.
    // 生效状态与 epoch；Core 会把 epoch 记到每个任务上。
    public @NotNull Map<String, Object> payload() {
        synchronized (lock) {
            String key = root();
            String effective = state();
            Reported reported = parseReported();
            // Epoch follows the effective state: a platform-side change (or the
            // first read after a restart) also invalidates older authority.
            // epoch 跟随生效状态：平台侧变化或重启后的首次读取同样让旧授权失效。
            int epoch = reported.epoch;
            if (!effective.equals(reported.state)) {
                epoch = reported.epoch + 1;
                TrustDecisions.getInstance().records.put(key, effective + "@" + epoch);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("state", effective);
            result.put("epoch", epoch);
            result.put("root", key);
            result.put("source", source());
            return result;
        }
    }

    // -------------------------------------------------------------- mutation

    // Explicit consent from this user on this machine.
    // 用户在本机上的显式同意。
    public @NotNull Map<String, Object> grant() {
        return setState(TRUSTED);
    }

    // Stop new work and invalidate anything the old trust granted.
    // 停止新工作，并作废旧信任授予的一切。
    public @NotNull Map<String, Object> revoke() {
        return setState(REVOKED);
    }

    public @NotNull Map<String, Object> setState(@NotNull String state) {
        synchronized (lock) {
            String normalized = normalizeState(state);
            Reported reported = parseReported();
            TrustDecisions.getInstance().consent.put(root(), normalized);
            LOG.info("workspace trust " + reported.state + " -> " + normalized
                    + " (epoch " + (reported.epoch + 1) + ", project=" + root() + ")");
            return payload();
        }
    }

    // --------------------------------------------------------------- helpers

    @Nullable
    private String platformState() {
        try {
            return TrustedProjects.isProjectTrusted(project) ? TRUSTED : RESTRICTED;
        } catch (Throwable error) {
            // An older/newer IDE without the API falls back to local consent.
            // 平台没有该 API 时退回本地显式同意。
            LOG.debug("platform trust unavailable", error);
            return null;
        }
    }

    private Reported parseReported() {
        String raw = TrustDecisions.getInstance().records.get(root());
        if (raw == null || raw.isBlank()) {
            return new Reported(null, 0);
        }
        int at = raw.lastIndexOf('@');
        if (at < 0) {
            return new Reported(normalizeState(raw), 0);
        }
        int epoch;
        try {
            epoch = Integer.parseInt(raw.substring(at + 1));
        } catch (NumberFormatException error) {
            epoch = 0;
        }
        return new Reported(normalizeState(raw.substring(0, at)), Math.max(0, epoch));
    }

    private static String normalizeState(@Nullable String value) {
        if (value == null) {
            return RESTRICTED;
        }
        String text = value.trim().toLowerCase(java.util.Locale.ROOT);
        return TRUSTED.equals(text) || REVOKED.equals(text) ? text : RESTRICTED;
    }

    private static String normalize(String path) {
        try {
            Path normalized = Paths.get(path).toAbsolutePath().normalize();
            return normalized.toString().replace('\\', '/');
        } catch (RuntimeException error) {
            return path.replace('\\', '/');
        }
    }

    // reported record: the last state handed to the Core, and its epoch.
    // 上报记录：上次交给 Core 的状态及其 epoch。
    private record Reported(@Nullable String state, int epoch) {
    }
}
