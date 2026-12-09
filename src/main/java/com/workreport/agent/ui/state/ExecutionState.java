package com.workreport.agent.ui.state;

// Execution dimension of the session view state, shared by the Swing panel and the ledger gate
// so both front ends use one vocabulary instead of a private enum each.
// "Waiting for input" is deliberately absent: a pending confirm or ask card is an authorization
// fact, and the turn keeps counting as running while a card waits.
// 会话视图状态里的「执行」维度，由 Swing 面板与账本门共用，两端用同一套词汇而不是各自的私有枚举。
// 这里刻意没有「等待输入」：待确认、待回答的卡片属于授权维度，卡片等待期间本轮仍算运行中。
public enum ExecutionState {
    // Nothing running: the next turn has not been accepted yet.
    // 空闲：下一轮还没有被受理。
    IDLE,
    // Accepted locally, still checking the workspace and the ledger before chat/start.
    // 已本地受理，正在核对工作区与账本，尚未 chat/start。
    STARTING,
    // chat/start returned a taskId; events for this turn may arrive.
    // chat/start 已返回 taskId，本轮事件可以到达。
    RUNNING,
    // The user asked to stop; the Core has not confirmed the final tool states yet.
    // 用户已请求停止，Core 还没有给出工具调用的最终结果。
    STOPPING
}
