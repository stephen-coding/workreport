package com.workreport.agent.ui;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.workreport.agent.AgentBundle;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;

// Tool window factory — mounts the agent chat panel in the IDE bottom bar.
// 工具窗口工厂 — 在 IDE 底部挂载 Agent 聊天面板。
public final class AgentToolWindowFactory implements ToolWindowFactory {

    private static final Logger LOG = Logger.getInstance(AgentToolWindowFactory.class);

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        JComponent component = buildPanel(project, toolWindow);
        Content content = ContentFactory.getInstance().createContent(component, "Agent", false);
        toolWindow.getContentManager().addContent(content);
    }

    // A construction failure used to leave an empty tool window and nothing but a line in
    // idea.log. Surface the reason in place and offer a retry instead.
    // 构造失败以前只在 idea.log 留一行、面板整块空白；现在就地显示原因并允许重试。
    private JComponent buildPanel(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        try {
            AgentChatPanel panel = new AgentChatPanel(project);
            Disposer.register(project, panel);
            return panel;
        } catch (Throwable t) {
            LOG.error("Agent panel construction failed", t);
            return errorPanel(project, toolWindow, t);
        }
    }

    private JComponent errorPanel(@NotNull Project project, @NotNull ToolWindow toolWindow,
                                  @NotNull Throwable failure) {
        JPanel root = new JPanel(new BorderLayout(0, 8));
        root.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

        JBLabel title = new JBLabel(AgentBundle.message("ui.error.startup.title"));
        title.setFont(title.getFont().deriveFont(Font.BOLD));

        JTextArea detail = new JTextArea(AgentBundle.message("ui.error.startup.detail",
                failure.getClass().getSimpleName(), String.valueOf(failure.getMessage())));
        detail.setEditable(false);
        detail.setLineWrap(true);
        detail.setWrapStyleWord(true);
        detail.setOpaque(false);

        JPanel header = new JPanel(new BorderLayout(0, 4));
        header.setOpaque(false);
        header.add(title, BorderLayout.NORTH);
        header.add(detail, BorderLayout.CENTER);

        JButton retry = new JButton(AgentBundle.message("ui.error.startup.retry"));
        retry.addActionListener(e -> {
            toolWindow.getContentManager().removeAllContents(true);
            createToolWindowContent(project, toolWindow);
        });
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        actions.setOpaque(false);
        actions.add(retry);

        root.add(header, BorderLayout.CENTER);
        root.add(actions, BorderLayout.SOUTH);
        return root;
    }
}
