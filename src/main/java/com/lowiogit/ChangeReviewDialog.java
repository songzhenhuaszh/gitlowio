package com.lowiogit;

import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import javax.swing.*;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.function.Consumer;
import java.nio.file.Path;
import java.util.List;

final class ChangeReviewDialog extends DialogWrapper {
    private static final int PAGE = 32000;
    private final Project project;
    private final Path root;
    private final List<GitCliRunner.ChangedFile> files;
    private final JComboBox<GitCliRunner.DiffKind> kind = new JComboBox<>(GitCliRunner.DiffKind.values());
    private final CommitDiffPanel text;
    private final DiffCache cache;
    private final String branch;
    private volatile boolean closed;
    private final JLabel position = new JLabel();
    private final JButton previous = new JButton("上一文件");
    private final JButton next = new JButton("下一文件");
    private final JButton back = new JButton("上一页");
    private final JButton more = new JButton("下一页");
    private final JButton refresh = new JButton("重读");
    private int index;
    private int page;
    private String content;

    static void bindSingleFile(JTable table, Consumer<GitCliRunner.ChangedFile> open) {
        table.setToolTipText("双击文件名打开独立对比。右键移动到变更列表。");
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (!table.isEnabled() || !SwingUtilities.isLeftMouseButton(e) || e.getClickCount() != 2) return;
                int row = table.rowAtPoint(e.getPoint());
                int col = table.columnAtPoint(e.getPoint());
                if (row < 0 || col < 0 || table.convertColumnIndexToModel(col) != 2) return;
                var model = (ChangedFileTableModel) table.getModel();
                open.accept(model.at(table.convertRowIndexToModel(row)));
            }
        });
    }

    ChangeReviewDialog(Project project, Path root, String branch, DiffCache cache,
                       List<GitCliRunner.ChangedFile> files, GitCliRunner.DiffKind initial) {
        this(project, root, branch, cache, files, initial, System.nanoTime());
    }

    private ChangeReviewDialog(Project project, Path root, String branch, DiffCache cache,
                               List<GitCliRunner.ChangedFile> files, GitCliRunner.DiffKind initial, long opened) {
        super(project, true);
        this.project = project;
        this.root = root;
        this.branch = branch;
        this.cache = cache;
        text = new CommitDiffPanel(project);
        this.files = List.copyOf(files);
        kind.setSelectedItem(initial);
        setModal(false);
        init();
        load(0, false, opened);
    }

    @Override protected Action[] createActions() { return new Action[]{getCancelAction()}; }

    @Override protected JComponent createCenterPanel() {
        var panel = new JPanel(new BorderLayout(6, 8));
        panel.setPreferredSize(new Dimension(900, 540));
        var bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        for (JComponent control : new JComponent[]{previous, next, kind, refresh, back, more, position}) bar.add(control);
        previous.addActionListener(e -> load(index - 1, false));
        next.addActionListener(e -> load(index + 1, false));
        kind.addActionListener(e -> load(index, false));
        refresh.addActionListener(e -> load(index, true));
        back.addActionListener(e -> display(page - 1));
        more.addActionListener(e -> display(page + 1));
        panel.add(bar, BorderLayout.NORTH);
        panel.add(text, BorderLayout.CENTER);
        panel.add(new JLabel("按需读取磁盘或暂存区，未保存的编辑不在其中。单文件差异上限 8 MiB。"), BorderLayout.SOUTH);
        return panel;
    }

    @Override protected void dispose() {
        closed = true;
        text.close();
        super.dispose();
    }

    private void load(int i, boolean force) {
        load(i, force, System.nanoTime());
    }

    private void load(int i, boolean force, long start) {
        index = i;
        var file = files.get(i);
        var mode = (GitCliRunner.DiffKind) kind.getSelectedItem();
        var timing = new DiffTiming(start, true, mode);
        setTitle(files.size() == 1 ? "文件差异  ·  " + file.path
                : "核对勾选 Diff  ·  " + (i + 1) + " / " + files.size() + "  ·  " + file.path);
        previous.setVisible(files.size() > 1);
        next.setVisible(files.size() > 1);
        for (JComponent control : new JComponent[]{previous, next, kind, refresh, back, more}) control.setEnabled(false);
        position.setText("");
        content = "";
        text.setText("正在读取…");
        new Task.Backgroundable(project, "核对文件差异", false) {
            private DiffPreview result;
            @Override public void run(ProgressIndicator indicator) {
                try {
                    if (force) cache.clear();
                    result = cache.load(root, branch, file, mode, () -> !closed, true, timing);
                }
                catch (Exception e) { result = DiffPreview.text("读取失败  " + e); }
            }
            @Override public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                if (result == null) return;
                kind.setEnabled(true);
                refresh.setEnabled(true);
                previous.setEnabled(index > 0);
                next.setEnabled(index + 1 < files.size());
                boolean paired = result.paired();
                back.setVisible(!paired);
                more.setVisible(!paired);
                if (paired) text.display(result, timing);
                else {
                    content = result.fallback();
                    display(0, timing);
                }
            }
        }.queue();
    }

    private int boundary(int offset) {
        if (offset >= content.length()) return content.length();
        return Character.isLowSurrogate(content.charAt(offset)) ? Math.max(0, offset - 1) : offset;
    }

    private void display(int value) {
        display(value, new DiffTiming(System.nanoTime(), true, (GitCliRunner.DiffKind) kind.getSelectedItem()));
    }

    private void display(int value, DiffTiming timing) {
        page = value;
        int pages = Math.max(1, (content.length() + PAGE - 1) / PAGE);
        text.displayText(content.substring(boundary(page * PAGE), boundary((page + 1) * PAGE)), timing);
        position.setText((page + 1) + " / " + pages);
        back.setEnabled(page > 0);
        more.setEnabled(page + 1 < pages);
    }
}
