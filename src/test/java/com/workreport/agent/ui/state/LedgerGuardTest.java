package com.workreport.agent.ui.state;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

// The ledger gate is the U0 safety rule: a batch or row action must never be offered while the
// turn is running, while a stop is unconfirmed, or while an earlier decision is still in flight.
// It lives outside the panels so it can be asserted without the IDE runtime.
// 账本门是 U0 的安全规则：本轮执行中、停止未确认、上一个决定还没回来时，不提供集合或行级动作。
// 规则放在面板之外，因此不依赖 IDE 运行时就能断言。
class LedgerGuardTest {

    @Test
    void idleWithNothingPendingUnlocksTheLedger() {
        assertNull(LedgerGuard.lockReason(ExecutionState.IDLE, false, false));
    }

    @Test
    void everyRunningPhaseNamesItsOwnReason() {
        assertEquals("changes.locked.starting",
                LedgerGuard.lockReason(ExecutionState.STARTING, false, false));
        assertEquals("changes.locked.running",
                LedgerGuard.lockReason(ExecutionState.RUNNING, false, false));
        assertEquals("changes.locked.stopping",
                LedgerGuard.lockReason(ExecutionState.STOPPING, false, false));
    }

    // A decision already submitted is the narrowest truth, even while the turn keeps running.
    // 已经提交、还没回的决定是最贴近事实的解释，即使本轮仍在执行。
    @Test
    void decisionInFlightWinsOverEveryExecutionPhase() {
        for (ExecutionState state : ExecutionState.values()) {
            assertEquals("changes.locked.deciding", LedgerGuard.lockReason(state, true, false),
                    "state " + state);
        }
    }

    // An unfinalised call leaves the ledger unsettled even after the turn went idle.
    // 没有最终结果的调用会让账本处于未核对状态，即使本轮已经空闲。
    @Test
    void unfinalisedCallsKeepTheLedgerLockedWhileIdle() {
        assertEquals("changes.locked.pending", LedgerGuard.lockReason(ExecutionState.IDLE, false, true));
    }

    // A reason that resolves to a raw key name in the strip is a defect, not a translation gap.
    // 原因在变更条上直接露出键名就是缺陷，不是缺翻译。
    @Test
    void everyReasonShipsInBothLanguages() throws IOException {
        Properties zh = load("AgentBundle.properties");
        Properties en = load("AgentBundle_en.properties");
        for (String key : new String[]{
                "changes.locked.starting", "changes.locked.running", "changes.locked.stopping",
                "changes.locked.deciding", "changes.locked.pending"}) {
            for (Properties bundle : new Properties[]{zh, en}) {
                String value = bundle.getProperty(key);
                assertNotNull(value, "missing key: " + key);
                assertFalse(value.isBlank(), "blank value: " + key);
            }
        }
    }

    private static Properties load(String name) throws IOException {
        Properties properties = new Properties();
        try (InputStream stream = LedgerGuardTest.class.getResourceAsStream("/messages/" + name)) {
            assertNotNull(stream, "missing bundle: " + name);
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return properties;
    }
}
