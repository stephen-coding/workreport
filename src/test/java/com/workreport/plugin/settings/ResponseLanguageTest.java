package com.workreport.plugin.settings;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

// The answer language is pushed to the Core on every settings update; an unknown persisted value
// must never widen it to something the Core cannot interpret, so the normalisation is unit-tested.
// 回答语言随每次设置下发给 Core；未知的持久化取值不能被放行，否则 Core 无法解释，因此单测归一化。
class ResponseLanguageTest {

    @Test
    void freshStateDefaultsToAuto() {
        ReportSettingsState state = new ReportSettingsState();
        assertEquals(ReportSettingsState.LANGUAGE_AUTO, state.responseLanguage);
    }

    @Test
    void explicitLanguagesSurviveReload() {
        ReportSettingsState saved = new ReportSettingsState();
        saved.responseLanguage = ReportSettingsState.LANGUAGE_EN;

        ReportSettingsState loaded = new ReportSettingsState();
        loaded.loadState(saved);

        assertEquals(ReportSettingsState.LANGUAGE_EN, loaded.responseLanguage);
    }

    @Test
    void missingOrUnknownLanguageFallsBackToAuto() {
        ReportSettingsState saved = new ReportSettingsState();
        saved.responseLanguage = "fr";

        ReportSettingsState loaded = new ReportSettingsState();
        loaded.loadState(saved);

        assertEquals(ReportSettingsState.LANGUAGE_AUTO, loaded.responseLanguage);
        assertEquals(ReportSettingsState.LANGUAGE_AUTO, ReportSettingsState.normalizeLanguage(null));
    }

    @Test
    void languageMatchingIsCaseInsensitive() {
        assertEquals(ReportSettingsState.LANGUAGE_EN, ReportSettingsState.normalizeLanguage("EN"));
        assertEquals(ReportSettingsState.LANGUAGE_ZH, ReportSettingsState.normalizeLanguage("zh-cn"));
        assertEquals(ReportSettingsState.LANGUAGE_AUTO, ReportSettingsState.normalizeLanguage("auto"));
    }
}
