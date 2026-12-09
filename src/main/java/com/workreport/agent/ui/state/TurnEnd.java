package com.workreport.agent.ui.state;

// What a finished turn is allowed to claim.
// 一轮结束后允许给出的结论。
//
// A call that never reported back leaves the turn unaccounted for, so the shell may say the
// turn ended but not that it succeeded. A failed turn stays failed no matter how many calls
// are still unsettled: the error is the stronger fact.
// 没有回报的调用让这一轮无法结清，因此界面可以说「本轮已结束」，但不能说「成功」。
// 出错的一轮无论还有多少未决调用都仍是最失败的结论：错误是更强的事实。
public enum TurnEnd {
    READY,
    ENDED_UNKNOWN,
    ERROR;

    public static TurnEnd of(int unsettledCalls, boolean failed) {
        if (failed) {
            return ERROR;
        }
        return unsettledCalls > 0 ? ENDED_UNKNOWN : READY;
    }
}
