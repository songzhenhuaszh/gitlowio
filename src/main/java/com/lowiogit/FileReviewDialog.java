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

    static boolean confirmAmend(Project project, String head, List<GitCliRunner.ChangedFile> selected, boolean indexOnly) {
        if (head == null || "(initial)".equals(head)) {
            com.intellij.openapi.ui.Messages.showInfoMessage(project, "请刷新并确认已有提交。", "无法修正提交");
            return false;
        }
        String title = "修正最近一次提交 " + head.substring(0, Math.min(12, head.length()));
        if (selected.isEmpty()) {
            if (indexOnly) return false;
            return com.intellij.openapi.ui.Messages.showYesNoDialog(project, "仅修改提交说明，保留全部暂存和工作区改动。继续吗？",
                    title, com.intellij.openapi.ui.Messages.getWarningIcon()) == com.intellij.openapi.ui.Messages.YES;
        }
        return new FileReviewDialog(project, title, indexOnly ? "以以下文件的暂存内容修正提交。" : "以以下文件的工作区内容修正提交。",
                selected.stream().map(f -> f.oldPath == null ? f.path : f.oldPath + " → " + f.path).toList(),
                "确认修正提交").showAndGet();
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
