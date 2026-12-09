package com.workreport.agent.ui.state;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

// finish must not be read as success: a turn with unsettled calls ends "unknown", and an
// error stays an error. The resource check keeps both bundles able to say that.
// 收尾不等于成功：有未决调用的一轮以「未知」结束，出错的一轮仍是出错；资源检查保证两套
// 文案都能把这句话说出来。
class TurnEndTest {

    @Test
    void aCleanTurnIsReady() {
        assertEquals(TurnEnd.READY, TurnEnd.of(0, false));
    }

    @Test
    void anUnsettledCallEndsUnknownInsteadOfReady() {
        assertEquals(TurnEnd.ENDED_UNKNOWN, TurnEnd.of(1, false));
        assertEquals(TurnEnd.ENDED_UNKNOWN, TurnEnd.of(4, false));
    }

    @Test
    void aFailedTurnStaysFailedWhateverIsUnsettled() {
        assertEquals(TurnEnd.ERROR, TurnEnd.of(0, true));
        assertEquals(TurnEnd.ERROR, TurnEnd.of(3, true));
    }

    @Test
    void bothBundlesCanReportAnUnsettledTurn() throws IOException {
        for (String bundle : new String[]{"AgentBundle.properties", "AgentBundle_en.properties"}) {
            Properties properties = load(bundle);
            for (String key : new String[]{"status.turnEndedUnknown", "ui.turnUnsettled"}) {
                String value = properties.getProperty(key);
                assertFalse(value == null || value.isBlank(), bundle + " 缺少 " + key);
            }
            String template = properties.getProperty("status.turnEndedUnknown");
            assertFalse(!template.contains("{0}"),
                    bundle + " 的 status.turnEndedUnknown 必须保留数量占位符");
        }
    }

    private static Properties load(String name) throws IOException {
        Properties properties = new Properties();
        try (InputStream stream = TurnEndTest.class.getResourceAsStream("/messages/" + name)) {
            if (stream == null) {
                throw new IOException("missing resource " + name);
            }
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return properties;
    }
}
