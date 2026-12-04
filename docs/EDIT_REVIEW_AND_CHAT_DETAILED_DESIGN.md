# 多文件编辑、变更审阅与双端聊天体验详设

## 1. 设计来源与范围

本文件记录已批准的《IntelliJ 与 VS Code 多文件编辑、变更管理及聊天体验改造详设》的工程契约与实施验收。原始批准计划保持不变。

- 两个客户端同步改造，保留 Python Core 决策、IDE Shell 写文件的架构。
- 默认写入后审阅（after_apply），可选写入前预览（before_apply）。删除始终单独确认。
- 多文件编辑复用 write_file / edit_file / delete_file，不新增复杂批量工具。
- 提供文件列表、原生 Diff、单项/全部 Keep、Undo，重启可恢复记录。
- Keep 不等于 Git 提交；Undo 不覆盖后续手工修改；不自动提交、推送或发布。
- 不提供逐 hunk 接受、Redo、强制覆盖撤销、自动冲突合并或跨文件原子事务。
- 终端、MCP 与外部程序产生的任意变化不属于可保证撤销的范围，不伪造变更记录。
- 两端功能一致，但不共享快照库，不承诺跨 IDE/跨进程协同编辑事务。
- 不重做报告生成器、记忆、索引、Rust 加速和行内补全，维持相关回归。

## 2. 调查与基线

主链路：聊天界面 → Shell RPC → Agent 循环 → 调度器 → tool/invoke → Shell → tool/result → 界面。

已确认：
1. Core 已支持多个调用，但除提问外基本全并发，结果字典按模型 ID 存储。
2. 编辑统一 30 秒超时包含 Shell 排队和用户确认；Shell 写锁内等待确认且不可取消。
3. 远程等待表只按模型 ID 关联，取消没有配套 Shell 取消协议。
4. IntelliJ 的 autoAcceptEdits 可错误跳过删除确认；VS Code 编辑不直接服从有效 permission。
5. 旧快照只有内存文本，缺存在性、后状态、编码、持久化和冲突检查；VS Code 快照跨会话。
6. VS Code 正文纯文本、token 强制贴底，缺 reasoning/ask 事件处理。
7. IntelliJ 工具过程硬编码英文，中文资源也包含 steps/running/done。

这些是源码事实；用户现场“只改一个文件”的唯一原因尚未复现，需要确定性回归验证。

实施前实测：
- Core：319 项 unittest，OK，跳过 1 项；一次未关闭子进程 transport 的 ResourceWarning 待复查。
- VS Code：tsc --noEmit 无诊断；settings parity 通过，两端各 14 字段。
- Python 3.9、Node.js 18；保持兼容。
- Maven 当前使用 JDK 21，IntelliJ 263 SDK 需要 JDK 25 编译，产物仍为 Java 21 字节码。
- D:/Java 未找到 JDK 25；Java 构建尚未验证，不降低 SDK、不修改系统环境、不把 CI 配置当作已通过。

保护既有变动：docs/walkthrough/README.md 已修改；scripts/publish_plugin.ps1 已删除；根目录彩票与检查脚本未跟踪。均不属于本任务，不覆盖、恢复或清理。

## 3. 调度、身份与生命周期

### 3.1 顺序

内部 effect 分类为 read_only / interactive / side_effect，默认未知副作用；不能根据 permission=auto 推断只读。

- 连续只读调用有界并行，结果保留输入位置。
- 副作用是顺序屏障：等前一批完成，再独立执行，后续等待。
- 文件修改、删除、恢复、命令及状态变更均为屏障。
- ask_user 所在批次仅执行提问；其余返回 DEFERRED_AFTER_ASK，模型根据答案重规划。
- 副作用失败后，剩余调用返回 SKIPPED_AFTER_FAILURE；已成功文件保留待审阅。
- 团队派发不持有文件锁，避免父子死锁。

### 3.2 身份

- 模型 ToolCall.id 只用于模型消息配对。
- 每次执行新建 UUID invocationId，贯穿开始/进度/结束、等待表、账本。
- taskId 对应一次用户请求，sessionId 对应聊天，agentId 对应主代理/具体子代理实例。
- 子代理继承用户 sessionId/taskId，使用独立 agentId，不把临时子会话 ID 当文件归属。
- 同一响应中缺失/重复的模型 ID 在保存历史前规范化。
- UI 按 invocationId 更新一条步骤，不能按开始/结束日志行计数。

### 3.3 时间与取消

状态：queued → awaiting_approval → running → succeeded / failed / cancelled。

- v2 远程调用由 RPC 协调器计时，scheduler 不重复用 30 秒包裹。
- 接收 10 秒、排队 900 秒、确认 1800 秒、普通实际执行 30 秒。
- 命令实际预算默认 120 秒、最大 600 秒；Core/Shell 一致。
- Shell 每 5 秒发阶段/存活信息，20 秒无响应进入异常核对，不断言未写入。
- 子代理/团队预算只扣活跃时间；全部活动子操作等待队列或用户时暂停，重叠时间不重复扣减。
- 两 Shell 使用项目级 FIFO 副作用队列，确认发生在实际写临界区之外，获批后重新校验。
- 取消标记 taskId/invocationId，移除排队项、关闭确认，排队后/快照前/提交前复查取消。
- 已进入原子提交的操作如已落盘，仍记录真实结果；停止不会自动 Undo。
- 断连、关闭标签与 Core 退出撤销相关排队工作；账本不丢失。
- 未知结果不自动重试；先核对 invocationId；未核对路径禁止新副作用。

## 4. 变更账本

### 4.1 归并与模型

每会话一个开放 review set。跨轮同路径保留第一次 before、最新 AI after 和操作日志。Keep/Undo 后记录终结，下一次修改使用新的 changeId 和基线。全部解决后关闭集合。

其他会话写入有未决记录的相同路径返回 PENDING_CHANGE_OWNED_BY_OTHER_SESSION；不同文件可继续。手工变化不自动并入 AI 基线。

- ChangeSet：schemaVersion、id、sessionId、projectRootIdentity、revision、创建/更新/关闭时间。
- FileChange：id、changeSetId、相对路径/规范路径键、created/modified/deleted、before/after、状态、操作和任务 IDs、成员、可选增删行数、冲突原因及 revision。
- before/after：exists、SHA-256、blobRef、byteLength、charset、BOM、必要文件属性。
- 文件状态：pending / kept / undone / conflict / net_zero。
- EditOperation：invocationId、agentId、toolCallId、toolName、taskId、前后引用、准备/提交时间，以及 prepared / applied / aborted / recovery_conflict。
- 未计算的行数为空，不能假装为零。

### 4.2 持久化

- 各 Shell 项目 dataDir/changes-v1 下保存 JSON manifest 与 SHA-256 原始字节 blobs。
- 原始内容不发给 Core，不混入聊天、搜索索引或日志，不放进项目 Git。
- manifest 临时文件刷盘并替换；项目写入前持久化 prepared 与前后快照，写成功后提交 applied 再报告成功。
- 重启 prepared 恢复：当前等于 after → applied；等于 before → aborted；否则 recovery_conflict，不自动写。
- 每个 before/after 限制 4 MiB；项目预算 256 MiB；已终结保留 14 天，空间不足优先清理无引用已终结 blobs。
- 未决/冲突/prepared 不自动清理；仍超限则在写入前拒绝，不无快照写入。
- 缺失/损坏快照显示错误，不清空记录伪装恢复成功；旧内存快照不猜测迁移。

### 4.3 安全文件适配

1. 规范化根与真实祖先，拒绝越界、目录、设备、symlink/junction 写路径。
2. 未保存文档返回 DIRTY_DOCUMENT，要求保存后重读，不 saveAllDocuments。
3. read_file 记录 agentId/taskId/path 读取版本；编辑成功更新。已有文件写/删基于最新读取或成功编辑版本。
4. 支持可选 expected_hash；省略用读取记录。创建必须原路径不存在，读取错误不是空文件。
5. 提交前复核哈希、存在性、文档版本、取消；变化返回 FILE_CHANGED。
6. 保留原编码/BOM/未触及换行；不能无损编码则拒绝。新文件 UTF-8 无 BOM。
7. 支持 UTF-8、带 BOM UTF-16LE/BE、GBK；恢复以原始字节为准。
8. IntelliJ 对接 WriteCommandAction/VFS；VS Code 对接 workspace 文件 API，禁止磁盘写完保存旧 dirty buffer。
9. IDE 文档变化和外部变化进入冲突核对，不自动重试覆盖；不承诺操作系统外部进程的通用 CAS。
10. 核对实际落盘字节，格式化/外部变化保留证据，不报告虚假成功。

### 4.4 用户操作

- Keep：仅标记接受，不改文件、不提交 Git。
- Undo：当前内容/存在性必须等于 AI after，且无 dirty 文档；新增恢复为不存在，修改恢复 before，删除仅在仍不存在时恢复。
- 成功才终结记录，失败保留快照；不删除原有目录、不递归清理目录。
- 冲突提供 Diff/打开/明确确认后保留当前内容并结束跟踪，不提供强制覆盖。
- 全部操作限当前会话，按集合 revision 快照与 actionId 幂等处理；冲突跳过，安全项继续并汇总结果，不宣称原子回滚。
- 任务执行/取消未确认/状态未稳定期间禁用 Keep/Undo，Diff 可用。
- revert_file 仅恢复本会话待处理文件最后一次成功操作，不能撤销已 Keep 或其他会话记录。

## 5. RPC 与兼容

protocolVersion 保持 1.0，可选能力 tool-lifecycle-v2、change-review-v1，双方声明才启用完整功能。

| 消息 | 扩展 |
| --- | --- |
| tool/invoke | sessionId、agentId、invocationId、执行预算 |
| tool/progress | invocationId、taskId、单调阶段及时间 |
| tool/cancel | taskId、可选 invocationId、reason，幂等 |
| tool/result | invocationId、终态、errorCode、changeRefs、fileRevision |
| chat/toolStart / chat/toolEnd | invocationId、结构化状态、耗时/错误码 |
| changes/update | sessionId、changeSetId、revision、摘要，无正文 |
| changes/snapshot | 重连按会话分片，每片最多 100 项，最后一片完成才替换 |
| chat/start | review revision、语言提示；同会话重复启动 SESSION_BUSY |

- 旧字段保留；新 Core 对旧 Shell 使用唯一传输 ID 并回映模型 ID。
- 能力不足时 after_apply 不静默写入，提示升级或明确切回旧预览；旧预览不宣称可靠取消/持久化 Undo。
- 同 invocationId 同参数重复请求返回缓存，不重复写；不同参数报协议错误。
- 落盘幂等记录随日志持久化，不自动重放未决写入。
- 迟到结果不能串任务；真实文件结果仍进入账本。
- Core Session/SessionStore 保存可选摘要，兼容旧数据；Undo 后下一轮要求重新读取，不继续假定旧改动存在。

## 6. 聊天界面

布局：会话栏 → 正文/折叠过程/可选思考 → 可折叠待处理变更 → 状态 → 多行输入及附件/模型/团队/编辑模式/发送停止。

- 变更区最多默认 5 行，内部滚动，高度约不超过对话 30%；文件行显示类型、路径、计数、Diff、Keep、Undo。
- 状态明确区分待确认、保留、撤销、冲突、恢复待核对；长路径 tooltip，删除项仍可看快照。
- 差异后台计算，采用有界算法，超预算不显示假计数。
- 工具开始/结束更新同条记录；成功折叠，失败摘要可展开；排队/等待/执行/取消/未执行分别展示。
- 正文与工具交错时封闭片段；无 token 的 fullText 可见，终态不重复追加。

IntelliJ：复用 UiTheme/UiMetrics/Markdown/40ms 合批；新增 ChangesPanel，StepGroupView 结构化；项目级服务路由文件执行；DiffManager 展示只读快照；保留附件、团队、待办和复制。

VS Code：拆分宿主桥、view model、Webview 入口/样式，不引入大型框架。markdown-it 14.1.x + esbuild 0.25.x（Node18兼容，锁补丁版本）；token 建 DOM、textContent，禁 raw HTML，不拼危险 innerHTML。仅允许 http/https 与宿主验证项目链接，禁止 command/javascript，不自动加载远程图片。保持 CSP/nonce；消息传 changeId，不信任任意路径。

- ready 后发送完整状态再增量，宿主保留 view model；约 40ms 合批。
- 仅原本在底部才跟随，否则显示回到最新。
- 补齐 reasoning、ask/user、ask/withdraw，支持多选/自由输入/跳过。
- TextDocumentContentProvider + vscode.diff，不遗留临时明文。
- 输入自动增高约 8 行；Enter 发送、Shift+Enter 换行、保留 Ctrl/Cmd+Enter；IME 不误发。
- 支持键盘、可访问性、深浅/高对比主题及窄面板。

## 7. 设置、语言与会话

- 界面跟随 IDE 语言；IntelliJ 沿用 AgentBundle，VS Code 使用本地字符串表。
- response_language：auto / zh-CN / en；用户明确语言要求最高，否则跟随最新用户自然语言，参考会话与 UI locale，不从代码标识猜英文。
- 任务级语言传播到主代理、子代理、团队；移除角色强制中文冲突。代码、命令、路径、JSON、错误原文不翻译；不对结果二次翻译。
- reasoning 仅可选折叠原样展示，不承诺重写其内部语言。
- editReviewMode：after_apply 默认、before_apply 可选；两种成功写入均记账，删除始终确认。
- 旧 autoAcceptEdits 弃用但兼容；首次迁移告知 after_apply 与切回入口，不覆盖删除权限。
- 团队预审不等于 Keep，不豁免安全检查。
- 设置页/输入区/loadState/settings parity 同步，任务启动冻结配置。
- 会话状态 idle/starting/running/stopping/finished；starting 即防重复发送，补齐启动期间取消。
- 同会话一个主任务；事件按 taskId 路由，迟到事件不污染当前会话。
- 关闭标签保留账本；历史恢复读取本地账本。删除有未决变更的会话被阻止并提供查看入口。
- 历史被外部删除时仍可从项目待处理变更入口访问孤立记录；重启先核对再开放按钮。

## 8. 实施阶段与验收

| 阶段 | 工作 | 出口 |
| --- | --- | --- |
| 0 | 设计落库、基线、保护用户变动、JDK 检查 | 已有验证与阻塞透明 |
| 1 | 先写回归，调度/身份/计时/取消/幂等/双端队列/删除权限 | 三文件顺序成功、命令屏障、取消不迟写、重复不重复执行 |
| 2 | 共用契约案例、双端字节账本、安全版本、恢复、Keep/Undo、Core摘要 | 两端相同安全案例，失败不虚报/不丢快照 |
| 3 | IntelliJ 变更面板、Diff、过程、恢复、设置/文案 | 完整修改→Diff→接受撤销→重开流程 |
| 4 | VS Code 同步、Markdown/ready/滚动/提问/安全消息 | 同等流程，重建不丢状态 |
| 5 | 语言/兼容、完整自动化与GUI、文档 | 四项需求有实现和验证证据 |

测试矩阵：
- 调度：只读并发、读写屏障、同文件依赖、重复 ID、ask 后重规划、失败跳过、长确认、子代理预算、取消竞态/断连/迟到/新旧能力。
- 文件：新增修改删除、空文件区分、净零变化、手工已保存/未保存、重建删除文件、原有 Git 脏改、跨轮/跨会话、编码换行、越界/链接/只读/超限、prepared 各崩溃点、缺 blob、配额、恢复重试、全部操作部分冲突。
- 界面：步骤去重、终态、fullText、交错流、语言策略、资源/设置一致性、HTML/URI/伪造 ID、防重复发送/IME/启动取消/历史滚动/恢复。

验证入口：Core unittest + 现有 tools/ask/team/v3 等 smoke + 新生命周期 smoke；JDK25 下 mvn test/package；VS Code compile/test/check:settings/smoke；更新 verify_all 和 CI 真正运行新测试。

GUI 两端：深浅主题、320px 面板、长中文路径、20 文件、长回答、复制、手工冲突、关闭恢复、Core重启、停止。使用临时项目；无法运行的明确记未验证。打包检查必须确认使用新 Core，不以源码通过冒充旧 exe 已更新。

完成后仅更新 README、USER_GUIDE、COMPATIBILITY、UI_OVERHAUL 相关章节，不改用户正在修改的 walkthrough/README。

## 9. 实施记录

- 阶段 0：设计已落库，基线见第 2 节。初始未找到 JDK25；后在已安装的 IntelliJ IDEA 2025.2.5 自带 JBR 中找到 OpenJDK 25.0.3（含 javac），仅对 maven 进程临时指定 JAVA_HOME，未修改系统环境、未降低 SDK。
- 阶段 1（Core/Shell 实现完成，待 GUI 验收）：调度屏障、invocationId、分阶段计时、取消、幂等、双端 FIFO 队列与删除确认已实现。Core `python -m unittest discover -s core/tests` 372 项通过（跳过 1）；既有 MCP 相关 ResourceWarning 仍可复现。`mvn -B -f tests/java-core/pom.xml test` 117 项通过；JDK25 下完整 `mvn test` 132 项通过，编译 94 个源文件。VS Code `npm test` 133 项通过。`smoke-lifecycle.js` 通过（三文件顺序、同文件依赖、命令屏障、重复 ID、取消不落盘、部分成功、旧 Shell 兼容）。
- 阶段 2（账本/安全/摘要完成，待真实 IDE 验收）：双端 changes-v1 账本、字节快照、编码、读取版本、配额、prepared 恢复、批量 Keep/Undo、明确确认结束跟踪、中断审阅动作恢复入口（摘要读取时仅核对不续写）已实现，共享 fixture `tests/fixtures/change-ledger-v1.json` 由 Core/Java/TS 共同消费。change-review-v1 摘要经连接级分页同步，chat/start 携带精确 reviewRevision，历史删除有本地与 Core 双重保护。Shell 目前发送完整 changes/snapshot，changes/update 增量未接。
- 阶段 3（IntelliJ 实现完成，待真实 GUI 验收）：
  - 写入门控：`ToolDispatcher` 新增 `reviewSupported` 与 `needsApproval(tool, permission, editReviewMode)`；仅当 `after_apply` 且 Core 声明 `change-review-v1` 时 write_file/edit_file 跳过逐次预览，delete_file 与 before_apply 一律确认。能力在 `core/hello` 协商、`close`/`restart` 归零。
  - 变更面板：新增 `ChangesPanel`（标题 + 全部保留/全部撤销，最多 5 行内部滚动）。行显示 A/M/D 徽标、左侧省略路径、+n/-m、状态标签；pending 出 Diff/Keep/Undo，conflict 出 Diff/Release（非删除再加打开），prepared/recovery_conflict 只出 Diff/打开，等下次摘要核对落定。忙碌时只禁账本动作，Diff/打开始终可用。
  - Diff 与打开：`ToolDispatcher.changeDiff` 校验会话归属后返回 before/after 字节，冲突或未稳定时额外捕获当前字节；`ChatSessionPanel` 用 `FileText.decode` + `DiffContentFactory/SimpleDiffRequest/DiffManager` 展示左侧快照、右侧当前（或在快照），打开走 `LocalFileSystem` + `FileEditorManager`。
  - 动作与通知：单飞 `reviewActionPending` + `UUID` actionId，集合 revision 随请求发送；keep_current 先前置 EDT 确认，再 `confirmCurrent.approve` → verify → acceptCurrent。结果按成功/冲突/失败汇总成一条提示，随后刷新摘要。
  - 推送链路：写工具完成后 `reviewSync` → `AgentCoreService.refreshReview`（内联 owner 校验）→ `reviewListener` → `AgentChatPanel.onReviewSummary` → `ChatSessionPanel.applyReviewSummary`；无连接时直接读本地快照。
  - 步骤与文案：一次工具调用一条步骤（invocationId 优先），状态用 step.*；子代理行、用量、忙态、断连、兼容提示全部走 AgentBundle（中英两套）。
  - 设置：`ReportSettingsState.editReviewMode` 默认 `after_apply`，旧 `autoAcceptEdits` 仅作迁移来源并首次提示；设置页加「编辑模式」下拉（after/before + 说明），输入区 chip 与设置页双向一致，每次发送前 `settings/update` 下发 `edit_review_mode`。
  - 验证：JDK25 下 `mvn -B -f pom.xml test` 138 项通过（新增 `EditReviewModeTest` 6 项覆盖默认值、显式 before_apply、缺失/未知值回退、旧开关迁移与提示标记）。
- 阶段 4（VS Code 实现完成，待真实 GUI 验收）：
  - 写入门控：`ToolRunner.setEditReview(afterApply, supported)` + `skipPreview`；只有 after_apply 且 Core 声明 `change-review-v1` 时 write_file/edit_file 跳过 `confirmEdit`，delete_file 始终 `confirmAction`。设置页改动经 `onDidChangeConfiguration → refreshEditMode` 同步门控与面板，无账本能力时面板如实显示「写入前预览」。
  - 变更面板：`ChatPanel.setChanges/rowsOf` 只下发可处置状态（pending/conflict/prepared/recovery_conflict），行显示 A/M/D、省略路径、+n/-m、状态；pending 出 Diff/保留/撤销，conflict 出 Diff/打开/结束跟踪，prepared 只出 Diff/打开；`canAct` 与忙态仅禁账本动作，Diff 始终可用；头部「全部保留/全部撤销」仅在有 pending 时可用。
  - Diff 与打开：`ToolRunner.changeDiff` 校验 changeId 属于该会话，两侧取字节快照，二进制/不可解码时给占位文本，冲突或未结算时附当前文件；`diff.ts` 导出 `showDiff` 复用 `agent-preview` 内容提供器 + `vscode.diff`，标签为「快照 / 当前文件（或修改后）」。
  - 动作与通知：单飞 `reviewPending` + `randomUUID` actionId + 集合 revision；keep_current 先前置 modal 确认，再走 verify/acceptCurrent；结果按成功/冲突/失败汇总进时间线，`finally` 刷新摘要。拒绝理由与 Core 错误码一致（SESSION_BUSY/FILE_CHANGED 等）。
  - 结构化步骤：宿主以 `toolTraces` 缓存每次调用的首行标签与起始时间（`chat/toolEnd` 不带 args），key 依次取 invocationId/toolCallId/`call:n`；行文案与 IntelliJ 同形 `tool · 参数 · 1.2s · 摘要 · 错误码 · 状态`，无法归属的进度/结束事件丢弃；本轮取消/失败时 `settleTools` 把未收尾的行标为已取消。
  - 聊天渲染同步：宿主常驻 transcript（user/assistant/system/reasoning）+ 步骤表 + 摘要/忙态/模式，`ready` 后先 `replay()` 全量重发再增量；token 40ms 合批，仅读者原本在底部才跟随；reasoning 走独立通道折成「思考过程」块，正文开始即封闭；ask/user 渲染选项/多选/自由输入/跳过，回答走 `ask/userAnswer`，ask/withdraw 收起，停止时立即回跳过而不是等 Core 超时；`ide/hello` 由此声明 `ask-user`（与 IntelliJ 一致）。输入区支持 Enter 发送、Shift+Enter 换行、IME 组合不误发，高度自适应至 180px。
  - 偏离第 6 节：未引入 markdown-it 14.1 与 esbuild 0.25 打包链，改为宿主侧结构化 view model + `textContent` 构建 DOM（理由：为单一渲染引入构建/发布面不划算）。安全约束全部保留：CSP/nonce、禁 raw HTML、消息只传 changeId 与 askId、不信任任意路径。
  - 验证：`npm run compile` 通过；`npm test` 143 项通过（新增 `sessionSteps.test.js` 10 项：步骤键/文案/错误码/无 id/收尾、写后审阅门控、reasoning 通道、提问归一化与回答、超时收起、停止跳过）；`npm run check:settings` 15 字段对齐；`npm run smoke:lifecycle` 通过。
- 阶段 5（语言/设置与回归完成，待真实 GUI 双语验收）：
  - Core 语言策略：`loop.language_instruction(config)` 生成一段系统提示，显式 `zh-CN`/`en` 固定语言；`auto` 要求跟随用户最新消息的自然语言，并以 `ui_locale`（zh 前缀→简体中文，其余→英文）兜底；三种取值都写明「用户明确的语言要求最高」与「代码、命令、路径、JSON 键名与错误原文保留原样，不翻译」。该段在 `run_chat` 拼到 system prompt 末尾，因此主代理、每个子代理与团队成员（都走同一循环、共享任务级 config）自动继承同一语言；`SubagentService._prompt_for(None)` 的默认子代理提示词不再硬编码中文，改为「语言遵循本轮语言规则」。
  - IntelliJ 设置：`ReportSettingsState.responseLanguage`（默认 `auto`，`normalizeLanguage` 大小写不敏感、缺失/未知值一律回落 `auto`），设置页 Agent 卡片新增「回答语言」下拉（自动/简体中文/English）并参与 isModified/apply/reset；`AgentCoreService.pushSettings` 下发 `response_language` 与 `ui_locale`（`DynamicBundle.getLocale()` 取 IDE 消息语言，旧版回退 `Locale.getDefault()`）。AgentBundle 中英两套新增 `settings.language*`。
  - VS Code 设置：`settings.ts` 新增 `response_language`（`agentCoder.responseLanguage`，enum auto/zh-CN/en，非法值回落 auto）与 `ui_locale`（`vscode.env.language`，缺省 zh-CN）；两端 `settings/update` 字段保持 17 项一致。
  - VS Code 界面文案：新增 `strings.ts` 中英对照表（`t()` 供宿主、`strings()` 整表注入 webview 的 `L()`），面板静态标签、动态行（变更区、提问卡、历史、记忆、交付物、团队、待办、思考过程）、角色前缀、确认卡按钮与状态栏文案都随 IDE 显示语言切换；回答语言仍是独立设置，中文界面可以要英文回答。
  - 验证：Core `python -m unittest discover -s tests` 381 项通过（新增 `test_language.py` 9 项：显式中英、auto 两种 locale 兜底、空值等同 auto、用户要求优先、system prompt 注入、保留 base_prompt、子代理默认提示词不再强制中文）；JDK25 下 `mvn -B -f pom.xml test` 144 项通过（新增 `ResponseLanguageTest` 4 项：默认 auto、显式值重载、未知值回落、大小写不敏感；`AgentBundleParityTest` 2 项：中英键集合完全一致、本轮新增界面键两边都非空）；`npm test` 147 项通过（新增 `strings.test.js` 4 项：中英键集合一致且非空、随 env.language 切换、无 env 回落中文、缺参保留占位符）；`npm run check:settings` 17 字段对齐；`npm run smoke:lifecycle` 通过。
  - 界面文案补齐：IntelliJ 侧 `[错误]`/`[错误:code]`/`[提示]`/`[系统]` 前缀、会话默认名与消息条数、记忆来源（纠正/偏好）、删除历史的忙碌与未确认提示、Core 启动失败、Diff 确认标题（修改/删除）与两侧标签、新文件/删除文件/无变化/截断提示、命令执行确认（标题、执行/跳过、工作目录、提示）全部改走 AgentBundle；VS Code 侧 `strings.ts` 同步补 `sys.*`/`msg.*`/`diff.*`/`confirm.*`/`history.delete.*`/`changes.keepCurrent.*`，diff 预览与 quick pick 按钮（按下标判定，不用本地化标签作键）、删除文件与命令确认、删除历史会话与「保留当前」确认、变更/历史操作的状态行（含 `[变更]` 结果汇总）都随 IDE 语言切换。
  - 仍为中文的三类（有意保留）：发给模型或 Core 的提示词与工具结果（`ChatAttachment` 附件说明、`tools.ts` 的 `已完成 …`/错误原文）、旧周报生成器的中文模板（`GitLogCollectorService`）、隐私同意弹框（`PrivacyNoticeUtil`）。
  - 剩余项：真实 GUI 的中英切换未执行，见下条未验证清单。
- 验收证据（`scripts/verify_all.ps1` + `scripts/build_plugin.ps1`，2026-12-04，Windows 11 / PowerShell；Maven 进程内临时 `JAVA_HOME` 指向 IntelliJ IDEA 2025.2.5 自带 JBR 25.0.3，未改系统环境；Python 3.9、Node 18.18、Maven 3.9.2）：
  - `verify_all.ps1` → **VERIFY ALL PASS**，无失败步骤：Core 单测 `Ran 381 tests ... OK (skipped=1)`；9 个 Core 协议冒烟全 OK（tools / memory / mcp / subagent / command / todos / v3 / ask / team）；VS Code `npm test` 147 通过（编译 + 单测）、`check:settings` 17 字段一致、`smoke`（RPC）与 `smoke:lifecycle` 均 OK；纯 Java 壳测试 `tests/java-core/pom.xml` 117 通过；`mvn -B test` 144 通过（含 `AgentBundleParityTest` 2、`ResponseLanguageTest` 4、`EditReviewModeTest` 6，以及变更账本/执行队列/命令进程等 117+）；`mvn -B -DskipTests package` OK。
  - `build_plugin.ps1` → Rust 加速器就绪（`native_info` 的 backend/tokenizer/codesoup 均为 `rust`，`core/src/agent_core_native.pyd` 为最新）；PyInstaller 产出 `core/dist/agent-core.exe`（29,614,636 字节，`--version` 输出 `agent-core 3.3.3`）；插件 zip 为 `target/workreport-ai-assistant-3.3.3.zip`（30,909,933 字节 / 29.5 MB），包内已核对 `com.workreport.ai-assistant/agent-core/agent-core.exe` 与新 Core 同尺寸，不是旧产物。
  - 上述打包只证明「产物存在且内置新 Core」；把该 zip 安装到真实 IDE 后跑通双端流程仍未执行。
- 未验证：双端真实 GUI（变更面板、Diff、Keep/Undo、提问卡、Webview 重建、主题/窄面板/IME）、after_apply 默认模式与设置迁移的实际交互、真实 Core 进程重启场景、远程 CI、中英双语界面在真实 IDE 下的整体观感与长文案截断、`workreport-ai-assistant-3.3.3.zip` 在真实 IDE 安装后的运行（含内置 Core 启动）。
