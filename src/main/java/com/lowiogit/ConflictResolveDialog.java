package com.lowiogit;

import com.intellij.diff.DiffManager;
import com.intellij.diff.DiffRequestFactory;
import com.intellij.diff.merge.MergeRequest;
import com.intellij.diff.merge.MergeResult;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.table.JBTable;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import com.lowiogit.GitCliRunner.ConflictEntry;
import com.lowiogit.GitCliRunner.ConflictView;
import com.lowiogit.GitCliRunner.MergeSession;

/**
 * 仿 IDEA 原生 Conflicts 弹窗的低 IO 冲突解决界面：
 * - 左侧为 Name / Directory / Yours / Theirs 四列冲突表（从索引阶段 1/2/3 直接推算，0 额外进程）；
 * - 右侧为 Accept Yours / Accept Theirs / Merge... 竖排操作栏；
 * - 双击默认仅解析工作区冲突块，也可显式打开 IDEA 原生三栏；
 * - 底层 100% 走低 IO Git 批量读写，零后台轮询。
 */
public class ConflictResolveDialog extends DialogWrapper {

    private final Project project;
    private final Path repoRoot;
    private final String currentBranch;

    private MergeSession session;
    private Map<String, ConflictEntry> snapshot = Map.of();
    private boolean busy;
    private boolean loaded;

    private final JButton refreshBtn = new JButton("刷新");
    private final JButton oursBtn = new JButton("Accept Yours");
    private final JButton theirsBtn = new JButton("Accept Theirs");
    private final JButton mergeBtn = new JButton("轻量合并…");
    private final JButton nativeBtn = new JButton("IDEA 原生三栏…");
    private Action finishMergeAction;
    private Action abortMergeAction;
    private final JBLabel statusLabel = new JBLabel();
    private final JTextField searchField = new JTextField();

    private record Directory(String path, int count) {
        @Override public String toString() {
            return (path == null ? "全部目录" : path) + "  (" + count + ")";
        }
    }

    private final JComboBox<Directory> directories = new JComboBox<>();
    private final ConflictTableModel tableModel = new ConflictTableModel();
    private final JBTable conflictTable = new JBTable(tableModel);

    public ConflictResolveDialog(Project project, Path repoRoot, String currentBranch) {
        this(project, repoRoot, currentBranch, null);
    }

    ConflictResolveDialog(Project project, Path repoRoot, String currentBranch, ConflictView initial) {
        super(project, true);
        this.project = project;
        this.repoRoot = repoRoot;
        this.currentBranch = currentBranch;

        setTitle("Conflicts  ·  低 IO 冲突解决");
        setModal(false);
        init();
        if (initial != null && initial.session().acceptsBranch(currentBranch)) showView(initial);
        else reloadConflictsAsync();
    }

    @Override
    protected JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(10, 8));
        root.setPreferredSize(new Dimension(880, 480));

        JPanel topBar = new JPanel(new BorderLayout(8, 6));
        statusLabel.setText("当前分支: " + currentBranch + "  |  正在加载冲突列表...");
        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.BOLD));
        topBar.add(statusLabel, BorderLayout.WEST);

        refreshBtn.addActionListener(e -> reloadConflictsAsync());
        topBar.add(refreshBtn, BorderLayout.EAST);

        JPanel filterBar = new JPanel(new BorderLayout(6, 0));
        filterBar.add(new JBLabel("搜索文件:"), BorderLayout.WEST);
        searchField.setToolTipText("按文件名或路径关键字筛选");
        searchField.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent e) { filterDirectory(); }
        });
        filterBar.add(searchField, BorderLayout.CENTER);
        directories.addActionListener(e -> filterDirectory());
        directories.setPrototypeDisplayValue(new Directory("src/example/directory", 100));
        filterBar.add(directories, BorderLayout.EAST);
        topBar.add(filterBar, BorderLayout.SOUTH);
        root.add(topBar, BorderLayout.NORTH);

        conflictTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        conflictTable.setRowHeight(24);
        conflictTable.getColumnModel().getColumn(0).setPreferredWidth(210);
        conflictTable.getColumnModel().getColumn(1).setPreferredWidth(250);
        conflictTable.getColumnModel().getColumn(2).setPreferredWidth(95);
        conflictTable.getColumnModel().getColumn(3).setPreferredWidth(95);
        conflictTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    openLightMerge();
                }
            }
        });
        root.add(new JBScrollPane(conflictTable), BorderLayout.CENTER);

        // 右侧竖排按钮栏（与 IDEA 原生 Conflicts 弹窗一致）
        JPanel rightButtons = new JPanel();
        rightButtons.setLayout(new BoxLayout(rightButtons, BoxLayout.Y_AXIS));
        rightButtons.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 0));
        Dimension btnSize = new Dimension(150, 30);
        for (JButton btn : List.of(mergeBtn, nativeBtn, oursBtn, theirsBtn)) {
            btn.setMaximumSize(btnSize);
            btn.setPreferredSize(btnSize);
            btn.setAlignmentX(Component.CENTER_ALIGNMENT);
            rightButtons.add(btn);
            rightButtons.add(Box.createVerticalStrut(8));
        }
        oursBtn.addActionListener(e -> resolveSelectedBySide(true));
        theirsBtn.addActionListener(e -> resolveSelectedBySide(false));
        mergeBtn.addActionListener(e -> openLightMerge());
        nativeBtn.addActionListener(e -> openThreeWayMergeForSelected());
        root.add(rightButtons, BorderLayout.EAST);

        return root;
    }

    @Override
    protected Action[] createActions() {
        finishMergeAction = new AbstractAction("完成合并提交 (git commit)") {
            @Override
            public void actionPerformed(ActionEvent e) {
                executeFinishMerge();
            }
        };
        abortMergeAction = new AbstractAction("中止合并 (merge --abort)") {
            @Override
            public void actionPerformed(ActionEvent e) {
                executeAbortMerge();
            }
        };
        finishMergeAction.setEnabled(false);
        abortMergeAction.setEnabled(false);
        return new Action[]{finishMergeAction, abortMergeAction, getCancelAction()};
    }

    private void groupDirectories() {
        var previous = (Directory) directories.getSelectedItem();
        var model = new DefaultComboBoxModel<Directory>();
        model.addElement(new Directory(null, snapshot.size()));
        var counts = new java.util.TreeMap<String, Integer>();
        for (var file : snapshot.keySet()) counts.merge(ConflictBlobs.parent(file), 1, Integer::sum);
        counts.forEach((path, count) -> {
            var group = new Directory(path, count);
            model.addElement(group);
            if (previous != null && path.equals(previous.path())) model.setSelectedItem(group);
        });
        directories.setModel(model);
        filterDirectory();
    }

    private void filterDirectory() {
        var group = (Directory) directories.getSelectedItem();
        String term = searchField.getText() == null ? "" : searchField.getText().strip().toLowerCase(Locale.ROOT);
        List<ConflictRow> rows = new ArrayList<>();
        for (var entry : snapshot.entrySet()) {
            String path = entry.getKey();
            if (group != null && group.path() != null && !group.path().equals(ConflictBlobs.parent(path))) continue;
            if (!term.isEmpty() && !path.toLowerCase(Locale.ROOT).contains(term)) continue;
            rows.add(ConflictRow.of(path, entry.getValue()));
        }
        tableModel.setRows(rows);
        if (!rows.isEmpty()) conflictTable.setRowSelectionInterval(0, 0);
    }

    private List<String> selectedPaths() {
        int[] idx = conflictTable.getSelectedRows();
        List<String> out = new ArrayList<>(idx.length);
        for (int row : idx) {
            if (row >= 0 && row < tableModel.getRowCount()) out.add(tableModel.at(row).path());
        }
        return out;
    }

    private void setBusy(boolean value) {
        busy = value;
        boolean ready = loaded && !value;
        refreshBtn.setEnabled(!value);
        conflictTable.setEnabled(ready);
        searchField.setEnabled(ready);
        directories.setEnabled(ready && !snapshot.isEmpty());
        mergeBtn.setEnabled(ready && !snapshot.isEmpty());
        nativeBtn.setEnabled(ready && !snapshot.isEmpty());
        oursBtn.setEnabled(ready && !snapshot.isEmpty());
        theirsBtn.setEnabled(ready && !snapshot.isEmpty());
        finishMergeAction.setEnabled(ready && session.active() && snapshot.isEmpty());
        abortMergeAction.setEnabled(ready && session.active());
    }

    private <T> void execute(String title, Callable<T> task, Consumer<T> success) {
        if (busy || isDisposed()) return;
        setBusy(true);
        new Task.Backgroundable(project, title, false) {
            private T result;
            private Exception failure;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    result = task.call();
                } catch (Exception e) {
                    failure = e;
                }
            }

            @Override
            public void onSuccess() {
                if (isDisposed() || project.isDisposed()) return;
                if (failure instanceof ConflictText.Unsupported) {
                    setBusy(false);
                    Messages.showInfoMessage(conflictTable, failure.getMessage(), "此文件不适合轻量合并");
                    return;
                }
                if (failure != null) {
                    loaded = false;
                    statusLabel.setText("操作已停止。请刷新冲突列表，分支或合并变化时请重新打开面板。");
                    setBusy(false);
                    Messages.showErrorDialog(conflictTable, failure.getMessage() == null ? failure.toString()
                            : failure.getMessage(), title + "失败");
                    return;
                }
                setBusy(false);
                success.accept(result);
            }
        }.queue();
    }

    private void reloadConflictsAsync() {
        MergeSession expected = session;
        execute("读取冲突列表", () -> {
            var token = expected == null ? GitCliRunner.mergeSession(repoRoot) : expected;
            if (expected == null && !token.acceptsBranch(currentBranch))
                throw new java.io.IOException("分支已变化，请重新打开合并面板。");
            return new ConflictView(token, GitCliRunner.conflictEntries(repoRoot, token));
        }, this::showView);
    }

    private void showView(ConflictView view) {
        session = view.session();
        snapshot = new java.util.LinkedHashMap<>(view.files());
        loaded = true;
        updateList();
    }

    private void resolved(List<String> paths) {
        paths.forEach(snapshot::remove);
        updateList();
    }

    private void updateList() {
        groupDirectories();
        String name = session.operationLabel();
        finishMergeAction.putValue(Action.NAME, session.pending() == null ? "完成合并提交" : "继续 " + name);
        abortMergeAction.putValue(Action.NAME, "中止 " + name);
        oursBtn.setText(session.rebasing() ? "Accept Base (Ours)" : "Accept Yours");
        theirsBtn.setText(session.rebasing() ? "Accept Replay (Theirs)" : "Accept Theirs");
        String message = !snapshot.isEmpty() ? "剩余 " + snapshot.size() + " 个冲突（双击轻量合并）"
                : session.active() ? "冲突已全部解决，请点击下方完成提交。" : "没有待处理的冲突。";
        String label = session.rebasing() ? session.pending().branch() : session.branch();
        statusLabel.setText((session.active() ? name + "  ·  " : "") + label + "  |  " + message);
        setBusy(false);
    }

    private void openLightMerge() {
        if (busy || !loaded) return;
        List<String> paths = selectedPaths();
        if (paths.isEmpty()) return;
        String path = paths.get(0);
        var selected = List.of(path);
        if (!checkEditors(selected)) return;
        var token = session;
        var entry = snapshot.get(path);
        execute("读取工作区冲突块", () -> WorktreeMerge.open(repoRoot, path, token, entry), merge -> {
            long started = System.nanoTime();
            LightMergeDialog dialog = new LightMergeDialog(project, path, merge.text, token.rebasing());
            GitActivity.recordPhase("MERGE", "merge-ui-init", System.nanoTime() - started,
                    "blocks=" + merge.text.blocks.size());
            if (!dialog.showAndGet() || isDisposed() || !checkEditors(selected)) return;
            var choices = dialog.decisions();
            execute("保存并暂存轻量合并结果", () -> {
                merge.save(choices);
                return selected;
            }, this::resolved);
        });
    }

    private void openThreeWayMergeForSelected() {
        if (busy || !loaded) return;
        List<String> picked = selectedPaths();
        if (picked.isEmpty()) return;
        String relPath = picked.get(0);
        if (!checkEditors(List.of(relPath))) return;
        var entry = snapshot.get(relPath);
        execute("读取三方内容", () -> GitCliRunner.readConflictStages(repoRoot, relPath, session, entry),
                stages -> {
                    setBusy(true);
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (!isDisposed()) showNativeThreeWayMerge(relPath, stages);
                    });
                });
    }

    private boolean checkEditors(List<String> selected) {
        try {
            EditorSave.requireSaved(repoRoot, selected);
            return true;
        } catch (RuntimeException e) {
            Messages.showErrorDialog(conflictTable, e.getMessage(), "请先保存编辑器修改");
            return false;
        }
    }

    private void showNativeThreeWayMerge(String relPath, GitCliRunner.ConflictStages stages) {
        try {
            File targetIo = repoRoot.resolve(relPath).toFile();
            VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(targetIo);
            if (vf == null) {
                setBusy(false);
                Notifier.error(project, "找不到冲突文件", "工作区文件不存在（可能是删除/修改冲突，请直接使用 Accept Yours 或 Accept Theirs 按钮）: " + relPath);
                return;
            }
            List<byte[]> contents = Arrays.asList(stages.ours, stages.base, stages.theirs);
            List<String> titles = session.rebasing()
                    ? List.of("变基基线 (Ours)", "共同祖先 (Base)", "重放提交 (Theirs)")
                    : List.of("Your Version (" + currentBranch + ")", "Base Version", "Changes from Incoming (Theirs)");

            MergeRequest req = DiffRequestFactory.getInstance().createMergeRequest(
                    project,
                    vf,
                    contents,
                    "Merge Revisions for " + relPath,
                    titles,
                    mergeResult -> {
                        if (isDisposed()) return;
                        setBusy(false);
                        if (mergeResult != MergeResult.CANCEL) {
                            try {
                                EditorSave.mergedFile(vf);
                            } catch (RuntimeException failure) {
                                Messages.showErrorDialog(conflictTable, failure.toString(), "未保存合并结果，已停止暂存");
                                return;
                            }
                            markResolvedAsync(relPath, stages.snapshot);
                        }
                    }
            );
            DiffManager.getInstance().showMerge(project, req);
        } catch (Throwable t) {
            setBusy(false);
            Notifier.error(project, "打开三栏合并窗口失败", t.getMessage());
        }
    }

    private void markResolvedAsync(String relPath, Map<Integer, String> expected) {
        execute("暂存三栏合并结果", () -> {
            GitCliRunner.markConflictResolved(repoRoot, relPath, session, expected);
            return relPath;
        }, ignored -> resolved(List.of(relPath)));
    }

    private void resolveSelectedBySide(boolean acceptOurs) {
        if (busy || !loaded) return;
        List<String> selected = selectedPaths();
        if (selected.isEmpty() || !checkEditors(selected)) return;
        var expected = snapshot;
        int stage = acceptOurs ? 2 : 3;
        String sideName = (acceptOurs ? oursBtn : theirsBtn).getText();
        var operations = selected.stream().map(p ->
                (expected.get(p).stages().containsKey(stage) ? "覆盖  " : "删除  ") + p).toList();
        if (!new FileReviewDialog(project, sideName,
                "以下文件将被整份覆盖或删除，未暂存的手动修改将丢失。", operations, "确认 " + sideName).showAndGet()) return;
        execute(sideName, () -> {
            var deletes = selected.stream().filter(path -> !expected.get(path).stages().containsKey(stage))
                    .collect(java.util.stream.Collectors.toSet());
            GitCliRunner.resolveBatch(repoRoot, selected, acceptOurs, session, expected, deletes);
            return selected.size();
        }, ignored -> resolved(selected));
    }

    private void executeFinishMerge() {
        if (!loaded || busy || !session.active()) return;
        String action = session.pending() == null ? "完成合并提交" : "继续 " + session.operationLabel();
        execute("核对暂存区", () -> GitCliRunner.reviewMerge(repoRoot, session), review -> {
            if (!new FileReviewDialog(project, "核对暂存区",
                    "将使用整个暂存区，共 " + review.paths().size() + " 个差异。请检查是否包含其他暂存内容。",
                    review.paths(), action).showAndGet()) return;
            if (session.pending() != null) {
                runStep(false, review);
                return;
            }
            execute(action, () -> GitCliRunner.finishMergeCommit(repoRoot, review), output -> {
                Notifier.info(project, "合并已完成 (" + currentBranch + ")", output);
                close(OK_EXIT_CODE);
            });
        });
    }

    private void runStep(boolean abort, GitCliRunner.MergeReview review) {
        var expected = session;
        String name = expected.operationLabel();
        execute((abort ? "中止 " : "继续 ") + name,
                () -> RepositoryOps.finishOperation(repoRoot, expected, review, abort), result -> {
            if (result.next() != null) {
                session = result.next();
                loaded = false;
                reloadConflictsAsync();
                Notifier.warn(project, name + " 仍需处理", "已更新当前步骤，请核对冲突列表。");
                return;
            }
            Notifier.info(project, name + (abort ? " 已中止" : " 已完成"), result.output());
            close(abort ? CANCEL_EXIT_CODE : OK_EXIT_CODE);
        });
    }

    private void executeAbortMerge() {
        if (!loaded || busy) return;
        String name = session.operationLabel();
        if (Messages.showYesNoDialog(project, "中止本次 " + name + " 并回退冲突修改吗？",
                "确认中止 " + name, Messages.getWarningIcon()) != Messages.YES) return;
        if (session.pending() != null) {
            runStep(true, null);
            return;
        }
        execute("中止合并", () -> GitCliRunner.abortMerge(repoRoot, session), output -> {
            Notifier.info(project, "合并已中止", output);
            close(CANCEL_EXIT_CODE);
        });
    }

    private record ConflictRow(String path, String name, String dir, String yours, String theirs) {
        static ConflictRow of(String path, ConflictEntry entry) {
            int slash = path.lastIndexOf('/');
            String name = slash < 0 ? path : path.substring(slash + 1);
            String dir = slash < 0 ? "." : path.substring(0, slash);
            Map<Integer, String> stages = entry == null ? Map.of() : entry.stages();
            boolean hasBase = stages.containsKey(1);
            boolean hasOurs = stages.containsKey(2);
            boolean hasTheirs = stages.containsKey(3);
            String yours = hasOurs ? (hasBase ? "Modified" : "Added") : "Deleted";
            String theirs = hasTheirs ? (hasBase ? "Modified" : "Added") : "Deleted";
            return new ConflictRow(path, name, dir, yours, theirs);
        }
    }

    private static final class ConflictTableModel extends AbstractTableModel {
        private static final String[] COLS = {"Name", "Directory", "Yours (我方)", "Theirs (对方)"};
        private List<ConflictRow> rows = List.of();

        void setRows(List<ConflictRow> rows) {
            this.rows = List.copyOf(rows);
            fireTableDataChanged();
        }

        ConflictRow at(int row) {
            return rows.get(row);
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int column) { return COLS[column]; }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            ConflictRow r = rows.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> r.name();
                case 1 -> r.dir();
                case 2 -> r.yours();
                case 3 -> r.theirs();
                default -> "";
            };
        }
    }
}
