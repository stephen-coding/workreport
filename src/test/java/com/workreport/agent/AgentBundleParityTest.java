package com.workreport.agent;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

// The shell chrome follows the IDE language through two bundles. A key added to one and forgotten
// in the other shows up as a raw key name at runtime, which reads like a bug rather than a gap.
// 界面文案靠两份 bundle 跟随 IDE 语言；只加一边、漏了另一边时运行期会直接露出键名，
// 看起来像缺陷而不是缺翻译，所以键集合必须完全一致。
class AgentBundleParityTest {

    // Chrome added while localizing status prefixes, confirmations and the command dialog.
    // 本地化状态前缀、确认框与命令弹框时新增的键。
    private static final List<String> RECENT_CHROME = List.of(
            "ui.error.prefix", "ui.error.code", "ui.hint.prefix", "ui.system.prefix",
            "ui.session.defaultName", "ui.session.messageCount", "ui.session.busyDelete",
            "ui.core.startFailed", "changes.confirm.title", "changes.confirm.deleteTitle",
            "changes.confirm.truncated", "confirm.command.title", "confirm.command.cwd");

    @Test
    void bothLanguagesCarryTheSameKeys() throws IOException {
        assertEquals(new TreeSet<>(load("AgentBundle.properties").stringPropertyNames()),
                new TreeSet<>(load("AgentBundle_en.properties").stringPropertyNames()));
    }

    @Test
    void localizedChromeExistsInBothLanguages() throws IOException {
        Properties zh = load("AgentBundle.properties");
        Properties en = load("AgentBundle_en.properties");
        for (String key : RECENT_CHROME) {
            String chinese = zh.getProperty(key);
            String english = en.getProperty(key);
            assertNotNull(chinese, "missing zh key: " + key);
            assertNotNull(english, "missing en key: " + key);
            // An empty prefix would silently drop the [Error] / [Hint] marker.
            // 空前缀会让 [错误] / [提示] 这类标记静默消失。
            assertFalse(chinese.isBlank(), "blank zh value: " + key);
            assertFalse(english.isBlank(), "blank en value: " + key);
        }
    }

    private static Properties load(String name) throws IOException {
        Properties properties = new Properties();
        try (InputStream stream = AgentBundleParityTest.class
                .getResourceAsStream("/messages/" + name)) {
            assertNotNull(stream, "missing bundle: " + name);
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return properties;
    }
}
