// Map VS Code settings to the Core ``settings/update`` payload.
// 将 VS Code 配置映射为 Core 的 settings/update 载荷。

import * as vscode from "vscode";

// Endpoint shape wins over the typed provider, mirroring agent_core.llm.detect_provider().
// 端点形状优先于「类型」：OpenAI 形状的网关必须带上 Key，与 Core 的判定保持一致。
function detectProvider(configured: string, baseUrl: string): string {
  const provider = (configured || "").trim().toLowerCase();
  const base = (baseUrl || "").trim().toLowerCase().replace(/\/+$/, "");
  if (!base) {
    return provider || "ollama";
  }
  if (/\/api\/(chat|generate|embed|embeddings|tags)$/.test(base)) {
    return "ollama";
  }
  if (base.includes("/chat/completions") || base.endsWith("/v1")) {
    return "openai_compat";
  }
  return provider === "openai_compat" ? "openai_compat" : "ollama";
}

// Edit review mode: after_apply records the write and offers Diff/Keep/Undo, before_apply keeps
// the per-write preview. Deletes always ask in both modes.
// 编辑审阅模式：after_apply 先落盘并记账（Diff/保留/撤销）；before_apply 保留逐次预览。
// 两种模式下删除文件都单独确认。
export const AFTER_APPLY = "after_apply";
export const BEFORE_APPLY = "before_apply";

export function editReviewMode(): string {
  const configured = vscode.workspace.getConfiguration("agentCoder")
    .get<string>("editReviewMode", AFTER_APPLY);
  return configured === BEFORE_APPLY ? BEFORE_APPLY : AFTER_APPLY;
}

// Answer language, same three values as IntelliJ: auto follows the user's wording and the VS Code
// UI locale, zh-CN / en pin it. Code, commands and raw errors are never translated.
// 回答语言与 IntelliJ 同一组取值：auto 跟随用户措辞与 VS Code 界面语言；代码、命令与错误原文不翻译。
export const RESPONSE_LANGUAGES = ["auto", "zh-CN", "en"] as const;

export function responseLanguage(): string {
  const configured = vscode.workspace.getConfiguration("agentCoder")
    .get<string>("responseLanguage", "auto");
  return (RESPONSE_LANGUAGES as readonly string[]).includes(configured) ? configured : "auto";
}

// Verification mode, same three values as IntelliJ. Only an approved profile can
// produce evidence, and a zero exit code is not the same as "tests passed".
// 验证模式与 IntelliJ 同一组取值；只有已批准的档案能产生证据，退出码 0 不等于测试通过。
export const VERIFY_SUGGEST = "suggest";
export const VERIFY_RUN_APPROVED = "run_approved";
export const VERIFY_OFF = "off";

export function verificationMode(): string {
  const configured = vscode.workspace.getConfiguration("agentCoder")
    .get<string>("verificationMode", VERIFY_SUGGEST);
  return configured === VERIFY_RUN_APPROVED || configured === VERIFY_OFF ? configured : VERIFY_SUGGEST;
}

// Approved verification profiles: the only commands whose exit code may become evidence.
// 已批准的验证档案：只有这些命令的退出码能成为验证证据。
export function verificationProfiles(): Array<Record<string, unknown>> {
  const configured = vscode.workspace.getConfiguration("agentCoder")
    .get<unknown[]>("verificationProfiles", []);
  return Array.isArray(configured)
    ? configured.filter((item): item is Record<string, unknown> => !!item && typeof item === "object")
    : [];
}

// The key lives outside the settings (SecretStorage / env, see secrets.ts), so it
// is passed in rather than read here.
// Key 不在设置里读（见 secrets.ts），由调用方传入。
export function collectSettings(apiKey: string): Record<string, unknown> {
  const config = vscode.workspace.getConfiguration("agentCoder");
  const configured = config.get<string>("provider", "ollama");
  const baseUrl = config.get<string>("baseUrl", "http://localhost:11434");
  const settings: Record<string, unknown> = {
    provider: detectProvider(configured, baseUrl),
    base_url: baseUrl,
    model: config.get<string>("model", "qwen2.5:7b"),
    // Same field set as the IntelliJ pushSettings payload (§4.5).
    // 与 IntelliJ pushSettings 下发同一套字段（§4.5）。
    embedding_model: config.get<string>("embeddingModel", "") ?? "",
    max_iterations: config.get<number>("maxIterations", 40),
    context_window: config.get<number>("contextWindow", 32000),
    temperature: config.get<number>("temperature", 0.2),
    max_tokens: config.get<number>("maxTokens", 4096),
    tool_concurrency: config.get<number>("toolConcurrency", 4),
    subagent_concurrency: config.get<number>("subagentConcurrency", 3),
    // Team switch: empty string means "no team", the 3.3.0 default.
    // 团队开关：空串表示不启用，即 3.3.0 的默认值。
    active_team: config.get<string>("activeTeam", "") ?? "",
    // Both shells push the same knob so the Core mirrors it in every tool/invoke.
    // 两端下发同一个字段，Core 在每次 tool/invoke 里回传。
    edit_review_mode: editReviewMode(),
    // Answer language + shell locale: the Core turns them into one prompt paragraph shared by the
    // main agent, every subagent and every team member.
    // 回答语言与界面语言：Core 据此生成一条提示词段落，主代理/子代理/团队成员共享。
    response_language: responseLanguage(),
    ui_locale: vscode.env?.language || "zh-CN",
    // 3.7 knobs, pushed so both shells configure one Core identically.
    // 3.7 开关，两端下发同一套字段，Core 行为一致。
    verification_mode: verificationMode(),
    root_token_budget: config.get<number>("rootTokenBudget", 100000),
    index_max_files: config.get<number>("indexMaxFiles", 50000),
  };

  const profiles = verificationProfiles();
  if (profiles.length > 0) {
    settings.verification_profiles = profiles;
  }

  if (apiKey) {
    settings.api_key = apiKey;
  }

  const mcpServers = config.get<unknown[]>("mcpServers", []);
  if (Array.isArray(mcpServers) && mcpServers.length > 0) {
    settings.mcp_servers = mcpServers;
  }

  // Non-empty overrides the Core's built-in list; empty keeps the defaults.
  // 非空列表覆盖 Core 内置白名单，空列表继续用默认值。
  const allowlist = config.get<string[]>("commandAllowlist", []);
  if (Array.isArray(allowlist)) {
    settings.command_allowlist = allowlist
      .map((entry) => String(entry).trim())
      .filter((entry) => entry.length > 0);
  }
  return settings;
}

// Deprecated: the old "auto run" flag only lives on for old settings files.
// 已弃用：旧的「自动执行」开关只用于兼容旧配置。
export function autoAcceptEdits(): boolean {
  return vscode.workspace.getConfiguration("agentCoder").get<boolean>("autoAcceptEdits", false);
}
