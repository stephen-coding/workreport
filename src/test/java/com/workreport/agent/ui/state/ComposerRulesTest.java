package com.workreport.agent.ui.state;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The composer rules: sending and stopping are separate decisions, a running task only accepts a
// newline from Enter, an IME keeps Enter to itself, and a failed draft is only restored into an
// empty box.
// 输入区规则：发送与停止是两个独立判断；任务运行时回车只换行；输入法组字时回车归输入法；
// 失败草稿只还原到空输入框。
class ComposerRulesTest {

    @Test
    void nothingToSendAndNothingToStopWhileIdleAndEmpty() {
        assertFalse(ComposerRules.canSend(false, false, false));
        assertFalse(ComposerRules.stopVisible(false));
    }

    @Test
    void textOrAnAttachmentIsEnoughToSend() {
        assertTrue(ComposerRules.canSend(false, true, false));
        assertTrue(ComposerRules.canSend(false, false, true));
    }

    @Test
    void aRunningTaskCannotSendAndAlwaysShowsTheStopButton() {
        assertFalse(ComposerRules.canSend(true, true, true));
        assertTrue(ComposerRules.stopVisible(true));
    }

    @Test
    void enterSendsWhenIdleButOnlyBreaksTheLineWhileRunning() {
        assertEquals(ComposerRules.Enter.SEND, ComposerRules.enterAction(false, false));
        assertEquals(ComposerRules.Enter.NEWLINE, ComposerRules.enterAction(true, false));
    }

    @Test
    void anImeKeepsEnterEvenWhileNothingRuns() {
        assertEquals(ComposerRules.Enter.IGNORE, ComposerRules.enterAction(false, true));
        assertEquals(ComposerRules.Enter.IGNORE, ComposerRules.enterAction(true, true));
    }

    @Test
    void theShortcutHintFollowsTheRuleInForce() {
        assertEquals("ui.composer.keys", ComposerRules.keyHint(false, false));
        assertNull(ComposerRules.keyHint(false, true));
        // 运行中无论输入框有没有字，都要写明「回车换行、停止结束任务」。
        assertEquals("ui.composer.keys.running", ComposerRules.keyHint(true, false));
        assertEquals("ui.composer.keys.running", ComposerRules.keyHint(true, true));
    }

    @Test
    void aDraftGoesBackOnlyIntoAnEmptyBox() {
        assertTrue(ComposerRules.canRestoreDraft(true, false));
        assertFalse(ComposerRules.canRestoreDraft(false, false));
        assertFalse(ComposerRules.canRestoreDraft(true, true));
    }

    @Test
    void bothBundlesCanStateTheRunningRule() throws IOException {
        Properties zh = load("AgentBundle.properties");
        Properties en = load("AgentBundle_en.properties");
        for (Properties bundle : new Properties[]{zh, en}) {
            for (String key : new String[]{"ui.composer.keys", "ui.composer.keys.running",
                    "ui.composer.stop.tip", "ui.composer.send.tip"}) {
                String value = bundle.getProperty(key);
                assertFalse(value == null || value.isBlank(), "缺少 " + key);
            }
            assertFalse(bundle.getProperty("ui.composer.keys").equals(
                    bundle.getProperty("ui.composer.keys.running")),
                    "运行时的按键规则必须与空闲时不同");
        }
    }

    private static Properties load(String name) throws IOException {
        Properties properties = new Properties();
        try (InputStream stream = ComposerRulesTest.class.getResourceAsStream("/messages/" + name)) {
            if (stream == null) {
                throw new IOException("missing resource " + name);
            }
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return properties;
    }
}
