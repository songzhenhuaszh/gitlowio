package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.table.JBTable;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * 一体化低 IO Git 工具窗口（靠拢 LazyGit 多面板键盘流 + Git Extensions 拓扑图/Diff 视图）：
 * - 严格按需刷新，绝不后台轮询、绝不启动时自动扫盘；
 * - 所有 Git 命令经 GitCliRunner 单入口按工作树串行执行。
 */
public final class LowIoToolWindowFactory implements ToolWindowFactory, DumbAware {

    @Override
    public void createToolWindowContent(Project project, ToolWindow toolWindow) {
        var cards = new JPanel(new CardLayout());
        var roots = new JComboBox<String>();
        var panels = new java.util.LinkedHashMap<String, WorkspacePanel>();
        JPanel host = new JPanel(new BorderLayout());
        JPanel header = new JPanel(new BorderLayout(6, 0));
        header.add(new JBLabel("仓库"), BorderLayout.WEST);
        header.add(roots, BorderLayout.CENTER);
        var add = new JButton("添加仓库…");
        header.add(add, BorderLayout.EAST);
        host.add(header, BorderLayout.NORTH);
        host.add(cards, BorderLayout.CENTER);
        roots.addActionListener(e -> {
            if (roots.getSelectedItem() instanceof String key) ((CardLayout) cards.getLayout()).show(cards, key);
        });
        java.util.function.Consumer<Path> open = path -> {
            String key = path == null ? "项目目录  ·  " + project.getBasePath() : path.toString();
            for (var entry : panels.entrySet()) {
                if (path != null && path.equals(entry.getValue().repoRoot)) {
                    roots.setSelectedItem(entry.getKey());
                    return;
                }
            }
            WorkspacePanel panel = new WorkspacePanel(project, path);
            panels.put(key, panel);
            cards.add(panel, key);
            roots.addItem(key);
            roots.setSelectedItem(key);
        };
        open.accept(null);
        add.addActionListener(e -> {
            var dir = com.intellij.openapi.fileChooser.FileChooser.chooseFile(
                    com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFolderDescriptor(), project, null);
            if (dir == null) return;
            Path selected = Path.of(dir.getPath());
            add.setEnabled(false);
            new Task.Backgroundable(project, "定位 Git 工作树", false) {
                Path root;
                String error;
                @Override public void run(ProgressIndicator indicator) {
                    try { root = GitCliRunner.findGitRepoRoot(selected); }
                    catch (Exception ex) { error = ex.toString(); }
                }
                @Override public void onSuccess() {
                    if (project.isDisposed() || panels.isEmpty()) return;
                    add.setEnabled(true);
                    if (root == null) Notifier.error(project, "添加仓库失败", error);
                    else open.accept(root);
                }
            }.queue();
        });
        var content = ContentFactory.getInstance().createContent(host, "", false);
        content.setDisposer(() -> { panels.values().forEach(WorkspacePanel::stopReads); panels.clear(); });
        toolWindow.getContentManager().addContent(content);
    }

    private static final class WorkspacePanel extends JPanel {
        private final Project project;
        private volatile Path repoRoot;
        private final JTabbedPane tabs = new JTabbedPane();
        private final ChangesTab changesTab;
        private final GraphTab graphTab;
        private final BranchesTab branchesTab;
        private final StashReflogTab stashTab;

        WorkspacePanel(Project project, Path root) {
            super(new BorderLayout());
            this.project = project;
            this.repoRoot = root;
            this.changesTab = new ChangesTab();
            this.graphTab = new GraphTab();
            this.branchesTab = new BranchesTab();
            this.stashTab = new StashReflogTab();

            tabs.addTab("变更与提交 (Changes)", changesTab);
            tabs.addTab("拓扑图与历史 (Graph)", graphTab);
            tabs.addTab("分支与远端 (Branches)", branchesTab);
            tabs.addTab("Stash 与 Reflog", stashTab);
            JTextArea perfArea = new JTextArea();
            Runnable refreshPerf = () -> {
                perfArea.setText(GitActivity.formatLogText());
                perfArea.setCaretPosition(0);
            };
            tabs.addTab("耗时监控 (Log)", PerfLogDialog.createLogPanel(project, perfArea, refreshPerf));
            tabs.addChangeListener(e -> {
                if (tabs.getSelectedIndex() == 4) refreshPerf.run();
            });
            add(tabs, BorderLayout.CENTER);
        }

        private void stopReads() {
            graphTab.reads.clear();
            stashTab.reads.clear();
            graphTab.graphRequest++;
            stashTab.stashRequest++;
            stashTab.reflogRequest++;
            if (changesTab.previewLoader != null) changesTab.previewLoader.clear();
            changesTab.lists.close();
            changesTab.diffArea.close();
        }

        private Path ensureRepoRoot() throws Exception {
            if (repoRoot != null) return repoRoot;
            String base = project.getBasePath();
            if (base == null) throw new IllegalStateException("当前项目没有本地目录。");
            repoRoot = GitCliRunner.findGitRepoRoot(Path.of(base));
            return repoRoot;
        }

        @FunctionalInterface
        private interface CancellableWork<T> {
            T call(ProgressIndicator indicator) throws Exception;
        }

        private <T> void runBg(String title, boolean cancellable, Callable<T> work,
                               Consumer<T> onOk, Consumer<String> onErr) {
            runBgCancellable(title, cancellable, ind -> work.call(), onOk, onErr);
        }

        private <T> void runBgCancellable(String title, boolean cancellable, CancellableWork<T> work,
                                          Consumer<T> onOk, Consumer<String> onErr) {
            new Task.Backgroundable(project, title, cancellable) {
                private T result;
                private String error;

                @Override
                public void run(ProgressIndicator indicator) {
                    try {
                        result = work.call(indicator);
                    } catch (Throwable t) {
                        error = t.getMessage() == null ? t.toString() : t.getMessage();
                    }
                }

                @Override
                public void onCancel() {
                    if (!project.isDisposed()) onErr.accept("操作已取消，请核对本地与远端状态。");
                }

                @Override
                public void onSuccess() {
                    if (project.isDisposed()) return;
                    if (error != null) onErr.accept(error);
                    else onOk.accept(result);
                }
            }.queue();
        }

        /** 等待 Swing 首次分配实际尺寸，避免较矮的工具窗口将下半区挤出视口。 */
        private static void initialSplit(JSplitPane pane, double ratio) {
            pane.setResizeWeight(ratio);
            pane.addComponentListener(new java.awt.event.ComponentAdapter() {
                @Override public void componentResized(java.awt.event.ComponentEvent e) {
                    int size = pane.getOrientation() == JSplitPane.VERTICAL_SPLIT ? pane.getHeight() : pane.getWidth();
                    if (size <= pane.getDividerSize()) return;
                    pane.removeComponentListener(this);
                    pane.setDividerLocation(ratio);
                }
            });
        }

        private static JComponent scrollBar(JPanel actions) {
            var scroll = new JBScrollPane(actions, JScrollPane.VERTICAL_SCROLLBAR_NEVER, JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
            scroll.setBorder(null);
            scroll.getHorizontalScrollBar().setUnitIncrement(32);
            scroll.setPreferredSize(new Dimension(100, actions.getPreferredSize().height
                    + scroll.getHorizontalScrollBar().getPreferredSize().height));
            return scroll;
        }

        private static JButton smallBtn(String text, Runnable action) {
            JButton b = new JButton(text);
            b.addActionListener(e -> action.run());
            return b;
        }

        // ==================== Tab 1: 变更与提交 (LazyGit 风格) ====================
        private final class ChangesTab extends JPanel {
            private final JBLabel branchLabel = new JBLabel("未加载（点击“刷新”按需扫描，绝不后台轮询）");
            private final JCheckBox untrackedBox = new JCheckBox("未跟踪 (??)");
            private final JTextField search = new JTextField(14);
            private final JComboBox<ChangedFileTableModel.Group> groupBox =
                    new JComboBox<>(ChangedFileTableModel.Group.values());
            private final ChangedFileTableModel model = new ChangedFileTableModel();
            private final JBTable table = new JBTable(model);
            private final JComboBox<GitCliRunner.DiffKind> diffKind =
                    new JComboBox<>(GitCliRunner.DiffKind.values());
            private final CommitDiffPanel diffArea = new CommitDiffPanel(project);
            private final JTextArea msgArea = new JTextArea(2, 32);
            private final JCheckBox amendBox = new JCheckBox("Amend");
            private final JBLabel infoLabel = new JBLabel();
            private PreviewLoader previewLoader;
            private final ChangeListBar lists;
            private String currentBranch = "";
            private String currentHead;
            private String tracking;
            private boolean busy;

            private final List<JButton> actions = new java.util.ArrayList<>();
            private boolean showingUntracked;

            private JButton changeButton(String text, Runnable action) {
                var button = smallBtn(text, () -> { if (!busy) action.run(); });
                actions.add(button);
                return button;
            }

            private void setBusy(boolean value) {
                busy = value;
                lists.busy(value);
                search.setEnabled(!value);
                groupBox.setEnabled(!value);
                actions.forEach(b -> b.setEnabled(!value));
                table.setEnabled(!value);
                msgArea.setEditable(!value);
                amendBox.setEnabled(!value && currentHead != null && !"(initial)".equals(currentHead));
                untrackedBox.setEnabled(!value);
                if (value && previewLoader != null) previewLoader.clear();
            }

            private <T> void runChange(String title, boolean cancellable, CancellableWork<T> work,
                                       Consumer<T> success, Consumer<String> error) {
                if (busy) return;
                setBusy(true);
                runBgCancellable(title, cancellable, work,
                        result -> { setBusy(false); success.accept(result); },
                        message -> { setBusy(false); error.accept(message); });
            }

            ChangesTab() {
                super(new BorderLayout(6, 6));
                JPanel top = new JPanel(new BorderLayout(6, 2));
                top.add(branchLabel, BorderLayout.WEST);
                JPanel topActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
                topActions.add(untrackedBox);
                topActions.add(changeButton("刷新 (R)", this::reload));
                topActions.add(changeButton("Fetch", this::doFetch));
                topActions.add(changeButton("Pull", this::doPull));
                topActions.add(changeButton("仅推送", this::doPushOnly));
                topActions.add(changeButton("上游差距", this::doCompare));
                topActions.add(changeButton("合并/冲突…", this::openMerge));
                top.add(topActions, BorderLayout.EAST);
                add(top, BorderLayout.NORTH);

                lists = new ChangeListBar(table, msgArea, amendBox, () -> {
                    if (previewLoader != null) previewLoader.cancelSelection();
                    diffArea.setText("单击预览，双击文件名打开独立对比。");
                });
                table.getColumnModel().getColumn(0).setMaxWidth(38);
                table.getColumnModel().getColumn(1).setMaxWidth(48);
                table.getSelectionModel().addListSelectionListener(e -> {
                    if (!e.getValueIsAdjusting() && !busy) loadSelectedDiff();
                });
                ChangeReviewDialog.bindSingleFile(table, file -> {
                    if (!busy && previewLoader != null) new ChangeReviewDialog(project, repoRoot, currentBranch,
                            previewLoader.cache(), List.of(file), (GitCliRunner.DiffKind) diffKind.getSelectedItem()).show();
                });
                bindKey(table, "SPACE", this::toggleRow);
                bindKey(table, "S", this::doStage);
                bindKey(table, "U", this::doUnstage);
                bindKey(table, "H", this::openHunk);
                bindKey(table, "I", this::doIgnore);
                bindKey(table, "R", this::reload);

                JPanel filterBar = new JPanel(new BorderLayout(4, 0));
                filterBar.add(search, BorderLayout.CENTER);
                filterBar.add(groupBox, BorderLayout.EAST);
                search.getDocument().addDocumentListener(new DocumentAdapter() {
                    @Override protected void textChanged(DocumentEvent e) { applyFilter(); }
                });
                groupBox.addActionListener(e -> applyFilter());

                JPanel leftBottom = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
                leftBottom.add(changeButton("暂存 (S)", this::doStage));
                leftBottom.add(changeButton("取消暂存 (U)", this::doUnstage));
                leftBottom.add(changeButton("分块 (H)…", this::openHunk));
                var more = new FileActionMenu();
                more.item("全选", () -> model.setAllChecked(true));
                more.item("全不选", () -> model.setAllChecked(false));
                more.separator();
                more.item("加入 .gitignore (I)…", this::doIgnore);
                more.item("撤销已跟踪改动…", this::doRevert);
                more.item("删除未跟踪文件…", this::doDeleteUntracked);
                actions.add(more);
                leftBottom.add(more);

                JPanel left = new JPanel(new BorderLayout(4, 4));
                JPanel header = new JPanel(new BorderLayout(0, 4));
                header.add(lists, BorderLayout.NORTH);
                header.add(filterBar, BorderLayout.CENTER);
                left.add(header, BorderLayout.NORTH);
                left.add(new JBScrollPane(table), BorderLayout.CENTER);

                diffArea.setText("点击“刷新”扫描工作区变更。支持键盘：Space 勾选 / S 暂存 / U 取消暂存 / H 按 Hunk 暂存 / R 刷新。");
                JPanel rightTop = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
                rightTop.add(diffKind);
                rightTop.add(infoLabel);
                diffKind.addActionListener(e -> loadSelectedDiff());

                JPanel right = new JPanel(new BorderLayout(4, 4));
                right.add(rightTop, BorderLayout.NORTH);
                right.add(diffArea, BorderLayout.CENTER);

                JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right);
                split.setDividerLocation(470);
                add(split, BorderLayout.CENTER);

                JPanel bottom = new JPanel(new BorderLayout(6, 4));
                msgArea.setLineWrap(true);
                msgArea.setWrapStyleWord(true);
                bottom.add(new JBScrollPane(msgArea), BorderLayout.CENTER);
                JPanel commitBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
                amendBox.addActionListener(e -> {
                    if (amendBox.isSelected() && msgArea.getText().isBlank() && repoRoot != null) {
                        String expected = currentHead;
                        runBg("读取上次提交说明", false, () -> GitCliRunner.readHeadCommitMessage(repoRoot),
                                m -> { if (!busy && amendBox.isSelected() && expected.equals(currentHead) && msgArea.getText().isBlank()) msgArea.setText(m); }, err -> {});
                    }
                });
                amendBox.setEnabled(false);
                commitBar.add(amendBox);
                commitBar.add(changeButton("仅提交暂存区", () -> doCommit(false, true)));
                commitBar.add(changeButton("整文件提交", () -> doCommit(false, false)));
                commitBar.add(changeButton("提交并推送", () -> doCommit(true, false)));
                msgArea.setToolTipText("提交说明");
                bottom.add(leftBottom, BorderLayout.WEST);
                bottom.add(commitBar, BorderLayout.EAST);
                add(bottom, BorderLayout.SOUTH);
            }

            private void bindKey(JComponent comp, String key, Runnable r) {
                comp.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(key), "tw_" + key);
                comp.getActionMap().put("tw_" + key, new AbstractAction() {
                    @Override public void actionPerformed(ActionEvent e) { if (!busy) r.run(); }
                });
            }

            private void toggleRow() {
                int row = table.getSelectedRow();
                if (row >= 0) model.setValueAt(!((Boolean) model.getValueAt(row, 0)), row, 0);
            }

            private void applyFilter() {
                if (previewLoader != null) previewLoader.cancelSelection();
                diffArea.setText("单击预览，双击文件名打开独立对比。");
                model.filter((ChangedFileTableModel.Group) groupBox.getSelectedItem(), search.getText());
            }

            void reload() { reload(true); }

            private void reload(boolean saveEditors) {
                boolean inc = untrackedBox.isSelected();
                branchLabel.setText("正在按需扫描...");
                runChange("扫描 Git 状态", false, ind -> {
                    Path root = ensureRepoRoot();
                    if (saveEditors) EditorSave.saveRepository(root);
                    var st = GitCliRunner.readStatus(root, inc);
                    return GitCliRunner.commitStatus(root, st, true);
                }, loaded -> displayStatus(loaded, inc), err -> {
                    currentHead = null;
                    tracking = null;
                    amendBox.setSelected(false);
                    amendBox.setEnabled(false);
                    model.setFiles(List.of());
                    diffArea.setText("");
                    infoLabel.setText("");
                    branchLabel.setText("扫描失败");
                    Notifier.error(project, "扫描失败", err);
                });
            }

            private void displayStatus(GitCliRunner.CommitStatus loaded, boolean inc) {
                var status = loaded.status();
                var outgoing = loaded.outgoing();
                if (previewLoader == null) {
                    previewLoader = new PreviewLoader(repoRoot,
                            t -> ApplicationManager.getApplication().executeOnPooledThread(t),
                            diffArea::display);
                }
                previewLoader.clear();
                if (!status.branch().equals(currentBranch) || !status.oid().equals(currentHead)) amendBox.setSelected(false);
                showingUntracked = inc;
                currentBranch = status.branch();
                currentHead = status.oid();
                tracking = status.tracking();
                amendBox.setEnabled(!"(initial)".equals(currentHead));
                branchLabel.setText(repoRoot.getFileName() + "  /  " + currentBranch
                        + (tracking != null ? "  →  " + tracking : "  (无上游)"));
                lists.display(repoRoot, status, inc);
                int pendingPush = outgoing == null ? 0 : outgoing.size();
                String pushLabel = pendingPush > 20 ? "20+" : String.valueOf(pendingPush);
                boolean outOfSync = loaded.outOfSync();
                infoLabel.setText("共 " + status.files().size() + " 项改动"
                        + (pendingPush > 0 ? "  ·  待推送 " + pushLabel + " 条提交"
                        : outOfSync ? "  ·  与上游 " + tracking + " 有差异" : ""));
                String emptyText = inc ? "工作区干净。" : "已跟踪文件无改动。";
                if (pendingPush > 0) {
                    StringBuilder sb = new StringBuilder(emptyText).append("\n\n");
                    sb.append("========== 待推送提交 (").append(pushLabel).append(" 条)  ·  ")
                            .append(currentBranch).append(" → ").append(tracking).append(" ==========\n");
                    for (int i = 0; i < Math.min(20, outgoing.size()); i++) {
                        sb.append("  • ").append(outgoing.get(i)).append('\n');
                    }
                    sb.append("\n点击上方「仅推送」即可推送；若远端有更新会自动提示先拉取再推送。");
                    emptyText = sb.toString();
                } else if (outOfSync) {
                    emptyText += "\n提示：与上游 " + tracking + " 有未同步提交，可点击「Pull」或「仅推送」。";
                }
                diffArea.setText(status.files().isEmpty() ? emptyText : model.getRowCount() > 0
                        ? "单击预览，双击文件名打开独立对比。" : "当前列表没有匹配的文件。可切换到“全部列表”或清除筛选。");
            }

            private void loadSelectedDiff() {
                int row = table.getSelectedRow();
                if (busy || previewLoader == null) return;
                if (row < 0 || row >= model.getRowCount() || table.getSelectedRowCount() > 1) {
                    previewLoader.cancelSelection();
                    diffArea.setText(table.getSelectedRowCount() > 1 ? "右键移动高亮行，提交按勾选项执行。" : "");
                    return;
                }
                var file = model.at(row);
                if (file.needsExplicitPreview()) {
                    previewLoader.cancelSelection();
                    diffArea.setText(file.path + " 超过 2 MiB，双击文件名打开独立对比。");
                    return;
                }
                diffArea.setText("正在加载 " + file.path + " ...");
                previewLoader.select(currentBranch, file, (GitCliRunner.DiffKind) diffKind.getSelectedItem());
            }

            private void doStage() {
                var selected = model.getCheckedFiles();
                if (selected.isEmpty() && table.getSelectedRowCount() == 1) {
                    selected = List.of(model.at(table.getSelectedRow()));
                }
                if (selected.isEmpty()) return;
                var files = selected;
                if (files.stream().anyMatch(GitCliRunner.ChangedFile::isPartial)
                        && Messages.showYesNoDialog(project, "将用工作区内容覆盖原有的部分暂存内容。继续吗？",
                        "确认整文件暂存", Messages.getWarningIcon()) != Messages.YES) return;
                var previous = model.allFiles();
                boolean inc = untrackedBox.isSelected();
                boolean partialRefresh = inc == showingUntracked;
                runChange("暂存文件", false, ind -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveSelected(files.stream().map(f -> root.resolve(f.path)).toList());
                    GitCliRunner.stageOnly(root, files);
                    var updated = partialRefresh ? GitCliRunner.afterStage(root, files, previous, inc)
                            : GitCliRunner.readStatus(root, inc);
                    return GitCliRunner.commitStatus(root, updated, false);
                }, status -> {
                    displayStatus(status, inc);
                    Notifier.info(project, "已暂存", "共 " + files.size() + " 个文件");
                }, err -> { Notifier.error(project, "暂存或刷新失败", err); reload(false); });
            }

            private void doUnstage() {
                var selected = model.getCheckedFiles().stream().filter(GitCliRunner.ChangedFile::staged).toList();
                if (selected.isEmpty() && model.getCheckedFiles().isEmpty() && table.getSelectedRowCount() == 1) {
                    var f = model.at(table.getSelectedRow());
                    if (f.staged()) selected = List.of(f);
                }
                if (selected.isEmpty()) return;
                var files = selected;
                if (!new FileReviewDialog(project, "确认取消暂存",
                        "工作区保持原样。仅存在于暂存区的修改将丢失。",
                        files.stream().map(f -> f.oldPath == null ? f.path : f.oldPath + " → " + f.path).toList(),
                        "取消所列文件的暂存").showAndGet()) return;
                runChange("取消暂存", false, ind -> GitCliRunner.unstage(ensureRepoRoot(), files),
                        n -> { Notifier.info(project, "已取消暂存", "共 " + n + " 个文件"); reload(false); },
                        err -> Notifier.error(project, "取消暂存失败", err));
            }

            private void openHunk() {
                int row = table.getSelectedRow();
                if (table.getSelectedRowCount() != 1 || repoRoot == null) return;
                var f = model.at(row);
                if (f.isUntracked() || f.isConflict() || f.isSubmodule()) {
                    Notifier.warn(project, "不支持 Hunk 操作", "请选择已跟踪的文本文件。");
                    return;
                }
                boolean staged = diffKind.getSelectedItem() == GitCliRunner.DiffKind.STAGED;
                var dialog = new HunkStageDialog(project, repoRoot, f, staged);
                dialog.show();
                if (dialog.wasModified()) reload(false);
            }

            private void doRevert() {
                var selected = model.getCheckedFiles();
                if (selected.isEmpty()) return;
                var paths = selected.stream().filter(f -> !f.isUntracked()).map(f -> f.path).toList();
                if (paths.isEmpty()) return;
                if (!new FileReviewDialog(project, "确认撤销改动",
                        "已跟踪文件将恢复到 HEAD。", paths, "撤销").showAndGet()) return;
                runChange("撤销改动", false, ind -> {
                            Path root = ensureRepoRoot();
                            EditorSave.requireSaved(root, paths);
                            return GitCliRunner.revertTrackedFiles(root, selected);
                        },
                        n -> { Notifier.info(project, "已撤销", "已回滚 " + n + " 个文件"); reload(false); },
                        err -> Notifier.error(project, "撤销失败", err));
            }

            private void doIgnore() {
                var selected = model.getCheckedFiles();
                selected = selected.stream().filter(GitCliRunner.ChangedFile::isUntracked).toList();
                if (selected.isEmpty()) {
                    Notifier.warn(project, "未勾选新文件", "请勾选未跟踪的文件。忽略规则对已跟踪文件无效。");
                    return;
                }
                var paths = selected.stream().map(f -> f.path).toList();
                if (!new FileReviewDialog(project, "加入 .gitignore",
                        "将下列路径写入 .gitignore，完成后刷新改动。", paths, "确认写入").showAndGet()) return;
                runChange("写入 .gitignore", false, ind -> {
                            Path root = ensureRepoRoot();
                            EditorSave.requireSaved(root, List.of(".gitignore"));
                            return GitCliRunner.addToGitIgnore(root, paths);
                        },
                        n -> { Notifier.info(project, "已写入 .gitignore", "新增 " + n + " 条规则"); reload(false); },
                        err -> Notifier.error(project, "写入失败", err));
            }

            private void doDeleteUntracked() {
                var untracked = model.getCheckedFiles().stream().filter(GitCliRunner.ChangedFile::isUntracked).toList();
                if (untracked.isEmpty()) { Notifier.warn(project, "无未跟踪文件", "请先勾选未跟踪新文件 (??)。"); return; }
                var list = untracked;
                if (!new FileReviewDialog(project, "确认删除未跟踪文件",
                        "以下未跟踪文件将从磁盘永久删除：", list.stream().map(f -> f.path).toList(), "永久删除").showAndGet()) return;
                runChange("删除未跟踪文件", false, ind -> {
                            Path root = ensureRepoRoot();
                            EditorSave.requireSaved(root, list.stream().map(f -> f.path).toList());
                            return GitCliRunner.deleteUntrackedFiles(root, list);
                        },
                        n -> { Notifier.info(project, "已删除", "共删除 " + n + " 个未跟踪文件"); reload(false); },
                        err -> Notifier.error(project, "删除失败", err));
            }

            private void doCommit(boolean push, boolean indexOnly) {
                String msg = msgArea.getText().trim();
                boolean amend = amendBox.isSelected();
                if (msg.isEmpty()) { Notifier.warn(project, "缺少提交说明", "请先填写提交说明。"); return; }
                if (amend && push) { Notifier.warn(project, "Amend 不自动推送", "请先 Amend 后单独确认推送。"); return; }
                var selected = indexOnly ? model.approvedIndex() : model.getCheckedFiles();
                if (selected.isEmpty() && (indexOnly || !amend)) {
                    Notifier.warn(project, "未选中提交内容", indexOnly
                            ? "仅提交暂存区需要勾选所有已暂存文件。请检查其他列表，或使用整文件提交单独提交本组。"
                            : "请勾选要提交的文件。");
                    return;
                }
                String branch = currentBranch, head = currentHead, up = tracking;
                if (amend) {
                    if (!FileReviewDialog.confirmAmend(project, head, selected, indexOnly)) return;
                } else if (push || indexOnly) {
                    if (push && up == null) {
                        Notifier.warn(project, "没有推送目标", "请先设置上游并刷新。");
                        return;
                    }
                    if (!new FileReviewDialog(project, push ? "确认提交并推送" : "确认提交整个暂存区",
                            push ? "将提交所列文件并推送到 " + up : "仅提交所列文件的已暂存内容。",
                            selected.stream().map(f -> f.oldPath == null ? f.path : f.oldPath + " → " + f.path).toList(),
                            push ? "提交并推送" : "确认提交").showAndGet()) return;
                }
                if (!lists.confirmMixed(selected)) return;
                Runnable submitted = lists.onSubmitted(selected, indexOnly);
                var committed = new java.util.concurrent.atomic.AtomicBoolean();
                runChange(amend ? "Amend 提交" : (push ? "提交并推送" : "提交"), push, ind -> {
                    Path root = ensureRepoRoot();
                    if (!indexOnly && !selected.isEmpty()) {
                        var paths = new LinkedHashSet<Path>();
                        for (var f : selected) {
                            paths.add(root.resolve(f.path));
                            if (f.oldPath != null) paths.add(root.resolve(f.oldPath));
                        }
                        EditorSave.saveSelected(paths);
                    }
                    try {
                        var result = amend ? GitCliRunner.amendCommit(root, selected, indexOnly, msg, branch, head)
                                : indexOnly ? GitCliRunner.commitIndex(root, selected, msg)
                                : GitCliRunner.stageAndCommit(root, selected, msg, push, branch, up, ind::isCanceled);
                        committed.set(true);
                        return result;
                    } catch (GitCliRunner.PushFailed failed) {
                        committed.set(true);
                        throw failed;
                    }
                }, res -> {
                    submitted.run();
                    amendBox.setSelected(false);
                    Notifier.info(project, "提交成功 (" + res.branch + ")", "处理 " + res.fileCount + " 个文件。");
                    reload(false);
                }, err -> {
                    if (committed.get()) submitted.run();
                    if (push && up != null && GitErrors.isNonFastForward(err)) {
                        msgArea.setText("");
                        offerPullAndPush(branch, up, err);
                    } else {
                        Notifier.error(project, "提交失败", err);
                        reload(false);
                    }
                });
            }

            private void offerPullAndPush(String branch, String target, String errMsg) {
                String[] options = {"拉取并重新推送", "仅拉取", "取消"};
                int choice = Messages.showDialog(project,
                        "远端分支 " + target + " 已有新提交，推送被拒绝。\n是否先低 IO 拉取合并，无冲突时自动重新推送？\n\n" + errMsg,
                        "远端有更新：先拉取再推送？", options, 0, Messages.getQuestionIcon());
                if (choice == 1) {
                    doPull();
                    return;
                }
                if (choice != 0) {
                    reload(false);
                    return;
                }
                runChange("低 IO 拉取合并并推送", true, ind -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    return GitCliRunner.pullAndPush(root, branch, target, ind::isCanceled);
                }, res -> {
                    if (res.pull().hasConflicts) {
                        Notifier.warn(project, "拉取产生冲突，已中止自动推送", "请先解决冲突后再推送。");
                        new ConflictResolveDialog(project, repoRoot, res.pull().branch).show();
                    } else if (res.pushed()) {
                        Notifier.info(project, "拉取合并并推送成功", "已推送到 " + target);
                    }
                    reload(false);
                }, e -> { Notifier.error(project, "拉取并推送失败", e); reload(false); });
            }

            private void doFetch() {
                runChange("低 IO Fetch", true, ind -> GitCliRunner.fetch(ensureRepoRoot(), true, ind::isCanceled),
                        out -> Notifier.info(project, "Fetch 完成", out.isBlank() ? "远端引用已更新。" : out),
                        err -> Notifier.error(project, "Fetch 失败", err));
            }

            private void doPull() {
                runChange("单分支低 IO 拉取", true, ind -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    return GitCliRunner.singleBranchPull(root, ind::isCanceled);
                }, res -> {
                    if (res.hasConflicts) {
                        Notifier.warn(project, "拉取产生冲突", "已打开冲突解决面板。");
                        new ConflictResolveDialog(project, repoRoot, res.branch).show();
                    } else Notifier.info(project, "拉取完成", "更新 " + res.changedFileCount + " 个文件。");
                    reload(false);
                }, err -> { Notifier.error(project, "拉取未完成", err); reload(false); });
            }

            private void doPushOnly() {
                if (tracking == null || currentHead == null) {
                    Notifier.warn(project, "无上游或未刷新", "请先刷新并确认分支已设置上游。");
                    return;
                }
                if (Messages.showYesNoDialog(project, "推送 " + currentBranch + " → " + tracking + "？",
                        "确认仅推送", Messages.getQuestionIcon()) != Messages.YES) return;
                String b = currentBranch, h = currentHead, t = tracking;
                runChange("仅推送", true, ind -> GitCliRunner.pushExisting(ensureRepoRoot(), b, h, t, ind::isCanceled),
                        out -> { Notifier.info(project, "推送成功", "已推送到 " + t); reload(false); },
                        err -> {
                            if (GitErrors.isNonFastForward(err)) offerPullAndPush(b, t, err);
                            else Notifier.error(project, "推送失败", err);
                        });
            }

            private void doCompare() {
                if (tracking == null || currentHead == null) {
                    Notifier.warn(project, "无上游或未刷新", "请先刷新并确认分支已设置上游。");
                    return;
                }
                String b = currentBranch, h = currentHead, t = tracking;
                runChange("比较上游差距", false, ind -> GitCliRunner.divergence(ensureRepoRoot(), b, h, t),
                        d -> infoLabel.setText("领先 " + d.ahead() + "  ·  落后 " + d.behind()),
                        err -> Notifier.error(project, "比较失败", err));
            }

            private void openMerge() {
                runChange("检查当前操作", false, ind -> GitCliRunner.mergeSession(ensureRepoRoot()),
                        state -> new ConflictResolveDialog(project, repoRoot, state.branch()).show(),
                        error -> Notifier.error(project, "读取操作失败", error));
            }
        }

        // ==================== Tab 2: 拓扑图与历史 (Git Extensions 风格) ====================
        private final class GraphTab extends JPanel {
            private final JCheckBox allBranches = new JCheckBox("全部分支 (--all)");
            private final JTextField searchField = new JTextField(12);
            private final JTextField authorField = new JTextField(10);
            private final DefaultListModel<RepositoryOps.GraphRow> graphModel = new DefaultListModel<>();
            private final JBList<RepositoryOps.GraphRow> graphList = new JBList<>(graphModel);
            private final DefaultListModel<String> fileModel = new DefaultListModel<>();
            private final JBList<String> fileList = new JBList<>(fileModel);
            private final JTextArea diffArea = new JTextArea();
            private final JButton prevBtn = new JButton("上一页");
            private final JButton nextBtn = new JButton("下一页");
            private final JBLabel status = new JBLabel("按需加载提交拓扑图");
            private RepositoryOps.GraphPage page;
            private int offset;
            private String selectedOid;
            private int graphRequest;
            private RepositoryOps.Filter loadedFilter;
            private final JTextField idField = new JTextField(16);
            private final JTextField fromField = new JTextField(12);
            private final JTextField toField = new JTextField(12);
            private final JTextField pathField = new JTextField(26);
            private final JButton advanced = new JButton("高级筛选…");
            private final LatestSelection reads = new LatestSelection(
                    task -> ApplicationManager.getApplication().executeOnPooledThread(task));

            GraphTab() {
                super(new BorderLayout(6, 6));
                JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
                top.add(allBranches);
                top.add(new JLabel("说明:"));
                top.add(searchField);
                top.add(new JLabel("作者:"));
                top.add(authorField);
                advanced.addActionListener(e -> filterDialog());
                top.add(advanced);
                top.add(smallBtn("加载 / 刷新", () -> reload(0)));
                prevBtn.addActionListener(e -> reload(Math.max(0, offset - RepositoryOps.PAGE)));
                nextBtn.addActionListener(e -> reload(offset + RepositoryOps.PAGE));
                prevBtn.setEnabled(false);
                nextBtn.setEnabled(false);
                top.add(prevBtn);
                top.add(nextBtn);
                top.add(smallBtn("Cherry-pick", this::doCherryPick));
                top.add(smallBtn("Revert", this::doRevert));
                top.add(smallBtn("Reset…", this::doReset));
                top.add(smallBtn("建分支…", this::doCreateBranchAt));
                top.add(smallBtn("打标签…", this::doCreateTagAt));
                top.add(status);
                add(scrollBar(top), BorderLayout.NORTH);

                graphList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
                graphList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
                graphList.addListSelectionListener(e -> {
                    if (!e.getValueIsAdjusting()) onSelectCommit();
                });

                fileList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
                fileList.addListSelectionListener(e -> {
                    if (!e.getValueIsAdjusting()) onSelectFile();
                });

                diffArea.setEditable(false);
                diffArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
                diffArea.setText("选择提交后点击右侧文件按需加载 Diff。");

                JSplitPane rightSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                        new JBScrollPane(fileList), new JBScrollPane(diffArea));
                initialSplit(rightSplit, 0.36);

                JSplitPane mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                        new JBScrollPane(graphList), rightSplit);
                mainSplit.setDividerLocation(520);
                add(mainSplit, BorderLayout.CENTER);
            }

            private void filterDialog() {
                var fields = List.of(idField, fromField, toField, pathField);
                var before = fields.stream().map(JTextField::getText).toList();
                var labels = List.of("提交 ID（至少 4 位）", "起始日期 YYYY-MM-DD", "结束日期 YYYY-MM-DD", "仓库相对路径（文件或目录）");
                var form = new JPanel(new GridLayout(0, 2, 6, 6));
                for (int i = 0; i < fields.size(); i++) {
                    form.add(new JLabel(labels.get(i)));
                    form.add(fields.get(i));
                }
                int answer = JOptionPane.showOptionDialog(this, form, "与说明和作者一起筛选", JOptionPane.DEFAULT_OPTION,
                        JOptionPane.PLAIN_MESSAGE, null, new String[]{"查询", "清除高级条件", "取消"}, "查询");
                if (answer == 1) fields.forEach(f -> f.setText(""));
                else if (answer != 0) {
                    for (int i = 0; i < fields.size(); i++) fields.get(i).setText(before.get(i));
                    return;
                }
                advanced.setText(fields.stream().anyMatch(f -> !f.getText().isBlank()) ? "高级筛选 ●" : "高级筛选…");
                reload(0);
            }

            void reload(int requested) {
                var filter = new RepositoryOps.Filter(allBranches.isSelected(), searchField.getText(), authorField.getText(),
                        idField.getText(), fromField.getText(), toField.getText(), pathField.getText());
                int start = filter.equals(loadedFilter) ? requested : 0;
                int request = ++graphRequest;
                reads.clear();
                status.setText("加载中...");
                var anchor = start != 0 && page != null ? page.session() : null;
                runBg("加载提交拓扑图", false,
                        () -> RepositoryOps.loadGraph(ensureRepoRoot(), start, anchor, filter),
                        res -> {
                            if (request != graphRequest) return;
                            reads.clear();
                            diffArea.setText("");
                            loadedFilter = filter;
                            page = res;
                            offset = start;
                            graphModel.clear();
                            fileModel.clear();
                            selectedOid = null;
                            for (var r : res.rows()) graphModel.addElement(r);
                            prevBtn.setEnabled(offset > 0);
                            nextBtn.setEnabled(res.more());
                            status.setText(res.rows().isEmpty() ? "没有匹配的提交" : "分支 " + res.session().branch() + "  ·  第 " + (offset / RepositoryOps.PAGE + 1) + " 页");
                        },
                        err -> { if (request == graphRequest) { status.setText("加载失败"); Notifier.error(project, "加载拓扑图失败", err); } });
            }

            private void onSelectCommit() {
                var row = graphList.getSelectedValue();
                reads.clear();
                selectedOid = null;
                fileModel.clear();
                diffArea.setText("");
                if (row == null || !row.isCommit()) return;
                selectedOid = row.oid();
                diffArea.setText("正在读取提交文件清单...");
                String oid = selectedOid;
                reads.submit(() -> RepositoryOps.commitPaths(ensureRepoRoot(), oid),
                        paths -> {
                            if (!oid.equals(selectedOid)) return;
                            for (String p : paths) fileModel.addElement(p);
                            diffArea.setText(paths.isEmpty() ? "该提交无文件改动。" : "点击上方文件查看该文件的 Diff。");
                        },
                        err -> diffArea.setText("读取失败: " + err));
            }

            private void onSelectFile() {
                String path = fileList.getSelectedValue();
                if (path == null || selectedOid == null) { reads.clear(); diffArea.setText(""); return; }
                String oid = selectedOid;
                diffArea.setText("正在加载 " + path + " Diff...");
                reads.submit(() -> RepositoryOps.commitFileDiff(ensureRepoRoot(), oid, path),
                        text -> { if (oid.equals(selectedOid)) DiffHighlight.apply(diffArea, text); },
                        err -> diffArea.setText("读取 Diff 失败: " + err));
            }

            private void doCherryPick() {
                var row = graphList.getSelectedValue();
                if (row == null || !row.isCommit() || page == null) return;
                if (Messages.showYesNoDialog(project, "Cherry-pick " + row.oid().substring(0, 8) + " 到当前分支？",
                        "Cherry-pick", Messages.getQuestionIcon()) != Messages.YES) return;
                var s = page.session();
                runBg("Cherry-pick", false, () -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    return RepositoryOps.cherryPick(root, s, row.oid());
                },
                        conflicts -> {
                            if (conflicts) new ConflictResolveDialog(project, repoRoot, s.branch()).show();
                            else { Notifier.info(project, "Cherry-pick 完成", row.oid().substring(0, 8)); reload(0); }
                        }, err -> Notifier.error(project, "Cherry-pick 失败", err));
            }

            private void doRevert() {
                var row = graphList.getSelectedValue();
                if (row == null || !row.isCommit() || page == null) return;
                if (Messages.showYesNoDialog(project, "Revert 提交 " + row.oid().substring(0, 8) + "？",
                        "Revert 提交", Messages.getQuestionIcon()) != Messages.YES) return;
                var s = page.session();
                runBg("Revert 提交", false, () -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    return RepositoryOps.revertCommit(root, s, row.oid());
                },
                        conflicts -> {
                            if (conflicts) new ConflictResolveDialog(project, repoRoot, s.branch()).show();
                            else { Notifier.info(project, "Revert 完成", row.oid().substring(0, 8)); reload(0); }
                        }, err -> Notifier.error(project, "Revert 失败", err));
            }

            private void doReset() {
                var row = graphList.getSelectedValue();
                if (row == null || !row.isCommit() || page == null) return;
                var s = page.session();
                var mode = (RepositoryOps.ResetMode) JOptionPane.showInputDialog(this,
                        "重置当前分支 " + s.branch() + " 到 " + row.oid().substring(0, 8) + "：",
                        "Reset", JOptionPane.WARNING_MESSAGE, null,
                        RepositoryOps.ResetMode.values(), RepositoryOps.ResetMode.MIXED);
                if (mode == null) return;
                if (mode == RepositoryOps.ResetMode.HARD && Messages.showYesNoDialog(project,
                        "HARD Reset 将永久丢弃当前未提交修改！确认继续？",
                        "高危确认", Messages.getWarningIcon()) != Messages.YES) return;
                runBg("Reset " + mode.flag, false, () -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    RepositoryOps.resetToCommit(root, s, row.oid(), mode);
                    return null;
                }, v -> { Notifier.info(project, "Reset 完成", mode.flag + " " + row.oid().substring(0, 8)); reload(0); },
                        err -> Notifier.error(project, "Reset 失败", err));
            }

            private void doCreateBranchAt() {
                var row = graphList.getSelectedValue();
                if (row == null || !row.isCommit() || page == null) return;
                String name = Messages.showInputDialog(project,
                        "在提交 " + row.oid().substring(0, 8) + " 处创建新分支名：", "从此提交建分支", Messages.getQuestionIcon());
                if (name == null || name.isBlank()) return;
                boolean switchNow = Messages.showYesNoDialog(project, "创建后立即切换到 " + name.strip() + "？",
                        "切换分支", Messages.getQuestionIcon()) == Messages.YES;
                var s = page.session();
                runBg("创建分支", false, () -> {
                    Path root = ensureRepoRoot();
                    if (switchNow) EditorSave.saveRepository(root);
                    RepositoryOps.createBranchAt(root, s, name.strip(), row.oid(), switchNow);
                    return null;
                }, v -> { Notifier.info(project, "已创建分支", name.strip()); reload(0); },
                        err -> Notifier.error(project, "创建分支失败", err));
            }

            private void doCreateTagAt() {
                var row = graphList.getSelectedValue();
                if (row == null || !row.isCommit() || page == null) return;
                String tag = Messages.showInputDialog(project,
                        "为提交 " + row.oid().substring(0, 8) + " 创建 Tag 名称（如 v1.0.0）：", "创建 Tag", Messages.getQuestionIcon());
                if (tag == null || tag.isBlank()) return;
                String note = Messages.showInputDialog(project, "附注说明（留空则创建轻量 Tag）：", "Tag 说明", Messages.getQuestionIcon());
                if (note == null) return;
                var s = page.session();
                runBg("创建 Tag", false, () -> {
                    RepositoryOps.createTag(ensureRepoRoot(), s, tag.strip(), row.oid(), note);
                    return null;
                }, v -> { Notifier.info(project, "已创建 Tag", tag.strip()); reload(0); },
                        err -> Notifier.error(project, "创建 Tag 失败", err));
            }
        }

        // ==================== Tab 3: 分支、远端与标签 ====================
        private final class BranchesTab extends JPanel {
            private final DefaultListModel<RepositoryOps.Item> localModel = new DefaultListModel<>();
            private final JBList<RepositoryOps.Item> localList = new JBList<>(localModel);
            private final DefaultListModel<RepositoryOps.Item> remoteModel = new DefaultListModel<>();
            private final JBList<RepositoryOps.Item> remoteList = new JBList<>(remoteModel);
            private final DefaultListModel<RepositoryOps.Item> tagModel = new DefaultListModel<>();
            private final JBList<RepositoryOps.Item> tagList = new JBList<>(tagModel);
            private GitCliRunner.MergeSession session;
            private RepositoryOps.BranchLists snapshot;

            BranchesTab() {
                super(new BorderLayout(6, 6));
                JPanel leftBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
                leftBar.add(smallBtn("刷新分支/Tag", this::reload));
                leftBar.add(smallBtn("对比分支…", this::compareBranches));
                leftBar.add(smallBtn("切换分支…", () -> switchLocal(false)));
                leftBar.add(smallBtn("新建", () -> switchLocal(true)));
                leftBar.add(smallBtn("合并到当前", this::mergeSelected));
                leftBar.add(smallBtn("Rebase 到此", this::rebaseSelected));
                leftBar.add(smallBtn("继续 / 中止…", this::openOperation));
                leftBar.add(smallBtn("重命名", this::renameSelected));
                leftBar.add(smallBtn("删除", this::deleteSelected));
                leftBar.add(smallBtn("设上游", this::setUpstreamSelected));

                JPanel left = new JPanel(new BorderLayout(4, 4));
                add(scrollBar(leftBar), BorderLayout.NORTH);
                left.add(new JBScrollPane(localList), BorderLayout.CENTER);

                JPanel rightBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
                rightBar.add(smallBtn("Fetch 更新分支 (--no-tags --prune)", this::fetchAll));
                rightBar.add(smallBtn("检出远端分支…", this::checkoutRemote));

                JPanel remotePanel = new JPanel(new BorderLayout(4, 4));
                remotePanel.add(rightBar, BorderLayout.NORTH);
                remotePanel.add(new JBScrollPane(remoteList), BorderLayout.CENTER);

                JPanel tagBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
                tagBar.add(new JBLabel("本地 Tag:"));
                tagBar.add(smallBtn("新建 Tag…", this::createTagOnHead));
                tagBar.add(smallBtn("推送 Tag…", this::pushSelectedTag));
                tagBar.add(smallBtn("删除 Tag", this::deleteSelectedTag));
                JPanel tagPanel = new JPanel(new BorderLayout(4, 4));
                tagPanel.add(tagBar, BorderLayout.NORTH);
                tagPanel.add(new JBScrollPane(tagList), BorderLayout.CENTER);

                JSplitPane rightSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, remotePanel, tagPanel);
                initialSplit(rightSplit, 0.5);

                JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, rightSplit);
                split.setDividerLocation(500);
                add(split, BorderLayout.CENTER);
            }

            private boolean loading;

            void reload() { reload(null); }

            private void reload(Runnable afterLoad) {
                if (loading) return;
                loading = true;
                runBg("读取分支与 Tag 列表", false, () -> RepositoryOps.branchLists(ensureRepoRoot()), lists -> {
                    loading = false;
                    snapshot = lists;
                    session = lists.session();
                    localModel.clear();
                    localModel.addAll(lists.local());
                    remoteModel.clear();
                    remoteModel.addAll(lists.remote());
                    tagModel.clear();
                    tagModel.addAll(lists.tags());
                    if (afterLoad != null) afterLoad.run();
                }, err -> { loading = false; Notifier.error(project, "读取分支失败", err); });
            }

            private void compareBranches() {
                if (session == null) { reload(); return; }
                var choices = new java.util.ArrayList<RepositoryOps.Item>();
                for (int i = 0; i < localModel.size(); i++) {
                    var item = localModel.get(i);
                    choices.add(new RepositoryOps.Item(item.oid(), "本地 / " + item.label()));
                }
                int locals = choices.size();
                for (int i = 0; i < remoteModel.size(); i++) {
                    var item = remoteModel.get(i);
                    choices.add(new RepositoryOps.Item(item.oid(), "远端 / " + item.label()));
                }
                if (choices.size() < 2) { Notifier.warn(project, "分支对比", "至少需要两个分支。"); return; }
                var a = new JComboBox<>(choices.toArray(RepositoryOps.Item[]::new));
                var b = new JComboBox<>(choices.toArray(RepositoryOps.Item[]::new));
                for (int i = 0; i < locals; i++)
                    if (localModel.get(i).label().equals(session.branch())) a.setSelectedIndex(i);
                int target = remoteList.getSelectedIndex() >= 0 ? locals + remoteList.getSelectedIndex() : localList.getSelectedIndex();
                b.setSelectedIndex(target >= 0 && target != a.getSelectedIndex() ? target : a.getSelectedIndex() == 0 ? 1 : 0);
                var form = new JPanel(new GridLayout(0, 1, 4, 4));
                form.add(new JLabel("基准 A（按列表快照对比）")); form.add(a);
                form.add(new JLabel("目标 B")); form.add(b);
                if (JOptionPane.showConfirmDialog(this, form, "分支对比", JOptionPane.OK_CANCEL_OPTION,
                        JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
                var base = choices.get(a.getSelectedIndex());
                var tip = choices.get(b.getSelectedIndex());
                runBg("对比分支", false, () -> RepositoryOps.comparePaths(ensureRepoRoot(), base.oid(), tip.oid()),
                        paths -> CommitDiffDialog.compare(project, repoRoot, base, tip, paths),
                        err -> Notifier.error(project, "对比失败", err));
            }

            private void createTagOnHead() {
                if (session == null) { reload(); return; }
                String tag = Messages.showInputDialog(project, "在当前 HEAD 创建 Tag 名称：", "新建 Tag", Messages.getQuestionIcon());
                if (tag == null || tag.isBlank()) return;
                String note = Messages.showInputDialog(project, "附注说明（可留空）：", "Tag 说明", Messages.getQuestionIcon());
                if (note == null) return;
                var s = session;
                runBg("创建 Tag", false, () -> {
                    RepositoryOps.createTag(ensureRepoRoot(), s, tag.strip(), s.head(), note);
                    return null;
                }, v -> { Notifier.info(project, "已创建 Tag", tag.strip()); reload(); },
                        err -> Notifier.error(project, "创建 Tag 失败", err));
            }

            private void deleteSelectedTag() {
                var item = tagList.getSelectedValue();
                if (item == null) return;
                if (Messages.showYesNoDialog(project, "删除本地 Tag " + item.label() + " (" + item.oid().substring(0, 10) + ")？",
                        "删除 Tag", Messages.getWarningIcon()) != Messages.YES) return;
                runBg("删除 Tag", false, () -> { RepositoryOps.deleteLocalTag(ensureRepoRoot(), item); return null; },
                        v -> { Notifier.info(project, "已删除 Tag", item.label()); reload(); },
                        err -> Notifier.error(project, "删除 Tag 失败", err));
            }

            private void pushSelectedTag() {
                var item = tagList.getSelectedValue();
                if (item == null) return;
                String remote = Messages.showInputDialog(project, "推送 Tag " + item.label() + " (" + item.oid().substring(0, 10) + ") 到远端：",
                        "推送 Tag", Messages.getQuestionIcon(), "origin", null);
                if (remote == null || remote.isBlank()) return;
                runBgCancellable("推送 Tag", true, ind -> RepositoryOps.pushTag(ensureRepoRoot(), remote.strip(), item, ind::isCanceled),
                        out -> Notifier.info(project, "Tag 推送成功", item.label() + " → " + remote.strip()),
                        err -> Notifier.error(project, "Tag 推送失败", err));
            }

            private void afterSwitch() {
                reload();
                if (changesTab.currentHead != null && !changesTab.busy) changesTab.reload(false);
            }

            private void switchLocal(boolean create) {
                if (loading) return;
                if (snapshot == null) { reload(() -> switchLocal(create)); return; }
                var s = session;
                var choice = create ? null : BranchPicker.choose(project, s.branch(), snapshot.local(),
                        snapshot.local(), localList.getSelectedValue(), false);
                if (!create && choice == null) return;
                var item = create ? null : choice.source();
                String name = create ? Messages.showInputDialog(project, "新本地分支名：", "新建分支", Messages.getQuestionIcon())
                        : choice.localName();
                if (name == null || name.isBlank()) return;
                runBg("切换分支", false, () -> {
                    EditorSave.saveRepository(ensureRepoRoot());
                    RepositoryOps.switchBranch(ensureRepoRoot(), s, name.strip(), item);
                    return name.strip();
                }, b -> { Notifier.info(project, "已切换分支", b); afterSwitch(); },
                        err -> Notifier.error(project, "切换分支失败", err));
            }

            private void mergeSelected() {
                var item = localList.getSelectedValue();
                if (item == null || session == null) return;
                var s = session;
                if (Messages.showYesNoDialog(project, "合并 " + item.label() + " (" + item.oid().substring(0, 8) + ") 到 " + s.branch() + "？",
                        "合并分支", Messages.getQuestionIcon()) != Messages.YES) return;
                runBg("合并分支", false, () -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    return GitCliRunner.mergeBranch(root, GitCliRunner.BranchTip.local(item), s);
                },
                        res -> {
                            if (res.hasConflicts) new ConflictResolveDialog(project, repoRoot, s.branch(), res.view).show();
                            else { Notifier.info(project, "合并完成", item.label()); reload(); }
                        }, err -> Notifier.error(project, "合并失败", err));
            }

            private void rebaseSelected() {
                var item = localList.getSelectedValue();
                if (item == null || session == null) return;
                var s = session;
                if (Messages.showYesNoDialog(project, "将 " + s.branch() + " Rebase 到 " + item.label() + " (" + item.oid().substring(0, 8) + ")？",
                        "Rebase", Messages.getWarningIcon()) != Messages.YES) return;
                runBg("Rebase", false, () -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    return RepositoryOps.rebaseOnto(root, s, item);
                },
                        conflicts -> {
                            if (conflicts) new ConflictResolveDialog(project, repoRoot, s.branch()).show();
                            else { Notifier.info(project, "Rebase 完成", item.label()); reload(); }
                        }, err -> Notifier.error(project, "Rebase 失败", err));
            }

            private void openOperation() {
                runBg("检查当前操作", false, () -> GitCliRunner.mergeSession(ensureRepoRoot()), state -> {
                    if (state.active()) new ConflictResolveDialog(project, repoRoot, state.branch()).show();
                    else Notifier.info(project, "无需继续", "没有待完成的合并、变基、拣选或还原。");
                }, error -> Notifier.error(project, "读取操作失败", error));
            }

            private void renameSelected() {
                var item = localList.getSelectedValue();
                if (item == null || session == null) return;
                String name = Messages.showInputDialog(project, "新名称：", "重命名分支", Messages.getQuestionIcon(), item.label(), null);
                if (name == null || name.isBlank()) return;
                var s = session;
                runBg("重命名分支", false, () -> { RepositoryOps.renameLocalBranch(ensureRepoRoot(), s, item, name.strip()); return null; },
                        v -> { Notifier.info(project, "重命名成功", name.strip()); reload(); },
                        err -> Notifier.error(project, "重命名失败", err));
            }

            private void deleteSelected() {
                var item = localList.getSelectedValue();
                if (item == null || session == null) return;
                String[] opts = {"安全删除 (-d)", "强制删除 (-D)", "取消"};
                int c = Messages.showDialog(project, "删除本地分支 " + item.label() + "？", "删除分支", opts, 2, Messages.getWarningIcon());
                if (c != 0 && c != 1) return;
                var s = session;
                runBg("删除分支", false, () -> { RepositoryOps.deleteLocalBranch(ensureRepoRoot(), s, item, c == 1); return null; },
                        v -> { Notifier.info(project, "已删除分支", item.label()); reload(); },
                        err -> Notifier.error(project, "删除失败", err));
            }

            private void setUpstreamSelected() {
                var local = localList.getSelectedValue();
                var remote = remoteList.getSelectedValue();
                if (local == null || remote == null || session == null) {
                    Notifier.warn(project, "请先选择分支", "请分别在左侧选定本地分支、右侧选定远端分支。");
                    return;
                }
                var s = session;
                runBg("设置上游", false, () -> { RepositoryOps.setUpstream(ensureRepoRoot(), s, local.label(), remote.label()); return null; },
                        v -> Notifier.info(project, "已设置上游", local.label() + " → " + remote.label()),
                        err -> Notifier.error(project, "设置上游失败", err));
            }

            private void fetchAll() {
                new Task.Backgroundable(project, "Fetch 更新分支 (--no-tags --prune)...", true) {
                    String err;
                    @Override public void run(ProgressIndicator ind) {
                        try { GitCliRunner.fetch(ensureRepoRoot(), false, ind::isCanceled); }
                        catch (Throwable t) { err = t.getMessage(); }
                    }
                    @Override public void onSuccess() {
                        if (err != null) Notifier.error(project, "Fetch 失败", err);
                        else { Notifier.info(project, "Fetch 完成", "远端跟踪分支已更新。"); reload(); }
                    }
                }.queue();
            }

            private void checkoutRemote() {
                if (loading) return;
                if (snapshot == null) { reload(this::checkoutRemote); return; }
                var s = session;
                var choice = BranchPicker.choose(project, s.branch(), snapshot.local(), snapshot.remote(),
                        remoteList.getSelectedValue(), true);
                if (choice == null) return;
                var remote = choice.source();
                String local = choice.localName();
                runBg("检出远端分支", false, () -> {
                    EditorSave.saveRepository(ensureRepoRoot());
                    RepositoryOps.checkoutRemoteBranch(ensureRepoRoot(), s, remote, local.strip());
                    return local.strip();
                }, b -> { Notifier.info(project, "检出成功", b); afterSwitch(); },
                        err -> Notifier.error(project, "检出失败", err));
            }
        }

        // ==================== Tab 4: Stash 与 Reflog ====================
        private final class StashReflogTab extends JPanel {
            private final DefaultListModel<RepositoryOps.Item> stashModel = new DefaultListModel<>();
            private final JBList<RepositoryOps.Item> stashList = new JBList<>(stashModel);
            private final DefaultListModel<String> stashFileModel = new DefaultListModel<>();
            private final JBList<String> stashFileList = new JBList<>(stashFileModel);
            private final JTextArea diffArea = new JTextArea();
            private final DefaultListModel<RepositoryOps.Item> reflogModel = new DefaultListModel<>();
            private final JBList<RepositoryOps.Item> reflogList = new JBList<>(reflogModel);
            private GitCliRunner.MergeSession session;
            private String selectedStashOid;
            private int stashRequest;
            private int reflogRequest;
            private GitCliRunner.MergeSession reflogSession;
            private final LatestSelection reads = new LatestSelection(
                    task -> ApplicationManager.getApplication().executeOnPooledThread(task));

            StashReflogTab() {
                super(new BorderLayout(6, 6));
                JPanel stashBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
                stashBar.add(smallBtn("刷新 Stash", this::reloadStash));
                stashBar.add(smallBtn("保存改动", () -> saveStash(false)));
                stashBar.add(smallBtn("保存(含新文件 -u)", () -> saveStash(true)));
                stashBar.add(smallBtn("Apply", () -> applyOrPop(false)));
                stashBar.add(smallBtn("Pop", () -> applyOrPop(true)));
                stashBar.add(smallBtn("Drop", this::dropSelected));

                stashList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
                stashList.addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) onSelectStash(); });
                stashFileList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
                stashFileList.addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) onSelectStashFile(); });

                diffArea.setEditable(false);
                diffArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));

                JPanel stashLeft = new JPanel(new BorderLayout(4, 4));
                add(stashBar, BorderLayout.NORTH);
                stashLeft.add(new JBScrollPane(stashList), BorderLayout.CENTER);

                JSplitPane stashRight = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                        new JBScrollPane(stashFileList), new JBScrollPane(diffArea));
                initialSplit(stashRight, 0.35);

                JSplitPane topSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, stashLeft, stashRight);
                initialSplit(topSplit, 0.3);

                JPanel reflogBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
                reflogBar.add(new JBLabel("Reflog (误操作恢复):"));
                reflogBar.add(smallBtn("加载最近 50 条 Reflog", this::reloadReflog));
                reflogBar.add(smallBtn("Reset 到选中记录…", this::resetToReflog));
                reflogList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));

                JPanel reflogPanel = new JPanel(new BorderLayout(4, 4));
                reflogPanel.add(reflogBar, BorderLayout.NORTH);
                reflogPanel.add(new JBScrollPane(reflogList), BorderLayout.CENTER);

                JSplitPane outer = new JSplitPane(JSplitPane.VERTICAL_SPLIT, topSplit, reflogPanel);
                initialSplit(outer, 0.55);
                add(outer, BorderLayout.CENTER);
            }

            void reloadStash() {
                int request = ++stashRequest;
                reads.clear();
                runBg("读取 Stash", false, () -> RepositoryOps.load(ensureRepoRoot(), RepositoryOps.Mode.STASH, 0, null),
                        p -> {
                            if (request != stashRequest) return;
                            reads.clear();
                            diffArea.setText("");
                            session = p.session();
                            stashModel.clear();
                            stashFileModel.clear();
                            selectedStashOid = null;
                            for (var i : p.items()) stashModel.addElement(i);
                        }, err -> Notifier.error(project, "读取 Stash 失败", err));
            }

            private void onSelectStash() {
                var item = stashList.getSelectedValue();
                reads.clear();
                selectedStashOid = null;
                stashFileModel.clear();
                diffArea.setText("");
                if (item == null) return;
                selectedStashOid = item.oid();
                diffArea.setText("读取 Stash 文件中...");
                String oid = selectedStashOid;
                reads.submit(() -> RepositoryOps.stashPaths(ensureRepoRoot(), oid),
                        paths -> {
                            if (!oid.equals(selectedStashOid)) return;
                            for (String p : paths) stashFileModel.addElement(p);
                            diffArea.setText("点击上方文件查看 Stash Diff。");
                        }, err -> diffArea.setText("读取失败: " + err));
            }

            private void onSelectStashFile() {
                String path = stashFileList.getSelectedValue();
                if (path == null || selectedStashOid == null) { reads.clear(); diffArea.setText(""); return; }
                diffArea.setText("正在加载 " + path + " Diff...");
                String oid = selectedStashOid;
                reads.submit(() -> RepositoryOps.stashFileDiff(ensureRepoRoot(), oid, path),
                        text -> { if (oid.equals(selectedStashOid)) DiffHighlight.apply(diffArea, text); },
                        err -> diffArea.setText("读取 Diff 失败: " + err));
            }

            private void saveStash(boolean untracked) {
                String msg = Messages.showInputDialog(project, "Stash 说明（可留空）：", "保存 Stash", Messages.getQuestionIcon());
                if (msg == null) return;
                runBg("保存 Stash", false, () -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    var s = GitCliRunner.mergeSession(root);
                    var approved = untracked ? null : RepositoryOps.reviewSave(root, s);
                    RepositoryOps.save(root, s, approved, msg, untracked);
                    return null;
                }, v -> { Notifier.info(project, "已保存 Stash", ""); reloadStash(); },
                        err -> Notifier.error(project, "保存 Stash 失败", err));
            }

            private void applyOrPop(boolean pop) {
                var item = stashList.getSelectedValue();
                if (item == null || session == null) return;
                var s = session;
                runBg(pop ? "Pop Stash" : "Apply Stash", false, () -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    if (pop) RepositoryOps.popStash(root, s, item);
                    else RepositoryOps.restore(root, s, item);
                    return null;
                }, v -> { Notifier.info(project, pop ? "Pop 完成" : "Apply 完成", item.label()); reloadStash(); },
                        err -> Notifier.error(project, "恢复 Stash 失败", err));
            }

            private void dropSelected() {
                var item = stashList.getSelectedValue();
                if (item == null || session == null) return;
                if (Messages.showYesNoDialog(project, "永久删除 Stash？\n" + item.label(),
                        "确认 Drop", Messages.getWarningIcon()) != Messages.YES) return;
                var s = session;
                runBg("Drop Stash", false, () -> { RepositoryOps.dropStash(ensureRepoRoot(), s, item); return null; },
                        v -> { Notifier.info(project, "已删除 Stash", ""); reloadStash(); },
                        err -> Notifier.error(project, "删除 Stash 失败", err));
            }

            private void reloadReflog() {
                int request = ++reflogRequest;
                reflogSession = null;
                reflogModel.clear();
                runBg("读取 Reflog", false, () -> RepositoryOps.reflogPage(ensureRepoRoot(), 50),
                        page -> {
                            if (request != reflogRequest) return;
                            reflogSession = page.session();
                            for (var i : page.items()) reflogModel.addElement(i);
                        }, err -> { if (request == reflogRequest) Notifier.error(project, "读取 Reflog 失败", err); });
            }

            private void resetToReflog() {
                var item = reflogList.getSelectedValue();
                var expected = reflogSession;
                if (item == null || expected == null) return;
                var mode = (RepositoryOps.ResetMode) JOptionPane.showInputDialog(this,
                        "重置 " + expected.branch() + " 到 Reflog 记录 " + item.oid().substring(0, 8) + "：",
                        "Reflog 恢复", JOptionPane.WARNING_MESSAGE, null,
                        RepositoryOps.ResetMode.values(), RepositoryOps.ResetMode.MIXED);
                if (mode == null) return;
                if (mode == RepositoryOps.ResetMode.HARD && Messages.showYesNoDialog(project,
                        "HARD Reset 将永久丢弃当前未提交修改！确认继续？",
                        "高危确认", Messages.getWarningIcon()) != Messages.YES) return;
                runBg("Reflog Reset", false, () -> {
                    Path root = ensureRepoRoot();
                    EditorSave.saveRepository(root);
                    RepositoryOps.resetToCommit(root, expected, item.oid(), mode);
                    return null;
                }, v -> { Notifier.info(project, "已重置", item.oid().substring(0, 8)); reloadReflog(); },
                        err -> Notifier.error(project, "重置失败", err));
            }
        }
    }
}
