# Changelog

Mirror of `plugin.xml` `<change-notes>`: every released version gets one section here, and the
Marketplace entry is copied from it. Core, Shell and VS Code Shell share the numbered release.

## 3.7.3

紧急修复 IntelliJ 2026.1 下的工具窗口启动失败（动效开关读取异常），并为面板初始化失败增加兜底提示。

- **根因**：IntelliJ 2026.1 移除了 `ide.animation.disable` 这个 registry key，`Registry.is(...)` 不再返回默认值，而是抛 `MissingResourceException`；标签条构造时的选中动效正好读它，工具窗口创建在 ChatView 之外再次被中断。
- **修复**：`UiAnim` 对读取做容错并缓存结果（缺失 key 视为「开启动画」），装饰性开关不再能让面板构造失败。
- **兜底**：`AgentToolWindowFactory` 捕获构造异常，就地显示错误面板（异常摘要 + `idea.log` 指引 + 重试按钮），不再留一块空白。
- **验证**：IntelliJ `mvn test` 196 例全部通过；Core 与 VS Code 无改动。

## 3.7.2

3.7.1 的紧急修复：Agent 面板冷启动构造异常导致对话区整块空白（P0）。修正 ChatView 字段初始化顺序，并新增构造回归测试防止复发。

- **根因**：`ChatView` 的 `ScrollFollow` 字段声明在 `BackToBottom` 之后，而该按钮构造期就要读角标文案；字段按声明顺序初始化，读到 `null` 抛 `NullPointerException`，工具窗口初始化失败，对话区整块不渲染。
- **修复**：`ScrollFollow` 声明前移到 `BackToBottom` 之前并加防回归注释；`surefire` 增加 `--add-opens java.desktop/javax.swing`（`JBViewport` 静态初始化需要）。
- **回归测试**：新增 `ChatViewConstructionTest`，在 EDT 上构造 `ChatView` 并断言角标可访问名；已实证旧顺序下该用例失败。
- **验证**：IntelliJ `mvn test` 196 例全部通过（新增 1 例）；Core 与 VS Code 无改动。

## 3.7.1

3.7.1 复审整改与交互整改：R01–R07 缺陷修复、UI-S01 行级 Keep/Undo、账本能力门、未收尾调用保留 unknown，以及输入区、滚动跟随、三维交付卡与确认卡授权范围。

- **验证**：Core `unittest` 570 例（跳过 2）、IntelliJ `mvn test` 195 例、VS Code `npm test` 170 例全部通过；
  `protocolVersion` 与已声明能力名不变，两端可各自升级。

## 3.7.0

可靠性优先：先确认信任再执行、命令授权结构化、执行记录可核对、验证结论有证据、成本有硬上限。三阶段（3.5 执行安全与恢复 / 3.6 可靠代码理解 / 3.7 验证交付与成本）合成一个构建，Core 与 IntelliJ、VS Code 两个 Shell 同步落地。

- **工作区信任（`workspace-trust-v1`）**：受限工作区不启动进程、不读项目资产、不建索引、不起 MCP，保留历史与安全阅读。两端在 `ide/hello` 后立即下发 `workspace/trust`（`state` / 单调 `epoch` / `root`），Core 拒绝旧 epoch 与其他根目录的授权；握手、重连与重新授予信任都会重新对账。IntelliJ 用平台「受信任项目」状态，VS Code 用 `workspace.isTrusted`，信任结论变化时 epoch +1（多根工作区首次目录变化也算新授权范围）。失败位置直接给授权入口（`chat/error` 的 `TRUST_REQUIRED`），不把用户指向做不了这件事的设置页。
- **结构化命令授权（`command-policy-v1`）**：`run_command` 由 Core 归一化成 `argv` 或 `shell` 两种形态，附可执行身份、项目内规范 `cwd`、`requestHash` 与类别（`inspect` / `build_test` / `arbitrary` / `forbidden`）；授权是一次性 grant，绑定请求哈希、可执行基名、cwd、配置摘要与任务，用尽即失效，配置变化一律吊销。Shell 侧只负责启动与记账：`argv` 不经 shell 直接启动，`shell` 字符串每次都重新确认，Windows 批处理仍要走 `cmd.exe`（例外在确认卡上可见），超时用 `taskkill /T /F`（POSIX 用进程组）杀整棵树。自动执行只存在于受信任工作区里的结构化只读 `argv`；旧的白名单前缀降级为确认卡上的提示（设置页与文案同步更新），`smoke_command` 覆盖「未授信被拒 → 授信 → argv 自动 / shell 确认 / 两种形态均拒绝」。
- **运行时记录与恢复（`execution-recovery-v1`）**：两端各写一份 `executions-v1/journal.jsonl`——进程存在之前写意图，结束后写终态（含退出码与 changeRefs）。Core 重启后通过 `runtime/reconcile`（`snapshotId` / `page` / `pages` / `complete` 分页，每页上限 100 条）合并：有终态就导入，只有意图保持 `unknown`，缺页或不完整的快照不会清除不确定状态，**任何情况都不重放**。日志超过 4 MiB 压缩到未决记录，磁盘写失败不影响已完成的结果。
- **显式终态与结果核对（`task-outcomes-v1`）**：`tool/result` 的 `state` 明确区分 `succeeded` / `failed` / `cancelled` / `not_executed` / `unknown`；取消与超时不再伪装成功，没有退出码就如实缺失；同一 `invocationId` 重复结果不重复计入用量。
- **验证证据（`verification-evidence-v1`）**：只有用户在设置里批准的验证档案（`verificationProfiles`：`profileId` / `executable` / `args` / `label`）才能产生记录，且必须精确命中可执行基名与逐项参数——包装脚本不能借用档案权限。未批准档案的运行仍会记录但一律 `inconclusive`；退出码 0 不等于「测试通过」；运行时有未保存文档（`dirty`）把通过降级为 `inconclusive`；源码/配置改动、撤销、手工编辑都会让旧的通过记录变 `stale`；`verificationMode` 为 `off` 时不产生任何证据。
- **根级预算与成本上限（`root-budget-v1` / `index-policy-v1`）**：新增 `rootTokenBudget`（默认 100000），在派发工具调用之前预留额度，并行子代理无法透支；修复预算内 `reserve()` 在持有非可重入锁时调用自身统计导致的自锁。索引新增 `indexMaxFiles`（默认 50000）与代际原子发布，超限如实报告截断。
- **代码导航（`code-navigation-v1`）**：新增 `code_navigation` 工具（定义 / 引用 / 符号），2 秒与 200 条双上限，`status` 明确为 `ok|unsupported|indexing|timeout|error`；IntelliJ 侧改为语言无关实现——只用 `PsiNamedElement` 与引用解析，不再依赖 Java 插件，因此装在无 Java 支持的 IDE 上也不会缺类。
- **工作区变更提示**：两端新增 `WorkspaceMonitor`（IntelliJ `VFS_CHANGES` / VS Code `FileSystemWatcher`），去抖 400 ms、去重、忽略 `.git` / `node_modules` / `target` 等目录，只上报「哪些路径变了，不传内容」。忽略文件变更触发 `index/policyChanged`，其他路径让先前的验证证据失效（`workspace-changed`）。受限工作区不产生任何事件。
- **设置项双端对齐**：新增 `verification_mode` / `verification_profiles` / `root_token_budget` / `index_max_files` 四个字段，`check-settings` 断言两端一致（现为 21 字段），IntelliJ 设置页新增「可靠性」卡片（验证模式、验证档案、根预算、索引上限与一键授予信任）。
- **协议**：`protocolVersion` 保持 1.0，新增可选能力 `workspace-trust-v1` / `execution-recovery-v1` / `command-policy-v1` / `verification-evidence-v1` / `root-budget-v1` / `code-navigation-v1` / `index-policy-v1` / `task-outcomes-v1`；双方声明才启用，旧 Core 忽略多余字段，旧 Shell 不下发时 Core 用默认值（`suggest` / 100000 / 50000），两端可各自升级。
- **验证**：Core `unittest` **542 例**（跳过 2）、9 个协议冒烟全过；`tests/java-core` **117 例**；插件 `mvn test` **144 例**（含 `AgentBundleParityTest` / `ResponseLanguageTest` / `EditReviewModeTest` 及变更账本、执行队列、命令进程用例）与 `mvn -DskipTests package` 通过；VS Code `npm test` **147 例**、`check:settings` 21 字段一致、`smoke` 与 `smoke:lifecycle` 通过。
- **3.7.0 已知问题与整改（开发分支完成，随 3.7.1 发布）**：[复审报告](docs/RELIABILITY_IMPLEMENTATION_REVIEW_3.7.0.md)对 `cd73e4c..c6690e1` 确认了 7 项缺陷与 1 项 UI 缺陷。3.7.0 发布构建按既定判定照常提供，下列修复不改变 `protocolVersion` 与能力名：
  - `R01` `_git_inspect` 的位置参数没有约束，`git config core.sshCommand …` 这类写操作能借只读分类被自动执行；改为子命令级只读 profile，flags 与位置参数双白名单。
  - `R02` 未声明 `workspace-trust-v1` 的 Shell 原先免于受限模式（fail-open），索引、内联补全、MCP 与项目文件读取全部放行；现一律 fail-closed，`_trust_managed()` 只决定是否额外记录证据。
  - `R03` 两端 `ExecutionJournal` 把意图写盘当作事后证据（写不进只静默），现意图是前置条件：写不进就拒绝启动命令并回 `RUNTIME_STORE_FAILED` / `not_executed`，终态仍只做证据。
  - `R04` 工具调用只写意图不结算，`session/delete` 会被永久拦在 `TOOL_RESULT_UNKNOWN`；现在正常的 `tool/result` 会结算 durable invocation，`unknown` 仍然不结算。
  - `R05` `code_files` 的主键无法用 `ALTER TABLE ADD COLUMN` 迁移，旧库与三列 `ON CONFLICT` 不匹配；改为主键事务化重建，行数据保留。
  - `R06` 验证聚合遇到 `PASSED` 就提前返回通过，失败会被遮蔽；现在按 `profileId` 取当前 attempt，必需检查全部通过才算通过。
  - `R07` 预算预留只在 `run_with_retries` 外层做一次，内部重试不逐次预留；现在下沉到每次 transport attempt，并修正 provider usage 键名未归一化（`prompt_tokens` 与 `in`）导致真实端点预留永不结算的问题。
  - `UI-S01` IntelliJ 行级 Keep/Undo 不带 `changeId`，会被放大成整个变更集的批量动作；现在行级动作始终点名目标文件，集合范围只留给「全部保留 / 全部撤销」按钮。
  - 复审整改后的验证：Core `unittest` **570 例**（跳过 2）、插件 `mvn test` **152 例**、VS Code `npm test` **150 例**。
  - `UI-U0`（[UI 与交互整改方案](docs/UI_INTERACTION_REMEDIATION_DESIGN.md) 的安全语义阶段）：账本动作改为双端同一条能力门——本轮「准备中 / 运行中 / 取消中」、审阅决定已在提交、以及仍有未回报调用时，Keep / Undo / 结束跟踪一律禁用，并在变更条上写出具体原因（IntelliJ `ChangesPanel` 新增一行可见原因，VS Code 变更区新增 `.clock` 行），不再只靠一次性的状态行或静默吞点；Diff 与「打开」只读账本，任何状态下仍可用。规则抽到与平台无关的 `ui/state/LedgerGuard`（配套 `ExecutionState` 取代 `ChatSessionPanel` 私有的 `SendState`），两端共用同一套词汇并可单测；「全部保留 / 全部撤销」改为带目标数量（`全部保留（3）`），并用可见文案与提示说明属于本会话当前变更集、不提交 Git、不替代验证。
- **版本号收口**：`pom.xml`、`plugin.xml` 与内置 Core 可执行文件同步 3.7.0（`agent-core --version` 与 `core/hello.coreVersion` 都应是 3.7.0）。

## 3.4.0

变更审阅：写入默认先落盘再审阅（Diff / 保留 / 撤销），并重构工具执行与回答语言。两个客户端（IntelliJ / VS Code）同步改造，保留 Core 决策、IDE Shell 写文件的架构。

- **编辑审阅模式**：默认 `after_apply`——写入直接落盘并记账，改动进入「待处理变更」，可 Diff / 保留 / 撤销；`before_apply` 保留为可选模式（每次写入先弹 diff 确认）。两种模式下 `delete_file` 都单独确认；旧开关 `autoAcceptEdits` 自动迁移并提示一次，Core 未声明 `change-review-v1` 时如实退回「写入前预览」，不静默写入。
- **变更账本（`changes-v1`）**：双端各在项目 dataDir 保存 manifest 与 SHA-256 原始字节快照（单项 4 MiB、项目 256 MiB、终结记录保留 14 天）；跨轮同路径保留首个 before 与最新 after。`prepared` 崩溃恢复按当前字节判定 applied / aborted / recovery_conflict，不自动续写；Keep 只标记接受、不提交 Git，Undo 要求当前内容等于 AI after 且无 dirty 文档。
- **变更面板与 Diff**：新增 IntelliJ `ChangesPanel`（最多 5 行内部滚动，A/M/D 徽标 + 省略路径 + `+n/-m` + 状态）与 VS Code 变更区；pending 出 Diff/Keep/Undo，conflict 出 Diff/结束跟踪（非删除再加打开），prepared/recovery_conflict 只出 Diff/打开。Diff 左侧为写入前快照、右侧为当前内容，Diff 与「打开文件」在忙碌时仍可用，只禁账本动作。
- **工具执行重构**：副作用顺序屏障（只读调用有界并行，写入/删除/命令独立成屏障，失败后剩余调用标记 SKIPPED_AFTER_FAILURE）；每次执行新增 `invocationId` 贯穿开始/进度/结束与账本；分阶段计时（接收 10s / 排队 900s / 确认 1800s / 执行 30s，命令默认 120s、上限 600s）；`tool/cancel` 幂等取消，同 `invocationId` 同参重复请求返回缓存；双端项目级 FIFO 队列，确认移出写临界区，获批后重新校验。
- **回答语言**：新增 `response_language`（`auto` / `zh-CN` / `en`）与 `ui_locale`。`auto` 跟随用户最新消息的自然语言，判断不出时用界面语言兜底，用户明确的语言要求始终最高优先；语言规则注入 system prompt 并传播到主代理、子代理与团队成员，代码、命令、路径、JSON 键名与错误原文不翻译。
- **聊天体验**：工具过程改为按 `invocationId` 的一条步骤（`tool · 参数 · 1.2s · 摘要 · 错误码 · 状态`），排队/等待/执行/取消/未执行分别展示；两端补齐 reasoning 与 `ask/user`（多选 + 自由输入 + 跳过 + 超时收起）；VS Code 新增 `strings.ts` 中英对照，界面随 IDE 语言切换，设置项与 IntelliJ 对齐 17 项。
- **兼容**：`protocolVersion` 保持 1.0，新增可选能力 `tool-lifecycle-v2` / `change-review-v1`，双方声明才启用；旧 Shell 不下发新字段时 Core 用默认值（`auto` + `zh-CN`），旧 Core 忽略多余字段，两端可各自升级。会话删除前若仍有未决变更会被阻止并提供查看入口。
- **验证**：Core `unittest` **381 例**（跳过 1）、9 个协议冒烟全过；`tests/java-core` 纯逻辑单测 **117 例**；插件 `mvn test` **144 例**（含 `AgentBundleParityTest`、`ResponseLanguageTest`、`EditReviewModeTest` 及变更账本/执行队列/命令进程用例）与 `mvn -DskipTests package` 通过；VS Code `npm test` **147 例**、`check:settings` 17 字段一致、`smoke` 与 `smoke:lifecycle` 通过；`scripts/verify_all.ps1` → **VERIFY ALL PASS**。CI 新增 `shell-java` 作业与 VS Code 双平台矩阵，intellij 作业改为真正运行 test + package。
- **版本号收口**：`pom.xml`、`plugin.xml` 与内置 Core 可执行文件同步 3.4.0（`agent-core --version` 与 `core/hello.coreVersion` 都应是 3.4.0）。

## 3.3.3

3.3.3 修复长任务被误停：停止键增加保护窗口，关闭运行中标签先确认，中断来源全程可追溯。

- **长任务防误停**：停止键与发送共用一个按钮，`chat/start` 毫秒级返回后按钮立刻变停止，此前发送后紧接着的第二下点击（双击 / 补点）会把刚跑起来的任务取消；现在任务起跑 1 秒内的点击视为连点直接忽略，之后一点即停（`ChatComposer` 的 `STOP_GUARD_MS` / `busySinceMs`）。
- **关标签确认**：关闭仍在运行任务的标签先弹一次确认（新增 `session.closeRunning.*` 中英各 3 键），从历史里删除会话复用同一张弹框，不再二次询问；关闭标签与面板释放各写一条 `chat/cancel from ... task=` 日志。
- **取消来源可追**：Core 侧 `chat/cancel` 与 `session/delete` 都记录任务 id 与在跑任务表，任务级 trace 新增 `cancel_request`（含 `reason="session-delete"`），再出现「长任务自己停」时可以直接区分停止键、关标签与进程关停。
- **取消语义收紧**：`_cancel` 的空 `taskId` 不再等于「取消全部任务」（旧的真值判断把空串放大成全局取消），未知 id 只告警不动作；新增 `core/tests/test_cancel.py` 覆盖空串 / 指定 / 未知 / `None` 四条路径。
- **根因结论**：11-24 的两次中断都不是 Core 自发取消——10:27 那次是 `deepseek-flash` 建连 10s 超时重试后失败（网络侧），10:28 那次是 LLM 已 200 OK 后 56s 收到外部 `task.cancel()`（Shell 侧 `chat/cancel`）；同一天 8 轮 / 147s 的 team 任务正常跑完，可排除时长上限。
- **验证**：Core 单测 **319 例**全绿（新增 4 例取消路径）、`mvn -DskipTests compile` BUILD SUCCESS；`pom.xml`、`plugin.xml` 与内置 Core 可执行文件同步 3.3.3。

## 3.3.2

修复任务清单进度不回写与「回到底部」按钮点击无效；新增任务级诊断日志（`~/.agent/logs/tasks`）。

- **任务清单回写**：状态栏每轮重复当前清单快照，并附一句命令式回写要求；连续 3 轮没有 `todo_write` 升级为「已经 N 轮没有回写清单」的直接催促，新一轮开始时提示「沿用上一轮清单」。`todo_write` 描述改为「整表覆盖、每完成一项立刻重写」，空数组由报错改为「清空成功」并广播；缺参 / 非数组 / 条目全部不可用分别给精确报错，不再静默清空。
- **回到底部**：悬浮胶囊由自绘 `JComponent` + `mouseClicked` 改为 `JButton` + `ActionListener`；点击时先 `validate()` 再量底部，动画每帧重算终点，并关闭重叠子组件的绘制优化，避免点击吞掉、滚回原地与残影。
- **诊断日志**：新增任务级 JSONL trace（`~/.agent/logs/tasks/*.jsonl`，含派发、工具批次、LLM 轮次、失败摘要与 `dispatchErrors`），同时镜像到主日志；`AGENT_TRACE=0` 或 `--no-trace` 可关闭。
- **版本号收口**：`pom.xml`、`plugin.xml` 与内置 Core 可执行文件同步 3.3.2（`agent-core --version` 与 `core/hello.coreVersion` 都应是 3.3.2）。

## 3.3.1

3.3.0 的维护构建：功能与 3.3.0 完全一致，仅递增版本号，用于在 Marketplace 上承载新的构建。

- **版本号收口**：`pom.xml`、`plugin.xml` 与内置 Core 可执行文件同步 3.3.1（`agent-core --version` 与 `core/hello.coreVersion` 都应是 3.3.1）。
- **无功能变更**：代码、协议、设置页与 UI 均与 3.3.0 相同。

## 3.3.0

Agent 团队：可创建、启用并由项目经理编排多成员协作；默认关闭，不启用时行为与 3.1.2 逐帧一致。

- **内置团队**：`software-dev-team` = 调研员（只读）+ 全栈工程师（可写）+ 测试工程师（可写+终端）+ 代码审查员（只读）；团队说明与协作指令逐字取自需求，作为 PM 剧本注入主代理提示词。
- **自由组合**：团队只是对角色的引用 + 能力授权，`TEAM.md` 支持 builtin → `~/.agent/teams` → `<项目>/.agent/teams` 逐级覆盖；同一角色可在 A 团队只读、在 B 团队授权写。
- **能力模型**：`readonly` / `write` / `command` 三档只对启用团队的成员生效；临时 `subagent_dispatch` 仍然只读（D1 不被削弱），`delete_file` 永不随能力授予。
- **预审检查点（D-A）**：实现阶段前 `team_preapprove` 出一次「计划 + 首个 diff」确认卡；通过后本阶段常规写自动执行，删除、白名单外命令与危险命令仍逐次确认/拒绝。
- **团队黑板**：`team_post`/`team_read` 传递研究、计划、实现、测试、审查交付物，随会话落盘（store v3），重开会话可回看。
- **协议（只增不改）**：`ChatConfig` 新增 `active_team` / `team_max_members` / `team_turn_cap` / `team_auto_after_preapprove`；新增 `team/list`、`team/artifacts`；`chat/subagent` 扩 `teamRunId`/`actor`/`capability`，新增 `chat/artifact`，`tool/invoke` 可带 `member`，`agent/confirm` 新增 `kind="preapprove"`，`core/hello` 能力加 `team`。
- **IntelliJ 接入**：输入区新增「团队」下拉（Core 的 `team/list` 名册，含人数与说明）与「交付物」按钮（`team/artifacts` → 列表→只读全文窗）；预审卡是 `ToolCallCard` 的特化（计划 / 文件 / diff，多行可滚）；成员时间线显示「全栈工程师[write]」；i18n 新增 `ui.team.*` / `ui.preapprove.*`（265 键中英等量）。
- **VS Code 对齐**：新增 `agentCoder.activeTeam` 设置项（与 IntelliJ 的 `settings/update.active_team` 字段对等，`check-settings` 断言 14 项一致）；Webview 团队下拉 + 「交付物」抽屉 + 预审卡（标题 + 多行正文）；`ide/hello` 声明 `team` 能力。
- **兼容护栏**：Core 只在 Shell 声明 `team` 能力时才发预审卡；旧 Shell 收不到也不会把预审误当 MCP 确认。
- **性能基线**：`bench_core.py` 新增帧数 / 字节 / 编解码占比三项指标并支持 `--stream-chunks`；800 段流式实测 1601 帧 / 152.8 KB，JSON 编解码仅占墙钟 2.0%，据此在 ROADMAP §7.4 定下「继续 JSON Lines」的结论。
- **设置页重做**：一列到底的 `FormBuilder` + 表格换成圆角卡片分节（模型与端点 / Agent 行为 / 编辑器与索引 / Git 日报 / MCP 服务 / 命令白名单 / Core 运行环境）。模型改为「左侧列表 + 右侧表单」：新增类型下拉、`JBPasswordField` 密码框与「当前模型」下拉（不必回聊天面板切换）；API Key 字段留空即保持不变，MCP 配置边输边做 JSON 校验，保存时对空名 / 重名 / 缺端点直接报错。
- **输入区**：发送与停止合并为一个按钮（运行中变方块并切换提示），工具栏用细竖线分成「附件 / 模型·团队·交付物 / 自动」三组；状态行耗时在运行期每秒刷新。
- **流畅度**：Core 事件统一归一到 EDT——此前 `chat/todos` / `chat/artifact` / `chat/finish` 在 RPC 读线程直接改 Swing 组件；流式 token 改为入队合批、每批只投递一次 EDT 任务；输入框自增高 60 ms 去抖，底部滚动请求合并，长文本输入与高速流式不再堆积 EDT 队列。
- **思考过程**：此前 Core 只读 `delta.content`，vLLM `--reasoning-parser` / DeepSeek / Qwen3 写在 `delta.reasoning_content`（部分端点用 `delta.reasoning`）与 Ollama 的 `message.thinking` 里的思考被整段丢弃，界面上看不到。现在两个流式累加器各自解析思考字段，经新增的 `chat/reasoning` 通知（`{taskId, delta}`，与 `chat/token` 并行、顺序先于正文）下发；Shell 新增 `ReasoningView` 折成正文上方一行，思考期间展开随到随看，正文一开始就收起为「思考过程 · 12.4s · 3204 字」，点标题仍是**全文**（折叠只隐藏、绝不截断）。历史消息与 `chat/token` 格式不受影响。
- **工具时间线改英文**：`[工具] read_file 执行中...` / `完成|失败` / `[子代理] ... 开始：` / `[确认] MCP 服务 ...` 换成开发者日志风格——`read_file · src/main/App.java · done · 0.4s · summary`、`agent 全栈工程师[write] · start|done|failed · 3.2s · summary`、`mcp server · tool · approval required`、`queued · waiting for session 2 · edit_file`；参数取 `path/command/query/pattern/...` 中第一个命中项，空白压成单空格、超长截断到 120 字。步骤组标题也随之变成 `3 steps · running|done|failed`（`ui.steps.*` 中英两个包同值）。
- **状态不再靠中文关键词嗅探**：删除 `ChatView.isRunningTool(String)` 的 `contains("执行中")`/`contains("开始：")` 与 `StepGroupView` 的 `contains("失败")`，改为 `addToolLine(text, running, failed)` / `add()` 结构化传参；并行调用用 `activeSteps` 计数，「还在跑」不再被先返回的那个工具提前置为 done；`chat/finish` 与 `chat/cancel` 清空在途表，步骤组不会永远停在 running。
- **团队开关修复**：冷启动时 Core 还没起来、`team/list` 名册为空，按钮按 `!teams.isEmpty()` 置灰，而 `UiButton` 的 `isEnabled()` 判断直接把点击吞掉——表现就是「点了没反应」，且名册只在面板构造时拉一次，Core 起来后也不会自愈。现在按钮只随 `busy` 置灰，点击时按需启动 Core 并拉名册；名册为空改为时间线提示「读不到团队名册」，`core/hello` 后自动刷新一次（与 VS Code 对齐），重启 IDE 也能显示上次保存的团队名。
- **验证**：Core 单测 **298 例**全绿（含 D1 只读回归护栏，新增 4 例 `reasoning_content` / `thinking` 分流与「思考先于正文」顺序断言）、9 个协议冒烟 PASS（含 `smoke_team.py`：预审一次 → 成员写自动执行 → 黑板回传）；`mvn -DskipTests compile` 与 `mvn test`（15 例）通过，`npm run compile` 通过，`node scripts/check-settings.js` = SETTINGS PARITY OK。

## 3.1.2

修复标签条上「新建会话」（`+`）与「设置」按钮不显示。

- **图标资源**：`SessionTabsBar` 取的是 `icons/add.svg` 与 `icons/settings.svg`，但包里一直只有
  `agent` / `attach` / `history` / `memory` 四个图标；`UiIcons.icon()` 在文件缺失时退化成
  `EmptyIcon`，两个按钮就成了看不见、只能靠悬停底色判断位置的空白。
- **补齐资源**：新增 `add.svg` / `add_dark.svg`、`settings.svg` / `settings_dark.svg`，与既有图标
  同一套线宽（1.4~1.6）和明/暗取色（`#6B7178` / `#A9AEB4`）。
- **防回归**：`UiIcons.icon()` 加载失败时写 `WARN` 日志而不是静默退化；新增 `UiIconsResourceTest`
  校验面板引用的每个图标都带 `_dark` 变体。

## 3.1.1

适配 IntelliJ IDEA 2026.3（构建号 `263.*`），无功能变化。

- **平台基线**：`pom.xml` 的 `intellij.version` 从 `261.25134.95`（2026.1）升到 `263.7307.259`（2026.3），
  `until-build` 从 `262.*` 提到 `263.*`，安装区间变成 2025.2 ~ 2026.3。
- **Kotlin**：`kotlin.version` 跟平台内置的 `kotlin-stdlib` 一致，`2.3.20-RC2` → `2.4.21-RC`；
  `kotlinx-coroutines-core-jvm` 同步到 `1.11.0-intellij-1`，`org.jetbrains:annotations` 同步到 `26.1.0`。
- **构建工具链**：2026.3 平台的 class 文件版本是 69（Java 25），`mvn compile` 改用 JDK 25（本机可借用 IDE 的
  JBR 25）；`source/target` 仍是 21，插件字节码不变。`verify_all.ps1` / `build_plugin.ps1` / CI 都加了
  JDK 25 检查或改用 JDK 25。
- **Git 依赖**：263 把 Git 插件拆成 frontend / shared / backend，`com.jetbrains.intellij.vcs:git` 只剩插件描述符，
  新增 `git-backend` / `git-shared` 两个 `provided` 依赖提供 `git4idea.*`。
- **核心包版本**：`pom.xml`、`plugin.xml` 与内置 Core 可执行文件同步 3.1.1（`agent-core --version` 与
  `core/hello.coreVersion` 都应是 3.1.1）。

## 3.1.0

对话渲染与界面视觉重做（`docs/UI_OVERHAUL.md` 记录了设计令牌与组件清单）。

- **渲染内核**：不再用 `JEditorPane` + `MarkdownRenderer.toHtml` 重建整段 HTML。Markdown 先解析成
  块模型（标题 / 段落 / 列表 / 代码块 / 引用 / 表格 / 分割线），再由自绘块视图排版；流式只重解析
  尾部块（`IncrementalParser`，40 ms 合并窗口），长回答不再掉帧、不跳滚动条。
- **布局**：`BlockListLayout` 按宽度缓存每块高度，只失效被修改的块；超过 120 块折叠为一行
  「查看更早的 N 条消息」，分批展开。
- **消息容器**：用户消息右对齐气泡、助手卡片（角色 chip + 元信息 + hover 复制）、步骤组
  （连续的 `[工具]`/`[子代理]` 行合并为可折叠时间线）、提示/错误细状态行。
- **面板**：`SessionTabsBar` 自绘标签（选中指示条、运行中呼吸点、hover 关闭、`Ctrl+Tab`/`Ctrl+1..8`
  切换、溢出折叠为 `»`）、状态行下移到输入区上方、`EmptyState` 建议卡、浮动卡片输入区
  （焦点环、圆形发送、自绘附件 chip）、`TodoStrip` 自绘状态标记。
- **弹窗**：历史与记忆共用 `PickerPopup`（顶部搜索 + hover 动作 + ↑↓/Enter/Esc），记忆的
  `duplicate` 提示改为行内黄色小字。
- **MCP 确认**：模态对话框改为对话区内的 `ToolCallCard`，Enter 允许 / Esc 拒绝；面板不在屏幕上时
  仍用对话框兜底。
- **主题**：所有颜色走 `JBColor` 在绘制时解析，跟随明/暗/高对比主题即时切换。
- **回退开关**：`-Dagent.ui.classic=true` 仍可退回 3.0 的 HTML 渲染（3.2.0 删除）。
- **模型提问**：新增阻塞式 `ask_user` 工具（1~3 题、每题 2~4 个选项 + 自定义答案）。Core 发 `ask/user`、Shell 回 `ask/userAnswer`，`AskCard` 插在对话区（`Enter` 提交 / `Esc` 跳过）；交互式工具独占一轮，避免“用户还在选、文件已被改”；Shell 在 `ide/hello` 声明 `ask-user`，未声明或超时（30 分钟）时降级为“带假设继续”，`chat/cancel` 会撤销卡片（`ask/withdraw`）。`todo_write` 之后，Agent 又多了一条“先问清楚再动手”的路径。
- 版本号收口：`pom.xml`、`plugin.xml` 同步 3.1.0；`plugin.xml` 的 `toolWindow` 补上图标；新增 `core/scripts/smoke_ask.py` 端到端冒烟与 `tests/test_ask.py`。

## 3.0.0

产品化收口（ROADMAP §7）。

- **记忆沉淀**：对话里出现「以后都…」「不要…」这类偏好，或「不是…而是…」这类纠正时，
  Core 用规则抽取候选，落到 `<项目>/.agent/memories/_pending/`，不进 `memory_overview`。
  面板「记忆」里可确认 / 编辑 / 忽略（`memory/pending`、`memory/promote`、`memory/discard`），
  确认时对已有记忆做相似度提示。
- **会话全文检索**：`sessions.db` 中的 `sessions_text` 镜像 + FTS5（trigram，不支持时回退
  `LIKE`），保存会话时增量索引，首次启动后台全量建索引并上报 `session/indexProgress`。
  `session/search` 返回带 `<mark>` 的片段，历史弹窗顶部搜索框 300 ms 防抖即时搜索。
- **本地用量统计**：`~/.agent/logs/usage.jsonl` 每任务一行，超过 10 MB 轮转为
  `usage-YYYYMM.jsonl`；`usage/report` 按需聚合近 7/30 天，不上报、不做用户标识。
- **性能基线**：`core/scripts/bench_core.py` 记录冷启动、空闲 RSS、单轮延迟、千条会话列表；
  千条列表从 211 ms 降到 105~110 ms（并行读取 + 单连接批量建索引）。
- **i18n**：Shell 按钮、状态行、设置页标签走 `AgentBundle`（`properties` / `_en.properties`），
  IDE 切英文即为英文；Core 提示词与工具描述保持中文。
- Marketplace `change-notes` + 版本号收口（`pom.xml`、`plugin.xml` 同步 3.0.0）。

## 2.7.0

- VS Code：行内补全（`inline.ts`）、设置项补齐与 `settings/update` 一致性断言、
  API Key 迁移到 SecretStorage、历史会话面板。
- 能力矩阵核对表归档到 `vscode/README.md`。

## 2.6.0

- `run_command` 工具：白名单直接执行、其余逐次确认、`rm -rf` / `git push` / `format` 等
  危险命令直接拒绝；两端实现与单测。
- `diagnostics` 工具、`todo_write` 工具 + `chat/todos` 事件 + 会话落盘 + 两端清单 UI。

## 2.5.0

- 上下文预算（`contextWindow`，按 75% 折算历史预算）；用量聚合与 `usageTotal`；
  传输层重试退避；日志落盘与轮转；设置页四项与双端下发对齐。

## 2.4.10

- CI 覆盖 `develop` / `master`；About 文案；`agent_core.__version__` 支持环境变量注入；
  `--version` 与 `core/hello.coreVersion` 一致。
