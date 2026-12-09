package com.workreport.agent.ui;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.workreport.agent.AgentBundle;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComponent;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.nio.file.Path;

// Modal confirmation shown before running a non-allowlisted terminal command.
// 非白名单命令执行前的模态确认框。
public final class CommandConfirmCard {

    private CommandConfirmCard() {
    }

    // Blocking on purpose: called from a pooled thread, shows the dialog on the EDT.
    // 有意阻塞：在后台线程调用，切到 EDT 展示对话框。
    public static boolean confirm(Project project, String command, Path cwd) {
        return CancellableConfirmation.show(() -> {
            JBLabel hint = new JBLabel(AgentBundle.message("confirm.command.hint"));
            hint.setForeground(Color.GRAY);
            hint.setFont(hint.getFont().deriveFont(Font.ITALIC, 11f));
            DialogWrapper dialog = new DialogWrapper(project, false) {
                private final JBTextArea area = new JBTextArea(command);

                {
                    init();
                    setTitle(AgentBundle.message("confirm.command.title"));
                    setOKButtonText(AgentBundle.message("confirm.command.run"));
                    setCancelButtonText(AgentBundle.message("confirm.command.skip"));
                }

                // Focus starts on the command text, not on the Run button: a reflexive Enter must
                // not launch a command, and the text is what the user needs to read first.
                // 初始焦点放在命令文本上而不是「执行」按钮：随手一按 Enter 不会直接运行命令，
                // 而用户本来就要先看清这条命令。
                @Override
                public @Nullable JComponent getPreferredFocusedComponent() {
                    return area;
                }

                @Override
                protected @Nullable JComponent createCenterPanel() {
                    area.setEditable(false);
                    area.setLineWrap(true);
                    area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
                    JBScrollPane scroll = new JBScrollPane(area);
                    scroll.setPreferredSize(new Dimension(720, 160));
                    JPanel panel = new JPanel(new BorderLayout(0, 8));
                    panel.add(new JBLabel(AgentBundle.message("confirm.command.cwd", cwd)), BorderLayout.NORTH);
                    panel.add(scroll, BorderLayout.CENTER);
                    panel.add(hint, BorderLayout.SOUTH);
                    return panel;
                }
            };
            return dialog;
        });
    }
}
