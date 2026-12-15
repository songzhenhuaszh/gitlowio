package com.lowiogit;

import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * LazyGit 风格 Hunk 级 & 行级（Line-level）局部暂存 / 取消暂存 / 丢弃窗口：
 * - 左侧选 Hunk，右侧支持多选单行/连续行（+/-）；
 * - 底层通过 git apply --cached / --reverse 走 stdin 管道直接应用，零临时文件。
 */
final class HunkStageDialog extends DialogWrapper {

    private final Project project;
    private final Path root;
    private GitCliRunner.ChangedFile file;
    private boolean stagedMode;
    private boolean modified;
    private boolean busy;

    private final JComboBox<String> modeBox = new JComboBox<>(new String[]{"未暂存改动（工作区 → 暂存区）", "已暂存改动（暂存区 → 工作区）"});
    private final DefaultListModel<HunkPatch.Hunk> hunkModel = new DefaultListModel<>();
    private final JBList<HunkPatch.Hunk> hunkList = new JBList<>(hunkModel);
    private final DefaultListModel<HunkPatch.DiffLine> lineModel = new DefaultListModel<>();
    private final JBList<HunkPatch.DiffLine> lineList = new JBList<>(lineModel);
    private final JButton stageOrUnstageHunkBtn = new JButton("暂存整块 Hunk (S)");
    private final JButton discardHunkBtn = new JButton("丢弃整块 Hunk (D)");
    private final JButton stageOrUnstageLinesBtn = new JButton("仅暂存选中行 (L)");
    private final JButton discardLinesBtn = new JButton("仅丢弃选中行");
    private final JButton refreshBtn = new JButton("刷新");
    private final JLabel statusLabel = new JLabel();

    HunkStageDialog(Project project, Path root, GitCliRunner.ChangedFile file, boolean initialStaged) {
        super(project, true);
        this.project = project;
        this.root = root;
        this.file = file;
        this.stagedMode = initialStaged;
        modeBox.setSelectedIndex(initialStaged ? 1 : 0);
        setTitle("Hunk / 行级局部暂存  ·  " + file.path);
        init();
        reloadHunks();
    }

    boolean wasModified() {
        return modified;
    }

    @Override
    protected Action[] createActions() {
        return new Action[]{getCancelAction()};
    }

    @Override
    protected JComponent createCenterPanel() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setPreferredSize(new Dimension(960, 560));

        JPanel top = new JPanel(new BorderLayout(8, 0));
        top.add(modeBox, BorderLayout.WEST);
        top.add(statusLabel, BorderLayout.CENTER);
        top.add(refreshBtn, BorderLayout.EAST);
        panel.add(top, BorderLayout.NORTH);

        hunkList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        hunkList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) populateLines(hunkList.getSelectedValue());
        });

        lineList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        lineList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        lineList.setCellRenderer(new DiffLineRenderer());

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                new JBScrollPane(hunkList), new JBScrollPane(lineList));
        split.setDividerLocation(290);
        panel.add(split, BorderLayout.CENTER);

        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        bottom.add(stageOrUnstageHunkBtn);
        bottom.add(discardHunkBtn);
        bottom.add(new JSeparator(SwingConstants.VERTICAL));
        bottom.add(stageOrUnstageLinesBtn);
        bottom.add(discardLinesBtn);
        panel.add(bottom, BorderLayout.SOUTH);

        modeBox.addActionListener(e -> {
            stagedMode = modeBox.getSelectedIndex() == 1;
            updateButtonLabels();
            reloadHunks();
        });
        refreshBtn.addActionListener(e -> reloadHunks());
        stageOrUnstageHunkBtn.addActionListener(e -> applyHunkSelected(stagedMode ? GitCliRunner.HunkAction.UNSTAGE : GitCliRunner.HunkAction.STAGE));
        discardHunkBtn.addActionListener(e -> applyHunkSelected(GitCliRunner.HunkAction.DISCARD));
        stageOrUnstageLinesBtn.addActionListener(e -> applyLinesSelected(stagedMode ? GitCliRunner.HunkAction.UNSTAGE : GitCliRunner.HunkAction.STAGE));
        discardLinesBtn.addActionListener(e -> applyLinesSelected(GitCliRunner.HunkAction.DISCARD));

        bindKey(panel, "S", () -> { if (!stagedMode) applyHunkSelected(GitCliRunner.HunkAction.STAGE); });
        bindKey(panel, "U", () -> { if (stagedMode) applyHunkSelected(GitCliRunner.HunkAction.UNSTAGE); });
        bindKey(panel, "D", () -> { if (!stagedMode) applyHunkSelected(GitCliRunner.HunkAction.DISCARD); });
        bindKey(panel, "L", () -> applyLinesSelected(stagedMode ? GitCliRunner.HunkAction.UNSTAGE : GitCliRunner.HunkAction.STAGE));

        updateButtonLabels();
        return panel;
    }

    private void populateLines(HunkPatch.Hunk hunk) {
        lineModel.clear();
        if (hunk == null) return;
        for (var line : hunk.lines()) {
            lineModel.addElement(line);
        }
    }

    private void bindKey(JComponent comp, String key, Runnable action) {
        comp.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(key), "hunk_" + key);
        comp.getActionMap().put("hunk_" + key, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!busy) action.run();
            }
        });
    }

    private void updateButtonLabels() {
        stageOrUnstageHunkBtn.setText(stagedMode ? "取消暂存整块 Hunk (U)" : "暂存整块 Hunk (S)");
        stageOrUnstageLinesBtn.setText(stagedMode ? "仅取消暂存选中行 (L)" : "仅暂存选中行 (L)");
        discardHunkBtn.setVisible(!stagedMode);
        discardLinesBtn.setVisible(!stagedMode);
    }

    private void setBusy(boolean value) {
        busy = value;
        boolean ready = !value;
        modeBox.setEnabled(ready);
        refreshBtn.setEnabled(ready);
        hunkList.setEnabled(ready);
        lineList.setEnabled(ready);
        boolean hasHunk = ready && !hunkModel.isEmpty();
        stageOrUnstageHunkBtn.setEnabled(hasHunk);
        discardHunkBtn.setEnabled(hasHunk && !stagedMode);
        stageOrUnstageLinesBtn.setEnabled(hasHunk);
        discardLinesBtn.setEnabled(hasHunk && !stagedMode);
    }

    private void reloadHunks() {
        setBusy(true);
        statusLabel.setText("正在加载 Hunk...");
        hunkModel.clear();
        lineModel.clear();
        boolean staged = stagedMode;
        new Task.Backgroundable(project, "加载文件 Hunk", false) {
            private List<HunkPatch.Hunk> hunks;
            private GitCliRunner.ChangedFile latestFile;
            private String error;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    var status = GitCliRunner.readStatus(root, false);
                    latestFile = status.files().stream().filter(f -> f.path.equals(file.path)).findFirst().orElse(null);
                    hunks = latestFile == null ? List.of() : GitCliRunner.loadHunks(root, latestFile, staged);
                } catch (Exception ex) {
                    error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                if (latestFile != null) file = latestFile;
                if (error != null) {
                    statusLabel.setText("加载失败: " + error);
                    setBusy(false);
                    return;
                }
                for (var h : hunks) hunkModel.addElement(h);
                if (!hunkModel.isEmpty()) {
                    hunkList.setSelectedIndex(0);
                    statusLabel.setText("共 " + hunkModel.size() + " 个 Hunk（右侧可 Ctrl/Shift 多选单行后点击“仅操作选中行”）");
                } else {
                    statusLabel.setText(staged ? "该文件当前没有已暂存的文本 Hunk。" : "该文件当前没有未暂存的文本 Hunk。");
                }
                setBusy(false);
            }
        }.queue();
    }

    private void applyHunkSelected(GitCliRunner.HunkAction action) {
        HunkPatch.Hunk hunk = hunkList.getSelectedValue();
        if (busy || hunk == null) return;
        if (!confirmDiscardIfNeeded(action, "确认丢弃整块 Hunk 的工作区修改？此操作不可撤销。\n" + hunk.header())) return;
        runApply(action, () -> GitCliRunner.applyHunk(root, file, hunk, action));
    }

    private void applyLinesSelected(GitCliRunner.HunkAction action) {
        HunkPatch.Hunk hunk = hunkList.getSelectedValue();
        List<HunkPatch.DiffLine> picked = lineList.getSelectedValuesList();
        if (busy || hunk == null) return;
        Set<Integer> indices = new LinkedHashSet<>();
        for (var l : picked) {
            if (l.isChange()) indices.add(l.index());
        }
        if (indices.isEmpty()) {
            Messages.showInfoMessage(project, "请在右侧列表中选中至少 1 行增删代码（以 + 或 - 开头的行）。", "未选中增删行");
            return;
        }
        if (!confirmDiscardIfNeeded(action, "确认仅丢弃选中的 " + indices.size() + " 行工作区修改？此操作不可撤销。")) return;
        runApply(action, () -> GitCliRunner.applySelectedLines(root, file, hunk, indices, action));
    }

    private boolean confirmDiscardIfNeeded(GitCliRunner.HunkAction action, String prompt) {
        if (action != GitCliRunner.HunkAction.DISCARD) return true;
        try {
            EditorSave.requireSaved(root, List.of(file.path));
        } catch (RuntimeException ex) {
            Messages.showErrorDialog(lineList, ex.getMessage(), "请先保存编辑器文件");
            return false;
        }
        return Messages.showYesNoDialog(project, prompt, "确认丢弃修改", Messages.getWarningIcon()) == Messages.YES;
    }

    @FunctionalInterface
    private interface ThrowingTask {
        void run() throws Exception;
    }

    private void runApply(GitCliRunner.HunkAction action, ThrowingTask work) {
        setBusy(true);
        statusLabel.setText("正在执行 " + action + "...");
        new Task.Backgroundable(project, "应用补丁", false) {
            private String error;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    work.run();
                } catch (Exception ex) {
                    error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                if (error != null) {
                    setBusy(false);
                    Messages.showErrorDialog(lineList, error, "局部补丁操作失败");
                    reloadHunks();
                    return;
                }
                modified = true;
                reloadHunks();
            }
        }.queue();
    }

    private static final class DiffLineRenderer extends DefaultListCellRenderer {
        private static final Color ADDED_BG = new JBColor(0xd9f4df, 0x244635);
        private static final Color REMOVED_BG = new JBColor(0xfbe1e2, 0x532d35);

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                      boolean isSelected, boolean cellHasFocus) {
            Component c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (!isSelected && value instanceof HunkPatch.DiffLine line) {
                if (line.kind() == '+') c.setBackground(ADDED_BG);
                else if (line.kind() == '-') c.setBackground(REMOVED_BG);
            }
            return c;
        }
    }
}
