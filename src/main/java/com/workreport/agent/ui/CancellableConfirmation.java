package com.workreport.agent.ui;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.ui.DialogWrapper;
import com.workreport.agent.tools.ToolExecutionContext;

import java.util.function.Supplier;

/** 将确认框绑定到执行令牌，排队取消与断连均能关闭旧确认。 */
final class CancellableConfirmation {
    private CancellableConfirmation() {}

    static boolean show(Supplier<DialogWrapper> factory) {
        ToolExecutionContext context = ToolExecutionContext.current();
        if (context != null) { context.awaitingApproval(); }
        boolean[] accepted = {false};
        ApplicationManager.getApplication().invokeAndWait(() -> {
            if (context != null && context.cancelled()) { return; }
            DialogWrapper dialog = factory.get();
            try (AutoCloseable hook = context == null ? () -> {} : context.onCancel(() ->
                    ApplicationManager.getApplication().invokeLater(() ->
                            dialog.close(DialogWrapper.CANCEL_EXIT_CODE), ModalityState.any()))) {
                if (context == null || !context.cancelled()) { accepted[0] = dialog.showAndGet(); }
                else { dialog.close(DialogWrapper.CANCEL_EXIT_CODE); }
            } catch (Exception error) { throw new IllegalStateException("确认框执行失败", error); }
        });
        if (context != null) { context.check(); }
        return accepted[0];
    }
}
