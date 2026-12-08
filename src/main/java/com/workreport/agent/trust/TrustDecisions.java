package com.workreport.agent.trust;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashMap;
import java.util.Map;

// Trust decisions live in IDE configuration, never in the project: a repository
// file must not be able to grant itself execution rights.
// 信任决定只保存在 IDE 配置里，绝不写进项目：仓库文件不能给自己授予执行权。
@State(name = "WorkReportTrust", storages = @Storage("workReportTrust.xml"))
@Service(Service.Level.APP)
public final class TrustDecisions implements PersistentStateComponent<TrustDecisions> {

    // Explicit local consent: project root path -> "trusted" / "revoked".
    // Absent means "no local opinion", so the platform's answer is used instead.
    // 本机显式同意：项目根路径 -> "trusted" / "revoked"；缺省表示本机没有意见，
    // 采用 IDE 平台给出的信任结论。
    public Map<String, String> consent = new LinkedHashMap<>();

    // Last state reported to the Core: project root path -> "<state>@<epoch>".
    // A flat string map keeps the XML readable and version-stable.
    // 上次上报给 Core 的状态：项目根路径 -> "<state>@<epoch>"；
    // 扁平字符串映射的 XML 易读且跨版本稳定。
    public Map<String, String> records = new LinkedHashMap<>();

    public static TrustDecisions getInstance() {
        return ApplicationManager.getApplication().getService(TrustDecisions.class);
    }

    @Override
    public TrustDecisions getState() {
        return this;
    }

    @Override
    public void loadState(@NotNull TrustDecisions state) {
        this.consent = state.consent == null ? new LinkedHashMap<>() : new LinkedHashMap<>(state.consent);
        this.records = state.records == null ? new LinkedHashMap<>() : new LinkedHashMap<>(state.records);
    }
}
