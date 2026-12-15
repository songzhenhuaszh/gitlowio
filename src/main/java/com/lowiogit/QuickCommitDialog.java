package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.table.JBTable;

import javax.swing.AbstractAction;
import javax.swing.Action;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.JComboBox;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.text.DefaultHighlighter;
import com.intellij.ui.JBColor;
import com.intellij.ui.DocumentAdapter;
import javax.swing.event.DocumentEvent;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.ActionEvent;
import java.nio.file.Path;
import java.util.LinkedHashSet;

import java.util.List;

/**
 * 极速低 IO Git 提交 / 推送弹窗：
 * - 打开时仅执行一次单进程 `git status --porcelain=v2`；
 * - 默认跳过未跟踪大目录扫描（可勾选实时开启）；
 * - 点击单个文件时按需加载 Diff，不预先全量计算 Diff；
 * - 提交时直接走配置的 Git，跳过重型提交前代码检查与全库扫描。
 */
public class QuickCommitDialog extends DialogWrapper {

    private final Project project;
    private final Path repoRoot;
    private String currentBranch = "加载中…";
    private int refreshId;
    private String tracking;
    private String currentHead;
    private final JButton pushOnly = new JButton("仅推送…");
    private final JButton pullBtn = new JButton("拉取 (Pull)");
    private final JButton fetchBtn = new JButton("Fetch");
    private final JButton compare = new JButton("上游差距");
    private final JButton unstage = new JButton("取消暂存…");
    private final JButton hunkBtn = new JButton("Hunk 暂存…");
    private final JButton history = new JButton("文件历史");
    private final JButton review = new JButton("核对勾选 Diff…");
    private final JCheckBox amendBox = new JCheckBox("Amend 修正上次提交");
    private final JBLabel counts = new JBLabel();
    private final ChangeListBar lists;
    private final JTextField search = new JTextField();
    private final JComboBox<ChangedFileTableModel.Group> group =
            new JComboBox<>(ChangedFileTableModel.Group.values());
    private final JComboBox<GitCliRunner.DiffKind> diffMode = new JComboBox<>(GitCliRunner.DiffKind.values());
    private final JButton loadLarge = new JButton("加载大文件差异");
    private final JBLabel countLabel = new JBLabel();
    private final JPanel prefixBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
    private final PreviewLoader previews;
    private final JButton refreshBtn = new JButton("刷新改动");
    private final JButton toolsBtn = new JButton("分支 / 历史 / Stash");
    private final FileActionMenu fileActions = new FileActionMenu();
    private final JButton revertBtn = new JButton("撤销改动 (Revert)");
    private Action[] writeActions;
    private boolean committing;

    private void setWriting(boolean writing) {
        committing = writing;
        if (writing) {
            previews.clear();
        }
        updateActions();
    }

    private void updateActions() {
        boolean available = !committing && !refreshing;
        lists.busy(!available);
        if (writeActions != null) for (Action action : writeActions) action.setEnabled(available);
        revertBtn.setEnabled(available);
        fileActions.setEnabled(available);
        refreshBtn.setEnabled(available);
        toolsBtn.setEnabled(available);
        pushOnly.setEnabled(available && tracking != null);
        pullBtn.setEnabled(available && tracking != null);
        fetchBtn.setEnabled(available && tracking != null);
        compare.setEnabled(available && tracking != null);
        history.setEnabled(available);
        unstage.setEnabled(available);
        hunkBtn.setEnabled(available);
        amendBox.setEnabled(available && currentHead != null && !"(initial)".equals(currentHead));
        review.setEnabled(available);
        untrackedCheckBox.setEnabled(available);
        fileTable.setEnabled(available);
        group.setEnabled(available);
        diffMode.setEnabled(available);
        search.setEnabled(available);
        loadLarge.setEnabled(available);
        for (var component : prefixBar.getComponents()) if (component != amendBox) component.setEnabled(!committing);
        messageArea.setEditable(!committing);
    }
    private boolean refreshing;

    private final JBLabel branchLabel = new JBLabel();
    private final JCheckBox untrackedCheckBox = new JCheckBox("显示未跟踪新文件 (??)");
    private final ChangedFileTableModel tableModel = new ChangedFileTableModel();
    private final JBTable fileTable = new JBTable(tableModel);
    private final CommitDiffPanel diffArea;
    private final JTextArea messageArea = new JTextArea(4, 60);

    public QuickCommitDialog(Project project, Path repoRoot) {
        super(project, true);
        this.project = project;
        this.repoRoot = repoRoot;
        diffArea = new CommitDiffPanel(project);
        previews = new PreviewLoader(repoRoot,
                task -> ApplicationManager.getApplication().executeOnPooledThread(task), diffArea::display);

        lists = new ChangeListBar(fileTable, messageArea, amendBox, () -> {
            previews.cancelSelection();
            loadLarge.setVisible(false);
            diffArea.setText("选择文件预览差异。");
        });
        untrackedCheckBox.setSelected(false);

        setTitle("低 IO 快速提交 / 推送 (Git CLI)");
        setModal(false);
        init();
        reloadChangesAsync();
    }

    @Override
    protected JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setPreferredSize(new Dimension(990, 660));

        // 顶部状态栏
        JPanel topBar = new JPanel(new BorderLayout(8, 4));
        updateBranchLabel();
        topBar.add(branchLabel, BorderLayout.WEST);

        JPanel topRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        untrackedCheckBox.addActionListener(e -> {
            reloadChangesAsync();
        });
        refreshBtn.addActionListener(e -> reloadChangesAsync());
        toolsBtn.addActionListener(e -> RepositoryAction.open(project, repoRoot, () -> {
            if (!isDisposed() && !project.isDisposed() && !committing) reloadChangesAsync(false);
        }));
        JButton logBtn = new JButton("耗时日志");
        logBtn.addActionListener(e -> new PerfLogDialog(project).show());
        topRight.add(toolsBtn);
        topRight.add(logBtn);
        topRight.add(untrackedCheckBox);
        topRight.add(refreshBtn);
        topBar.add(topRight, BorderLayout.EAST);
        var more = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        for (var button : List.of(pullBtn, fetchBtn, pushOnly, compare, unstage, hunkBtn, history, review)) more.add(button);
        more.add(counts);
        pullBtn.setToolTipText("拉取并合并当前分支的上游更新 (git pull --no-tags --no-recurse-submodules)。");
        fetchBtn.setToolTipText("仅拉取当前分支的远端引用 (git fetch --no-tags)，不修改工作区。");
        compare.setToolTipText("仅比较本地上游跟踪引用，不联网。需要已设置的上游。");
        pushOnly.setToolTipText("推送已有提交，需要已设置的上游。");
        pullBtn.addActionListener(e -> executePull());
        fetchBtn.addActionListener(e -> runOperation("低 IO Fetch", true, indicator -> {
            String out = GitCliRunner.fetch(repoRoot, true, indicator::isCanceled);
            return out.isBlank() ? "远端引用已更新。" : out;
        }, false));
        pushOnly.addActionListener(e -> sync(true));
        compare.addActionListener(e -> sync(false));
        unstage.addActionListener(e -> unstageChecked());
        hunkBtn.addActionListener(e -> openHunkStage());
        history.addActionListener(e -> {
            int row = fileTable.getSelectedRow();
            if (row < 0 || fileTable.getSelectedRowCount() != 1) {
                Notifier.warn(project, "请先选中一行", "也可以在编辑器右键查看文件历史。");
                return;
            }
            var f = tableModel.at(row);
            RepositoryAction.history(project, repoRoot, f.oldPath == null ? f.path : f.oldPath);
        });
        review.addActionListener(e -> {
            var files = tableModel.getCheckedFiles();
            if (files.isEmpty()) Notifier.warn(project, "未勾选文件", "请先勾选要核对的文件。");
            else new ChangeReviewDialog(project, repoRoot, currentBranch, previews.cache(), files, (GitCliRunner.DiffKind) diffMode.getSelectedItem()).show();
        });
        topBar.add(more, BorderLayout.SOUTH);
        root.add(topBar, BorderLayout.NORTH);

        ChangeReviewDialog.bindSingleFile(fileTable, file -> {
            if (!refreshing && !committing) new ChangeReviewDialog(project, repoRoot, currentBranch,
                    previews.cache(), List.of(file), (GitCliRunner.DiffKind) diffMode.getSelectedItem()).show();
        });
        // 左侧文件列表
        fileTable.getColumnModel().getColumn(0).setMaxWidth(42);
        fileTable.getColumnModel().getColumn(1).setMaxWidth(52);
        fileTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                int row = fileTable.getSelectedRow();
                if (row < 0) {
                    previews.cancelSelection();
                    loadLarge.setVisible(false);
                    diffArea.setText("选择文件预览差异。");
                } else if (fileTable.getSelectedRowCount() > 1) {
                    previews.cancelSelection();
                    loadLarge.setVisible(false);
                    diffArea.setText("已高亮 " + fileTable.getSelectedRowCount() + " 项。右键移动分组，提交按勾选项执行。");
                } else if (!refreshing && !committing && row >= 0 && row < tableModel.getRowCount())
                    selectPreview(row, false);
            }
        });
        fileTable.getInputMap().put(KeyStroke.getKeyStroke("SPACE"), "toggleCheck");
        fileTable.getActionMap().put("toggleCheck", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) {
                int row = fileTable.getSelectedRow();
                if (fileTable.isEnabled() && row >= 0)
                    tableModel.setValueAt(!((Boolean) tableModel.getValueAt(row, 0)), row, 0);
            }
        });
        tableModel.addTableModelListener(event -> countLabel.setText("可见 " + tableModel.getRowCount()
                + " 项，已勾选 " + tableModel.checkedCount() + " 项。仅操作可见的勾选项。"));
        var filterBar = new JPanel(new BorderLayout(6, 0));
        filterBar.add(new JBLabel("搜索文件"), BorderLayout.WEST);
        search.setToolTipText("按文件名或路径搜索，清空后恢复全部文件");
        search.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent event) { filterFiles(); }
        });
        group.addActionListener(e -> {
            filterFiles();
            diffMode.setSelectedItem(switch ((ChangedFileTableModel.Group) group.getSelectedItem()) {
                case STAGED -> GitCliRunner.DiffKind.STAGED;
                case WORKING -> GitCliRunner.DiffKind.WORKING;
                default -> GitCliRunner.DiffKind.FULL;
            });
        });
        filterBar.add(group, BorderLayout.EAST);
        filterBar.add(search, BorderLayout.CENTER);
        var listHeader = new JPanel(new BorderLayout(0, 4));
        listHeader.add(lists, BorderLayout.NORTH);
        listHeader.add(filterBar, BorderLayout.CENTER);
        listHeader.add(countLabel, BorderLayout.SOUTH);

        JPanel leftBottom = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        JButton selectAllBtn = new JButton("全选");
        selectAllBtn.addActionListener(e -> { if (fileTable.isEnabled()) tableModel.setAllChecked(true); });
        JButton unselectAllBtn = new JButton("全不选");
        unselectAllBtn.addActionListener(e -> { if (fileTable.isEnabled()) tableModel.setAllChecked(false); });
        revertBtn.addActionListener(e -> executeRevertSelected());
        fileActions.item("加入 .gitignore…", this::executeIgnoreSelected);
        fileActions.item("删除未跟踪文件…", this::executeDeleteUntracked);
        leftBottom.add(selectAllBtn);
        leftBottom.add(unselectAllBtn);
        leftBottom.add(revertBtn);
        leftBottom.add(fileActions);

        JPanel leftPanel = new JPanel(new BorderLayout(4, 4));
        leftPanel.add(listHeader, BorderLayout.NORTH);
        leftPanel.add(new JBScrollPane(fileTable), BorderLayout.CENTER);
        leftPanel.add(leftBottom, BorderLayout.SOUTH);

        // 右侧单文件 Diff 预览
        diffArea.setText("单击预览差异，双击文件名打开独立对比。");
        JPanel rightPanel = new JPanel(new BorderLayout());
        loadLarge.setVisible(false);
        loadLarge.addActionListener(e -> {
            int row = fileTable.getSelectedRow();
            if (row >= 0 && fileTable.getSelectedRowCount() == 1 && !refreshing && !committing) selectPreview(row, true);
        });
        var diffBar = new JPanel(new BorderLayout(6, 0));
        diffBar.add(diffMode, BorderLayout.WEST);
        diffBar.add(loadLarge, BorderLayout.EAST);
        diffMode.addActionListener(e -> {
            int row = fileTable.getSelectedRow();
            if (row >= 0 && fileTable.getSelectedRowCount() == 1 && !refreshing && !committing) selectPreview(row, false);
        });
        rightPanel.add(diffBar, BorderLayout.NORTH);
        rightPanel.add(diffArea, BorderLayout.CENTER);

        JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftPanel, rightPanel);
        splitPane.setDividerLocation(470);
        root.add(splitPane, BorderLayout.CENTER);

        // 底部 Commit Message 区域
        JPanel bottomPanel = new JPanel();
        bottomPanel.setLayout(new BoxLayout(bottomPanel, BoxLayout.Y_AXIS));
        bottomPanel.setBorder(BorderFactory.createEmptyBorder(4, 0, 0, 0));


        prefixBar.add(new JBLabel("提交说明 (UTF-8):"));
        for (String prefix : new String[]{"feat: ", "fix: ", "refactor: ", "chore: "}) {
            JButton pBtn = new JButton(prefix.trim());
            pBtn.addActionListener(e -> insertPrefix(prefix));
            prefixBar.add(pBtn);
        }
        amendBox.addActionListener(e -> {
            if (amendBox.isSelected() && messageArea.getText().isBlank()) loadLastCommitMessage();
        });
        prefixBar.add(Box.createHorizontalStrut(10));
        prefixBar.add(amendBox);
        bottomPanel.add(prefixBar);
        bottomPanel.add(Box.createVerticalStrut(4));

        messageArea.setLineWrap(true);
        messageArea.setWrapStyleWord(true);
        bottomPanel.add(new JBScrollPane(messageArea));
        root.add(bottomPanel, BorderLayout.SOUTH);

        return root;
    }

    @Override
    protected Action[] createActions() {
        Action stageOnlyAction = new AbstractAction("仅暂存 (git add)") {
            @Override
            public void actionPerformed(ActionEvent e) {
                executeStageOnly();
            }
        };
        Action commitOnlyAction = new AbstractAction("整文件提交") {
            @Override
            public void actionPerformed(ActionEvent e) {
                executeCommit(false, false);
            }
        };
        Action commitAndPushAction = new AbstractAction("提交并推送 (Commit & Push)") {
            @Override
            public void actionPerformed(ActionEvent e) {
                executeCommit(true, false);
            }
        };
        Action indexAction = new AbstractAction("仅提交暂存区…") {
            @Override public void actionPerformed(ActionEvent e) {
                executeCommit(false, true);
            }
        };
        commitOnlyAction.putValue(DEFAULT_ACTION, Boolean.TRUE);
        writeActions = new Action[]{stageOnlyAction, indexAction, commitOnlyAction, commitAndPushAction};
        return new Action[]{stageOnlyAction, indexAction, commitOnlyAction, commitAndPushAction, getCancelAction()};
    }

    private void filterFiles() {
        previews.cancelSelection();
        loadLarge.setVisible(false);
        tableModel.filter((ChangedFileTableModel.Group) group.getSelectedItem(), search.getText());
        diffArea.setText(tableModel.getRowCount() == 0 ? "没有匹配的文件。可切换到“全部列表”或清除筛选。" : "选择文件预览差异。");
    }

    private void selectPreview(int row, boolean explicit) {
        var file = tableModel.at(row);
        boolean defer = !explicit && file.needsExplicitPreview();
        loadLarge.setVisible(defer);
        if (defer) {
            previews.cancelSelection();
            diffArea.setText(file.path + " 超过 2 MiB。点击上方按钮按需读取差异。");
            return;
        }
        diffArea.setText("正在加载 " + file.path + " 的 Diff...");
        previews.select(currentBranch, file, (GitCliRunner.DiffKind) diffMode.getSelectedItem());
    }

    private void openHunkStage() {
        int row = fileTable.getSelectedRow();
        if (row < 0 || fileTable.getSelectedRowCount() != 1) {
            Notifier.warn(project, "请先选中一行", "在左侧列表选中单个已跟踪文件后即可按 Hunk 暂存或丢弃。");
            return;
        }
        var f = tableModel.at(row);
        if (f.isUntracked() || f.isConflict() || f.isSubmodule()) {
            Notifier.warn(project, "不支持 Hunk 暂存", "未跟踪、冲突或子模块文件请使用整文件操作。");
            return;
        }
        boolean staged = diffMode.getSelectedItem() == GitCliRunner.DiffKind.STAGED;
        var dialog = new HunkStageDialog(project, repoRoot, f, staged);
        dialog.show();
        if (dialog.wasModified() && !isDisposed()) {
            reloadChangesAsync(false);
        }
    }

    private void loadLastCommitMessage() {
        String head = currentHead;
        new Task.Backgroundable(project, "读取上次提交说明", false) {
            private String msg;
            @Override public void run(ProgressIndicator indicator) {
                try { msg = GitCliRunner.readHeadCommitMessage(repoRoot); }
                catch (Exception ignored) {}
            }
            @Override public void onSuccess() {
                if (!isDisposed() && amendBox.isSelected() && !refreshing && !committing
                        && java.util.Objects.equals(head, currentHead) && msg != null && messageArea.getText().isBlank()) {
                    messageArea.setText(msg);
                }
            }
        }.queue();
    }

    private boolean savedForWrite(List<String> paths) {
        try {
            EditorSave.requireSaved(repoRoot, paths);
            return true;
        } catch (RuntimeException e) {
            Messages.showErrorDialog(messageArea, e.toString(), "请先保存文件再刷新");
            return false;
        }
    }

    private void executeIgnoreSelected() {
        if (refreshing || committing) return;
        var selected = tableModel.getCheckedFiles().stream().filter(GitCliRunner.ChangedFile::isUntracked).toList();
        if (selected.isEmpty()) {
            Notifier.warn(project, "未勾选新文件", "请勾选未跟踪的文件。忽略规则对已跟踪文件无效。");
            return;
        }
        var paths = selected.stream().map(f -> f.path).toList();
        if (!new FileReviewDialog(project, "加入 .gitignore",
                "将下列路径写入 .gitignore，完成后刷新改动。",
                paths, "确认写入 .gitignore").showAndGet()) return;
        if (!savedForWrite(List.of(".gitignore"))) return;
        runOperation("写入 .gitignore", false, indicator -> {
            int added = GitCliRunner.addToGitIgnore(repoRoot, paths);
            return "已新增 " + added + " 条规则到 .gitignore。";
        }, false);
    }

    private void executeDeleteUntracked() {
        if (refreshing || committing) return;
        List<GitCliRunner.ChangedFile> untracked = tableModel.getCheckedFiles().stream()
                .filter(GitCliRunner.ChangedFile::isUntracked).toList();
        if (untracked.isEmpty()) {
            Notifier.warn(project, "未勾选未跟踪文件", "请先勾选显示未跟踪新文件 (??) 并选中要删除的文件。");
            return;
        }
        if (!new FileReviewDialog(project, "确认删除未跟踪文件",
                "以下未跟踪文件将从磁盘永久删除，操作不可撤销：",
                untracked.stream().map(f -> f.path).toList(), "永久删除所列文件").showAndGet()) return;
        if (!savedForWrite(untracked.stream().map(f -> f.path).toList())) return;
        runOperation("删除未跟踪文件", false, indicator ->
                "已安全删除 " + GitCliRunner.deleteUntrackedFiles(repoRoot, untracked) + " 个未跟踪文件。", false);
    }

    private void executeRevertSelected() {
        if (refreshing || committing) return;
        List<GitCliRunner.ChangedFile> selected = tableModel.getCheckedFiles();
        if (selected.isEmpty()) {
            Notifier.warn(project, "未勾选文件", "请先勾选要撤销改动的文件。");
            return;
        }
        var paths = selected.stream().filter(f -> !f.isUntracked()).map(f -> f.path).toList();
        if (paths.isEmpty()) {
            Messages.showInfoMessage(project, "未跟踪文件不会被删除。", "没有可撤销的内容");
            return;
        }
        if (!savedForWrite(paths)) return;
        if (!new FileReviewDialog(project, "确认撤销改动",
                "已跟踪文件将恢复到 HEAD，暂存的新增文件将取消暂存。", paths, "撤销所列改动").showAndGet()) return;
        setWriting(true);
        new Task.Backgroundable(project, "Git 撤销选中文件改动...", false) {
            private int count;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    count = GitCliRunner.revertTrackedFiles(repoRoot, selected);
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (isDisposed()) return;
                setWriting(false);
                if (errorMsg != null) {
                    Messages.showErrorDialog(messageArea, errorMsg, "撤销改动失败");
                } else {
                    Notifier.info(project, "撤销改动成功", "已回滚 " + count + " 个已跟踪文件的修改。");
                    reloadChangesAsync();
                }
            }
        }.queue();
    }

    private void executeStageOnly() {
        if (refreshing || committing) return;
        List<GitCliRunner.ChangedFile> selected = tableModel.getCheckedFiles();
        if (selected.isEmpty()) {
            Notifier.warn(project, "未勾选文件", "请至少勾选 1 个要暂存 (git add) 的文件。");
            return;
        }
        if (!saveSelectedSafely(selected)) return;
        if (selected.stream().anyMatch(GitCliRunner.ChangedFile::isPartial)
                && Messages.showYesNoDialog(project, "将覆盖这些文件之前的部分暂存内容。继续吗？",
                "确认整文件暂存", Messages.getWarningIcon()) != Messages.YES) return;
        setWriting(true);
        var previous = tableModel.allFiles();
        boolean includeNew = untrackedCheckBox.isSelected();
        new Task.Backgroundable(project, "Git 暂存选中文件 (git add)...", false) {
            private GitCliRunner.CommitStatus updated;
            private int count;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    count = GitCliRunner.stageOnly(repoRoot, selected);
                    updated = GitCliRunner.commitStatus(repoRoot, GitCliRunner.afterStage(repoRoot, selected, previous, includeNew), false);
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (isDisposed()) return;
                setWriting(false);
                if (errorMsg != null) {
                    Messages.showErrorDialog(messageArea, errorMsg, count > 0 ? "已暂存，刷新失败" : "git add 失败");
                    if (!isDisposed()) reloadChangesAsync(false);
                } else {
                    Notifier.info(project, "git add 成功", "已通过 Git 暂存 " + count + " 个文件。");
                    showStatus(updated, includeNew);
                }
            }
        }.queue();
    }

    private void updateBranchLabel() {
        branchLabel.setText(repoRoot.getFileName() + "   /   " + currentBranch);
        branchLabel.setToolTipText(repoRoot.toString());
    }

    private void insertPrefix(String prefix) {
        String cur = messageArea.getText();
        if (!cur.startsWith(prefix)) {
            messageArea.setText(prefix + cur);
        }
        messageArea.requestFocusInWindow();
    }

    private boolean saveSelectedSafely(List<GitCliRunner.ChangedFile> selected) {
        var paths = new LinkedHashSet<Path>();
        for (var file : selected) {
            paths.add(repoRoot.resolve(file.path));
            if (file.oldPath != null) paths.add(repoRoot.resolve(file.oldPath));
        }
        try {
            EditorSave.saveSelected(paths);
            return true;
        } catch (RuntimeException failure) {
            Messages.showErrorDialog(messageArea, failure.toString(), "无法保存选中文件");
            return false;
        }
    }

    private boolean saveOpenEditorsSafely() {
        try {
            EditorSave.saveRepository(repoRoot);
            return true;
        } catch (RuntimeException failure) {
            Messages.showErrorDialog(messageArea, failure.toString(), "保存编辑器失败，操作已停止");
            return false;
        }
    }

    private void reloadChangesAsync() {
        reloadChangesAsync(true);
    }

    private void reloadChangesAsync(boolean save) {
        if (save && !saveOpenEditorsSafely()) return;
        tracking = null;
        counts.setText("");
        refreshing = true;
        loadLarge.setVisible(false);
        updateActions();
        previews.clear();
        final int request = ++refreshId;
        final boolean includeUntracked = untrackedCheckBox.isSelected();
        new Task.Backgroundable(project, "低 IO 扫描 Git 改动...", false) {
            private GitCliRunner.CommitStatus status;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    status = GitCliRunner.commitStatus(repoRoot, GitCliRunner.readStatus(repoRoot, includeUntracked), true);
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (request != refreshId || isDisposed()) return;
                refreshing = false;
                updateActions();
                if (errorMsg != null) {
                    currentHead = null;
                    amendBox.setSelected(false);
                    updateActions();
                    tableModel.setFiles(List.of());
                    Notifier.error(project, "扫描改动失败", errorMsg);
                    return;
                }
                showStatus(status, includeUntracked);
            }
        }.queue();
    }

    private void showStatus(GitCliRunner.CommitStatus loaded, boolean includeUntracked) {
        var status = loaded.status();
        var outgoing = loaded.outgoing();
        if (!status.branch().equals(currentBranch) || !status.oid().equals(currentHead)) amendBox.setSelected(false);
        currentBranch = status.branch();
        tracking = status.tracking();
        currentHead = status.oid();
        int pendingPush = outgoing == null ? 0 : outgoing.size();
        String pushCountLabel = pendingPush > 20 ? "20+" : String.valueOf(pendingPush);
        pushOnly.setText(pendingPush > 0 ? "仅推送 (" + pushCountLabel + ")…" : "仅推送…");
        updateActions();
        updateBranchLabel();
        loadLarge.setVisible(false);
        lists.display(repoRoot, status, includeUntracked);
        boolean outOfSync = loaded.outOfSync();
        if (pendingPush > 0) {
            counts.setText("待推送 " + pushCountLabel + " 条提交 → " + status.tracking());
        } else if (outOfSync) {
            counts.setText("分支与上游 " + status.tracking() + " 有差异（可点「拉取 (Pull)」或「上游差距」）");
        } else {
            counts.setText("");
        }
        String emptyMsg = includeUntracked ? "工作区干净。" : "已跟踪文件无改动。如需查看新文件，请勾选上方选项。";
        if (pendingPush > 0) {
            StringBuilder sb = new StringBuilder();
            sb.append(emptyMsg).append("\n\n");
            sb.append("========== 待推送提交 (").append(pushCountLabel).append(" 条)  ·  ")
                    .append(status.branch()).append(" → ").append(status.tracking()).append(" ==========\n");
            int show = Math.min(20, outgoing.size());
            for (int i = 0; i < show; i++) {
                sb.append("  • ").append(outgoing.get(i)).append('\n');
            }
            if (outgoing.size() > 20) sb.append("  … 其余提交可在「分支 / 历史 / Stash」查看\n");
            sb.append("\n点击上方「仅推送 (").append(pushCountLabel).append(")…」即可推送；若远端有更新会自动提示先拉取再推送。");
            emptyMsg = sb.toString();
        } else if (outOfSync) {
            emptyMsg += "\n\n提示：当前分支与上游 " + status.tracking() + " 存在未同步提交，可直接点击上方「拉取 (Pull)」或「仅推送…」。";
        }
        diffArea.setText(!status.files().isEmpty() ? (tableModel.getRowCount() > 0
                ? "单击预览，双击文件名打开独立对比。部分暂存请用“仅提交暂存区”。" : "没有匹配的文件。可切换到“全部列表”或清除筛选。")
                : emptyMsg);
    }

    @Override
    protected void dispose() {
        if (previews != null) previews.clear();
        if (lists != null) lists.close();
        diffArea.close();
        super.dispose();
    }

    private void executePull() {
        if (tracking == null || committing || refreshing) return;
        if (!saveOpenEditorsSafely()) return;
        setWriting(true);
        new Task.Backgroundable(project, "低 IO 拉取当前分支 (--no-tags)...", true) {
            private GitCliRunner.PullResult result;
            private String error;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    result = GitCliRunner.singleBranchPull(repoRoot, indicator::isCanceled);
                } catch (Throwable t) {
                    error = t.getMessage() == null ? t.toString() : t.getMessage();
                }
            }

            @Override
            public void onCancel() {
                if (isDisposed() || project.isDisposed()) return;
                setWriting(false);
                Notifier.warn(project, "拉取已取消", "请核对工作区和合并状态后再重试。");
            }

            @Override
            public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                setWriting(false);
                if (error != null) {
                    Messages.showErrorDialog(messageArea, error, "低 IO 拉取失败");
                    reloadChangesAsync(false);
                } else if (result != null) {
                    if (result.hasConflicts) {
                        Notifier.warn(project, "拉取产生冲突", "已打开三栏冲突解决面板。");
                        new ConflictResolveDialog(project, repoRoot, result.branch).show();
                    } else {
                        Notifier.info(project, "拉取完成 (" + result.branch + ")",
                                "更新文件数: " + result.changedFileCount);
                    }
                    reloadChangesAsync(false);
                }
            }
        }.queue();
    }

    private void offerPullAndPush(String branch, String target, String errorMsg, boolean closeOnPush) {
        String[] options = {"拉取并重新推送", "仅拉取", "取消"};
        int choice = Messages.showDialog(
                project,
                "远端分支 " + target + " 已有新提交，本次推送被拒绝。\n是否先执行低 IO 拉取合并，无冲突时自动重新推送？\n\n" + errorMsg,
                "远端有更新：先拉取再推送？",
                options,
                0,
                Messages.getQuestionIcon()
        );
        if (choice == 1) {
            executePull();
            return;
        }
        if (choice != 0) return;
        if (!saveOpenEditorsSafely()) return;
        setWriting(true);
        new Task.Backgroundable(project, "低 IO 拉取合并并重新推送...", true) {
            private GitCliRunner.PullAndPushResult res;
            private String err;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    res = GitCliRunner.pullAndPush(repoRoot, branch, target, indicator::isCanceled);
                } catch (Throwable t) {
                    err = t.getMessage() == null ? t.toString() : t.getMessage();
                }
            }

            @Override
            public void onCancel() {
                if (isDisposed() || project.isDisposed()) return;
                setWriting(false);
                Notifier.warn(project, "拉取并推送已取消", "请核对本地与远端状态后再试。");
                reloadChangesAsync(false);
            }

            @Override
            public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                setWriting(false);
                if (err != null) {
                    Messages.showErrorDialog(messageArea, err, "拉取并重新推送失败");
                    reloadChangesAsync(false);
                } else if (res != null) {
                    if (res.pull().hasConflicts) {
                        Notifier.warn(project, "拉取产生冲突，已中止自动推送", "请先在三栏合并窗口解决冲突后再推送。");
                        new ConflictResolveDialog(project, repoRoot, res.pull().branch).show();
                        reloadChangesAsync(false);
                    } else if (res.pushed()) {
                        Notifier.info(project, "拉取合并并推送成功 (" + res.pull().branch + ")",
                                "已拉取更新 " + res.pull().changedFileCount + " 个文件并推送到 " + target + "。");
                        if (closeOnPush && !isDisposed()) close(OK_EXIT_CODE);
                        else reloadChangesAsync(false);
                    }
                }
            }
        }.queue();
    }

    private void sync(boolean push) {
        String branch = currentBranch, head = currentHead, target = tracking;
        if (target == null || head == null || committing || refreshing) return;
        if (push && Messages.showYesNoDialog(project, "推送分支 " + branch + " 到 " + target
                + "\n提交 " + head + "\n将推送截至该提交的全部待推送历史。不会提交工作区或暂存区。", "确认仅推送",
                Messages.getQuestionIcon()) != Messages.YES) return;
        if (push) counts.setText("");
        if (!push) {
            runOperation("比较本地跟踪引用", false, indicator -> {
                var delta = GitCliRunner.divergence(repoRoot, branch, head, target);
                return "本地快照   领先 " + delta.ahead() + "   落后 " + delta.behind();
            }, true);
            return;
        }
        setWriting(true);
        new Task.Backgroundable(project, "推送已有提交", true) {
            private String error;
            @Override public void run(ProgressIndicator indicator) {
                try {
                    GitCliRunner.pushExisting(repoRoot, branch, head, target, indicator::isCanceled);
                } catch (Throwable t) {
                    error = t.getMessage() == null ? t.toString() : t.getMessage();
                }
            }
            @Override public void onCancel() {
                if (isDisposed() || project.isDisposed()) return;
                setWriting(false);
                Notifier.warn(project, "推送已取消", "请先核对远端状态再重试。");
            }
            @Override public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                setWriting(false);
                if (error != null) {
                    if (GitErrors.isNonFastForward(error)) {
                        offerPullAndPush(branch, target, error, false);
                    } else {
                        Messages.showErrorDialog(messageArea, error, "推送已有提交失败");
                    }
                } else {
                    Notifier.info(project, "推送已有提交", "已推送到 " + target);
                    reloadChangesAsync(false);
                }
            }
        }.queue();
    }

    private void unstageChecked() {
        var files = tableModel.getCheckedFiles().stream().filter(GitCliRunner.ChangedFile::staged).toList();
        if (files.isEmpty()) {
            Notifier.warn(project, "没有勾选已暂存文件", "请勾选需要取消暂存的文件。");
            return;
        }
        if (!new FileReviewDialog(project, "取消暂存",
                "工作区保持原样。仅存在于暂存区的修改将丢失，新增文件将变为未跟踪。",
                files.stream().map(f -> f.oldPath == null ? f.path : f.oldPath + " → " + f.path).toList(),
                "取消所列文件的暂存").showAndGet()) return;
        runOperation("取消暂存", false, indicator -> "已取消暂存 " + GitCliRunner.unstage(repoRoot, files)
                + " 个文件。勾选显示未跟踪新文件即可查看新增文件。", false);
    }

    @FunctionalInterface
    private interface Operation {
        String run(ProgressIndicator indicator) throws Exception;
    }

    private void runOperation(String title, boolean cancellable,
                              Operation operation, boolean displayCounts) {
        setWriting(true);
        new Task.Backgroundable(project, title, cancellable) {
            private String result;
            private Exception failure;
            @Override public void run(ProgressIndicator indicator) {
                try { result = operation.run(indicator); }
                catch (Exception e) { failure = e; }
            }
            @Override public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                setWriting(false);
                if (failure != null) Notifier.error(project, title + "失败", failure.toString());
                else if (displayCounts) counts.setText(result);
                else Notifier.info(project, title, result);
                if (!displayCounts && !cancellable) reloadChangesAsync(false);
            }
            @Override public void onCancel() {
                if (isDisposed() || project.isDisposed()) return;
                setWriting(false);
                Notifier.warn(project, title + "已取消", "请先核对远端状态再重试。");
            }
        }.queue();
    }

    private void executeCommit(boolean pushAfterCommit, boolean indexOnly) {
        if (refreshing || committing) return;
        boolean amend = amendBox.isSelected();
        if (amend && pushAfterCommit) {
            Notifier.warn(project, "Amend 不自动推送", "修正历史提交后请人工确认再推送，避免误强推共享分支。");
            return;
        }
        List<GitCliRunner.ChangedFile> selected = indexOnly ? tableModel.approvedIndex() : tableModel.getCheckedFiles();
        if (selected.isEmpty() && (indexOnly || !amend)) {
            if (indexOnly) Messages.showInfoMessage(project, "仅提交暂存区需要勾选所有已暂存文件。请检查其他变更列表，或使用整文件提交单独提交本组。", "未选中完整暂存区");
            else Notifier.warn(project, "未勾选文件", "请至少勾选 1 个要提交的文件。");
            return;
        }
        String msg = messageArea.getText() == null ? "" : messageArea.getText().trim();
        if (msg.isEmpty()) {
            Notifier.warn(project, "缺少提交说明", "请先填写 Commit Message。");
            messageArea.requestFocusInWindow();
            return;
        }

        if (tableModel.hasConflicts()) {
            Notifier.warn(project, "存在冲突", "请先通过“合并分支 / 解决冲突”处理。");
            return;
        }
        if (amend) {
            if (!FileReviewDialog.confirmAmend(project, currentHead, selected, indexOnly)) return;
        } else if (indexOnly) {
            if (!new FileReviewDialog(project, "确认提交整个暂存区",
                    "只提交这些文件已暂存的内容，保留未暂存改动。",
                    selected.stream().map(f -> f.status.charAt(0) + "  " +
                            (f.oldPath == null ? f.path : f.oldPath + " → " + f.path)).toList(),
                    "确认提交暂存区").showAndGet()) return;
        } else if (selected.stream().anyMatch(GitCliRunner.ChangedFile::isPartial)) {
            Messages.showInfoMessage(project, "勾选项中有部分暂存文件。请使用“仅提交暂存区”，或先确认整文件暂存。",
                    "已保护部分暂存内容");
            return;
        }
        String expectedUpstream = tracking;
        if (pushAfterCommit) {
            if (expectedUpstream == null) {
                Messages.showErrorDialog(messageArea, "未设置上游，请先仅提交，再单独设置推送目标。", "没有推送目标");
                return;
            }
            if (!new FileReviewDialog(project, "确认提交并推送",
                    "将当前分支的提交推送到 " + expectedUpstream + "，本次整文件提交如下。",
                    selected.stream().map(f -> f.path).toList(), "确认提交并推送").showAndGet()) return;
        }
        if (!lists.confirmMixed(selected)) return;
        if (!indexOnly && !selected.isEmpty() && !saveSelectedSafely(selected)) return;
        Runnable submitted = lists.onSubmitted(selected, indexOnly);
        boolean grouped = tableModel.multipleLists();
        setWriting(true);
        String expectedBranch = currentBranch;
        String expectedHead = currentHead;

        String title = amend ? "低 IO Amend 修正提交..." : (pushAfterCommit ? "低 IO 提交并推送到远端..." : "低 IO 提交到本地仓库...");
        new Task.Backgroundable(project, title, pushAfterCommit) {
            private boolean committed;
            private GitCliRunner.CommitResult result;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    result = amend ? GitCliRunner.amendCommit(repoRoot, selected, indexOnly, msg, expectedBranch, expectedHead)
                            : indexOnly ? GitCliRunner.commitIndex(repoRoot, selected, msg)
                            : GitCliRunner.stageAndCommit(repoRoot, selected, msg, pushAfterCommit,
                            expectedBranch, expectedUpstream, indicator::isCanceled);
                    committed = true;
                } catch (GitCliRunner.PushFailed failure) {
                    committed = true;
                    errorMsg = failure.getMessage();
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onCancel() {
                if (errorMsg == null && result == null) errorMsg = "已取消，请核对本地和远端状态。";
                onSuccess();
            }

            @Override
            public void onSuccess() {
                if (committed) submitted.run();
                if (isDisposed()) {
                    if (errorMsg != null) Notifier.warn(project, "提交或推送未完成", errorMsg);
                    return;
                }
                if (committed) messageArea.setText("");
                setWriting(false);
                if (errorMsg != null) {
                    if (committed && pushAfterCommit && expectedUpstream != null && GitErrors.isNonFastForward(errorMsg)) {
                        offerPullAndPush(expectedBranch, expectedUpstream, errorMsg, true);
                    } else {
                        Messages.showErrorDialog(messageArea, errorMsg, committed ? "本地已提交，请检查推送" : "Git 提交失败");
                    }
                    if (!isDisposed()) reloadChangesAsync(false);
                } else if (result != null) {
                    if (grouped) {
                        amendBox.setSelected(false);
                        reloadChangesAsync(false);
                    } else if (!isDisposed()) close(OK_EXIT_CODE);
                    String actionText = result.pushed ? "提交并推送成功" : "本地提交成功";
                    Notifier.info(
                            project,
                            actionText + " (" + result.branch + ")",
                            "已处理 " + result.fileCount + " 个文件。\n" + result.output
                    );
                }
            }
        }.queue();
    }

}
