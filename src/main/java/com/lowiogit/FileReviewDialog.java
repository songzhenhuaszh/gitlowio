package com.lowiogit;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.*;
import java.awt.*;
import java.util.List;

/** 可滚动的只读清单，文件名按纯文本展示。 */
final class FileReviewDialog extends DialogWrapper {
    private final String prompt;
    private final List<String> paths;

    FileReviewDialog(Project project, String title, String prompt, List<String> paths, String action) {
        super(project, true);
        this.prompt = prompt;
        this.paths = paths;
        setTitle(title);
        setOKButtonText(action);
        init();
    }

    @Override
    protected JComponent createCenterPanel() {
        JPanel panel = new JPanel(new BorderLayout(0, 10));
        panel.add(new JLabel(prompt), BorderLayout.NORTH);
        JTextArea list = new JTextArea(paths.isEmpty() ? "相对当前 HEAD 没有文件差异。" : String.join("\n", paths));
        list.setEditable(false);
        list.setCaretPosition(0);
        var scroll = new JBScrollPane(list);
        scroll.setPreferredSize(new Dimension(560, Math.min(330, 80 + paths.size() * 20)));
        panel.add(scroll, BorderLayout.CENTER);
        return panel;
    }
}
