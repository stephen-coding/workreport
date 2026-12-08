package com.workreport.plugin.settings;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

// Persistent settings state — API Key is NOT stored here (encrypted via PasswordSafe)
// 持久化配置状态 — API Key 不在此存储（通过 PasswordSafe 加密存储）
@State(name = "WorkReportSettings", storages = @Storage("workReportSettings.xml"))
@Service(Service.Level.APP)
public final class ReportSettingsState implements PersistentStateComponent<ReportSettingsState> {

    // Report type: daily, weekly, quarterly, yearly
    // 报告类型：日报、周报、季报、年报
    public String reportType = "weekly";

    // Default to Ollama local mode
    // 默认使用 Ollama 本地模式
    public String apiEndpoint = "http://localhost:11434/api/chat";
    public String modelName = "qwen2.5:7b";
    public boolean useOllamaMode = true;

    // Privacy confirmation state — must confirm before first polish use
    // 隐私确认状态 — 首次使用润色必须确认
    public boolean privacyAccepted = false;

    // Git log author filter (empty = all authors)
    // Git 日志作者过滤（留空表示所有作者）
    public String authorFilter = "";

    // MCP servers as JSON (array or name map); project .agent/mcp.json wins
    // MCP 服务 JSON（数组或 name 映射）；项目内 .agent/mcp.json 优先
    public String mcpServersJson = "";

    // Optional Core overrides; blank = auto-detect (bundled -> AGENT_CORE_EXE -> core/dist)
    // 可选的 Core 路径覆盖；留空表示自动探测（插件内置 -> 环境变量 -> core/dist）
    public String coreExePath = "";
    public String coreHomePath = "";
    public String pythonPath = "";

    // Switchable model list: [{"name","provider","baseUrl","model"}] + the active one
    // 可切换的模型列表 + 当前选中的模型
    public String modelProfilesJson = "";
    public String activeProfile = "";

    // Auto mode: apply file edits without the diff confirmation prompt
    // 自动执行：写文件不再弹 diff 确认
    // Deprecated: only read when migrating an old XML file to editReviewMode.
    // 已弃用：只在把旧 XML 迁移到 editReviewMode 时读取。
    public boolean autoAcceptEdits = false;

    // Edit review mode: after_apply records the write and offers Diff/Keep/Undo, before_apply keeps
    // the per-write preview. Deletes always ask in both modes.
    // 编辑审阅模式：after_apply 先落盘并记账本（Diff/保留/撤销）；before_apply 保留逐次预览。
    // 两种模式下删除文件都单独确认。
    public static final String AFTER_APPLY = "after_apply";
    public static final String BEFORE_APPLY = "before_apply";
    public String editReviewMode = AFTER_APPLY;

    // One-time notice for users whose old "auto run" flag was migrated to after_apply.
    // 旧的「自动执行」迁移为 after_apply 后的首次提示标记。
    public boolean editReviewNoticeShown = false;

    // Answer language: auto follows the user's own wording and falls back to the IDE locale;
    // zh-CN / en pin it. Code, commands, paths and raw errors are never translated either way.
    // 回答语言：auto 跟随用户措辞并以界面语言兜底；zh-CN / en 为固定语言。
    // 无论哪种取值，代码、命令、路径与错误原文都保留原样。
    public static final String LANGUAGE_AUTO = "auto";
    public static final String LANGUAGE_ZH = "zh-CN";
    public static final String LANGUAGE_EN = "en";
    public String responseLanguage = LANGUAGE_AUTO;

    // Active agent team by name; empty means teams are off (the 3.3.0 default).
    // Shell 只负责记住用户选的那个团队；名册与成员能力全在 Core 侧。
    // 当前启用的 Agent 团队（按名称）；空表示不启用（3.3.0 的默认值）。
    public String activeTeam = "";

    // Editor inline completion (ghost text, fill-in-the-middle)
    // 编辑器行内补全（Ghost text，FIM）
    public boolean inlineCompletionEnabled = true;

    // Embedding model used by the semantic code index
    // 语义索引使用的 Embedding 模型
    public String embeddingModel = "nomic-embed-text";

    // How many LLM<->tool rounds one message may take before the agent stops.
    // Long audits (read every doc chapter, edit many files) need more than the old 15.
    // 单条消息最多跑多少轮「模型 + 工具」：复杂审计/批量改文件远超旧的 15 轮。
    public int maxIterations = 40;

    // Model context window in tokens; the Core derives its history budget from it
    // (75%, clamped to 4000~200000).
    // 模型上下文窗口（tokens）：Core 据此按 75% 计算历史裁剪预算。
    public int contextWindow = 32000;

    // Concurrency and sampling knobs pushed to the Core so both shells behave alike.
    // 并发与采样参数：随设置下发给 Core，保证两端行为一致。
    public int toolConcurrency = 4;
    public int subagentConcurrency = 3;
    public double temperature = 0.2;
    public int maxTokens = 4096;

    // Commands the agent may run without asking (one prefix per line).
    // Leave blank to use the Core's built-in list (mvn / npm / pytest / git status ...).
    // 免确认的命令前缀（每行一个）；留空使用 Core 内置白名单。
    public String commandAllowlist = "";

    // Verification workflow: suggest asks for authorisation per check, run_approved
    // runs only profiles the user approved, off leaves everything unverified.
    // 验证流程：suggest 逐次申请授权，run_approved 只跑已批准的档案，off 不做验证。
    public static final String VERIFY_SUGGEST = "suggest";
    public static final String VERIFY_RUN_APPROVED = "run_approved";
    public static final String VERIFY_OFF = "off";
    public String verificationMode = VERIFY_SUGGEST;

    // Approved checks as JSON: [{"profileId","executable","args","label"}].
    // Only these identities can ever produce a "passed" record; a bare exit code
    // from an unknown command is not evidence.
    // 已满足的验证档案 JSON；只有这里的身份能产生 passed，未知命令的退出码不算证据。
    public String verificationProfilesJson = "";

    // Root task token budget (input + output). Warning at 80%, hard stop at 100%.
    // 根任务 token 预算（输入+输出）：80% 警告，100% 停止调度新的模型调用。
    public int rootTokenBudget = 100000;

    // Upper bound of files the semantic index will consider per project.
    // Partial coverage is reported instead of silently indexing everything.
    // 语义索引每项目最多考虑的文件数；超出时如实报告部分覆盖。
    public int indexMaxFiles = 50000;

    public static ReportSettingsState getInstance() {
        return ApplicationManager.getApplication().getService(ReportSettingsState.class);
    }

    @Override
    public ReportSettingsState getState() {
        return this;
    }

    @Override
    public void loadState(@NotNull ReportSettingsState state) {
        this.reportType = state.reportType != null ? state.reportType : "weekly";
        this.apiEndpoint = state.apiEndpoint;
        this.modelName = state.modelName;
        this.useOllamaMode = state.useOllamaMode;
        this.privacyAccepted = state.privacyAccepted;
        this.authorFilter = state.authorFilter;
        this.mcpServersJson = state.mcpServersJson != null ? state.mcpServersJson : "";
        this.coreExePath = state.coreExePath != null ? state.coreExePath : "";
        this.coreHomePath = state.coreHomePath != null ? state.coreHomePath : "";
        this.pythonPath = state.pythonPath != null ? state.pythonPath : "";
        this.modelProfilesJson = state.modelProfilesJson != null ? state.modelProfilesJson : "";
        this.activeProfile = state.activeProfile != null ? state.activeProfile : "";
        this.autoAcceptEdits = state.autoAcceptEdits;
        // Older XML files have no editReviewMode: the old flag only meant "do not ask", so the
        // migration target is after_apply and the panel explains it once.
        // 旧配置文件没有 editReviewMode：「自动执行」只表示不再确认，因此迁移到 after_apply，
        // 由面板提示一次迁移说明。
        this.editReviewMode = BEFORE_APPLY.equals(state.editReviewMode) ? BEFORE_APPLY : AFTER_APPLY;
        this.editReviewNoticeShown = state.editReviewNoticeShown;
        this.responseLanguage = normalizeLanguage(state.responseLanguage);
        this.activeTeam = state.activeTeam != null ? state.activeTeam : "";
        this.inlineCompletionEnabled = state.inlineCompletionEnabled;
        this.embeddingModel = state.embeddingModel != null ? state.embeddingModel : "nomic-embed-text";
        // Older XML files have no value here (deserializes as 0) — keep the default.
        // 旧配置文件里没有这一项（读出来是 0），保留默认值。
        this.maxIterations = state.maxIterations > 0 ? state.maxIterations : 40;
        this.contextWindow = state.contextWindow > 0 ? state.contextWindow : 32000;
        this.toolConcurrency = state.toolConcurrency > 0 ? state.toolConcurrency : 4;
        this.subagentConcurrency = state.subagentConcurrency > 0 ? state.subagentConcurrency : 3;
        this.temperature = state.temperature > 0 ? state.temperature : 0.2;
        this.maxTokens = state.maxTokens > 0 ? state.maxTokens : 4096;
        this.commandAllowlist = state.commandAllowlist != null ? state.commandAllowlist : "";
        this.verificationMode = normalizeVerificationMode(state.verificationMode);
        this.verificationProfilesJson = state.verificationProfilesJson != null
                ? state.verificationProfilesJson : "";
        this.rootTokenBudget = state.rootTokenBudget > 0 ? state.rootTokenBudget : 100000;
        this.indexMaxFiles = state.indexMaxFiles > 0 ? state.indexMaxFiles : 50000;
    }

    public boolean isAfterApply() {
        return !BEFORE_APPLY.equals(editReviewMode);
    }

    // Old XML files have no responseLanguage and unknown values are not trusted.
    // 旧配置文件没有 responseLanguage，未知取值也不直接采信。
    public static String normalizeLanguage(@Nullable String value) {
        if (LANGUAGE_ZH.equalsIgnoreCase(value)) {
            return LANGUAGE_ZH;
        }
        if (LANGUAGE_EN.equalsIgnoreCase(value)) {
            return LANGUAGE_EN;
        }
        return LANGUAGE_AUTO;
    }

    // Old XML files have no verificationMode and unknown values are not trusted.
    // 旧配置没有 verificationMode，未知取值也不直接采信。
    public static String normalizeVerificationMode(@Nullable String value) {
        if (VERIFY_RUN_APPROVED.equalsIgnoreCase(value)) {
            return VERIFY_RUN_APPROVED;
        }
        if (VERIFY_OFF.equalsIgnoreCase(value)) {
            return VERIFY_OFF;
        }
        return VERIFY_SUGGEST;
    }

    // Reset privacy confirmation when API endpoint changes (require re-confirmation)
    // 当 API 端点变更时，重置隐私确认（要求用户重新确认）
    public void resetPrivacyIfEndpointChanged(String newEndpoint) {
        if (!apiEndpoint.equals(newEndpoint)) {
            privacyAccepted = false;
        }
    }

    // Check if API is configured (non-empty endpoint)
    // 检查 API 是否已配置（非空端点即可）
    public boolean isApiConfigured() {
        return apiEndpoint != null && !apiEndpoint.isBlank();
    }
}
