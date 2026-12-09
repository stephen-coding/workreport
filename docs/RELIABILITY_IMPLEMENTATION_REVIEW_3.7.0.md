# 可靠性演进方案实施审查报告（3.7.0）

> 状态：审查发现待整改，尚不满足完整方案验收与发布条件。
> 审查基线：`cd73e4c..c6690e1`，覆盖 `214869f`、`ed20d3f`、`83befd7`、`c6690e1` 四个实施提交。
> 本文整理上一轮代码审查及验证证据；文档整理时 HEAD 仍为 `c6690e1`，没有重新运行测试或实施修复。
> 配套文档：[原演进方案](RELIABILITY_FIRST_PLUGIN_EVOLUTION_3.5-3.7.md)、[UI 交互整改方案](UI_INTERACTION_REMEDIATION_DESIGN.md)。

## 1. 审查结论与范围

结论：当前实现已经建立多个可靠性模块，但模块存在不等于生产调用链和验收闭环完成。发现 7 项经定向检查复现的问题，涉及权限扩大、失效开放、持久化顺序、升级兼容、验证结论和预算记账。建议暂缓发布，修复后重新审查并完成候选安装包验收。

本次审查同时关注：

1. 正确性：正常、失败、中断和重试路径能否保持相同安全约束。
2. 完整性：方案承诺是否接入真实 Core、IntelliJ 和 VS Code 路径。
3. 影响：旧数据升级、混合版本、用户已有改动及双端行为是否受影响。

范围和限制：

- 审查对象是整个四提交差异，不是仅最后一条提交。
- 已覆盖关键安全、恢复、索引、验证、预算及双端执行链；没有逐项穷尽全部 69 个变更文件。
- 未修改源码、原方案、配置或发布产物，未进行提交。
- 不纳入此前已有的 walkthrough README 修改、发布脚本删除及彩票/辅助 Python 文件。
- 未跟踪的 `core/budget.*`、`core/direct.txt`、`core/ok.*` 等文件没有被当作测试通过证据。
- 真实 IDE、包内 Core 重启、性能基准和完整跨版本认证未完成。

## 2. 证据分级与优先级

| 标记 | 含义 | 使用边界 |
|---|---|---|
| 定向复现 | 调用生产函数，或以 mock/内存存储驱动生产控制流 | 证明对应条件下的问题，不等于真实 IDE 验收 |
| 静态链路 | 检查请求构造、调用方、处理方及状态变更 | 可确定代码路径；未宣称已经在 GUI 中操作复现 |
| 自动化测试 | 本轮审查实际运行的测试结果 | 仅覆盖所运行测试，不能证明未覆盖行为正确 |
| 实施说明 | 原方案第 13 节记录的交付情况 | 属于实现方记录，不替代独立验证 |

优先级：P1 为安全或执行事实完整性问题，优先修复；P2 为升级、结果可信度或资源约束问题，仍必须在宣称完整交付前关闭。编号用于跟踪，当前全部为 OPEN。

| 编号 | 优先级 | 问题 | 责任子系统 | 当前状态 |
|---|---|---|---|---|
| R01 | P1 | Git 写操作被当作只读探查自动授权 | Core command policy | OPEN |
| R02 | P1 | 缺少 trust capability 时放行受限操作 | Core RPC / 双端握手 | OPEN |
| R03 | P1 | Shell journal 写失败仍可启动命令 | 双端命令执行与 journal | OPEN |
| R04 | P1 | 正常工具结果未结算 durable invocation | Core RPC / runtime store | OPEN |
| R05 | P2 | 旧索引数据库主键迁移不完整 | Core code index | OPEN |
| R06 | P2 | 单项通过掩盖其他验证失败 | Core verification / 结果展示 | OPEN |
| R07 | P2 | Provider 内部重试未逐次预留预算 | Provider transport / budget | OPEN |

## 3. 缺陷详情：问题、修复方向与验收

### R01：Git 写操作被自动授权

位置：[policy.py](../core/src/agent_core/agent/policy.py#L420-L440)，以及同文件 structured argv 判定路径。

**问题与证据**

在 trusted 工作区中，以下参数仅用于调用分类器，返回值全部为 `auto`：

```text
["git", "config", "core.sshCommand", "evil"]
["git", "config", "--global", "core.sshCommand", "evil"]
["git", "tag", "unapproved"]
```

这些 Git 命令没有被实际执行。`_git_inspect()` 检查了选项，却没有严格校验位置参数是否构成写操作。沿 Core permission 到两端执行器的调用链可见，`auto` 会跳过确认，因此能够未经批准修改仓库乃至用户全局 Git 配置。基线默认白名单没有 `git config` 和 `git tag`，这是新增授权扩大。

**修复方向**

- 为每个可自动执行的子命令定义严格的只读 argv 语法、参数数量和选项组合。
- 无法证明只读的形式进入确认；禁止类别继续拒绝，不能被 grant 或 legacy allowlist 放行。
- 同时验证 executable identity、cwd、trust epoch；处理 Git 外部程序、pager、textconv、fsmonitor 等执行入口。
- 自动授权不得只依赖子命令名称或“没有危险选项”。

**验收**

- 上述三类写形式不再返回 `auto`；合法只读用例仍按明确 profile 工作。
- 增加位置参数、`--`、配置作用域、未知选项、wrapper 和可执行文件替换的共享用例。
- 双端集成测试证明需确认时没有绕过确认启动进程；测试使用 stub，不修改真实用户 Git 配置。

### R02：缺少信任能力时失效开放

位置：[server.py](../core/src/agent_core/rpc/server.py#L518-L533)、[MCP 刷新路径](../core/src/agent_core/rpc/server.py#L1026-L1047)。

**问题与证据**

当 Shell 未声明 `workspace-trust-v1` 时，`_trust_managed()` 返回假，多个受限操作跳过信任检查。定向检查使用默认 `TrustService`、空 capabilities，并把 MCP 替换为 `AsyncMock` 后调用真实 `_refresh_mcp()`，观察到：

```text
is_trusted=False
index_block_reason=None
mcp.refresh.await_count=1
```

虽然内部仍为 restricted，索引门没有阻断，MCP 刷新仍被调用。没有实际启动 MCP 服务。该行为与方案要求“缺少安全契约时禁止执行”相反。

**修复方向**

- 缺少有效信任声明、安全 capability 或完整握手时始终 restricted。
- 双端核对 trust/command/recovery 等必需契约；不满足时仅开放安全的本地历史和账本查看。
- 将信任门前移至定位器、项目指令读取、MCP 启动、索引和 inline completion 之前。
- 撤销信任必须取消排队工作、撤销授权并断开项目 MCP；未决副作用保持 unknown。

**验收**

- 无 capability、未握手、过期 epoch、旧 Core/新 Shell 和新 Core/旧 Shell 均 fail-closed。
- restricted 测试中项目代码读取/执行、MCP 启动和远程 embedding 调用次数为零。
- 撤销期间的任务、队列、迟到结果及既有变更仍被正确记录，不伪称取消成功。

### R03：意图记录落盘失败仍启动命令

位置：[executionJournal.ts](../vscode/src/executionJournal.ts#L154-L162)、[tools.ts](../vscode/src/tools.ts#L514-L518)、[ExecutionJournal.java](../src/main/java/com/workreport/agent/tools/ExecutionJournal.java#L213-L225)、[CommandTools.java](../src/main/java/com/workreport/agent/tools/CommandTools.java#L137-L147)。

**问题与证据**

两端 journal 的 `append()` 吞掉写入异常，`intent()` 正常返回后调用方继续启动进程。对 VS Code journal 注入 `ENOSPC` 后，生产 `intent()` 正常返回；后续继续启动来自静态调用链确认，没有真的运行命令。Java 实现存在同类异常处理。

影响：命令可能已经产生副作用，却没有可恢复的 owner intent，破坏方案要求的持久化先于副作用。

**修复方向**

- 执行前意图记录必须成功且满足落盘保证，否则返回 `RUNTIME_STORE_FAILED`，禁止启动。
- 执行后记录失败不能解释为“未执行”，必须保留 unknown 并阻止自动重放。
- 明确 flush/fsync、原子发布和失败状态的职责；不能把“写 API 已返回”直接等同完整持久化。

**验收**

- 两端注入磁盘满、权限失败和原子写失败，进程启动次数均为零。
- 命令已启动后终态记录失败，重启后保持不确定状态，不自动重复执行。
- 故障用例验证 UI 能解释持久化失败，而不是显示普通命令失败后建议无条件重试。

### R04：正常结果只结算内存，不结算 runtime

位置：[server.py 的结果处理](../core/src/agent_core/rpc/server.py#L748-L761)、[结算辅助路径](../core/src/agent_core/rpc/server.py#L793-L806)。

**问题与证据**

正常 `tool/result` 被内存执行层接收，但 `_settle_invocation()` 处理 verification/失效，没有调用 `RuntimeStore.settle_invocation()`。生产持久化结算仅见于 reconciliation。

定向注入成功 `read_file` 结果，得到 `received=True`，durable settlement 调用次数为 0。成功调用因此仍保留为 durable unresolved，可能阻止会话删除，并在重启核对时被错误归为 unknown。

**修复方向**

- 将正常结果的幂等持久化接入生产结果处理链，保留 invocation 归属、状态及 change references。
- 规定结果落盘、内存结算、完成 round checkpoint 与 ACK/终态通知的顺序。
- 迟到、重复、旧 epoch 和 altered invocation 不得修改另一任务或重复记账。
- 文件应用事实仍以 changes-v1 为权威，runtime 只保存引用和核对结果。

**验收**

- 正常成功/失败/取消结果落盘后不再 unresolved；重复结果只结算一次。
- 持久化失败不提前宣称完成；effectful unknown 仍阻断相关新工作。
- 成功操作后正常删除会话不被虚假未决项阻止；重启不重放已完成操作。

### R05：旧索引表无法兼容新冲突目标

位置：[store.py 迁移](../core/src/agent_core/codeindex/store.py#L136-L148)、[新写入 SQL](../core/src/agent_core/codeindex/store.py#L268-L273)。

**问题与证据**

旧 `code_files` 主键为 `(project_path,path)`；迁移只添加 generation 列，新写入使用 `(project_path,path,generation)` 作为冲突目标。使用内存 SQLite 创建旧表，再运行新初始化和 `replace_file()`，稳定得到：

```text
sqlite3.OperationalError:
ON CONFLICT clause does not match any PRIMARY KEY or UNIQUE constraint
```

没有操作用户实际索引数据库。已有用户升级后，索引更新/重建将失败。

**修复方向**

- 通过事务化表重建迁移主键、数据和索引，明确旧代际数据的映射与版本号。
- 迁移失败保留可恢复的旧数据；禁止用清空全部索引伪装为正常迁移。
- 新旧代际同时满足隐私策略；旧向量不能因兼容处理自动变为可用。

**验收**

- 用基线数据库 fixture 测试升级、增量更新、完整重建及重启。
- 中途故障能够回滚，原数据仍可识别；重复初始化不破坏数据。
- 新建库与升级库运行相同检索回归，不仅验证空库。

### R06：验证聚合把“存在通过”当成“整体通过”

位置：[verification.py](../core/src/agent_core/agent/verification.py#L250-L266)。

**问题与证据**

`status_for()` 先检测是否存在 passed。同任务 `unit=passed`、`integration=failed` 时，生产函数仍返回 `passed`，影响任务查询、verification status 及终态展示。

**修复方向**

- 先按 profile、有效 scope、输入 manifest 和最新有效 attempt 归并，再聚合必需检查。
- 保留重跑历史及替代关系，不能只交换 passed/failed 分支。
- stale、inconclusive、未执行和缺失必需证据不能自动升级为 passed。
- 退出码 0 仅代表命令成功退出；测试数量和覆盖率必须来自已验证产物。

**验收**

- 不同 profile 的 passed + failed 不得整体通过。
- 同 profile 失败后当前有效重跑通过、通过后失效、dirty buffers 和缺失检查分别有确定预期。
- 模型输出“测试通过”不能创建 factual record；双端展示与持久记录一致。

### R07：每次 transport attempt 未独立预留预算

位置：[budget.py](../core/src/agent_core/agent/budget.py#L227-L251)、[openai_compat.py 重试](../core/src/agent_core/llm/providers/openai_compat.py#L122-L147)。

**问题与证据**

reservation 包围整个 `chat_stream()`，真实 HTTP 重试却在内部。以 `httpx.MockTransport` 首次返回 503、第二次成功；root limit 与首请求输出预留均为 64，结果是 2 次 HTTP attempt、1 条 reservation、remaining=0。未访问外网。

影响：预算已经耗尽仍可继续发送请求，重试/fallback 费用不被逐次追踪。

**修复方向**

- 每次真实 transport dispatch 前创建独立 request ID 并原子预留。
- 分别处理明确未发送、已知 usage、可能已送达但 usage 缺失的结算。
- 所有 retry、工具不支持 fallback、主代理、子代理与团队共享同一根任务额度。
- 父级只汇总请求记录，不再次叠加子代理合计；embedding 用量独立展示。

**验收**

- 多次 HTTP attempt 对应多条唯一预留；余额不足时第二次请求不派发。
- 并发子任务不能超额争抢；重复响应不重复结算；未知费用不记为零。
- provider fallback、流中断和 retry 路径均有 mock 测试，无需真实计费请求。

## 4. 方案完整性差距

以下是尚未形成端到端闭环的要求，不全部等同新增回归，也不能由“新模块文件已存在”判定完成。

| 领域 | 已有实施基础 | 仍需关闭的差距 |
|---|---|---|
| 启动信任 | trust 状态、Shell 上报、argv 策略 | 信任门晚于定位/启动；撤销未闭环；host executable identity 与启动前复验未完整落实 |
| MCP 与 schema | 参数子集校验、既有 MCP manager | 独立 server startup approval、immutable registry generations、完整统一 schema 验证缺失；项目配置不得自授信 |
| 持久恢复 | runtime、Shell journal、reconciliation | barrier 未成为实际执行门；正常结果结算缺失；task/continue 只创建记录不调度；终态 checkpoint 的 user_request 为空 |
| 诊断与隐私 | 字段过滤、部分 redaction、发现策略 | 自由文本 summary/error 仍可保留源码；远程 embedding 明确同意未接入 |
| 索引与鲜度 | generations、FTS/vector 融合、磁盘 hash | 同步扫描并积存 pending；lexical 写入依赖 embedding 成功；事件/dirty/revision 未闭环；过滤晚于候选截断 |
| 导航与上下文 | IntelliJ PSI navigation、request planner | VS Code 缺少 code_navigation；output reserve 未约束实际 provider max_tokens |
| 验证与交付 | factual records、部分失效、root wrapper | host-approved workflow 与 manifest 绑定、两轮修复未闭环；repair_allowed 无生产调用；双端三维交付展示缺失 |

关键追踪入口：

- [MCP manager](../core/src/agent_core/mcp/manager.py#L44-L58)
- [task/continue](../core/src/agent_core/rpc/server.py#L638-L655)
- [redaction](../core/src/agent_core/security/redaction.py#L116-L117)
- [index build](../core/src/agent_core/codeindex/service.py#L224-L269)
- [request planner 到 provider 的连接](../core/src/agent_core/agent/loop.py#L193-L229)
- [VS Code finish 处理](../vscode/src/session.ts#L974-L989)

原方案第 13.3 节已经披露：40-task/50-query 评测集、Recall@10、固定 runner 延迟门、最低/最高版本 Plugin Verifier、双 IDE 实机认证、完整三语言 fault fixture harness 尚未完成。这些属于已披露的未验收项，不能作为上述生产接入缺口的豁免。

## 5. 验证记录与限制

### 5.1 上一轮审查实际执行

仓库根目录的主要验证命令如下；不是本次写文档时重新执行：

```powershell
$env:PYTHONPATH='D:\learn\workreport-intellij-plugin\core\src'
$env:PYTHONDONTWRITEBYTECODE='1'
python -m pytest core/tests -q -p no:cacheprovider
npm --prefix D:\learn\workreport-intellij-plugin\vscode test
npm --prefix D:\learn\workreport-intellij-plugin\vscode run check:settings
mvn -o -f D:\learn\workreport-intellij-plugin\pom.xml test
```

| 验证 | 观察结果 | 解释 |
|---|---|---|
| Core pytest | 543 passed，2 skipped | 该次运行通过，未覆盖本文全部故障条件 |
| VS Code test | TypeScript 编译完成，147 passed，0 failed | 非真实 Webview/IDE 交互认证 |
| Settings parity | 21 个字段一致 | 证明字段对齐，不证明授权/执行正确 |
| Maven 离线 test | testCompile 阶段失败 | 当前 JDK21 仅支持 class version 65；SDK 为 69，需 JDK25；作为环境限制，不归为新增源码错误 |

原实施说明记录 Core 542 passed、Java 117/144 passed 等属于不同验证记录。本文保留各自来源，不合并计数，也不以实现方记录替代本轮未完成的 Java 验证。

### 5.2 定向检查

| 条件 | 观察结果 |
|---|---|
| Git 写操作分类 | 三项均为 auto，未执行命令 |
| restricted + 空 trust capabilities | 索引门放行、mock MCP refresh 被调用 |
| VS Code journal 注入 ENOSPC | intent 正常返回，未启动真实进程 |
| 成功 tool/result | durable settlement 调用 0 次 |
| 旧索引表迁移 | SQLite 冲突目标错误 |
| passed 与 failed 并存 | 聚合为 passed |
| provider mock retry | 两个 HTTP attempt、一个 reservation |
| diagnostics 源码 canary | summary 中仍保留原文 |

上述一次性检查通过 `python -c` / `python -B -c`、`node -e` 及 mock/内存对象完成。尚未作为可回归的测试 fixture 落入仓库；整改时应固化，避免只修样例。

### 5.3 尚未验证

- 正确 JDK25 环境下的 Java 全套测试。
- 真实 IDE 安装、信任提示、焦点、导航、取消、Diff/Keep/Undo 和恢复。
- 候选包内 Windows Core 重启、完整协议 smoke 与跨版本矩阵。
- Plugin Verifier、性能门、检索质量及完整共享故障注入集。

因此，“现有测试全绿”不能替代发布认证，“构建出 3.7.0 包”也不能解释为 3.5–3.7 方案全部通过。

## 6. 整改顺序与关闭条件

| 顺序 | 工作包 | 退出条件 |
|---|---|---|
| A | R01/R02 与启动信任、MCP 授权、危险能力禁用 | restricted、旧版本及绕过样例均不能扩大权限 |
| B | R03/R04 与持久化、核对屏障、checkpoint/continue | 无意外重复副作用；成功结果可恢复；unknown 不自动重放 |
| C | R05 与索引迁移/隐私/鲜度 | 旧库升级可用；被排除内容不进入模型；失败重建不清空可用检索 |
| D | R06/R07 与完整上下文、workflow 和证据交付 | 结论可追溯；失败不被遮蔽；每个真实请求独立预留 |
| E | 配套 UI 整改与双端状态一致性 | 不伪成功、不丢草稿/编辑、不强拉焦点；禁用功能原因清晰 |
| F | 候选包、平台兼容和真实 IDE 认证 | 结果与包 hash 绑定，未测项明确记录，所有阻断项关闭 |

每项关闭必须记录：修复提交、对应测试、失败前/修复后的证据、受影响双端结果及剩余限制。仅新增 helper、模型、capability 字符串或修改交付文案，不能关闭问题。

## 7. UI 方案编制时补充的静态发现

该项独立于上一轮 7 项复现，不冒称已完成 GUI 复现，也未判定其首次引入提交。

**UI-S01：IntelliJ 行级 Keep/Undo 可能被扩大为集合操作。**

[ChatSessionPanel.submitReview](../src/main/java/com/workreport/agent/ui/ChatSessionPanel.java#L1342-L1356) 仅在 `keep_current` 时传递行级 `changeId`；普通行级 Keep/Undo 传入 null。[ChangeReview.run](../src/main/java/com/workreport/agent/changes/ChangeReview.java#L80-L84) 对 null 选择集合中所有未解决项。行按钮调用见 [onKeep/onUndo](../src/main/java/com/workreport/agent/ui/ChatSessionPanel.java#L1644-L1652)。本次文档整理已重新读取上述调用链确认。

整改要求：行级操作始终传入目标 ID，批量操作才允许集合范围；在“两文件变更集只操作其中一项”的宿主/UI 接线测试通过前，不开放错误范围的行级动作。既有账本内容冲突保护仍需保留，不能把它当作操作范围正确的替代。

## 8. 最终判定规则

- 本报告结论适用于标明的提交范围；后续修复须按新提交重新验证。
- 安全、恢复事实和用户数据保护是硬门槛，不用性能或视觉评分抵销。
- 区分“已实现”“已验证”“未验收”“受阻禁用”，不统一写为“整改完成”。
- 本文是整改与验收依据，不授权自动发布、上传、推送或修改用户项目数据。
