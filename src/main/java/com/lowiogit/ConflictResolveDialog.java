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
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.AbstractAction;
import javax.swing.Action;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.ListSelectionModel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.ActionEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import com.lowiogit.GitCliRunner.ConflictEntry;
import com.lowiogit.GitCliRunner.MergeSession;

/**
 * 低 IO 冲突解决面板：
 * - 底层 100% 走Git 读写冲突三方内容与标记已解决；
 * - 复用 IDEA 原生 DiffManager 三栏可视化合并界面；
 * - 支持一键采用我方/对方、完成合并提交 (git commit --no-edit)、安全中止合并 (git merge --abort)。
 */
public class ConflictResolveDialog extends DialogWrapper {

    private final Project project;
    private final Path repoRoot;
    private final String currentBranch;

    private MergeSession session;
    private Map<String, ConflictEntry> snapshot = Map.of();
    private boolean busy;
    private boolean loaded;
    private final JButton refreshBtn = new JButton("刷新冲突列表");
    private final JButton mergeBtn = new JButton("三栏可视化合并 (双击文件)");
    private final JButton oursBtn = new JButton("采用我方 (Ours)");
    private final JButton theirsBtn = new JButton("采用对方 (Theirs)");
    private Action finishMergeAction;
    private Action abortMergeAction;
    private final JBLabel statusLabel = new JBLabel();
    private record Directory(String path, int count) {
        @Override public String toString() {
            return (path == null ? "全部目录" : path) + "  (" + count + ")";
        }
    }
    private final javax.swing.JComboBox<Directory> directories = new javax.swing.JComboBox<>();
    private final DefaultListModel<String> listModel = new DefaultListModel<>();
    private final JBList<String> conflictList = new JBList<>(listModel);

    public ConflictResolveDialog(Project project, Path repoRoot, String currentBranch) {
        super(project, true);
        this.project = project;
        this.repoRoot = repoRoot;
        this.currentBranch = currentBranch;

        setTitle("低 IO 冲突解决 (Git + IDEA 三栏合并)");
        setModal(false);
        init();
        reloadConflictsAsync();
    }

    @Override
    protected JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setPreferredSize(new Dimension(760, 440));

        JPanel topBar = new JPanel(new BorderLayout(8, 4));
        statusLabel.setText("当前分支: " + currentBranch + "  |  正在加载冲突列表...");
        topBar.add(statusLabel, BorderLayout.WEST);

        refreshBtn.addActionListener(e -> reloadConflictsAsync());
        topBar.add(refreshBtn, BorderLayout.EAST);
        directories.addActionListener(e -> filterDirectory());
        directories.setPrototypeDisplayValue(new Directory("src/example/directory", 100));
        topBar.add(directories, BorderLayout.SOUTH);
        root.add(topBar, BorderLayout.NORTH);

        conflictList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        conflictList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    openThreeWayMergeForSelected();
                }
            }
        });
        root.add(new JBScrollPane(conflictList), BorderLayout.CENTER);

        JPanel toolBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        mergeBtn.addActionListener(e -> openThreeWayMergeForSelected());
        oursBtn.addActionListener(e -> resolveSelectedBySide(true));
        theirsBtn.addActionListener(e -> resolveSelectedBySide(false));

        toolBar.add(mergeBtn);
        toolBar.add(oursBtn);
        toolBar.add(theirsBtn);
        root.add(toolBar, BorderLayout.SOUTH);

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
        var model = new javax.swing.DefaultComboBoxModel<Directory>();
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
        listModel.clear();
        for (var path : snapshot.keySet())
            if (group == null || group.path() == null || group.path().equals(ConflictBlobs.parent(path)))
                listModel.addElement(path);
        if (!listModel.isEmpty()) conflictList.setSelectedIndex(0);
    }

    private void setBusy(boolean value) {
        busy = value;
        boolean ready = loaded && !value;
        refreshBtn.setEnabled(!value);
        conflictList.setEnabled(ready);
        directories.setEnabled(ready && !snapshot.isEmpty());
        mergeBtn.setEnabled(ready && !snapshot.isEmpty());
        oursBtn.setEnabled(ready && !snapshot.isEmpty());
        theirsBtn.setEnabled(ready && !snapshot.isEmpty());
        finishMergeAction.setEnabled(ready && session.merging() && snapshot.isEmpty());
        abortMergeAction.setEnabled(ready && session.merging());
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
                if (failure != null) {
                    loaded = false;
                    statusLabel.setText("操作已停止。请刷新冲突列表，分支或合并变化时请重新打开面板。");
                    setBusy(false);
                    Messages.showErrorDialog(conflictList, failure.getMessage() == null ? failure.toString()
                            : failure.getMessage(), title + "失败");
                    return;
                }
                setBusy(false);
                success.accept(result);
            }
        }.queue();
    }

    private record View(MergeSession session, Map<String, ConflictEntry> files) {}

    private void reloadConflictsAsync() {
        MergeSession expected = session;
        execute("读取冲突列表", () -> {
            var token = expected == null ? GitCliRunner.mergeSession(repoRoot) : expected;
            if (expected == null && !currentBranch.equals(token.branch()))
                throw new java.io.IOException("分支已变化，请重新打开合并面板。");
            return new View(token, GitCliRunner.conflictEntries(repoRoot, token));
        }, view -> {
            session = view.session();
            snapshot = view.files();
            loaded = true;
            groupDirectories();
            String message = !snapshot.isEmpty() ? "剩余 " + snapshot.size() + " 个冲突，双击文件进行三栏合并"
                    : session.merging() ? "所有冲突已解决，可以核对并提交合并" : "没有冲突，请通过对应 Git 操作继续。";
            statusLabel.setText("当前分支 " + currentBranch + "  |  " + message);
            setBusy(false);
        });
    }

    private void openThreeWayMergeForSelected() {
        if (busy || !loaded) return;
        String relPath = conflictList.getSelectedValue();
        if (relPath == null || !checkEditors(List.of(relPath))) return;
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
            Messages.showErrorDialog(conflictList, e.getMessage(), "请先保存编辑器修改");
            return false;
        }
    }

    private void showNativeThreeWayMerge(String relPath, GitCliRunner.ConflictStages stages) {
        try {
            File targetIo = repoRoot.resolve(relPath).toFile();
            VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(targetIo);
            if (vf == null) {
                setBusy(false);
                Notifier.error(project, "找不到冲突文件", "工作区文件不存在（可能是删除/修改冲突，请直接使用“采用我方”或“采用对方”按钮）: " + relPath);
                return;
            }
            List<byte[]> contents = Arrays.asList(stages.ours, stages.base, stages.theirs);
            List<String> titles = Arrays.asList("我方 (" + currentBranch + " / Ours)", "共同祖先 (Base)", "对方 (Incoming / Theirs)");

            MergeRequest req = DiffRequestFactory.getInstance().createMergeRequest(
                    project,
                    vf,
                    contents,
                    "低 IO 三栏合并: " + relPath,
                    titles,
                    mergeResult -> {
                        if (isDisposed()) return;
                        setBusy(false);
                        if (mergeResult != MergeResult.CANCEL) {
                            try {
                                EditorSave.mergedFile(vf);
                            } catch (RuntimeException failure) {
                                Messages.showErrorDialog(conflictList, failure.toString(), "未保存合并结果，已停止暂存");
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
        }, ignored -> reloadConflictsAsync());
    }

    private void resolveSelectedBySide(boolean acceptOurs) {
        if (busy || !loaded) return;
        List<String> selected = conflictList.getSelectedValuesList();
        if (selected.isEmpty() || !checkEditors(selected)) return;
        var expected = snapshot;
        int stage = acceptOurs ? 2 : 3;
        String sideName = acceptOurs ? "我方 (Ours)" : "对方 (Theirs)";
        var operations = selected.stream().map(p ->
                (expected.get(p).stages().containsKey(stage) ? "覆盖  " : "删除  ") + p).toList();
        if (!new FileReviewDialog(project, "采用" + sideName,
                "以下文件将被整份覆盖或删除，未暂存的手动修改将丢失。", operations, "确认采用所选版本").showAndGet()) return;
        execute("采用" + sideName, () -> {
            var deletes = selected.stream().filter(path -> !expected.get(path).stages().containsKey(stage))
                    .collect(java.util.stream.Collectors.toSet());
            GitCliRunner.resolveBatch(repoRoot, selected, acceptOurs, session, expected, deletes);
            return selected.size();
        }, ignored -> reloadConflictsAsync());
    }

    private void executeFinishMerge() {
        if (!loaded || busy) return;
        execute("核对暂存区", () -> GitCliRunner.reviewMerge(repoRoot, session), review -> {
            if (!new FileReviewDialog(project, "核对合并提交",
                    "将提交整个暂存区，共 " + review.paths().size() + " 个差异。请检查是否包含其他暂存内容。",
                    review.paths(), "确认合并提交").showAndGet()) return;
            execute("完成合并提交", () -> GitCliRunner.finishMergeCommit(repoRoot, review), output -> {
                Notifier.info(project, "合并已完成 (" + currentBranch + ")", output);
                close(OK_EXIT_CODE);
            });
        });
    }

    private void executeAbortMerge() {
        if (!loaded || busy) return;
        if (Messages.showYesNoDialog(project, "中止本次合并并回退冲突修改吗？",
                "确认中止合并", Messages.getWarningIcon()) != Messages.YES) return;
        execute("中止合并", () -> GitCliRunner.abortMerge(repoRoot, session), output -> {
            Notifier.info(project, "合并已中止", output);
            close(CANCEL_EXIT_CODE);
        });
    }
}
