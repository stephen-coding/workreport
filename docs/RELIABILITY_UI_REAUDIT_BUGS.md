# 可靠性与 UI 整改复审缺陷报告

> 文档性质：整理最近一轮审计的已确认问题，不是对后续提交的新一轮审计。
> 审计范围：以 `c6690e1` 为整改基线，覆盖相关后续提交、未提交改动及新增源码/测试。
> 审计开始 HEAD 为 `31dbf67`，期间外部提交推进，结束时为 `b7708738568c5615b69e070c226e0410fa061815`，并存在未提交代码；结论不能仅由该提交 hash 重建。
> 文档整理时 HEAD 已变为 `ec3da59`。本文未复审该后续版本，不能据此声称问题在最新代码中仍存在或已经修复。
> 本次只新增本文，不修改源码、既有报告或设计方案，不重新执行测试。

关联文档：

- [上一轮实施审查报告](RELIABILITY_IMPLEMENTATION_REVIEW_3.7.0.md)
- [UI 交互整改方案](UI_INTERACTION_REMEDIATION_DESIGN.md)
- [可靠性演进方案](RELIABILITY_FIRST_PLUGIN_EVOLUTION_3.5-3.7.md)

## 1. 审计结论与证据边界

最近一轮审计确认 1 项 P1、4 项 P2 缺陷，原 R01–R07 和 UI-S01 多数已有实质修复，但信任、持久化故障路径、恢复执行门及 UI 验收仍未闭环。

审计时结论：不能认定两份整改文档已全部实施完成，不建议以“整改完成”状态发布。后续是否可关闭问题，需要针对确定的修复版本重新验证。

证据分为：

| 类型 | 本文含义 |
|---|---|
| 静态确定性分析 | 根据初始化顺序、调用链或坐标关系确认代码错误；不冒称真实 IDE 已复现 |
| 生产模型探针 | 调用生产 helper/model，结合真实接线确认影响；不替代完整 GUI 测试 |
| Mock transport 复现 | 使用真实 provider 配合模拟 HTTP 响应，不访问外部服务、不产生真实费用 |
| 自动化测试 | 审计期间实际执行的命令及结果；不代表未覆盖入口正确 |

本文代码行号对应审计时读取位置，后续提交可能移动；定位时同时使用列出的类和方法名。没有冻结候选包或工作区快照，因此不能作为候选安装包认证。

## 2. 缺陷清单

“OPEN”表示审计时尚未关闭；最新版本状态均待复核。

| 编号 | 优先级 | 缺陷 | 影响范围 | 审计时状态 |
|---|---|---|---|---|
| F01 | P1 | 聊天视图字段初始化顺序导致空指针 | IntelliJ 默认聊天视图 | OPEN |
| F02 | P2 | HTTP 5xx 被错误认定未发送，释放未知费用 | Core transport / root budget | OPEN |
| F03 | P2 | 历史失败污染成功重跑后的当前结论 | Core handoff / 双端交付卡 | OPEN |
| F04 | P2 | “回到最新”受近底部条件拦截 | IntelliJ 聊天滚动 | OPEN |
| F05 | P2 | 阅读锚点恢复偏移方向错误 | IntelliJ 历史阅读 | OPEN |

P1 优先处理，因为影响主界面基本可用性；P2 也必须在声明本轮整改完成前关闭。P2 不表示可以忽略预算或验证事实的正确性。

## 3. 缺陷详情与验收条件

### F01：默认聊天视图构造时发生空指针

**位置**

- [ChatView.java：字段初始化](../src/main/java/com/workreport/agent/ui/chat/ChatView.java#L50-L59)
- [ChatView.java：BackToBottom 构造器及 label](../src/main/java/com/workreport/agent/ui/chat/ChatView.java#L844-L891)
- 相关入口：`ChatTranscript` 默认创建 `ChatView`。

**触发条件与根因**

创建默认聊天视图即可触发，不依赖用户输入。

Java 按声明顺序执行实例字段初始化。`backToBottom = new BackToBottom()` 在 `scrollFollow = new ScrollFollow()` 之前；按钮构造器立即调用 `label()` 设置可访问名称，后者调用 `scrollFollow.pending()`。此时 `scrollFollow` 仍为 null。

**影响与证据**

默认聊天会话无法正常构造，未发现该异常会自动回退到 Classic renderer。静态初始化顺序和实际入口链明确；真实 `ChatView` 构造探针未成功运行，未做 IDE GUI 复现。195 项 Java 测试通过不覆盖这一真实构造入口。

**修复建议**

- 将 `scrollFollow` 等被构造器使用的依赖置于按钮初始化之前，或显式按依赖顺序构造。
- 检查其他嵌套组件构造器是否读取尚未初始化的外部字段。
- 不仅给 `label()` 加空值兜底，应修正对象生命周期和依赖顺序。

**验收条件**

- 加入真实 `ChatView` 构造测试，而非只测试 `ScrollFollow`。
- 在候选安装包中打开默认聊天窗口、创建/切换会话、关闭后重开均无异常。
- 首次布局及按钮可访问名称正常；不能通过切换旧 renderer 隐藏默认入口故障。

### F02：HTTP 错误响应被当成确定未发送，未知费用归零

**位置**

- [transport.py：definitely_unsent](../core/src/agent_core/llm/transport.py#L102-L112)
- [transport.py：run_with_retries 释放分支](../core/src/agent_core/llm/transport.py#L153-L159)

**触发条件与根因**

Provider 收到可重试的 HTTP 500/502/503/504 等响应。`definitely_unsent()` 对所有 `RetryableStatus` 返回真，进而释放本次 reservation。

“可重试”和“确定没有送达/计费”不是同一事实。网关返回 504 时，上游模型可能已经运行甚至计费；没有返回正文也不能证明没有成本。429 等响应也不应仅依据通用状态码就获得“确定未发送”的语义。

**影响与证据**

原 R07 的逐次预留已经接入，但未知费用仍被当成免费，影响根任务预算约束。

使用真实 `OpenAICompatProvider` 与 `httpx.MockTransport`，每次返回 504，观察到：

```text
attempts=3
states=['released', 'released', 'released']
used=0
```

没有访问外部服务或发生真实计费。

**修复建议**

- 分离重试分类与费用结算分类。
- 没有明确未送达证明的请求，保留估算/预留，不归零。
- 只有能确定未发出的连接/连接池等故障才释放；依 provider 特定契约处理确定免费情况时，也不能将其误标为未发送。
- 下一次 retry 必须重新检查余额并独立预留；不能复用上次的 request ID。

**验收条件**

- 504/502 等模拟响应保留不确定费用，不出现全部 released 且 used=0。
- 余额被首个未知请求占用后，第二次请求不能无预留派发。
- 确定未发出的失败可释放；重复响应只结算一次。
- 流中断、fallback、并发子任务及重试都覆盖，而非仅修一个状态码。

### F03：历史失败被展示为当前必要检查失败

**位置**

- [deliveryFacts.ts：checkRows / execution](../vscode/src/ui/deliveryFacts.ts#L75-L115)
- [DeliveryCard.java：交付模型](../src/main/java/com/workreport/agent/ui/state/DeliveryCard.java)
- [server.py：handoff 检查记录构造](../core/src/agent_core/rpc/server.py#L1452-L1463)

**触发条件与根因**

同一 verification profile 先失败，随后有效重跑通过。Core 的 `status_for()` 已依据最新 attempt 计算为 passed，但 handoff 中仍含最近十条历史记录。双端新交付模型遍历所有记录，只要出现 failed 就追加“必要检查失败”。

**影响与证据**

交付卡与 Core 当前结论矛盾；验证数量混入已被替代的历史尝试，无法准确告诉用户现在是否还有失败检查。

调用编译后的生产 `deliveryCard()`，输入同 profile 的最新 passed 与旧 failed，得到：

```text
delivery.exec.checksFailed
delivery.verify.passed: 1
delivery.verify.failed: 1
```

Java 端存在同类判断。该项不是原 R06 未修复：Core 原聚合问题已修复，错误出现在新的交付投影。

**修复建议**

- Core 明确输出当前有效检查集合与历史尝试，两者分别展示。
- 当前集合按 profile、scope、输入版本和有效 attempt 归并；不能只按状态或最新时间粗略挑选。
- 双端使用相同契约，不独立重算截断后的历史列表。
- 历史失败可保留在详情中，但应标注已由哪次有效重跑替代。

**验收条件**

- 同 profile 失败后有效成功：当前状态通过，历史仍可查看，不显示当前必要检查失败。
- 不同必需 profile 一过一败：整体不得通过。
- 重跑输入不一致、证据 stale、dirty buffers 或缺必需检查：不得错误合并为通过。
- 历史超过十条时当前结论不受展示截断影响；双端结果一致。

### F04：“回到最新”在远离底部时失效

**位置**

- [ChatView.java：scrollToBottom](../src/main/java/com/workreport/agent/ui/chat/ChatView.java#L657-L679)
- [ScrollFollow.java：settle](../src/main/java/com/workreport/agent/ui/state/ScrollFollow.java#L77-L88)
- 按钮接线：`BackToBottom` 点击后调用 `scrollToBottom(true)`。

**触发条件与根因**

用户阅读历史，距离底部大于 24 个逻辑单位，再点击“回到最新”。代码虽然先调用 `resume()`，随后仍通过 `settle(mark, distanceFromBottom)` 判断。`settle()` 因距离大于阈值返回 false，实际滚动不执行。

**影响与证据**

按钮在用户最需要使用时无效。生产模型探针：

```text
userScroll(300) → resume() → settle(mark(), 300)
结果：false
```

已核实按钮到模型的接线；没有在真实 IDE 中点击验收。F01 修复后该问题仍独立存在。

**修复建议**

- 区分用户显式回到底部与被动流式跟随。
- 显式操作不要求当前已在底部附近，但仍检查调度后是否发生新的用户滚动意图。
- 被动跟随在内容变化前捕获跟随状态，避免用追加后的距离误判原来正在跟随的用户。
- 动画期间如用户再次滚动，应及时停止动画，避免持续覆盖用户位置。

**验收条件**

- 离底部超过阈值时，鼠标、Enter、Space 均能触发回到最新。
- 从顶部、中部及持续流式输出中均可回底。
- 点击后又主动向上滚动时，异步回底不得覆盖新的操作意图。
- 未点击回底的历史阅读用户不会因新增 token、确认卡或错误卡被拉到底部。

### F05：阅读锚点恢复偏移的符号错误

**位置**

- [ChatView.java：captureAnchor / restoreAnchor](../src/main/java/com/workreport/agent/ui/chat/ChatView.java#L732-L764)

**触发条件与根因**

视口顶部位于消息内部，随后追加内容或展开历史并执行锚点恢复。捕获使用：

```text
offset = viewportTop - rowY
```

恢复使用：

```text
viewportTop = rowY - offset
```

正确还原同一行内位置应使用 `rowY + offset`。

**影响与证据**

新增的阅读保护反而使视口跳动。确定性例子：行坐标 100、视口顶部 130，捕获偏移 30；当前恢复结果为 70，而非 130。已确认 `appendRow/revealOlder` 接线，未进行实机滚动测量。

**修复建议**

- 使用加偏移并保留合法滚动范围限制。
- 异步恢复前重新核对行是否存在、会话是否一致及用户是否已主动滚动。
- 锚点卸载时使用明确降级策略，不能猜测坐标后强制滚动。

**验收条件**

- 偏移为 0、行中间、接近行尾及接近滚动边界均正确。
- 在锚点前插入历史、折叠/展开步骤、内容重排后保持相同行内阅读位置。
- 加入坐标单元测试与真实 Swing 接线测试；人工测量锚点偏移目标不超过方案约定的 2 个逻辑单位。
- 用户在异步恢复前主动移动视口时，旧锚点恢复不能覆盖新位置。

## 4. 原问题复核与剩余风险

本表是最近一轮审计时的判定，不修改上一轮报告的历史内容，也不代表 `ec3da59` 已通过复验。

| 原编号 | 原故障结论 | 仍需完成的验收/修复 |
|---|---|---|
| R01 | Git config/tag 等写形式 auto 已修复 | executable identity、外部程序、双端确认到 spawn 的完整矩阵仍不足 |
| R02 | 部分修复 | index/inline/工具/MCP refresh 的旧绕过已封堵；chat/start 仍按 capability 决定信任要求，启动前信任及撤销链未闭环 |
| R03 | intent 写失败后的启动已阻断 | 缺明确 fsync 保证；终态追加失败未完整上报和转入 unknown；生产 spawn 故障注入不足 |
| R04 | 正常 tool/result 已持久结算 | 先内存完成后落盘，持久化异常仍 ACK；durable unresolved 未成为统一执行门 |
| R05 | 旧索引主键迁移已修复 | 中途迁移失败回滚、升级库完整检索认证不足 |
| R06 | Core 最新 attempt 聚合已修复 | 新双端交付卡存在 F03；scope/manifest、缺必需项及鲜度验收仍不足 |
| R07 | retry/fallback 已逐次预留 | F02 仍把不确定费用归零，不能关闭完整预算要求 |
| UI-S01 | 行级 changeId 范围已修复 | 两文件账本测试通过；真实 Swing 点击到宿主的完整验收未执行 |

其他未闭环项：

- 工作区信任检查仍晚于两端定位/启动 Core；撤销信任未完整取消队列、任务并断开 MCP。
- MCP 独立启动审批、不可变注册代际及完整统一 schema 契约未落实。
- reconciliation 返回值未成为统一执行门；task/continue 只建记录未调度，终态 checkpoint 的 user request 为空。
- diagnostics 的 summary 仍能保留普通源码 canary；远程 embedding 明确同意检查未接入。
- lexical 写入仍依赖 embedding 成功，路径过滤晚于候选截断，dirty buffer/revision 鲜度未闭环。
- VS Code navigation 无实现，未发布该工具是正确能力关闭，但不等于功能已完成。
- planner 的 output reserve 未约束实际 provider max_tokens；host-approved workflow 与两轮修复尚未完整接入。

上述属于原方案残留或完整性缺口，不全部包装为本轮新引入的 bug，但在相关能力开放前仍须解决或明确安全禁用。

## 5. UI 分期完成度

| 阶段 | 审计时结论 | 关键剩余项 |
|---|---|---|
| U0 安全语义 | 部分完成 | 行级范围及禁用原因已接入；展示态未决事实与持久执行状态未完全统一 |
| U1 主交互 | 部分完成且有回归 | F01/F04/F05；部分取消/断连路径未返还草稿；VS Code scroll epoch/锚点未闭环 |
| U2 审阅与交付 | 部分完成 | F03；编辑/Undo 后验证鲜度更新及完整证据/恢复快照不足 |
| U3 开放执行能力 | 受阻 | 信任、恢复、workflow 未闭环；没有入口不等于有说明的安全禁用 |
| U4 规模与可访问性 | 有实现，未验收 | 窄面板、IME、读屏、DPI/主题、长历史性能和内存证据缺失 |
| U5 候选包 | 未验收 | 未绑定候选包 hash、未实装、未检验包内 Core 和跨版本矩阵 |

补充：VS Code 回放没有完整恢复待决 confirm/ask、草稿和滚动锚点；Classic renderer 的 `updateDelivery()` 默认空实现，不能宣称 IntelliJ 两种 renderer 的交付展示一致。

## 6. 本轮审计实际验证记录

以下结果来自上一条审计任务，不是写本文时重跑。重复运行不累计用例数量。

| 验证 | 结果 | 范围 |
|---|---|---|
| Core 定向 pytest | 161 passed | 7 个测试文件，非全套 |
| VS Code npm test | 170 passed，0 failed | 包含 TypeScript 编译 |
| Settings parity | 21 个字段一致 | 不代表行为和授权正确 |
| JBR 25.0.2 下 Maven test | 195 tests，0 failures/errors/skipped | 增量 test，非 clean/package 或真实 IDE |

实际主要命令：

```powershell
$env:PYTHONPATH='D:\learn\workreport-intellij-plugin\core\src'
$env:PYTHONDONTWRITEBYTECODE='1'
python -m pytest core/tests/test_budget.py core/tests/test_commands.py core/tests/test_server_contracts.py core/tests/test_codeindex.py core/tests/test_verification.py core/tests/test_runtime_store.py core/tests/test_transport_errors.py -q -p no:cacheprovider
npm --prefix D:\learn\workreport-intellij-plugin\vscode test
npm --prefix D:\learn\workreport-intellij-plugin\vscode run check:settings
$env:JAVA_HOME='D:\PyCharm 2026.1\jbr'
$env:PATH="$env:JAVA_HOME\bin;$env:PATH"
mvn -o -f D:\learn\workreport-intellij-plugin\pom.xml test
```

Java 使用已安装 JBR25，仅临时修改进程环境。历史 JDK21 testCompile 失败不适用于本轮。

成功执行的非破坏探针：

1. Node 调用生产交付模型，复现 F03。
2. Python 调用费用分类器，确认 RetryableStatus 被当成确定未发送。
3. Python provider＋MockTransport，复现 F02 的 504 费用归零。
4. Python redaction canary，确认源码 summary 仍原样保留。
5. JShell 调用生产 ScrollFollow，复现 F04 模型行为。

限制：

- F01、F05 依赖静态确定性证据；未宣称 GUI 已复现。
- 部分早期命令因 PowerShell 引号、BOM 或后台输出不可取回而失败；统计以成功重跑的确定结果为准。
- 真实 ChatView 构造探针未成功运行；现有绿色测试不能排除构造缺陷。
- 未运行 Python 全套、真实 provider/MCP、真实 IDE、IME/读屏、性能或候选包兼容矩阵。
- 工作区在审计过程中被外部更新；通过计数不能绑定文档整理时的新 HEAD。

## 7. 整改与关闭顺序

1. **先恢复基本可用性**：修 F01，加入默认聊天视图真实构造回归。
2. **保证执行事实可信**：修 F02/F03，并关闭 R02/R04 的残留安全与持久化顺序问题。
3. **保证阅读可控**：修 F04/F05，验证显式回底、被动跟随、异步动画和锚点不相互覆盖。
4. **补足端到端验收**：将探针固化为测试，验证真实 UI→宿主接线，不能只测 helper。
5. **冻结候选版本再认证**：记录提交、工作区状态、包 hash、依赖与 IDE 环境，运行完整回归和双端实机矩阵。

每项缺陷关闭记录至少包含：

| 字段 | 要求 |
|---|---|
| 缺陷 ID | F01–F05 或原问题编号，避免重命名丢失追踪 |
| 修复版本 | commit 与必要的工作区差异说明 |
| 回归用例 | 修复前失败、修复后通过的用例及覆盖路径 |
| 端到端证据 | 实际入口、操作步骤、预期和实际结果 |
| 实机/包信息 | 涉及 GUI 或发布时记录 IDE、JBR、OS、包 hash |
| 剩余限制 | 明确未测项，不以测试总数覆盖限制 |

最终判定必须区分“原故障修复”“相关要求完整实现”“测试通过”“候选包验收”。仅修完五项新缺陷，仍不能自动宣称两份文档全部完成。
