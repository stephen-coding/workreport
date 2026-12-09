# Plugin Evolution and Detailed Design: 3.5–3.7

> Status: 3.5–3.7 shipped as 3.7.0. The third-party review of that build and the fixes it triggered are recorded in [RELIABILITY_IMPLEMENTATION_REVIEW_3.7.0.md](RELIABILITY_IMPLEMENTATION_REVIEW_3.7.0.md). Sections 2 and 10 keep the pre-implementation baseline and the acceptance targets; they are not a claim that every target has been certified.

## 1. Executive conclusion

The plugin has evolved beyond a report generator into a local-first coding agent with a shared runtime and two IDE integrations. Its next bottleneck is not the number of features: it is whether users can trust execution, recovery, context, and completion claims.

The recommended direction is:

**Reliable execution → reliable code understanding → evidence-backed delivery.**

The next three proposed releases are:

| Release | Theme | User-visible result |
|---|---|---|
| 3.5 | Execution safety and recovery | Understand what ran, what changed, what remains uncertain, and what is safe to continue after interruption |
| 3.6 | Fresh and explainable code context | Find relevant current code, understand references, and avoid context overflow or silent retrieval degradation |
| 3.7 | Verified delivery and bounded cost | Separate implemented, checked, and accepted work; account for the entire agent team’s usage |

This document was originally a design-only deliverable; the implementation it describes now ships as 3.7.0. Version numbers and effort estimates below are proposals, not release commitments.

### 1.1 Evolution to date

| Stage | Architectural development | What the next stage should retain |
|---|---|---|
| Original report plugin | Git collection and model-assisted daily/weekly reporting | Reporting as a Skill, not a second application architecture |
| 2.x Core separation | Python orchestration, IDE shells, stdio RPC, tools, persistence, indexing, completion | One implementation of agent policy and a stable IDE boundary |
| 2.5–3.0 productization | Context budgets, retries, terminal/diagnostics tools, local usage, memory review, session search | Local-first operation and graceful degradation |
| 3.1 interaction work | Incremental Markdown rendering, questions, improved input and task presentation | Existing UI components rather than another redesign |
| 3.3 collaboration | Optional teams, role capabilities, preapproval, shared artifacts | Optional collaboration with bounded authority |
| 3.4 execution safety | Durable edit ledger, after-apply review, invocation identity, cancellation, queues, language parity | Existing file-safety guarantees as the foundation |

The proposed releases advance from “an agent with many capabilities” to “an agent whose actions and results are accountable.”

## 2. Verified baseline and evidence

Baseline: commit `cd73e4c`, branch `develop`, IntelliJ product version 3.4.0. Inspection covered Core orchestration, both execution shells, indexing, context, teams, diagnostics, CI, and prior designs.

| Area | Current implementation | Implication |
|---|---|---|
| Edit safety | Durable byte snapshots, prepared/applied recovery, read-version guards, dirty-document protection, Keep/Undo, and persistent file-operation fingerprints already exist | Extend recovery around these mechanisms; do not rebuild the ledger |
| General execution recovery | [Remote execution state](../core/src/agent_core/rpc/tool_execution.py#L43-L136) is in memory. [Java queues](../src/main/java/com/workreport/agent/tools/ToolExecutionQueue.java) and [VS Code queues](../vscode/src/toolExecution.ts) maintain connection-local execution state | Command/MCP attempts and task interruption need durable reconciliation beyond the existing file ledger |
| Task completion | [The loop](../core/src/agent_core/agent/loop.py#L230-L299) returns ordinary results for normal completion, iteration exhaustion, and repeated refusal. [The server](../core/src/agent_core/rpc/server.py#L701-L771) marks normal returns successful | Stream termination must be separated from useful completion and verification |
| Persistence | [Session store v4](../core/src/agent_core/agent/store.py#L27-L137) saves conversation, todos, artifacts, teams, and review summaries, not a durable execution checkpoint | Conversation restoration is not safe task resumption |
| Commands | [The command policy](../core/src/agent_core/agent/commands.py) allows broad executable prefixes | Tighten authorization before increasing autonomy |
| Startup trust | [VS Code activation](../vscode/src/extension.ts) starts Core; [locator logic](../vscode/src/locator.ts) can select workspace-derived code. [MCP refresh](../core/src/agent_core/mcp/manager.py#L44-L89) starts configured servers before individual tool approval | Workspace trust must precede startup discovery and project MCP execution |
| Retrieval | [Index service](../core/src/agent_core/codeindex/service.py) scans synchronously, clears before rebuilding, and filters paths after vector ranking. [Chunker](../core/src/agent_core/codeindex/chunker.py) uses fixed exclusions and truncates large chunks | Improve privacy, consistency, freshness, and fallback before adding a new vector database |
| Context | [Context budgeting](../core/src/agent_core/llm/context.py) budgets history without complete rendered-request accounting | Count schemas, appended status, output reserve, and evidence together |
| Team quality/cost | [Subagent execution](../core/src/agent_core/agent/subagent.py#L480-L536) returns a success report after a normal loop return and does not propagate child usage totals | Aggregate at provider-request level and require real verification evidence |
| Diagnostics | [Trace formatting](../core/src/agent_core/diagnostics.py#L64-L118) truncates rather than redacts. Settings validation can log merged configuration in [server settings handling](../core/src/agent_core/rpc/server.py#L511-L524) | Metadata-only diagnostics and secret-safe validation are immediate priorities |
| Release validation | [CI](../.github/workflows/ci.yml) has six jobs. The [previous design](EDIT_REVIEW_AND_CHAT_DETAILED_DESIGN.md#L238-L242) explicitly leaves real-IDE installation, restart, and GUI flows unverified | Make actual IDE behavior a release gate, not an inferred consequence of unit tests |

A read-only classifier check in this analysis returned `auto` for `npm publish`, `npx some-package`, `mvn deploy`, and `git branch feature-demo`. These commands were **not executed**. A second pure check confirmed that a 4,000-token context window produces a 4,000-token history budget, while the default maximum output is 4,096.

Historical documented counts—381 Core, 117 pure-Java, 144 plugin, and 147 VS Code tests—were not rerun during this design. They are historical evidence, not current validation results.

## 3. Architectural decisions and non-goals

### 3.1 Preserve these boundaries

1. Keep Python Core, Java/Kotlin IntelliJ Shell, TypeScript VS Code Shell, optional Rust acceleration, and JSON Lines protocol version `1.0`.
2. Core owns orchestration and permission policy; shells own editor mutations and terminal execution.
3. Describe filesystem boundaries accurately: Core already reads source for indexing and manages local databases and memory mirrors. The invariant is that agent editing of project source goes through the shell.
4. Keep the shell change ledger authoritative for file application and review. Runtime recovery stores references, not a competing set of file snapshots.
5. Preserve `after_apply`, optional `before_apply`, separate deletion confirmation, and non-destructive conflict handling.
6. Keep ordinary subagents read-only and teams explicitly enabled. A team role never receives implicit publishing, deletion, or unrestricted command authority.
7. Keep telemetry local. Do not introduce network reporting or uploads for diagnostics.
8. Support one bound project root per Core. Reject rebinding to another root while tasks or unresolved effects exist. Multi-root orchestration is outside these releases.

### 3.2 Explicitly defer

- Core rewrite in Rust, protobuf, remote Core services, distributed execution, cloud memory, or external vector databases.
- Automatic replay of interrupted effects, unattended background development, cross-IDE editing transactions, or worktree-based multi-agent collaboration.
- Hunk-level acceptance, automatic conflict merging, and guaranteed rollback of arbitrary commands/MCP effects.
- More agent roles as a substitute for correctness.
- Broad platform packaging expansion before validating existing supported artifacts.

## 4. Release 3.5: execution safety and recovery

### 4.1 Trust before startup

Introduce host-authorized workspace trust with states `restricted`, `trusted`, and `revoked`, plus a monotonically increasing `trustEpoch`.

In restricted mode:

- Do not probe or execute workspace-derived interpreters, Core source, or executables.
- Do not load project Skills, teams, memory instructions, or MCP configuration.
- Do not read project code into prompts, index source, request inline completion, or start project commands.
- Allow shell-local history/review inspection and metadata-only compatibility diagnostics.
- Start Core only from a bundled or previously host-approved distribution supporting restricted bootstrap. Otherwise keep Core stopped.

VS Code integrates its native workspace trust API and reads execution-sensitive settings from user scope, not workspace overrides. IntelliJ uses platform trust; when unavailable, require explicit local project consent. Both retain executable/distribution approval outside the repository.

Trusting a project does not automatically trust every MCP server or all command execution. Provider endpoints, credentials, interpreter/Core selection, and permission grants remain host authority.

Revocation stops new operations, cancels queued work, invalidates grants, disconnects project MCP, and records unresolved in-flight effects honestly.

### 4.2 Structured command authorization

Extend the existing `run_command` tool rather than introducing a second terminal subsystem.

```json
{
  "mode": "argv",
  "executable": "git",
  "args": ["status", "--short"],
  "cwd": ".",
  "timeout_sec": 120
}
```

The legacy form remains `mode="shell"` with `command`. Exactly one form is valid. The model cannot provide an approval ID or permission decision; those are injected by Core after authorization.

Policy classes:

| Class | Default treatment |
|---|---|
| Recognized binary version probes and constrained Git inspection | Automatic only in a trusted workspace, using a host-resolved executable and validated flags |
| Builds, tests, repository scripts, package-manager operations | Explicit approval or an exact active workflow grant |
| Arbitrary shell strings, redirection, expansion, pipelines, unsupported flags | Per-attempt confirmation; prohibited operations still denied |
| Publishing, pushing, destructive repository/history operations | Denied in these releases; no prefix or persistent grant bypass |

Implementation rules:

- Replace executable-prefix trust with executable identity, validated argv profiles, canonical cwd, and operation category.
- Disable Git pagers, external diff/text conversion, and configured filesystem-monitor execution for automatic inspection profiles.
- Revalidate the resolved executable, cwd, trust epoch, request hash, and grant immediately before launch.
- Windows `.cmd`/`.bat` launchers are shell scripts. They never qualify as safe direct-argv probes; support them through an explicitly approved, tested wrapper path.
- Build and test commands execute arbitrary project code. State this in the confirmation UI; this design is not an OS sandbox.
- Keep the existing project FIFO and process cancellation implementation.

An approval binds project identity, command/request hash, cwd, executable identity, relevant configuration hashes, scope, expiry, and use count. Store grants outside the repository.

Default batch grant: at most ten exact request hashes, task-scoped, fifteen-minute lifetime, single-use entries. Relevant script/configuration/lockfile changes revoke remaining entries. Ordinary source changes are covered only when the user explicitly approved rerunning a named verification workflow on the evolving implementation. Such a grant cannot authorize altered build scripts or broader paths.

Existing broad `command_allowlist` values migrate to visible legacy preferences requiring reapproval; they must not silently retain automatic authority.

### 4.3 Tool contracts and MCP lifecycle

Validate tool arguments before handler execution. Invalid calls return `INVALID_TOOL_ARGUMENTS` with field paths, never raw sensitive values. Validate bounded arrays, finite numeric budgets, required fields, and mutually exclusive command forms.

Use typed Pydantic models for built-in contracts and a pinned Python-3.9-compatible JSON Schema validator for MCP schemas. Initial dependency selection: `jsonschema==4.23.0`; disable remote schema reference retrieval. Schemas exceeding size/depth limits are rejected at registration.

Publish golden protocol fixtures from these contracts and consume them in Python, Java, and TypeScript tests. Do not generate a new transport stack.

MCP authorization has three separate gates: workspace trust, server startup/connection approval, and tool invocation approval. Server annotations cannot grant permissions. Project-level `auto_approve` cannot create host approval.

Registry refresh creates an immutable generation. Calls bind to the selected tool/schema/configuration digest. Remove obsolete tools from new selection; do not mutate an in-flight call's contract. A changed server configuration needs renewed approval. Transport uncertainty after possible delivery must never cause automatic tool replay.

### 4.4 Durable runtime records

Retain existing session JSON and `changes-v1`. Add:

- Core `runtime-v1.sqlite` under the existing host-selected project data directory.
- Shell `executions-v1/` for durable command attempt records.
- No new data directories inside the repository.

Authority is explicit:

| Store | Authority |
|---|---|
| Shell change ledger | File-operation identity, application state, original/current snapshots, review |
| Shell execution journal | Command authorization, launch intent, observed process completion |
| Core runtime store | Task checkpoints, invocation intent, MCP attempts, root usage, terminal outcomes |
| Existing session JSON | Conversation/history presentation; not proof of execution |

Core uses SQLite transactions with durable synchronization. Shell records use the existing atomic-write/fsync pattern. A persistence failure before dispatch returns `RUNTIME_STORE_FAILED` and prevents new effects. An error after possible execution preserves `unknown`.

Core tables:

- `tasks`: IDs, parent/continuation links, project identity, checkpoint sequence, state, outcome, stop reason, non-secret config digest, trust epoch, timestamps.
- `invocations`: stable ID, owner, task/agent IDs, kind, canonical request digest, stage, result state, change references, approval digest, timestamps.
- `checkpoints`: latest complete round, pinned user request/constraints, transcript checkpoint, todos/artifact references, pending invocation IDs.
- Later additive tables: `llm_requests` and `verification_records`.

Invocation kinds are `read`, `file_edit`, `command`, and `mcp`. Persist invocation IDs explicitly; do not reconstruct them from serialized model tool-call IDs.

Defaults: 14-day retention for resolved terminal metadata; 128 MiB runtime quota per project. Unresolved attempts and active checkpoints are not automatically evicted. If safe cleanup cannot free capacity, refuse new effectful work with an actionable quota error. Keep existing edit-snapshot quotas unchanged.

### 4.5 Persistence order and recovery semantics

Execution sequence:

1. Persist task start and the initiating user request before acknowledging acceptance.
2. Persist the tool round and invocation intent before dispatch.
3. The effect owner persists authorization and launch/call intent before crossing the effect boundary.
4. Persist observed results before replying.
5. Core records results before advancing the completed-round checkpoint.
6. Persist terminal task state before emitting the terminal notification.

Recovery classification:

| Recovered evidence | Treatment |
|---|---|
| Existing file operation | Delegate to current change-ledger recovery; never duplicate snapshots or replay it |
| Durable command terminal result, missing Core acknowledgment | Import the result; do not relaunch |
| Intent recorded, no proven terminal observation | `unknown`; intent alone does not prove execution or non-execution |
| MCP connection lost after possible delivery | `unknown`; no automatic replay |
| Read-only request interrupted | Fail/reissue only through a new requested task; do not impose a project-wide side-effect barrier solely for a read timeout |
| Corrupt/missing runtime journal | Show recovery error and keep relevant mutations blocked |

After restart, active tasks become interrupted. Do not deserialize suspended coroutines or resend old tool queues.

Offer **Inspect**, **Reconcile**, and **Continue as a new task**. Continuation gets a new task ID and `continuationOf`; it rebuilds context from the last safe checkpoint and authoritative results, re-reads relevant files, freezes current configuration, and obtains current permissions. Missing tool results are represented as failed/unknown results before history is reused; never feed orphaned tool messages to the provider.

For unresolved commands, the original living shell may settle the process through its existing handle. Do not kill or adopt a process based only on a persisted PID after shell restart. Missing ownership proof remains uncertainty.

User acknowledgment can record risk acceptance for specific unresolved attempts and explicitly scoped new work. It does not convert unknown into success, create a passing verification record, or bypass file-ledger conflict guards.

### 4.6 Explicit terminal outcomes

Extend the internal result separately from provider `finish_reason`:

- `completed`: execution reached a normal terminal answer with no known unfinished mandatory step; not proof of correctness.
- `partial`: useful work exists, but a limit, refusal, failed required check, or remaining task prevented completion.
- `failed`: execution failed without a usable completion.
- `cancelled`: cancellation is settled with no unresolved effectful attempt.
- `interrupted`: process loss or unsettled effects prevent a definitive terminal account.

`stopReason` includes `normal`, `iteration_limit`, `context_exhausted`, `budget_exhausted`, `permission_denied`, `unknown_tool_limit`, `provider_error`, `verification_failed`, `user_cancelled`, and `process_lost`.

Subagents propagate these outcomes. An ordinary return from the loop no longer implies `ok=True`. Terminal rendering preserves applied changes and unresolved operations independently of whether the task completed.

### 4.7 Diagnostics and immediate indexing privacy

Default diagnostics record only IDs, categories, hashes, counts, durations, states, and exit codes. Remove prompt excerpts, source snippets, raw tool arguments, raw command strings, and merged settings values from logs.

Use whitelist-based event fields plus recursive redaction and known-secret replacement for unavoidable exception messages. Settings validation reports field paths and categories without values. Test with credential canaries.

Local support export is opt-in, limited to five MiB and a selected period up to 24 hours. Exclude credentials, source, raw edit snapshots, full commands, and reasoning content. Show a preview and let the user choose a destination; no upload function is introduced.

Before shipping new retrieval behavior, implement common discovery exclusions: nested Git ignore rules, `.agentignore`, generated/dependency directories, VCS internals, agent state, credential files, and paths escaping the project root. Initial ignore dependency: `pathspec==0.12.1`, with fixture-tested nested precedence. User rules may narrow access but cannot override mandatory secret/state exclusions.

Remote embedding requires explicit consent naming the destination and the fact that source chunks are transmitted. Repository configuration cannot grant that consent.

## 5. Release 3.6: reliable code understanding

### 5.1 Bounded indexing and freshness

Keep SQLite and the optional NumPy/Rust paths. Move filesystem scanning, chunking, and database work off the RPC event loop into a bounded worker pipeline:

- One indexing coordinator, one serialized database writer, four concurrent reads maximum.
- Retain the current 400 KiB file-size ceiling.
- Default 50,000 eligible files per project; report partial coverage when exceeded.
- Embedding batches of sixteen; 30-second request timeout; bounded queued batches.
- Saved-file event debounce: 750 ms, maximum five seconds before processing.
- Reconcile at startup and every five minutes to detect missed events.

Shell events cover save, external changes, delete, rename, and Undo. Changes invalidate affected records immediately; delayed embedding must not leave old contents labeled current.

Hash raw bytes. Decode supported UTF-8/BOM UTF-16/GBK consistently with shell file handling; report undecodable files rather than silently dropping bytes. Check canonical paths and realpath containment before reads. Detect changes during reading and retry within a bounded attempt count.

Do not index dirty buffers as if saved. Dirty state is visible in evidence; selected current editor text may enter the task as explicitly identified transient context. Edits still require shell re-reading/version validation.

Oversized function bodies become overlapping bounded chunks with accurate line spans. Do not truncate an entire function to its prefix while claiming the full function range. Keep parity fixtures for Python and Rust chunkers.

### 5.2 Atomic index generations

Introduce active and staging generations. Full rebuilds and model switches never clear the active lexical index first.

An embedding profile identifies provider/normalized endpoint, model, optional provider revision, vector dimension, normalization, chunker version, and policy digest. API keys are never part of stored metadata.

Validate batch count, finite values, common dimensions, and nonzero vector norms before committing. A file's hash and chunks advance together; invalid embedding data cannot mark the file successfully embedded.

Lexical chunks are independently usable. Vectors reference exact chunk/content hashes. When lexical content changes, old vectors for that content immediately become ineligible. When the embedding profile changes, stop using old vectors for the new query profile; use lexical retrieval while staging builds.

Atomic publication selects a coherent generation. Failed staging leaves usable lexical search and an explicit degraded semantic status. Tightened privacy policies apply immediately to all searches, including old generations, and cancel disallowed pending outbound batches.

### 5.3 Hybrid retrieval and evidence contracts

Retain `semantic_search` and add an internal retrieval coordinator:

1. Apply root, path, policy, and freshness eligibility before candidate ranking.
2. Retrieve up to 100 lexical candidates using SQLite FTS5 and up to 100 compatible vector candidates.
3. Fuse with reciprocal-rank fusion, constant 60; deduplicate by content/range identity.
4. Default ten results, maximum twenty to preserve the existing public limit.
5. If FTS5 is unavailable, use bounded literal/identifier matching with an explicit degraded status. If embeddings fail, lexical retrieval remains usable.

Every result carries `evidenceId`, relative path, raw-byte hash, exact range, retrieval source, generation, observed workspace revision, and freshness `current|stale|dirty|unknown`.

An index hit is not automatically current. Validate the small selected evidence set when materializing context. Stale hits can guide a fresh read but cannot be silently represented as current code.

Query text and retrieved file contents remain untrusted task data, not instructions capable of changing tool permissions.

### 5.4 Minimal IDE navigation

Add one remote read-only tool, `code_navigation`, advertised only under `code-navigation-v1`, with operations `definitions`, `references`, and `document_symbols`.

- IntelliJ: PSI-backed, cancellable read actions; explicitly report indexing/unavailable providers.
- VS Code: native language-provider commands.
- Two-second default timeout; 200 locations maximum; explicit truncation.
- Result status: `ok|unsupported|indexing|timeout|error`.
- Wire positions: one-based lines and zero-based UTF-16 columns; adapters translate explicitly, including supplementary Unicode characters.
- Unsupported providers fall back to lexical search, labeled lexical—not invented symbol results.

Use existing `tool/invoke` and lifecycle handling; do not introduce a competing reverse-RPC system. Grant this tool to eligible read-only subagents without widening their write capabilities.

### 5.5 Complete context budgeting

Replace the history-only budget with a planner enforcing:

`instructions + schemas + status + history + selected evidence + output reserve + safety reserve <= context window`.

Defaults:

- Output reserve: `min(configured max_tokens, floor(window / 4))`; the UI shows the effective value. An explicit user-selected larger reservation is allowed only if the complete request still fits.
- Safety reserve: `max(256, ceil(window * 0.05))`.
- Use a matching tokenizer when available; otherwise conservative UTF-8 byte-based estimates and label them estimated.
- Count the actual provider-rendered schemas and framing assumptions; do not append status text after budget validation.

Pin the latest user request, explicit constraints, essential instructions, and required tool schemas. Keep complete assistant/tool rounds. Drop optional evidence and oldest complete rounds deterministically.

If pinned material cannot fit, return `CONTEXT_OVERFLOW`/`context_exhausted` before a provider request. Do not discard a user constraint or knowingly submit an oversized request.

Maintain a deterministic task working set: constraints, active todos, changed-file references, current evidence IDs, and unresolved state. Model-written summaries are not authoritative permissions or automatically accepted long-term memory.

## 6. Release 3.7: verification-backed delivery and bounded cost

### 6.1 Three independent completion dimensions

The UI presents:

1. Runtime outcome: completed/partial/failed/cancelled/interrupted.
2. Verification: unverified/passed/failed/stale/inconclusive.
3. Human edit review: none/pending/kept/undone/mixed.

A stopped stream is not successful verification. Passing tests does not Keep edits. Kept edits do not imply passing tests.

The default verification mode is `suggest`: identify appropriate checks and request authorization. `run_approved` executes only a previously approved workflow. `off` permits handoff but leaves verification explicitly unverified.

### 6.2 Verification profiles and factual records

A verification profile contains `profileId`, executable/args, cwd, scope globs, relevant configuration paths, allowed generated-output paths, and timeout. Core may propose a profile; only host approval authorizes execution. Project files cannot self-approve profiles.

Only trusted shell execution adapters create factual records:

- `verificationId`, task/invocation/profile IDs.
- Command digest and safe display label.
- Scope and input-manifest digest.
- Start/end workspace revisions and dirty-document state.
- Toolchain/configuration fingerprints.
- Start/end timestamps, observed exit code, execution state.
- `passed|failed|stale|inconclusive`, plus invalidation reason.

Zero exit code proves that the named command exited successfully. It does not prove test discovery, coverage, absence of skipped tests, or every acceptance criterion. Display test counts only when supported by a validated result artifact; otherwise leave them unknown.

Default scope is the eligible project, including relevant untracked source, tests, configuration, and dependency manifests. Narrower scopes must be explicitly defined. Exclude approved generated outputs, not arbitrary changes discovered after the fact.

Capture input manifests before and after checking. Manual edits, AI edits, Undo, changed configuration, and dirty buffers invalidate affected evidence. Missed filesystem events require reconciliation. A check against disk while relevant unsaved buffers differ cannot be labeled current/passed for the editor state.

### 6.3 Controlled implementation–verification loop

For an authorized implementation workflow:

1. Record acceptance criteria and planned checks.
2. Implement using existing edit guards.
3. Execute approved checks.
4. Repair at most twice, within original scope and permissions.
5. Revalidate evidence freshness and present handoff.

Source changes inside an explicitly approved evolving-code workflow may be retested; altered scripts, execution configuration, expanded paths, or expired grants require new approval. Repair does not grant additional authority.

Normal question/report requests do not start this workflow. Small edits without an available check may finish with an honest unverified handoff.

Teams remain optional. Members return explicit outcomes and evidence IDs. The coordinator resolves IDs against durable records and cannot accept “tests passed” prose as execution evidence. Do not add a general DAG/workflow engine in this iteration.

### 6.4 Root-level usage and budgets

Track each provider attempt once, including main agent, subagents, team members, and retries. Assign request IDs at the provider/transport boundary before dispatch; the parent does not add child totals again.

Add atomic reservations in `llm_requests`:

- Estimated input tokens plus requested output ceiling are reserved before dispatch.
- Reported usage settles the reservation once.
- A definitely undispatched request releases it.
- Uncertain delivery with missing usage remains estimated rather than appearing free.
- Retries are separate attempts with separate reservations.

Defaults: 100,000 combined input/output tokens per root task, warning at 80%, existing iteration/turn caps retained. Child concurrency remains bounded by current settings and available reservations; do not increase default fan-out.

At exhaustion, stop scheduling new model calls and return partial completion. Preserve applied edits. This is a scheduling guard based on observed/estimated usage, not a guarantee of an external provider's invoice.

Background indexing/embedding usage is reported separately and never hidden in chat token totals. Do not start costly full remote reindexing without the consent described in 3.5.

### 6.5 Evidence-based handoff

Render a compact completion card containing:

- Changed files and review status.
- Checks actually executed, scope, exit result, and freshness.
- Skipped/unavailable checks and reasons.
- Unresolved invocations and required user decisions.
- Root usage with measured/estimated labels.

Keep the existing conversation, changes panel, and step timeline. Add recovery and verification views to these components rather than redesigning the entire UI.

## 7. Protocol evolution and compatibility

Use existing `core/hello` and `ide/hello`; add optional fields instead of introducing another handshake transport.

| Contract | Direction | Capability / behavior |
|---|---|---|
| hello fields `epoch`, capabilities | Both | Process identity and feature negotiation |
| `workspace/trust` | Shell → Core request | `workspace-trust-v1`; host authority, root identity, trust epoch |
| `runtime/reconcile` | Shell → Core request/response | `execution-recovery-v1`; paginated attempt summaries, missing-ID reconciliation, ready/barrier status |
| Existing `changes/snapshot` | Shell → Core | Existing ledger reconciliation remains authoritative |
| `task/get`, `task/continue` | Shell → Core requests | Inspect durable status; explicitly create a new linked task |
| `chat/state`; extended `chat/finish` | Core → Shell notifications | `task-outcomes-v1`; outcome, stop reason, recovery and later verification references |
| Existing tool lifecycle | Both | `command-policy-v1` and existing lifecycle capability; trusted request metadata and structured results |
| `workspace/events` | Shell → Core | `index-policy-v1`; revisioned changes, no automatic source upload |
| `code_navigation` through `tool/invoke` | Core → Shell → Core | `code-navigation-v1`; normal remote-tool contract |
| Structured command/verification result | Shell → Core | `verification-evidence-v1`; factual execution metadata |
| `usage/status` | Core → Shell | `root-budget-v1`; reservations and aggregate usage |

Frames use sender `epoch` and monotonic `eventSeq` where ordering matters. Invocation IDs remain stable operation identities; they are not replaced by sequence numbers. Gaps require a snapshot. Receiving an old-epoch event cannot complete a new task.

Reconciliation pages are capped at 100 entries and applied only after a complete matching snapshot ID. An incomplete snapshot never clears uncertainty. Responses identify Core intents absent from the shell summary; the shell explicitly reports authoritative results or unknown, rather than absence being interpreted as non-execution.

Startup order: restricted bootstrap → capability negotiation → host trust → ledger and runtime reconciliation → expose interrupted tasks → enable permitted work.

New safety behavior is fail-closed. A new shell paired with an older Core lacking required trust/command/recovery contracts disables agent execution and explains the required upgrade; shell-local history and safe existing ledger review remain available. A new Core defaults to restricted when trust is absent. Optional symbol support can degrade to text search; missing safety support cannot degrade to silent legacy auto-execution.

Preserve old response fields for decoding compatibility. Document that decoding compatibility does not imply permission to run unsafe mixed-version workflows.

## 8. Implementation map

Existing files are extension points. New modules below are proposed, not present deliverables.

| Subsystem | Existing extension points | Proposed focused modules |
|---|---|---|
| Lifecycle/contracts | [protocol.py](../core/src/agent_core/protocol.py), [server.py](../core/src/agent_core/rpc/server.py), [tool_execution.py](../core/src/agent_core/rpc/tool_execution.py), [loop.py](../core/src/agent_core/agent/loop.py), [base.py](../core/src/agent_core/llm/base.py) | `agent/runtime_store.py`, `agent/task_state.py`, `rpc/recovery.py`, `tools/validation.py` |
| Trust/commands/MCP | [commands.py](../core/src/agent_core/agent/commands.py), [manager.py](../core/src/agent_core/mcp/manager.py), [registry.py](../core/src/agent_core/tools/registry.py), [diagnostics.py](../core/src/agent_core/diagnostics.py) | `agent/policy.py`, `security/redaction.py` |
| IntelliJ integration | [PythonLocator.java](../src/main/java/com/workreport/agent/rpc/PythonLocator.java), [CommandTools.java](../src/main/java/com/workreport/agent/tools/CommandTools.java), [ToolExecutionQueue.java](../src/main/java/com/workreport/agent/tools/ToolExecutionQueue.java); existing RPC service and session UI | Host trust service, command journal, workspace monitor, PSI navigation adapter |
| VS Code integration | [extension.ts](../vscode/src/extension.ts), [locator.ts](../vscode/src/locator.ts), [toolExecution.ts](../vscode/src/toolExecution.ts), [session.ts](../vscode/src/session.ts), [panel.ts](../vscode/src/panel.ts) | `trust.ts`, `executionJournal.ts`, `workspaceMonitor.ts`, `navigation.ts` |
| Retrieval/context | [service.py](../core/src/agent_core/codeindex/service.py), [store.py](../core/src/agent_core/codeindex/store.py), [chunker.py](../core/src/agent_core/codeindex/chunker.py), [context.py](../core/src/agent_core/llm/context.py) | `codeindex/policy.py`, `codeindex/retrieval.py`, `agent/working_set.py` |
| Verification/budgets | [subagent.py](../core/src/agent_core/agent/subagent.py), [team.py](../core/src/agent_core/agent/team.py), [usage.py](../core/src/agent_core/usage.py); provider/transport implementations | `agent/verification.py`, `agent/budget.py` |
| Validation/release | [CI](../.github/workflows/ci.yml), [verify_all.ps1](../scripts/verify_all.ps1), [verify_marketplace.ps1](../scripts/verify_marketplace.ps1), [package.json](../vscode/package.json), [pyproject.toml](../core/pyproject.toml) | Shared runtime/command/navigation fixtures, restart smoke, deterministic evaluation runner |

Extract cohesive services while changing behavior; avoid an unrelated wholesale split of the large RPC server or UI classes. Tests accompany each extraction.

## 9. Migration, rollback, and release metadata

### 9.1 Data migration

- Session v4 remains readable. Optional runtime references are added without interpreting old conversations as completed or verified tasks.
- Do not migrate old in-memory invocation IDs by guessing.
- Keep `changes-v1` unchanged; extend by references only.
- Build the new index alongside the old database. Apply new policy immediately, then publish a validated generation. Never treat old-policy vectors as eligible by default.
- Task continuation reads the authoritative runtime checkpoint; history JSON remains a projection. Recovery must not depend on the last history save finishing.
- Deleting a session checks both pending file changes and unresolved runtime attempts, then deletes owned resolved runtime data and search entries. Unresolved records remain accessible through recovery views.

### 9.2 Configuration defaults

New settings include verification mode, root token budget, and indexing limits. Add them to both shells and the settings-parity tests together. Freeze effective task configuration at start, preserving the existing approach.

Trust and permission grants are separate host state, not project-editable settings. Existing edit-review and answer-language preferences remain unchanged.

### 9.3 Rollback

Version each store independently. Back up metadata before migrations. Unsupported newer runtime state causes a refusal to mutate, not destructive downgrade.

A release rollback requires draining active work and reconciling or explicitly retaining uncertainty. Never use rollback as a reason to reissue commands or discard snapshots. Old binaries cannot be assumed to enforce new safety rules; warn before installing them and retain the recovery data for a supported version.

### 9.4 Artifact consistency

Use one release version inventory rooted in the existing Maven version/bump workflow, validating plugin metadata, bundled Core version, VS Code package, and intended Python distribution metadata together. Remove unexplained 0.1.0 release metadata drift during 3.5 packaging.

The VS Code package currently declares MIT while the repository advertises Apache-2.0. Audit file ownership and attribution before correcting metadata; do not automatically relicense code. Unresolved attribution blocks publication, not local development.

Reuse the existing Marketplace verifier script in CI/release automation. Correct stale capability documentation, including the README diagram that omits already-implemented VS Code inline completion. Historical roadmaps remain labeled historical.

## 10. Verification and acceptance

All targets below are proposed; no new release has passed them yet.

### 10.1 Deterministic safety tests

Extend existing shared ledger fixtures with runtime and policy cases consumed by all three languages:

- Crash before intent, after intent, after dispatch, after effect, after owner persistence, and before Core acknowledgment.
- Duplicate and altered invocation IDs, dropped replies, stale epochs, incomplete snapshots, and late cancellation/results.
- Core restart while shell lives; shell restart while command state is uncertain.
- Queue cancellation, approval withdrawal, dirty buffers, external edits, and cross-session contention.
- Journal corruption, quota exhaustion, missing blobs, and persistence failure.
- Untrusted startup with workspace-supplied executables/MCP/settings; verify no project code is launched.
- Command profile bypass attempts, wrapper scripts, expansions, executable substitution, and grant invalidation.
- MCP reload/removal during calls and uncertain transport without replay.
- Secret canaries absent from logs/export; raw source and reasoning excluded.

Required result: **zero unintended duplicate effects, zero automatic replay of unknown commands/MCP calls, and zero permission escalation in the test corpus**.

### 10.2 Retrieval/context tests

- Nested ignore precedence, mandatory exclusions, symlink/junction escapes, alternate encodings, oversized functions, and Rust/Python chunk parity.
- Save/delete/rename/Undo events, dirty buffers, external changes, and missed-event reconciliation.
- Failed full rebuild/model switch with usable lexical search retained.
- Mismatched embedding batch length, dimensions, NaN/infinite/zero vectors.
- Path restriction before candidate selection; honest lexical fallback.
- Missing language providers, indexing mode, cancellation, truncation, and UTF-16 position mapping.
- Small-window requests, oversized schemas/user constraints, pinned instructions, complete tool-round trimming, and provider framing overhead.

Required result: no excluded content reaches embedding requests; every evidence item has provenance/freshness; every admitted request satisfies the total-budget invariant.

### 10.3 Verification/budget tests

- A fabricated “tests passed” response cannot create evidence.
- Check success followed by source/config/manual/Undo changes becomes stale.
- Dirty relevant documents prevent a current passing claim.
- Unknown command acknowledgment never becomes success.
- Duplicate result frames do not duplicate usage.
- Concurrent children cannot dispatch without reservations; failed/retried calls remain accounted for.
- Repair stops after two cycles and respects expired grants.
- Team members reference real records; partial members cannot masquerade as completed.
- Reporting Skills and simple read-only questions do not unexpectedly start build/test workflows.

### 10.4 Local evaluation and performance

Build a versioned local evaluation set, starting with forty tasks: twelve interruption/recovery cases, ten edit/review cases, ten retrieval/navigation cases, and eight verification/handoff cases. Keep deterministic mock-provider cases as CI gates; real-model evaluations require explicitly configured endpoints and are separate evidence.

Maintain an additional fifty-query annotated retrieval fixture. Proposed quality target: at least 90% expected-evidence Recall@10, with no privacy violations. Report performance against the 3.4 baseline rather than claiming an unmeasured improvement.

On a pinned reference runner:

- RPC ping P95 below 100 ms during a 10,000-file indexing workload with mock embeddings.
- Warm local retrieval P95 below 500 ms for 20,000 384-dimensional chunks with NumPy, excluding network embedding time.
- Record the pure-Python fallback separately; do not hide its slower performance.
- No regression above 20% in existing cold-start/mock-turn baselines without documented justification.

These are controlled benchmark gates, not latency promises for every user's model or hardware.

### 10.5 Real IDE and artifact gates

Every release must validate the actual packaged artifact, not only source mode:

- Run existing Core, Java, VS Code, settings-parity, and protocol/lifecycle suites.
- Add restart/recovery smoke using the packaged Windows Core.
- Run Plugin Verifier against the supported minimum and maximum IntelliJ builds through the existing verifier script.
- Exercise VS Code's supported minimum and the release test version.
- Install and verify trust prompts, execution confirmation, cancel/restart, changes/Diff/Keep/Undo, recovery, and release-specific views in both IDEs.
- Cover light/dark themes, narrow panels, keyboard/IME behavior, hidden/recreated views, and long paths.

Automated IDE tests are preferred. Where an integration harness is not yet available, require a recorded manual certification matrix with artifact hash, OS/IDE version, steps, result, and evidence. Unit tests and API verification do not replace runtime certification.

CI/build scripts must install dependencies from the project dependency definition and pinned release constraints, including newly added packages; do not leave the current hardcoded two-package install list divergent from packaging.

## 11. Delivery sequence and workload

| Release | Ordered implementation slices | Exit gate | Estimated engineering effort |
|---|---|---|---|
| 3.5 | Contract/fault fixtures → metadata-only diagnostics and trust bootstrap → structured command policy/MCP gates → explicit outcomes → durable journals/reconciliation → both-shell recovery UI → artifact certification | Safe interruption, no silent authority expansion, real-IDE validation | 9–13 engineer-weeks |
| 3.6 | Shared file policy/encoding → background indexing/generations → hybrid retrieval/freshness → IDE navigation → complete context budgeting → retrieval and performance certification | Current, private, explainable evidence within bounded context | 8–12 engineer-weeks |
| 3.7 | Structured command evidence → scope/revision invalidation → verification workflow/repair → request-level usage reservations → optional team integration → handoff/evaluation | Claims and budgets backed by recorded evidence | 7–11 engineer-weeks |

Planning assumption: experienced maintainers working on the current stack, with shared QA support. Total is approximately 24–36 engineer-weeks plus 4–7 QA/release engineer-weeks. Calendar duration depends on staffing and IDE integration work; no date commitment is implied.

If only two releases fit available capacity, ship 3.5 completely, then prioritize 3.6 retrieval/context correctness plus basic verification records. Defer richer team handoff and advanced evaluation presentation; do not weaken command/trust/recovery gates.

## 12. Risks and boundaries

| Risk | Design response |
|---|---|
| Journals mistaken for exactly-once guarantees | Preserve unknown states; no automatic replay of arbitrary effects |
| Startup trust checked too late | Gate locators, project loading, and MCP startup before execution |
| Approval becomes a blanket permission | Bind hashes/scope/expiry; model and project files cannot grant authority |
| Missed file events make evidence appear fresh | Revision plus content-manifest reconciliation; dirty/unknown states remain visible |
| More agents increase cost without quality | Keep teams optional; aggregate root usage; accept evidence rather than prose |
| Cross-shell drift | Shared contracts and identical fault fixtures; both shells ship in each release |
| Excessive rewrite delays useful safety fixes | Extend existing queues/ledger/UI, extract only cohesive services |
| Build success mistaken for usable product | Actual packaged-IDE flows are required release evidence |

Protect existing user work throughout future implementation: the modified walkthrough README, the deleted publishing script, and unrelated lottery/helper Python files remain out of scope.

The success criterion for this roadmap is not more autonomous activity. It is that users can tell **what happened, why it was allowed, what is uncertain, what was actually checked, and what remains theirs to approve**.

## 13. Implementation status (3.7.0)

Sections 1–12 are the design as written before implementation. This section records what actually shipped, and what did not.

### 13.1 Shipped

- The three releases were built as one numbered release, `3.7.0`, with Core and both shells updated together (protocol stays 1.0; the eight new capabilities are advertised in `core/hello` / `ide/hello`).
- Core: `agent/trust.py`, `agent/policy.py`, `agent/runtime_store.py`, `agent/task_state.py`, `agent/working_set.py`, `agent/verification.py`, `agent/budget.py`, `rpc/recovery.py`, `codeindex/policy.py`, `codeindex/retrieval.py`, `security/`, `tools/validation.py`.
- IntelliJ: `agent/trust/`, `agent/workspace/`, `tools/ExecutionJournal.java`, `tools/NavigationTools.java`, plus `execution` / `verification` handling in `CommandTools` and the reliability card in settings.
- VS Code: `src/trust.ts`, `src/executionJournal.ts`, `src/workspaceMonitor.ts`, plus the policy/verification paths in `tools.ts` and the four new settings.

| Gate | Result |
|---|---|
| Core unit tests | 542 passed, 2 skipped |
| Core protocol smokes | 9/9 passed (including the rewritten `smoke_command`: untrusted refusal → trust grant → argv auto / shell confirm / both forms denied) |
| `tests/java-core` | 117 passed |
| Plugin `mvn test` | 144 passed |
| IntelliJ `package` | `workreport-ai-assistant-3.7.0.zip` built |
| VS Code `npm test` / `check:settings` | 147 passed / 21 fields identical |
| `scripts/verify_all.ps1` | VERIFY ALL PASS |

### 13.2 Behavior that changed from the 3.4 baseline

- Automatic command execution now exists only for structured `argv` in a trusted workspace. A legacy allow-list prefix no longer grants authority; it appears as a hint on the confirmation card, and the settings copy says so.
- `root-budget-v1`, `index-policy-v1` and `task-outcomes-v1` are not capability-gated on the Core side: the budget applies whenever `rootTokenBudget > 0`, and indexing policy plus terminal-outcome fields are always in effect. Only navigation, review, trust, verification, team and ask-user are gated by the Shell's advertised capabilities.

### 13.3 Not done yet

These acceptance items from section 10 remain open and must not be read as satisfied:

- The forty-task local evaluation set and the fifty-query retrieval fixture (§10.4) were not built; no Recall@10 figure exists.
- The latency gates for RPC ping and warm retrieval (§10.4) were not measured on a pinned runner.
- Plugin Verifier was not run against the minimum and maximum supported builds (§10.5); the release artifacts were validated by unit/protocol/concurrency suites plus `package` only.
- No recorded manual certification matrix exists for real IDE installs in both shells (§10.5); trust prompts, recovery and changes flows were exercised through automated shells and the smoke suites, not certified by hand.
- Section 10.1–10.3 fault cases are covered partially: the shipped tests include crash-before/after-intent, stale epochs, incomplete snapshots, duplicate results, unknown-terminal handling, grant invalidation and dirty-document downgrades, but there is no shared three-language fixture harness.

