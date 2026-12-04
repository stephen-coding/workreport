package com.workreport.plugin.settings;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Edit review mode is the one setting whose persisted value decides whether a write lands first
// or is previewed, so its migration rules get unit tests: a wrong default would either write
// silently or nag on every write.
// 编辑审阅模式决定「先落盘」还是「先预览」，因此迁移规则单独测试：
// 默认值错了要么静默写入，要么每次写入都打扰用户。
class EditReviewModeTest {

    @Test
    void freshStateDefaultsToAfterApply() {
        ReportSettingsState state = new ReportSettingsState();
        assertEquals(ReportSettingsState.AFTER_APPLY, state.editReviewMode);
        assertTrue(state.isAfterApply());
    }

    @Test
    void explicitBeforeApplySurvivesReload() {
        ReportSettingsState saved = new ReportSettingsState();
        saved.editReviewMode = ReportSettingsState.BEFORE_APPLY;

        ReportSettingsState loaded = new ReportSettingsState();
        loaded.loadState(saved);

        assertEquals(ReportSettingsState.BEFORE_APPLY, loaded.editReviewMode);
        assertFalse(loaded.isAfterApply());
    }

    @Test
    void missingModeFallsBackToAfterApply() {
        ReportSettingsState saved = new ReportSettingsState();
        saved.editReviewMode = null;

        ReportSettingsState loaded = new ReportSettingsState();
        loaded.loadState(saved);

        assertEquals(ReportSettingsState.AFTER_APPLY, loaded.editReviewMode);
    }

    @Test
    void unknownModeFallsBackToAfterApply() {
        ReportSettingsState saved = new ReportSettingsState();
        saved.editReviewMode = "preview_sometimes";

        ReportSettingsState loaded = new ReportSettingsState();
        loaded.loadState(saved);

        assertEquals(ReportSettingsState.AFTER_APPLY, loaded.editReviewMode);
    }

    // Old XML files only had the "auto run" flag; it is kept so the panel can explain the
    // migration once, while the mode itself becomes after_apply.
    // 旧配置只有「自动执行」开关：保留它供面板提示一次迁移，模式本身迁移为 after_apply。
    @Test
    void legacyAutoAcceptMigratesToAfterApply() {
        ReportSettingsState saved = new ReportSettingsState();
        saved.autoAcceptEdits = true;

        ReportSettingsState loaded = new ReportSettingsState();
        loaded.loadState(saved);

        assertTrue(loaded.autoAcceptEdits);
        assertEquals(ReportSettingsState.AFTER_APPLY, loaded.editReviewMode);
        assertFalse(loaded.editReviewNoticeShown);
    }

    @Test
    void noticeFlagSurvivesReload() {
        ReportSettingsState saved = new ReportSettingsState();
        saved.autoAcceptEdits = true;
        saved.editReviewNoticeShown = true;

        ReportSettingsState loaded = new ReportSettingsState();
        loaded.loadState(saved);

        assertTrue(loaded.editReviewNoticeShown);
    }
}
