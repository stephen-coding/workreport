package com.workreport.agent.ui.state;

// Why the ledger buttons (Keep / Undo / end tracking) are disabled right now.
// The rule lives outside the panels so it can be unit-tested and so both front ends state the
// same reason. Diff and Open only read the ledger, so they stay available under every state.
// 账本按钮（保留/撤销/结束跟踪）此刻为什么不可用。
// 规则放在面板之外，既能单测，也让两端给出同一条原因；Diff 与打开只读账本，任何状态下都可用。
public final class LedgerGuard {

    private LedgerGuard() {
    }

    // Null means the ledger actions are available; otherwise the value is the AgentBundle key
    // naming the blocking reason.
    // 返回 null 表示账本动作可用；否则返回说明阻塞原因的 AgentBundle 键。
    public static String lockReason(ExecutionState execution, boolean decisionInFlight,
                                    boolean callsPending) {
        // A decision already on its way is the narrowest, most useful explanation.
        // 已经提交、还没回的决定是最具体、最有用的解释。
        if (decisionInFlight) {
            return "changes.locked.deciding";
        }
        if (execution == ExecutionState.STARTING) {
            return "changes.locked.starting";
        }
        if (execution == ExecutionState.RUNNING) {
            return "changes.locked.running";
        }
        if (execution == ExecutionState.STOPPING) {
            return "changes.locked.stopping";
        }
        // A call that never reported back leaves the ledger unsettled even with the turn idle.
        // 没有回报结果的调用会让账本处于未核对状态，即使本轮已空闲。
        return callsPending ? "changes.locked.pending" : null;
    }
}
