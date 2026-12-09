<div align="center">

# Agent Coding Assistant

**IntelliJ IDEA 插件 + VS Code 扩展 · 由语言无关的 Python Agent Core 驱动**

[![Version](https://img.shields.io/badge/version-3.7.3-blue.svg)](https://github.com/stephen-coding/workreport)
[![IntelliJ](https://img.shields.io/badge/IntelliJ-2025.2--2026.3-green.svg)](https://www.jetbrains.com/idea/)
![Build](https://img.shields.io/badge/since--build-252%20%7C%20until--build-263.*-lightgrey.svg)
[![JDK](https://img.shields.io/badge/JDK-25%20build%20%2F%2021%20bytecode-orange.svg)](https://adoptium.net/)
[![Python](https://img.shields.io/badge/Python-3.9%2B-yellow.svg)](https://www.python.org/)
[![License](https://img.shields.io/badge/license-Apache--2.0-lightgrey.svg)](LICENSE)

插件 ID：`com.workreport.ai-assistant`

</div>

---

## 这是什么

一套本地优先的编码 Agent。**一个 Core，两个 Shell**：

- **Agent Core**（Python，`core/`）：唯一的“大脑”。负责模型调用、工具循环、上下文裁剪、记忆、Skill、MCP、子代理与语义索引；它**不直接碰用户文件**。
- **IntelliJ Shell**（Java 21 + Kotlin，`src/main/`）：底部 `AgentCoder` 工具窗口、编辑审阅与变更账本、文件/搜索/Git 工具、行内补全。
- **VS Code Shell**（TypeScript，`vscode/`）：协议对等的轻量 Shell，共享同一个 Core。

Shell 与 Core 通过 **JSON Lines RPC（stdio）** 通信：Shell 发请求，Core 推送流式事件；Core 需要读写文件时再回调 Shell 执行。因此同一个 Core 可以同时服务 IntelliJ 全家桶和 VS Code，行为一致。

此外它还保留了项目最初的目标——从 Git 提交记录生成周报/日报：这部分已从独立的“报告生成器”迁移为 Core 内置的 **Skill**，通过普通对话触发。

---

## 核心能力

| 能力 | 说明 | 主要实现 |
|---|---|---|
| 流式对话 | token 流式渲染、停止、错误分级；用户消息右侧、Agent 正文左侧，Markdown 按块原生绘制（不再经过 HTML 编辑器） | `ChatView` / `ui/markdown/` / `rpc/server.py` |
| 思考过程 | 读取 `delta.reasoning_content` / `delta.reasoning`（vLLM `--reasoning-parser`、DeepSeek、Qwen3）与 Ollama `message.thinking`，经 `chat/reasoning` 独立通道下发；界面折成正文上方一行，展开即全文 | `llm/streaming.py` / `rpc/server.py` / `ReasoningView` |
| 工具循环 | 一轮 = 一次模型调用 + 该轮全部工具；默认预算 40 轮（5~300 可调） | `agent/loop.py` |
| 并行会话 | 最多 8 个标签各自独立 `sessionId` / `taskId`，事件按 `taskId` 路由；写操作在项目级串行 | `AgentChatPanel` / `ProjectWriteGate` |
| 会话持久化 | 每个会话一个 JSON，Core 重启后按需恢复；历史列表可回放、续聊、删除并回收磁盘 | `agent/store.py` / `session/*` RPC |
| 工具系统 | 11 个 Shell 侧工具 + 10 个 Core 内置工具，按 `auto/preview/confirm` 分级授权 | `tools/remote.py` / `agent/permissions.py` |
| 编辑审阅 | 默认写入后审阅：写入直接落盘并记账，改动进入上方「待处理变更」，可 Diff / 保留 / 撤销；`before_apply` 仍可切回逐次预览，两种模式下删除都单独确认 | `agent/changes/` / `ChangesPanel` / `changes/*` |
| 变更账本 | 双端各存字节级快照（SHA-256、单项 4 MiB、项目 256 MiB、终结记录 14 天），崩溃后按实际字节判定 applied / aborted / conflict，不自动重写；保留不提交 Git | `changes/ChangeStore` / `rpc/change_review.py` |
| 记忆 | SQLite FTS5 检索 + Markdown 镜像；启动时把 overview 注入 system prompt | `memory/` |
| Skill | `SKILL.md` 技能包，内置日报/周报/季报/年报四个报告技能，可被用户级/项目级覆盖 | `skills/` |
| MCP | stdio 与 HTTP 两种客户端，工具以 `mcp__server__tool` 暴露，调用需确认 | `mcp/` |
| 子代理 | 主代理按角色清单派发只读专家（4 个内置角色），支持混合派发、角色级模型/输出契约/超时 | `agent/subagent.py` |
| Agent 团队 | 可开关的多成员协作：团队 = 角色引用 + 能力授权，项目经理派发调研/实现/测试/审查；预审一次后本阶段写入自动执行 | `agent/team.py` / `agent/blackboard.py` |
| 行内补全 | 编辑器 Ghost text（FIM），Tab 接受 / Esc 取消，1.5 s 超时静默降级 | `AgentInlineCompletionProvider` / `llm/completion.py` |
| 语义索引 | 本地 Embedding + SQLite float32 向量，tree-sitter 切块，按 sha1 增量构建 | `codeindex/` |
| 多模型切换 | 模型列表 + 独立的每模型 API Key，输入区下拉即时切换 | `ReportSettingsConfigurable` / `settings/update` |
| 回答语言 | `auto` 跟随你最新一条提问的语言，判断不出时用 IDE 界面语言兜底；也可固定中文或 English，规则传播到子代理与团队 | `loop.language_instruction` / `response_language` |
| Rust 加速 | tokenizer 与代码切块可走 PyO3 扩展，缺失时自动回退纯 Python | `core/native/` |
| 免 Python 分发 | PyInstaller 打包 `agent-core.exe` 并塞进插件 zip | `packaging/agent-core.spec` |

---

## 架构

```
┌──────────────────────────── Shell 层（IDE 侧）────────────────────────────┐
│  IntelliJ 插件 (Java/Kotlin)                  VS Code 扩展 (TypeScript)     │
│  ├─ AgentCoder 工具窗口 / 多会话标签          ├─ Webview 对话视图           │
│  ├─ 文件 / 搜索 / Git 工具（IDE API）         ├─ Node fs / git CLI 工具     │
│  ├─ diff 确认卡 + 变更账本                    ├─ diff 确认 + 账本           │
│  └─ 行内补全 Provider                         └─ （无补全）                 │
└───────────────────────────────────┬───────────────────────────────────────┘
                 JSON Lines RPC over stdio（请求 + 通知，双向）
┌───────────────────────────────────┴───────────────────────────────────────┐
│                        Agent Core（Python 3.9+，单事件循环）               │
│  agent/      主循环 · 调度器 · 权限 · 上下文裁剪 · 状态栏 · 会话落盘       │
│  agent/subagent.py   角色清单 · 只读子代理池                               │
│  llm/        OpenAI 兼容 / Ollama · 流式 · 文本工具调用兜底 · FIM          │
│  tools/      注册表 + 远程工具代理（remote=True 转发给 Shell）             │
│  memory/     SQLite FTS5 + Markdown 镜像                                   │
│  skills/     SKILL.md 加载（builtin → 用户级 → 项目级）                    │
│  mcp/        stdio / HTTP 客户端 + 工具桥接                                │
│  codeindex/  切块 · Embedding · 向量检索                                   │
│  native/     Rust 扩展门面 + 纯 Python 降级                                │
└───────────────────────────────────────────────────────────────────────────┘
```

**职责边界**（改动代码前请先确认自己站在哪一侧）：

1. **Core 只思考与调度**，不写用户文件；`write_file` / `edit_file` / `delete_file` / `revert_file` 一律 `remote=True`，交给 Shell。
2. **Shell 只做 IDE 侧动作**：文件 IO、Git、编辑确认与变更账本、终端命令执行、行内补全。Shell 不实现 Agent 策略——终端命令是否弹窗由 Core 判定（白名单免确认、危险命令直接拒绝，见 [3.0 路线 §5.1](docs/ROADMAP_TO_3.0.md)）。
3. **协议是唯一契约**：新增能力要么加 RPC 方法/通知，要么加工具定义；不在两侧各写一份逻辑（`vscode/src/settings.ts` 复刻的协议判定是唯一例外，用于发送前的即时校验）。

### RPC 一览

| 方向 | 消息 | 方法 |
|---|---|---|
| Shell → Core | 请求 | `ping`、`chat/start`、`tool/result`、`tool/progress`、`changes/update`、`changes/snapshot`、`agent/confirmResult`、`ask/userAnswer`、`inline/complete`、`index/build`、`index/status`、`session/list`、`session/get`、`session/delete`、`session/search`、`memory/pending`、`memory/promote`、`memory/discard`、`usage/report`、`team/list`、`team/artifacts` |
| Shell → Core | 通知 | `ide/hello`（握手：协议版本 + IDE 类型 + capabilities）、`settings/update`（模型/端点/MCP/语言变更即时下发）、`chat/cancel` |
| Core → Shell | 通知 | 共 20 种：`core/hello`、`agent/ping`（3 s 心跳）、`session/indexProgress`、`index/progress`、`memory/pendingChanged`、`chat/token`、`chat/reasoning`（思考过程增量）、`chat/toolStart`、`chat/toolEnd`（按 `invocationId` 一条步骤）、`chat/notice`、`chat/subagent`、`chat/artifact`（黑板投稿）、`chat/todos`、`chat/finish`、`chat/error`、`tool/invoke`（Core 请求 Shell 执行工具）、`tool/cancel`（幂等取消，带 taskId / invocationId）、`agent/confirm`（弹确认；`kind="preapprove"` 为团队预审）、`ask/user`（模型提问）/ `ask/withdraw`（撤题） |

帧格式是一行一个 JSON 对象：请求 `{id, method, params, ts}`，响应 `{id, ok, result}` 或
`{id, ok, error:{code, message}}`；通知省略 `id`。项目根随 `chat/start` 的 `contextSnapshot.projectRoot`
首次上报，Core 据此重绑记忆、Skill、MCP 与子代理角色目录。错误码定义在
`core/src/agent_core/protocol.py`（`LLM_ERROR`、`TOOL_TIMEOUT`、`CONTEXT_OVERFLOW`、`RATE_LIMITED` 等）。

---

## 仓库结构

```
workreport-intellij-plugin/
├── core/                                  # Agent Core（Python，IDE 无关）
│   ├── src/agent_core/
│   │   ├── agent/                         # loop / scheduler / permissions / status / store / subagent
│   │   │   │                              # + team（团队编排）/ blackboard（团队黑板）
│   │   │   │                              # + execution（工具执行队列）/ change_summary（变更摘要 + 恢复核对）
│   │   │   └── subagents_builtin/         # 角色：4 个只读 + 调研员/全栈/测试/审查
│   │   ├── teams_builtin/                 # 团队定义：software-dev-team/TEAM.md
│   │   ├── llm/                           # providers（openai_compat / ollama）+ 流式 / 裁剪 / FIM
│   │   ├── tools/                         # 注册表 + 远程工具代理
│   │   ├── memory/                        # FTS5 + Markdown 镜像
│   │   ├── skills/builtin/                # daily / weekly / quarterly / yearly-report
│   │   ├── mcp/                           # stdio + HTTP 客户端
│   │   ├── codeindex/                     # chunker / embeddings / SQLite 向量库
│   │   ├── native/                        # Rust 门面 + 纯 Python 降级
│   │   ├── rpc/server.py                  # JSON Lines 服务端（方法分发 + 事件推送）
│   │   ├── rpc/tool_execution.py          # 分阶段执行预算 / invocationId / 副作用队列
│   │   ├── rpc/change_review.py           # changes/* 账本 RPC（摘要、分片快照、Keep/Undo）
│   │   └── protocol.py                    # 数据模型 / 信封 / 错误码
│   ├── native/                            # Rust 扩展源码（pyo3 abi3 + tiktoken + tree-sitter）
│   ├── tests/                             # unittest 套件（381 例）
│   ├── scripts/                           # 10 个协议冒烟（CI 跑其中 9 个）+ 性能基线
│   └── packaging/agent-core.spec          # PyInstaller 配置
├── src/main/java/com/workreport/
│   ├── agent/rpc/                         # CoreProcess / JsonRpcConnection / AgentCoreService / PythonLocator
│   ├── agent/changes/                     # 变更账本：ChangeStore / ChangeJournal / ChangeExecutor / ChangeReview
│   ├── agent/tools/                       # File / Edit / Search / Git 工具 + 快照 + 写锁 + 执行队列
│   ├── agent/ui/                          # 工具窗口 / 会话标签条 / 输入区 / 待处理变更 / 设计令牌 / 块渲染
│   ├── agent/inline/                      # 行内补全客户端
│   └── plugin/                            # 模型列表设置页（settings/）+ 旧报告服务（legacy，未注册窗口）
├── src/main/kotlin/com/workreport/agent/inline/   # 平台 inline completion provider 实现
├── tests/java-core/                       # 纯 Java 逻辑单测（不依赖 IDE 平台，JDK 21 可跑）
├── vscode/                                # VS Code Shell（TS）：rpc / session / panel / tools / changes / diff
├── scripts/                               # build_plugin / build_core / build_native / verify_all
├── docs/                                  # Agent 重构详设 / 编辑审阅与聊天详设 / UI 重做 / vLLM 部署
├── .github/workflows/ci.yml               # core / shell-java / intellij / vscode / native / core-exe 六个 job
├── pom.xml                                # Maven：IntelliJ 平台依赖 + 插件打包
└── README.md
```

---

## 快速开始

### 前置要求

| 用途 | 需要 |
|---|---|
| 只跑 Core | Python 3.9+，依赖仅 `pydantic>=2.5`、`httpx>=0.27`（`numpy` 可选，用于向量检索加速） |
| 编译 IntelliJ 插件 | **JDK 25** + Maven 3.6+；**本地无需安装 IDEA**，平台依赖由 Maven 从 JetBrains 仓库拉取。2026.3 平台用 Java 25 编译，旧 JDK 会报 `类文件具有错误的版本 69.0`；插件自身字节码仍是 Java 21（`-source/-target 21`），可跑在 2025.2+ 的 JBR 21 上 |
| 编译 VS Code 扩展 | Node.js 18+ |
| 运行插件 | IntelliJ IDEA 2025.2 ~ 2026.3（`since-build=252` / `until-build=263.*`） |
| 可选加速 | Rust 工具链（cargo）；无 cargo 时自动使用纯 Python 实现 |

### 1) 启动 Core

```bash
pip install -e ./core
python -m agent_core --project-id demo --data-dir "$HOME/.agent/data/demo"
```

Core 从 stdin 读 JSON Lines 请求、向 stdout 写响应与事件，日志走 stderr。命令行只有三个参数：
`--project-id`、`--data-dir`、`--log-level`；另有自检开关 `--native-info`，打印加速后端（`rust` / `python`）后退出。

### 2) IntelliJ 插件

```bash
mvn -q -DskipTests compile        # 编译
```

在 IDE 里用 `Run` → `Plugin` 配置启动沙箱；或直接安装打包产物（见下方“构建与发布”）。
Core 的定位顺序由 `PythonLocator` 决定，**显式配置永远优先**：

1. 可执行文件：设置页「Core 可执行文件」→ `AGENT_CORE_EXE` → 插件内置 `agent-core/` → 从工作目录向上找 `core/dist`
2. 都未命中时回退源码模式：Core 目录（设置页 / `AGENT_CORE_HOME` / 向上查找 `core/`）+ 解释器（设置页 / `AGENT_PYTHON` / `python`）

首次使用：`Tools` → 「模型设置…」（或输入区工具栏的「设置」），填入端点与模型；
vLLM 部署需要 `--enable-auto-tool-choice --tool-call-parser hermes`，否则 Core 会自动降级为纯对话并打一行 `[提示]`。

### 3) VS Code 扩展

```bash
cd vscode && npm install && npm run compile
# 用 VS Code 打开 vscode/ 目录后按 F5 启动扩展开发宿主
# 或者打包安装：
npx @vscode/vsce package && code --install-extension agent-coder-0.1.0.vsix
```

不启 IDE 时可 `npm run smoke` 直接拉起真实 Core 跑一轮对话。设置项以 `agentCoder.` 为前缀，
完整说明见 [vscode/README.md](vscode/README.md)。

### 4) 一键验证

```powershell
powershell -File scripts/verify_all.ps1             # 单测 + 9 个协议冒烟 + Java 编译 + TS 编译/冒烟
powershell -File scripts/verify_all.ps1 -SkipJava   # 仅 Core 与 VS Code
powershell -File scripts/verify_all.ps1 -SkipNode   # 仅 Core 与 IntelliJ
powershell -File scripts/verify_all.ps1 -Native     # 先编译 Rust 扩展，并强制断言后端为 rust
```

冒烟脚本（`core/scripts/smoke_*.py`）不依赖真实模型：它们在本地起一个模拟 OpenAI 兼容端点，
按协议跑通工具调用、记忆、MCP、子代理、终端命令、任务清单、v3 会话、模型提问与 Agent 团队九条链路。改动协议层时优先跑它们。

---

## 使用速览

### 面板

- 底部 `AgentCoder` 工具窗口；顶部标签栏 `+` 新建会话（最多 8 个），`×` 关闭后右侧标签左移补位，会话编号归还并优先复用最小空号。
- 输入区支持多行（`Enter` 发送 / `Shift+Enter` 换行）、拖动分隔条调高、附件内联文本、模型下拉、编辑模式与停止。
- 工具与子代理进度是**英文日志行**，插在对话流里：`read_file · src/main/App.java · done · 0.4s · 摘要`、`agent bug-hunter · qwen2.5-7b · done · 12.4s · 摘要`、`mcp server · tool · approval required`、`queued · waiting for session 2 · edit_file`；连续行合并为 `3 steps · running|done|failed`。`[提示] …` 与 `[错误:CODE] …` 仍是中文，因为内容来自 Core。
- 模型的思考过程单独折成一行：`思考过程 · 12.4s · 3204 字`（英文 IDE 为 `Thinking`）。思考期间展开随到随看，正文一开始就收起，点标题展开**全文**（折叠只隐藏、不截断）；内容不进会话历史。
- 多步任务会在对话区上方显示任务清单（模型经 `todo_write` 维护，`☐ / ◐ / ☑`），全部完成后自动折叠；清单随会话落盘，重开历史仍能看到。
- 模型缺信息时经 `ask_user` 在对话区插一张提问卡（1~3 题、单选/多选 + 自定义答案），阻塞等作答后继续；跳过或界面不可用时带假设继续并标注假设。
- 「历史」按钮列出本机保存的会话；关闭标签不等于删除历史，删除时才取消在跑任务并回收磁盘。

### 权限与编辑

| 权限 | 工具 | 行为 |
|---|---|---|
| `auto` | `read_file`、`list_dir`、`search_code`、`git_log`、`git_diff`、`revert_file`、`diagnostics`、`todo_write`、`ask_user`、白名单内的 `run_command` | 直接执行 |
| `preview` | `write_file`、`edit_file` | 取决于「编辑模式」：写入后审阅（默认）直接落盘并进入待处理变更；写入前预览仍先弹 diff 确认卡 |
| `confirm` | `delete_file`、白名单外的 `run_command`、MCP 工具（服务器可配 `auto_approve`） | 每次询问；用户连续拒绝 3 次即终止当前任务。`delete_file` 在两种编辑模式下都单独确认 |

终端命令的判定在 Core（`agent/commands.py`）：白名单前缀免确认，危险命令（`rm -rf`、`git push`、管道进解释器等）
直接拒绝并告知模型改走 `delete_file`，其余命令弹确认。

写入后审阅下，改动先落盘再进「待处理变更」：Diff 对比写入前与当前，保留只标记接受（不提交 Git），撤销要求文件仍是
AI 写入后的内容；冲突（被手工改过）只提供 Diff / 打开 / 明确结束跟踪，不做强制覆盖。快照保存在项目之外的
`dataDir/changes-v1`，不进项目 Git、不进聊天历史与搜索索引。

副作用（写入 / 删除 / 命令）在项目级 FIFO 队列里串行，确认发生在写临界区之外，获批后重新校验；只读调用仍有界并行。

### 报告生成

报告能力已是普通 Skill，不再有独立窗口：

- 输入「生成今天的日报」，或 `Tools` → 「生成今日日报」，或 VS Code 命令 `Agent: 生成日报`。
- 内置 4 个技能：`daily-report`、`weekly-report`、`quarterly-report`、`yearly-report`；
  搜索顺序为 `builtin` → `~/.agent/skills` → `<项目>/.agent/skills`，后者覆盖前者。
- 数据来源是 `git_log` 工具采集的提交记录（按日期区间），加上你自己的补充说明。

### 子代理

主代理的 system prompt 里带一份由 `SubagentLoader` 生成的角色清单与委派策略，因此**新增角色只需要放一个 `SUBAGENT.md`，不用改代码**：

| 角色 | 职责 | 工具白名单 | 轮次 | 输出 | 超时 |
|---|---|---|---|---|---|
| `code-reviewer` | 逻辑缺陷、边界、可维护性风险 | read_file / list_dir / search_code / git_diff / git_log | 6 | bullets | 240 s |
| `bug-hunter` | 按现象定位根因，给复现路径与最小修复 | 同上 | 6 | bullets | 300 s |
| `test-generator` | 设计正常/边界/异常的测试清单与用例 | read_file / list_dir / search_code | 5 | text | 300 s |
| `general` | 没有专门角色时的通用兜底 | 读类工具 + git_log / git_diff + memory_recall / skill_load | 4 | text | 180 s |

`SUBAGENT.md` 的 frontmatter 支持 `name`、`description`、`tools`、`max_iterations`，以及三个新增项：

```yaml
---
name: doc-writer
description: 文档撰写：按给定结构整理章节，输出中文 Markdown
tools: [read_file, list_dir, search_code]
max_iterations: 5
model: qwen2.5-7b
output: bullets
timeout_sec: 200
---
```

字段含义：`model` 留空表示继承主代理；`output` 取 `text` / `bullets` / `json`（非法值告警后按 `text` 处理）；
`timeout_sec` 默认 240 秒。frontmatter 不支持行内注释，值后面不要再跟 `# …`，否则注释会被当成值。

约束与语义：

- **严格只读**：三个环节（角色定义 → 任务构建 → 注册表过滤）都会剔除 `write_file`、`edit_file`、`delete_file`、`revert_file` 以及递归派发，子代理不可能改文件。
- 一次 `subagent_dispatch` 可以混合多个角色（`tasks` 列表，每项带 `type` / `goal` / `context` / `tools`），旧的 `type` + `goals` 写法仍然有效。
- 角色级 `model` 只覆盖模型名，端点与密钥继续继承主代理；超时到点返回“已跳过”的失败报告，不拖住主任务。
- 角色目录在 Core 启动时扫描并缓存，新增或修改 `SUBAGENT.md` 后需要重启 Core。

### Agent 团队

默认关闭。在输入区选一个团队后，主代理转为「项目经理」：它按 `team_dispatch` 把调研 / 实现 / 验证 / 审查分给成员，
自己只做编排与收口。团队不是另一套子代理，而是**对角色的引用 + 能力授权**：

| 成员能力 | 可得工具 | 说明 |
|---|---|---|
| `readonly` | 读类工具 + `git_log` / `git_diff` | 与临时子代理同级 |
| `write` | 读类 + `write_file` / `edit_file` / `revert_file` | 写入后审阅下改动进「待处理变更」；写入前预览下需预审通过或逐次确认 |
| `command` | 读类 + `run_command` | 命令判定仍在 Core（白名单 / 危险命令拒绝） |

- **预审（D-A）**：实现阶段前调 `team_preapprove` 出一次卡（计划 + 涉及文件 + 首个 diff）；允许后本阶段不再逐文件确认（写入后审阅下仍进「待处理变更」），
  删除与白名单外命令仍需逐次确认。未声明 `team` 能力的旧 Shell 收不到这张卡，退化为逐次确认。
- **成本护栏**：单次最多 `team_max_members=4` 个成员，整轮最多 `team_turn_cap=12` 个成员任务。
- **团队黑板**：`team_post` / `team_read` 传递交付物（`research` / `plan` / `impl` / `test` / `review` / `note`），
  随会话落盘（store v3），重开会话仍能在「交付物」里回看。
- **自定义**：内置 `software-dev-team`，自定义 `TEAM.md` 放 `~/.agent/teams/<name>/` 或 `<项目>/.agent/teams/<name>/`，
  逐级覆盖内置；同一角色在 A 团队可只读、在 B 团队可写。
- **不启用时零变化**：与 3.1.2 行为一致，`subagent_dispatch` 仍严格只读，`delete_file` 永不随能力授予。

### 数据落在哪

| 内容 | 位置 |
|---|---|
| 会话 JSON | `~/.agent/data/<项目位置哈希>/sessions/*.json` |
| 记忆索引 | `~/.agent/data/<项目位置哈希>/memory.db` |
| 语义索引 | `~/.agent/data/<项目位置哈希>/code_index.db` |
| 记忆镜像 | `<项目>/.agent/memories/*.md`（与全局 `~/.agent/memories`） |
| 用户级 Skill | `~/.agent/skills/<name>/SKILL.md` |
| 项目级 Skill / MCP | `<项目>/.agent/skills/`、`<项目>/.agent/mcp.json`（优先于设置页 JSON） |
| API Key | IntelliJ PasswordSafe（按模型名分开存储）；VS Code SecretStorage（首次启动自动迁移，环境变量兜底） |

---

## 工具清单

**Shell 侧（Core 通过 `tool/invoke` 回调，IDE 执行）**

| 工具 | 作用 | 权限 | 超时 |
|---|---|---|---|
| `read_file` | 按行范围读文本，带行号；自动识别 UTF-8 / UTF-16（BOM）/ GBK | auto | 15 s |
| `list_dir` | 列目录（不递归） | auto | 15 s |
| `search_code` | 正则搜索，返回文件与行号 | auto | 30 s |
| `git_log` | 按日期区间取提交记录 | auto | 30 s |
| `git_diff` | 工作区未提交变更 | auto | 30 s |
| `write_file` | 新建或整体覆盖（写入后审阅：直接落盘并记账；写入前预览：先弹 diff） | preview | 30 s |
| `edit_file` | 精确文本替换，要求唯一匹配（权限同上） | preview | 30 s |
| `delete_file` | 删除文件（两种编辑模式都确认） | confirm | 30 s |
| `revert_file` | 按快照回退本会话对该文件的最后一次修改 | auto | 15 s |
| `diagnostics` | 返回项目内的编译错误与告警（最多 50 条，可按路径过滤） | auto | 30 s |
| `run_command` | 执行终端命令，输出截断到 8000 字符 | 白名单 auto，其余 confirm | 120 s（上限 600 s） |

**Core 内置（本地执行）**：`semantic_search`、`build_index`、`memory_recall`、`memory_save`、
`memory_delete`、`skill_list`、`skill_load`、`subagent_list`、`subagent_dispatch`、`todo_write`、`ask_user`，
以及团队工具 `team_list`、`team_dispatch`、`team_preapprove`、`team_post`、`team_read`（始终注册；未启用团队时
`team_dispatch` / `team_preapprove` 直接返回「未启用团队」而不执行）。
MCP 工具在运行时以 `mcp__<server>__<tool>` 动态注册。

---

## 构建与发布

```powershell
# 完整打包：Rust 加速（有 cargo 时）→ PyInstaller 打包 Core → mvn package 并塞进 zip
powershell -File scripts/build_plugin.ps1

# 只重建 Core 可执行文件
powershell -File scripts/build_core.ps1

# 只编译 Rust 扩展（产出 core/src/agent_core_native.pyd，Linux 下为 .so）
powershell -File scripts/build_native.ps1
```

产物：

| 产物 | 路径 | 说明 |
|---|---|---|
| 可安装 zip | `target/workreport-ai-assistant-3.7.3.zip` | 内置 `agent-core/agent-core.exe`，用户机器**不需要 Python** |
| 插件 jar | `target/workreport-intellij-plugin-3.7.3.jar` | 插件本体，不含 Core 可执行文件 |
| Core 可执行文件 | `core/dist/agent-core.exe` | 也可单独被 `AGENT_CORE_EXE` 指定 |

只跑 `mvn package` 而不先构建 Core 时，zip 不含可执行文件，插件会回退到开发模式（需要 Python + `AGENT_CORE_HOME`）。

**CI**（`.github/workflows/ci.yml`，推送到 `develop` / `master` 或提 PR 时触发）六个 job：

| job | 矩阵 | 内容 |
|---|---|---|
| `core` | Ubuntu + Windows × Python 3.9 / 3.12 | 单测 + 9 个协议冒烟（tools / memory / mcp / subagent / command / todos / v3 / ask / team） |
| `shell-java` | Ubuntu + Windows × JDK 21 | `tests/java-core` 的纯逻辑单测（不依赖 IDE 平台） |
| `intellij` | Ubuntu + JDK 25 | `mvn test`（插件单测）+ `mvn -DskipTests package` |
| `vscode` | Ubuntu + Windows，Node 18 + Python 3.11 | `npm test` + `check:settings` + `smoke` + `smoke:lifecycle` |
| `native` | Ubuntu / Windows | 编译 Rust 扩展，并以 `AGENT_CORE_EXPECT_RUST=1` 跑单测 |
| `core-exe` | Windows | PyInstaller 打包 → `--help` / `--version` / `--native-info` 自检 → 校验 zip 内确实含 `agent-core.exe` |

---

## 兼容性与版本

| 项 | 当前值 |
|---|---|
| 插件版本 | 3.7.3 |
| 目标平台（编译用） | `intellij.version = 263.7307.259`（2026.3） |
| 安装区间 | `since-build=252` / `until-build=263.*`（2025.2 ~ 2026.3） |
| Kotlin | `2.4.21-RC`（平台内置 `kotlin-stdlib` 版本），必须与目标平台一致 |
| VS Code | `^1.85.0` |
| 验收基线 | Core 单测 **542 例**（跳过 2 个平台相关用例）、9 个协议冒烟 PASS；`tests/java-core` **117 例**、插件 `mvn test` **144 例**（含变更账本 / 执行队列 / 命令进程用例）、`mvn -DskipTests package` 通过；VS Code `npm test` **147 例** + `check:settings` 21 字段 + `smoke` / `smoke:lifecycle` PASS；`scripts/verify_all.ps1` → **VERIFY ALL PASS** |
| 性能基线 | 冷启动 343~398 ms、空闲 RSS 97.4~97.7 MB、单轮 20.6~22.1 ms、千条会话列表 105~110 ms；传输层 800 段流式 = 1601 帧 / 152.8 KB，JSON 编解码仅占墙钟 2.0%（`core/scripts/bench_core.py`） |

升级平台时 `pom.xml` 的 `intellij.version`、`kotlin.version` 与 `plugin.xml` 的 `since-build` /
`until-build` 必须一起改；版本号规则与多版本测试方法见 [COMPATIBILITY.md](COMPATIBILITY.md)。

### 版本演进（v2.0 → v3.7.3）

| 版本 | 提交 | 主要变更 |
|---|---|---|
| v2.0.0 | `66a18f8` | 插件 zip 内置 Agent Core（免 Python）；设置页更名，新增可执行文件 / Core 目录 / 解释器三个覆盖项 |
| v2.1.0 | `d3e4185` | 模型列表（每模型独立 API Key）+ 输入区模型下拉 + 自动执行；Core 会话抽成项目级服务复用连接 |
| v2.2.0 | `be1b359` | 行内补全（Ghost text，FIM + sanitize + 超时降级）与语义索引；`since-build` 提到 252 |
| v2.2.1 ~ v2.2.4 | 并入 `6605347` | 端点形状优先于「类型」；端点不支持 tools 时降级；Key 一律下发；气泡分侧；输入区重做 |
| v2.3.0 | `6605347` | 多会话并行 + 写操作串行；输入区重做；Markdown 渲染；协议按端点自动判定 |
| v2.3.1 | `811b7a7` | 端点拒绝 `tools` 改为 5 分钟假释，服务端补参数后自动恢复 |
| v2.3.2 | `c0bfffb` | 关闭设置页不再重建 Core；上下文按整轮裁剪，不留孤立 `tool` 消息 |
| v2.4.0 | `fb5a7c2` | 会话落盘 + `session/*` RPC + 历史列表；迭代预算 15 → 40 |
| v2.4.1 | `afec4ac` | 删除历史会话立即回收磁盘（取消任务 → 删 JSON → 打墓碑） |
| v2.4.2 | `eba1945` | 正文里的 `<tool_call>` 解析为真实调用；文件编码自动探测，写回保持原编码 |
| v2.4.3 | `ab746c2` | 长任务裁剪保留最新一轮提问，修 `400 No user query found` |
| v2.4.4 | `1c8cd6c` | `Shift+Enter` 真正换行；任务运行中 `Enter` 降级为换行 |
| v2.4.5 | `72fa5db` | Agent 自检状态栏（轮次 / 工具次数 / 重复 / 失败 / 已改文件）；修关闭标签残留空框 |
| v2.4.6 | `e92230c` | 未知工具报错列出真实工具名，同名连错 3 次停止；会话编号归还复用 |
| v2.4.7 | `43c3785` | 传输层异常写明阶段与端点，不再出现半截 `[错误:LLM_ERROR]` |
| v2.4.8 | `9fb339e` | 上下文裁剪从 O(n²) 改为线性（150 轮 40 s → 0.27 s），会话内存上限 240 条 |
| v2.4.9 | `d9df278` | 子代理角色化派发：`model` / `output` / `timeout_sec`、`tasks` 混合派发、角色清单注入、三层只读护栏 |
| v2.4.10 | `1781f4e` | Core 版本号改为构建注入（`--version` / `core/hello.coreVersion`）；CI 触发分支对齐 `master` |
| v2.5.0 | `914db69` | 上下文预算随模型窗口缩放、多轮用量汇总；传输层重试退避；日志落盘与轮转；设置页四项双端对齐 |
| v2.6.0 | `e6f3b38` | `run_command` 终端工具（白名单 auto / 其余 confirm / 危险命令拒绝）与 `diagnostics`；`todo_write` + `chat/todos` 两端任务清单 |
| v2.7.0 | `bba6051` | VS Code：行内补全、设置项补齐与一致性断言、SecretStorage 迁移、历史会话面板 |
| v3.0.0 | 本次提交 | 记忆候选人工确认、会话全文检索、本地用量统计、性能基线、中英双语 UI、Marketplace `change-notes` |
| v3.1.0 | `e296136` | 对话渲染内核重写（块级 Markdown + 增量解析 + 高度缓存）、标签条/输入区/空态/清单全面重绘、历史与记忆共用 `PickerPopup`、MCP 确认改为内联卡片、模型提问工具 `ask_user` + `AskCard`、`-Dagent.ui.classic=true` 一键回退 |
| v3.1.1 | `793b9be` | 适配 IntelliJ IDEA 2026.3（平台 263.7307.259 + Kotlin 2.4.21-RC），`until-build` 提到 `263.*`；功能无变化 |
| v3.1.2 | `793b9be` 之后 | 修复标签条「新建会话」/「设置」按钮不显示（图标 SVG 缺失导致退化成空图标）；图标加载失败写日志，新增 `UiIconsResourceTest` |
| v3.3.0 | 本次提交 | Agent 团队（默认关闭）：角色引用 + 能力授权、预审检查点、团队黑板、`team/*` 协议；IntelliJ 与 VS Code 双端接入；bench 新增帧数/字节/编解码占比指标 |
| v3.3.1 | 3.3.0 之后 | 维护构建：功能与 3.3.0 一致，仅版本号递增（`pom.xml` / `plugin.xml` / 内置 Core 同步 3.3.1），用于 Marketplace 重新发布 |
| v3.3.2 | 3.3.1 之后 | 修复：任务清单进度不回写、对话区「回到底部」胶囊点击无效；新增任务级诊断日志（`~/.agent/logs/tasks`） |
| v3.3.3 | 3.3.2 之后 | 修复长任务被误停：停止键保护窗口、关标签确认、`chat/cancel` 来源落日志 |
| v3.4.0 | 3.3.3 之后 | 变更审阅（after_apply + 变更账本 + Keep/Undo）、工具执行重构、回答语言 auto/zh-CN/en |
| v3.7.0 | 3.4.0 之后 | 可靠性优先：工作区信任 + 结构化命令授权 + 执行日志与 `runtime/reconcile`、显式终态、验证证据与根级 token 预算、`code_navigation`、双端设置对齐 21 字段 |
| v3.7.1 | 3.7.0 之后 | 复审整改 R01–R07 与 UI-S01、账本能力门、未收尾调用保留 unknown、输入区/滚动/交付卡/确认卡交互整改 |
| v3.7.2 | 3.7.1 之后 | 紧急修复：Agent 面板冷启动空白（ChatView 字段初始化顺序 NPE），并新增构造回归测试 |
| v3.7.3 | 3.7.2 之后 | 紧急修复：IntelliJ 2026.1 下工具窗口启动失败（动效开关读取已移除的 registry key），并新增初始化失败兜底面板 |

M1–M8 的从零落地集中在 `a49411f` ~ `47eafe6`；更早的 `bf89f58` 是重构前最后一次 CDN 下载修复。

---

## 文档导航

| 文档 | 内容 |
|---|---|
| [USER_GUIDE.md](USER_GUIDE.md) | 面向使用者的完整手册：安装、首次配置、面板、状态行、行内补全、语义索引、报告 Skill、MCP、子代理、FAQ |
| [CHANGELOG.md](CHANGELOG.md) | 各版本变更（与 `plugin.xml` 的 `change-notes` 一致，发版时同步到 Marketplace） |
| [docs/AGENT_REFACTOR_DETAILED_DESIGN.md](docs/AGENT_REFACTOR_DETAILED_DESIGN.md) | Agent 重构详设：分层、协议、工具、记忆、Skill、MCP、子代理逐项设计与 M1–M8 验收 |
| [docs/EDIT_REVIEW_AND_CHAT_DETAILED_DESIGN.md](docs/EDIT_REVIEW_AND_CHAT_DETAILED_DESIGN.md) | 3.4.0 编辑审阅与聊天体验：after_apply 账本、工具执行分阶段预算、回答语言与双端验收 |
| [docs/RELIABILITY_FIRST_PLUGIN_EVOLUTION_3.5-3.7.md](docs/RELIABILITY_FIRST_PLUGIN_EVOLUTION_3.5-3.7.md) | 3.5~3.7 可靠性详设：信任横幅、命令授权、执行记录与恢复、索引代际、验证档案与根预算 |
| [docs/ROADMAP_TO_3.0.md](docs/ROADMAP_TO_3.0.md) | 升级路线详设：v2.4.10 → v3.0.0 每个版本的改动位置、协议字段、兼容性与验收标准 |
| [docs/INLINE_COMPLETION_AND_SEMANTIC_INDEX.md](docs/INLINE_COMPLETION_AND_SEMANTIC_INDEX.md) | 行内补全全链路（FIM 报文 / sanitize / 超时降级）与语义索引原理、调试手册 |
| [docs/VLLM_DEPLOYMENT_GUIDE.md](docs/VLLM_DEPLOYMENT_GUIDE.md) | vLLM / 昇腾部署 27B 模型与工具调用参数 |
| [docs/UI_OVERHAUL.md](docs/UI_OVERHAUL.md) | 3.1 界面重做的设计令牌、组件清单与渲染内核说明（供 VS Code 端后续对齐） |
| [COMPATIBILITY.md](COMPATIBILITY.md) | IDE 版本号规则、兼容区间调整、多版本测试方法 |
| [vscode/README.md](vscode/README.md) | VS Code 扩展的设置项、命令与打包说明 |
| [TECHNICAL_DESIGN.md](TECHNICAL_DESIGN.md) | **历史文档**：v2.0 重构前「日报生成器」的实现，仅作对照 |
| [TECHNICAL_ARCHITECTURE.md](TECHNICAL_ARCHITECTURE.md) | **历史文档**：早期 UI / Git 采集 / AI 润色服务的架构说明 |

---

## 隐私与安全

- **本地优先**：配合 Ollama 可完全离线；Core 只与你配置的端点通信。
- **密钥加密**：IntelliJ 端 API Key 存 PasswordSafe（按模型名分开），不写进 `workReportSettings.xml`。
- **数据可控**：会话、记忆、索引全部落在本机 `~/.agent/` 与项目内 `.agent/`；删除即释放。
- **透明外发**：只有对话内容、被工具读取的代码片段、补全所需的光标前后文会发给模型端点；不上传项目全量代码。
- **写操作可控**：编辑模式可随时在「写入后审阅」（默认，改动进待处理变更，可 Diff / 保留 / 撤销）与「写入前预览」之间切换；账本按项目存字节级快照，并行会话的写操作在项目级排队。
- **信任先行**：工作区处于受限模式时不启动任何进程、不读项目资产、不建索引、不起 MCP；命令授权是按请求哈希绑定的一次性 grant，作废后不再生效。
- **执行记录**：两端各留一份命令尝试日志（仅 `~/.agent/data/<项目 locationHash>/executions-v1/journal.jsonl`），只记命令身份、工作目录与退出码，不记环境变量取值；重启后只对账、绝不自动重放。

---

## 贡献

欢迎 Issue 与 PR。提 Bug 请附：IDE 与插件版本、Core 日志（stderr）、复现步骤、是否使用打包版 Core。
改协议或工具定义时请同时更新 `core/tests`、`core/scripts/smoke_*.py` 与相关文档，并确保
`scripts/verify_all.ps1` 全绿。

---

## 许可证

Apache License 2.0，见 [LICENSE](LICENSE)。

---

## 致谢

[IntelliJ Platform SDK](https://plugins.jetbrains.com/docs/intellij/welcome.html) ·
[OkHttp](https://square.github.io/okhttp/) ·
[Ollama](https://ollama.ai/) ·
[Git4Idea](https://www.jetbrains.com/help/idea/git-integration.html) ·
[pyo3](https://pyo3.rs/) / [tiktoken](https://github.com/openai/tiktoken) / [tree-sitter](https://tree-sitter.github.io/tree-sitter/)

<div align="center">

**如果这个项目对你有帮助，请给一个 ⭐️ Star 支持！**

</div>
