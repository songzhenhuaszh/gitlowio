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
import javax.swing.ListSelectionModel;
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
import java.awt.Font;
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
    private final JButton compare = new JButton("上游差距");
    private final JButton unstage = new JButton("取消暂存…");
    private final JButton history = new JButton("文件历史");
    private final JButton review = new JButton("核对勾选 Diff…");
    private final JBLabel counts = new JBLabel();
    private String draftBranch;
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
        if (writeActions != null) for (Action action : writeActions) action.setEnabled(available);
        revertBtn.setEnabled(available);
        refreshBtn.setEnabled(available);
        toolsBtn.setEnabled(available);
        pushOnly.setEnabled(available && tracking != null);
        compare.setEnabled(available && tracking != null);
        history.setEnabled(available);
        unstage.setEnabled(available);
        review.setEnabled(available);
        untrackedCheckBox.setEnabled(available);
        fileTable.setEnabled(available);
        group.setEnabled(available);
        diffMode.setEnabled(available);
        search.setEnabled(available);
        loadLarge.setEnabled(available);
        for (var component : prefixBar.getComponents()) component.setEnabled(!committing);
        messageArea.setEditable(!committing);
    }
    private boolean refreshing;

    private final JBLabel branchLabel = new JBLabel();
    private final JCheckBox untrackedCheckBox = new JCheckBox("显示未跟踪新文件 (??)");
    private final ChangedFileTableModel tableModel = new ChangedFileTableModel();
    private final JBTable fileTable = new JBTable(tableModel);
    private final JTextArea diffArea = new JTextArea();
    private final JTextArea messageArea = new JTextArea(4, 60);

    public QuickCommitDialog(Project project, Path repoRoot) {
        super(project, true);
        this.project = project;
        this.repoRoot = repoRoot;
        previews = new PreviewLoader(repoRoot,
                task -> ApplicationManager.getApplication().executeOnPooledThread(task), text -> {
            if (isDisposed() || project.isDisposed()) return;
            showDiff(text);
            diffArea.setCaretPosition(0);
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
        toolsBtn.addActionListener(e -> RepositoryAction.open(project, repoRoot));
        topRight.add(toolsBtn);
        topRight.add(untrackedCheckBox);
        topRight.add(refreshBtn);
        topBar.add(topRight, BorderLayout.EAST);
        var more = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        for (var button : List.of(pushOnly, compare, unstage, history, review)) more.add(button);
        more.add(counts);
        compare.setToolTipText("仅比较本地上游跟踪引用，不联网。需要已设置的上游。");
        pushOnly.setToolTipText("推送已有提交，需要已设置的上游。");
        pushOnly.addActionListener(e -> sync(true));
        compare.addActionListener(e -> sync(false));
        unstage.addActionListener(e -> unstageChecked());
        history.addActionListener(e -> {
            int row = fileTable.getSelectedRow();
            if (row < 0) {
                Notifier.warn(project, "请先选中一行", "也可以在编辑器右键查看文件历史。");
                return;
            }
            var f = tableModel.at(row);
            RepositoryAction.history(project, repoRoot, f.oldPath == null ? f.path : f.oldPath);
        });
        review.addActionListener(e -> {
            var files = tableModel.getCheckedFiles();
            if (files.isEmpty()) Notifier.warn(project, "未勾选文件", "请先勾选要核对的文件。");
            else new ChangeReviewDialog(project, repoRoot, files, (GitCliRunner.DiffKind) diffMode.getSelectedItem()).show();
        });
        topBar.add(more, BorderLayout.SOUTH);
        root.add(topBar, BorderLayout.NORTH);

        // 左侧文件列表
        fileTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        fileTable.getColumnModel().getColumn(0).setMaxWidth(42);
        fileTable.getColumnModel().getColumn(1).setMaxWidth(52);
        fileTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                int row = fileTable.getSelectedRow();
                if (!refreshing && !committing && row >= 0 && row < tableModel.getRowCount())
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
        listHeader.add(filterBar, BorderLayout.NORTH);
        listHeader.add(countLabel, BorderLayout.SOUTH);

        JPanel leftBottom = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        JButton selectAllBtn = new JButton("全选");
        selectAllBtn.addActionListener(e -> { if (fileTable.isEnabled()) tableModel.setAllChecked(true); });
        JButton unselectAllBtn = new JButton("全不选");
        unselectAllBtn.addActionListener(e -> { if (fileTable.isEnabled()) tableModel.setAllChecked(false); });
        revertBtn.addActionListener(e -> executeRevertSelected());
        leftBottom.add(selectAllBtn);
        leftBottom.add(unselectAllBtn);
        leftBottom.add(revertBtn);

        JPanel leftPanel = new JPanel(new BorderLayout(4, 4));
        leftPanel.add(listHeader, BorderLayout.NORTH);
        leftPanel.add(new JBScrollPane(fileTable), BorderLayout.CENTER);
        leftPanel.add(leftBottom, BorderLayout.SOUTH);

        // 右侧单文件 Diff 预览
        diffArea.setEditable(false);
        diffArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        diffArea.setText("点击左侧文件即可按需预览该文件 Diff（不预先批量扫描以降低磁盘 IO）。");
        JPanel rightPanel = new JPanel(new BorderLayout());
        loadLarge.setVisible(false);
        loadLarge.addActionListener(e -> {
            int row = fileTable.getSelectedRow();
            if (row >= 0 && !refreshing && !committing) selectPreview(row, true);
        });
        var diffBar = new JPanel(new BorderLayout(6, 0));
        diffBar.add(diffMode, BorderLayout.WEST);
        diffBar.add(loadLarge, BorderLayout.EAST);
        diffMode.addActionListener(e -> {
            int row = fileTable.getSelectedRow();
            if (row >= 0 && !refreshing && !committing) selectPreview(row, false);
        });
        rightPanel.add(diffBar, BorderLayout.NORTH);
        rightPanel.add(new JBScrollPane(diffArea), BorderLayout.CENTER);

        JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftPanel, rightPanel);
        splitPane.setDividerLocation(420);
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
        previews.clear();
        loadLarge.setVisible(false);
        tableModel.filter((ChangedFileTableModel.Group) group.getSelectedItem(), search.getText());
        diffArea.setText(tableModel.getRowCount() == 0 ? "没有匹配的文件。" : "选择文件预览差异。");
    }

    private void selectPreview(int row, boolean explicit) {
        var file = tableModel.at(row);
        boolean defer = !explicit && file.needsExplicitPreview();
        loadLarge.setVisible(defer);
        if (defer) {
            previews.clear();
            diffArea.setText(file.path + " 超过 2 MiB。点击上方按钮按需读取差异。");
            return;
        }
        diffArea.setText("正在加载 " + file.path + " 的 Diff...");
        previews.select(currentBranch, file, (GitCliRunner.DiffKind) diffMode.getSelectedItem());
    }

    private void showDiff(String text) {
        var highlighter = diffArea.getHighlighter();
        highlighter.removeAllHighlights();
        diffArea.setText(text);
        if (!text.startsWith("diff ")) return;
        var added = new DefaultHighlighter.DefaultHighlightPainter(new JBColor(0xd9f4df, 0x244635));
        var removed = new DefaultHighlighter.DefaultHighlightPainter(new JBColor(0xfbe1e2, 0x532d35));
        int colored = 0;
        for (int start = 0; start < text.length() && colored < 800;) {
            int end = text.indexOf('\n', start);
            if (end < 0) end = text.length();
            char sign = text.charAt(start);
            if ((sign == '+' || sign == '-') && !text.startsWith("+++ ", start) && !text.startsWith("--- ", start)) {
                try {
                    highlighter.addHighlight(start, end, sign == '+' ? added : removed);
                    colored++;
                } catch (javax.swing.text.BadLocationException ignored) { break; }
            }
            start = end + 1;
        }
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
        try {
            EditorSave.requireSaved(repoRoot, paths);
        } catch (RuntimeException ex) {
            Messages.showErrorDialog(messageArea, ex.getMessage(), "请先保存文件再刷新");
            return;
        }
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
            private GitCliRunner.Status updated;
            private int count;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    count = GitCliRunner.stageOnly(repoRoot, selected);
                    updated = GitCliRunner.afterStage(repoRoot, selected, previous, includeNew);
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
            private GitCliRunner.Status status;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    status = GitCliRunner.readStatus(repoRoot, includeUntracked);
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
                    tableModel.setFiles(List.of());
                    Notifier.error(project, "扫描改动失败", errorMsg);
                    return;
                }
                showStatus(status, includeUntracked);
            }
        }.queue();
    }

    private void showStatus(GitCliRunner.Status status, boolean includeUntracked) {
        if (!status.branch().equals(draftBranch)) {
            if (draftBranch != null) CommitDrafts.save(repoRoot, draftBranch, messageArea.getText());
            if (draftBranch != null || messageArea.getText().isEmpty())
                messageArea.setText(CommitDrafts.restore(repoRoot, status.branch()));
            draftBranch = status.branch();
            tableModel.setFiles(List.of());
        }
        currentBranch = status.branch();
        tracking = status.tracking();
        currentHead = status.oid();
        updateActions();
        updateBranchLabel();
        loadLarge.setVisible(false);
        tableModel.setFiles(status.files());
        diffArea.setText(!status.files().isEmpty() ? (tableModel.getRowCount() > 0
                ? "选择文件预览差异。部分暂存的文件请使用“仅提交暂存区”。" : "没有匹配的文件。")
                : includeUntracked ? "工作区干净。" : "已跟踪文件无改动。如需查看新文件，请勾选上方选项。");
    }

    @Override
    protected void dispose() {
        if (previews != null) previews.clear();
        if (draftBranch != null) CommitDrafts.save(repoRoot, draftBranch, messageArea.getText());
        super.dispose();
    }

    private void sync(boolean push) {
        String branch = currentBranch, head = currentHead, target = tracking;
        if (target == null || head == null || committing || refreshing) return;
        if (push && Messages.showYesNoDialog(project, "推送分支 " + branch + " 到 " + target
                + "\n提交 " + head + "\n将推送截至该提交的全部待推送历史。不会提交工作区或暂存区。", "确认仅推送",
                Messages.getQuestionIcon()) != Messages.YES) return;
        if (push) counts.setText("");
        runOperation(push ? "推送已有提交" : "比较本地跟踪引用", push, indicator -> {
            if (push) {
                GitCliRunner.pushExisting(repoRoot, branch, head, target, indicator::isCanceled);
                return "已推送到 " + target;
            }
            var delta = GitCliRunner.divergence(repoRoot, branch, head, target);
            return "本地快照   领先 " + delta.ahead() + "   落后 " + delta.behind();
        }, !push);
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
        List<GitCliRunner.ChangedFile> selected = indexOnly ? tableModel.approvedIndex() : tableModel.getCheckedFiles();
        if (selected.isEmpty()) {
            if (indexOnly) Messages.showInfoMessage(project, "请切换到暂存区，清空搜索并勾选全部已暂存文件。", "未选中完整暂存区");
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
        if (indexOnly) {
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
        if (!indexOnly && !saveSelectedSafely(selected)) return;
        String draft = messageArea.getText();
        setWriting(true);
        String expectedBranch = currentBranch;

        String title = pushAfterCommit ? "低 IO 提交并推送到远端..." : "低 IO 提交到本地仓库...";
        new Task.Backgroundable(project, title, pushAfterCommit) {
            private boolean committed;
            private GitCliRunner.CommitResult result;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    result = indexOnly ? GitCliRunner.commitIndex(repoRoot, selected, msg)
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
                if (committed) CommitDrafts.submitted(repoRoot, expectedBranch, draft);
                if (isDisposed()) {
                    if (errorMsg != null) Notifier.warn(project, "提交或推送未完成", errorMsg);
                    return;
                }
                if (committed) messageArea.setText("");
                setWriting(false);
                if (errorMsg != null) {
                    Messages.showErrorDialog(messageArea, errorMsg, committed ? "本地已提交，请检查推送" : "Git 提交失败");
                    if (!isDisposed()) reloadChangesAsync(false);
                } else if (result != null) {
                    if (!isDisposed()) close(OK_EXIT_CODE);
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
