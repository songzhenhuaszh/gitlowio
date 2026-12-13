package com.lowiogit;

import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.components.JBScrollPane;
import javax.swing.*;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.nio.file.Path;
import java.util.List;

final class ChangeReviewDialog extends DialogWrapper {
    private static final int PAGE = 32000;
    private final Project project;
    private final Path root;
    private final List<GitCliRunner.ChangedFile> files;
    private final JComboBox<GitCliRunner.DiffKind> kind = new JComboBox<>(GitCliRunner.DiffKind.values());
    private final JTextArea text = new JTextArea();
    private final JLabel position = new JLabel();
    private final JButton previous = new JButton("上一文件");
    private final JButton next = new JButton("下一文件");
    private final JButton back = new JButton("上一页");
    private final JButton more = new JButton("下一页");
    private final JButton refresh = new JButton("重读");
    private int index;
    private int page;
    private String content;

    ChangeReviewDialog(Project project, Path root, List<GitCliRunner.ChangedFile> files, GitCliRunner.DiffKind initial) {
        super(project, true);
        this.project = project;
        this.root = root;
        this.files = List.copyOf(files);
        kind.setSelectedItem(initial);
        setModal(false);
        init();
        load(0);
    }

    @Override protected Action[] createActions() { return new Action[]{getCancelAction()}; }

    @Override protected JComponent createCenterPanel() {
        var panel = new JPanel(new BorderLayout(6, 8));
        panel.setPreferredSize(new Dimension(900, 540));
        var bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        for (JComponent control : new JComponent[]{previous, next, kind, refresh, back, more, position}) bar.add(control);
        previous.addActionListener(e -> load(index - 1));
        next.addActionListener(e -> load(index + 1));
        kind.addActionListener(e -> load(index));
        refresh.addActionListener(e -> load(index));
        back.addActionListener(e -> display(page - 1));
        more.addActionListener(e -> display(page + 1));
        text.setEditable(false);
        text.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        panel.add(bar, BorderLayout.NORTH);
        panel.add(new JBScrollPane(text), BorderLayout.CENTER);
        panel.add(new JLabel("打开时的勾选清单。按需读取磁盘或暂存区，未保存的编辑不在其中。单文件差异上限 8 MiB。"), BorderLayout.SOUTH);
        return panel;
    }

    private void load(int i) {
        index = i;
        var file = files.get(i);
        var mode = (GitCliRunner.DiffKind) kind.getSelectedItem();
        setTitle("核对勾选 Diff  ·  " + (i + 1) + " / " + files.size() + "  ·  " + file.path);
        for (JComponent control : new JComponent[]{previous, next, kind, refresh, back, more}) control.setEnabled(false);
        position.setText("");
        content = "";
        text.setText("正在读取…");
        new Task.Backgroundable(project, "核对文件差异", false) {
            private String result;
            @Override public void run(ProgressIndicator indicator) {
                try { result = GitCliRunner.reviewDiff(root, file, mode); }
                catch (Exception e) { result = "读取失败  " + e; }
            }
            @Override public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                content = result;
                kind.setEnabled(true);
                refresh.setEnabled(true);
                previous.setEnabled(index > 0);
                next.setEnabled(index + 1 < files.size());
                display(0);
            }
        }.queue();
    }

    private int boundary(int offset) {
        if (offset >= content.length()) return content.length();
        return Character.isLowSurrogate(content.charAt(offset)) ? Math.max(0, offset - 1) : offset;
    }

    private void display(int value) {
        page = value;
        int pages = Math.max(1, (content.length() + PAGE - 1) / PAGE);
        text.setText(content.substring(boundary(page * PAGE), boundary((page + 1) * PAGE)));
        text.setCaretPosition(0);
        position.setText((page + 1) + " / " + pages);
        back.setEnabled(page > 0);
        more.setEnabled(page + 1 < pages);
    }
}
