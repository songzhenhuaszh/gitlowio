package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

import static com.lowiogit.RepositoryOps.*;

public final class RepositoryAction extends AnAction implements DumbAware {
    @Override public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }
    @Override public void update(AnActionEvent event) {
        event.getPresentation().setEnabledAndVisible(event.getProject() != null);
    }

    @Override public void actionPerformed(AnActionEvent event) {
        Project project = event.getProject();
        if (project == null) return;
        var context = QuickCommitAction.resolveContextPath(event, project);
        new Task.Backgroundable(project, "定位 Git 仓库", false) {
            Path root;
            String error;
            @Override public void run(ProgressIndicator indicator) {
                try { root = QuickCommitAction.findRepoRootWithFallback(context, project); }
                catch (Exception e) { error = e.toString(); }
            }
            @Override public void onSuccess() {
                if (project.isDisposed()) return;
                if (root == null) Notifier.error(project, "无法打开仓库", error);
                else open(project, root);
            }
        }.queue();
    }

    static void open(Project project, Path root) {
        open(project, root, () -> {});
    }

    static void open(Project project, Path root, Runnable onSwitch) {
        new Panel(project, root, null, onSwitch).show();
    }

    static void history(Project project, Path root, String file) {
        new Panel(project, root, file, () -> {}).show();
    }

    private static final class Panel extends DialogWrapper {
        private final Project project;
        private final Path root;
        private final JComboBox<Mode> modes = new JComboBox<>(Mode.values());
        private final JTextField query = new JTextField();
        private final DefaultListModel<Item> visible = new DefaultListModel<>();
        private final JList<Item> list = new JList<>(visible);
        private final JLabel status = new JLabel();
        private final JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        private final JButton refresh = new JButton("刷新");
        private int offset;
        private Page page;
        private boolean busy;

        private final String file;
        private Item compareBase;

        private final Runnable onSwitch;

        Panel(Project project, Path root, String file, Runnable onSwitch) {
            super(project, true);
            this.project = project;
            this.root = root;
            this.file = file;
            this.onSwitch = onSwitch;
            if (file != null) {
                modes.setSelectedItem(Mode.HISTORY);
                modes.setEnabled(false);
            }
            setTitle(file == null ? "Git 仓库  ·  " + root.getFileName() : "文件历史  ·  " + file);
            setModal(false);
            init();
            reload(0);
        }

        @Override protected Action[] createActions() {
            return new Action[]{getCancelAction()};
        }

        @Override protected JComponent createCenterPanel() {
            var panel = new JPanel(new BorderLayout(6, 10));
            panel.setPreferredSize(new Dimension(770, 470));
            var header = new JPanel(new BorderLayout(8, 0));
            var search = new JPanel(new BorderLayout(5, 0));
            search.add(new JLabel("筛选本页"), BorderLayout.WEST);
            search.add(query, BorderLayout.CENTER);
            header.add(modes, BorderLayout.WEST);
            header.add(search, BorderLayout.CENTER);
            header.add(refresh, BorderLayout.EAST);
            panel.add(header, BorderLayout.NORTH);
            list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            var renderer = new DefaultListCellRenderer();
            renderer.putClientProperty("html.disable", true);
            list.setCellRenderer(renderer);
            list.setFixedCellHeight(28);
            panel.add(new JBScrollPane(list), BorderLayout.CENTER);
            var bottom = new JPanel(new BorderLayout(6, 8));
            bottom.add(status, BorderLayout.NORTH);
            bottom.add(bar, BorderLayout.SOUTH);
            panel.add(bottom, BorderLayout.SOUTH);
            modes.addActionListener(e -> { query.setText(""); reload(0); });
            refresh.addActionListener(e -> reload(0));
            query.getDocument().addDocumentListener(new DocumentAdapter() {
                @Override protected void textChanged(DocumentEvent e) { filter(); }
            });
            return panel;
        }

        private Mode mode() { return (Mode) modes.getSelectedItem(); }

        private void filter() {
            visible.clear();
            if (page == null) return;
            String term = query.getText().strip().toLowerCase(Locale.ROOT);
            for (Item item : page.items())
                if (item.label().toLowerCase(Locale.ROOT).contains(term) || item.oid().startsWith(term))
                    visible.addElement(item);
            if (!visible.isEmpty()) list.setSelectedIndex(0);
            status.setText("当前分支  " + page.session().branch() + "     " + visible.size() + " 项"
                    + (mode() == Mode.HISTORY ? "     第 " + (offset / PAGE + 1) + " 页，每页 50 条" : "")
                    + (mode() == Mode.STASH ? "     保存仅含已跟踪改动，恢复保留原条目。" : ""));
        }

        private void button(String label, Runnable action, boolean enabled) {
            var button = new JButton(label);
            button.addActionListener(e -> { if (!busy) action.run(); });
            button.setEnabled(enabled);
            bar.add(button);
        }

        private void buttons() {
            bar.removeAll();
            if (page != null) switch (mode()) {
                case BRANCH -> {
                    button("切换分支…", () -> switchTo(false), true);
                    button("创建并切换…", () -> switchTo(true), true);
                    button("检出远端分支…", this::checkoutRemote, true);
                    button("重命名…", this::renameSelectedBranch, true);
                    button("删除…", this::deleteSelectedBranch, true);
                    button("设置上游…", this::setUpstreamForBranch, true);
                    button("Rebase 到此…", this::rebaseOntoSelected, true);
                }
                case HISTORY -> {
                    button("上一页", () -> reload(offset - PAGE), offset > 0);
                    button("下一页", () -> reload(offset + PAGE), page.more());
                    button("查看文件与 Diff", this::showFiles, true);
                    if (file != null) {
                        button("设为基准", () -> {
                            compareBase = list.getSelectedValue();
                            buttons();
                        }, true);
                        button(compareBase == null ? "与基准对比" : "与 " + compareBase.oid().substring(0, 8) + " 对比",
                                this::compareVersions, compareBase != null);
                    } else {
                        button("Cherry-pick", this::cherryPickSelected, true);
                        button("Revert 提交", this::revertSelected, true);
                        button("Reset 到此…", this::resetSelected, true);
                    }
                }
                case STASH -> {
                    button("保存改动…", () -> saveWork(false), true);
                    button("保存(含新文件)…", () -> saveWork(true), true);
                    button("查看文件与 Diff", this::showFiles, true);
                    button("Apply (保留)…", () -> showStash(true, false), true);
                    button("Pop (恢复并删除)…", () -> showStash(true, true), true);
                    button("Drop (删除)…", this::dropSelectedStash, true);
                }
            }
            bar.revalidate();
            bar.repaint();
        }

        private <T> void runTask(String title, Callable<T> work, Consumer<T> done) {
            if (busy || isDisposed()) return;
            busy = true;
            refresh.setEnabled(false);
            modes.setEnabled(false);
            query.setEnabled(false);
            list.setEnabled(false);
            bar.removeAll();
            bar.revalidate();
            bar.repaint();
            status.setText(title + "…");
            new Task.Backgroundable(project, title, false) {
                T result;
                String error;
                @Override public void run(ProgressIndicator indicator) {
                    try { result = work.call(); }
                    catch (Exception e) { error = e.getMessage() == null ? e.toString() : e.getMessage(); }
                }
                @Override public void onSuccess() {
                    if (project.isDisposed()) return;
                    if (isDisposed()) {
                        if (error != null) Notifier.error(project, title, error);
                        return;
                    }
                    busy = false;
                    refresh.setEnabled(true);
                    modes.setEnabled(file == null);
                    query.setEnabled(true);
                    list.setEnabled(true);
                    buttons();
                    if (error != null) {
                        status.setText("操作未完成，请核对当前仓库并刷新。");
                        Messages.showErrorDialog(list, error, title);
                        return;
                    }
                    status.setText("当前分支  " + (page == null ? "" : page.session().branch()));
                    done.accept(result);
                }
            }.queue();
        }

        private void reload(int start) {
            Mode mode = mode();
            var anchor = start != 0 && page != null ? page.session() : null;
            page = null;
            visible.clear();
            runTask("读取" + mode, () -> load(root, mode, start, anchor, file), value -> {
                offset = start;
                page = value;
                filter();
                buttons();
            });
        }

        private boolean saveEditors() {
            try { EditorSave.saveRepository(root); return true; }
            catch (RuntimeException ex) {
                Messages.showErrorDialog(list, ex.toString(), "无法保存编辑器");
                return false;
            }
        }

        private void changed(String message) {
            Notifier.info(project, "Git 仓库", message);
            query.setText("");
            reload(0);
        }

        private void switchTo(boolean create) {
            var session = page.session();
            var choice = create ? null : BranchPicker.choose(project, session.branch(), page.items(),
                    page.items(), list.getSelectedValue(), false);
            if (!create && choice == null) return;
            Item item = create ? null : choice.source();
            String name = create ? Messages.showInputDialog(project, "从当前 HEAD 创建并切换到本地分支",
                    "新建分支", Messages.getQuestionIcon()) : choice.localName();
            if (name == null || name.isBlank() || !saveEditors()) return;
            runTask("切换分支", () -> {
                switchBranch(root, session, name, item);
                SwingUtilities.invokeLater(onSwitch);
                return name;
            }, branch -> changed("已切换到 " + branch));
        }

        private void compareVersions() {
            var target = list.getSelectedValue();
            if (compareBase == null || target == null) return;
            if (compareBase.filePath() == null || target.filePath() == null) {
                Messages.showErrorDialog(list, "无法唯一确定该版本的路径，请选择其他版本。", "文件对比");
                return;
            }
            CommitDiffDialog.compare(project, root, compareBase, target, List.of(target.filePath()));
        }

        private void showFiles() {
            if (mode() == Mode.STASH) { showStash(false, false); return; }
            var item = list.getSelectedValue();
            if (item == null) return;
            runTask("读取提交文件", () -> commitPaths(root, item.oid()), paths ->
                    new CommitDiffDialog(project, root, "提交文件与 Diff", "提交 " + item.oid(),
                            item.oid(), false, paths, "关闭").show());
        }

        private void showStash(boolean apply, boolean pop) {
            var item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            runTask("读取 Stash 文件", () -> stashPaths(root, item.oid()), paths -> {
                String prompt = !apply ? "此条目涉及以下文件，点击查看 Diff。"
                        : pop ? "将恢复文件和暂存状态，成功后删除此 Stash 条目。"
                        : "将恢复文件和暂存状态，原条目仍保留。";
                String okText = !apply ? "关闭" : (pop ? "确认 Pop" : "确认恢复");
                var dialog = new CommitDiffDialog(project, root, "Stash " + item.oid().substring(0, 10),
                        prompt, item.oid(), true, paths, okText);
                if (!dialog.showAndGet() || !apply || !saveEditors()) return;
                runTask(pop ? "Pop Stash" : "恢复 Stash", () -> {
                    if (pop) {
                        popStash(root, session, item);
                        return "已恢复改动并删除该 Stash 条目。";
                    }
                    restore(root, session, item);
                    return "已恢复改动，原 Stash 条目已保留。";
                }, this::changed);
            });
        }

        private void dropSelectedStash() {
            var item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            if (Messages.showYesNoDialog(project, "确认永久删除该 Stash 条目？\n" + item.label(),
                    "确认删除 Stash", Messages.getWarningIcon()) != Messages.YES) return;
            runTask("删除 Stash", () -> {
                dropStash(root, session, item);
                return "已删除 Stash 条目。";
            }, this::changed);
        }

        private void checkoutRemote() {
            var session = page.session();
            var locals = page.items();
            runTask("读取远端分支", () -> loadRemoteBranches(root), remotes -> {
                var choice = BranchPicker.choose(project, session.branch(), locals, remotes, null, true);
                if (choice == null || !saveEditors()) return;
                var target = choice.source();
                String local = choice.localName();
                runTask("检出远端分支", () -> {
                    checkoutRemoteBranch(root, session, target, local.strip());
                    SwingUtilities.invokeLater(onSwitch);
                    return "已检出并切换到 " + local.strip();
                }, this::changed);
            });
        }

        private void renameSelectedBranch() {
            Item item = list.getSelectedValue();
            if (item == null) return;
            String name = Messages.showInputDialog(project, "将本地分支 " + item.label() + " 重命名为：",
                    "重命名分支", Messages.getQuestionIcon(), item.label(), null);
            if (name == null || name.isBlank() || name.strip().equals(item.label())) return;
            var session = page.session();
            runTask("重命名分支", () -> {
                renameLocalBranch(root, session, item, name.strip());
                return "已重命名为 " + name.strip();
            }, this::changed);
        }

        private void deleteSelectedBranch() {
            Item item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            String[] opts = {"安全删除 (-d)", "强制删除 (-D)", "取消"};
            int choice = Messages.showDialog(project, "删除本地分支 " + item.label() + " (" + item.oid().substring(0, 8) + ")？",
                    "删除本地分支", opts, 2, Messages.getWarningIcon());
            if (choice != 0 && choice != 1) return;
            runTask("删除分支", () -> {
                deleteLocalBranch(root, session, item, choice == 1);
                return "已删除本地分支 " + item.label();
            }, this::changed);
        }

        private void setUpstreamForBranch() {
            Item item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            runTask("读取远端分支", () -> loadRemoteBranches(root), remotes -> {
                if (remotes.isEmpty()) {
                    Messages.showInfoMessage(project, "无可用远端跟踪分支，请先执行 Fetch。", "设置上游");
                    return;
                }
                String[] labels = remotes.stream().map(Item::label).toArray(String[]::new);
                String picked = (String) JOptionPane.showInputDialog(list,
                        "为本地分支 " + item.label() + " 选择上游跟踪分支：", "设置上游",
                        JOptionPane.PLAIN_MESSAGE, null, labels, labels[0]);
                if (picked == null) return;
                runTask("设置上游", () -> {
                    setUpstream(root, session, item.label(), picked);
                    return item.label() + " 已跟踪 " + picked;
                }, this::changed);
            });
        }

        private void rebaseOntoSelected() {
            Item item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            if (item.label().equals(session.branch())) return;
            if (Messages.showYesNoDialog(project,
                    "确认将当前分支 " + session.branch() + " 变基 (rebase) 到 " + item.label() + "？",
                    "确认 Rebase", Messages.getWarningIcon()) != Messages.YES) return;
            if (!saveEditors()) return;
            runTask("Rebase", () -> rebaseOnto(root, session, item), conflicts -> {
                if (conflicts) {
                    Notifier.warn(project, "Rebase 出现冲突", "请在冲突面板或低 IO 工具窗口中解决后继续或中止 Rebase。");
                    new ConflictResolveDialog(project, root, session.branch()).show();
                } else {
                    changed("Rebase 到 " + item.label() + " 完成");
                }
            });
        }

        private void cherryPickSelected() {
            Item item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            if (Messages.showYesNoDialog(project, "确认 Cherry-pick 提交到当前分支 " + session.branch() + "？\n" + item.label(),
                    "确认 Cherry-pick", Messages.getQuestionIcon()) != Messages.YES) return;
            if (!saveEditors()) return;
            runTask("Cherry-pick", () -> cherryPick(root, session, item.oid()), conflicts -> {
                if (conflicts) {
                    Notifier.warn(project, "Cherry-pick 出现冲突", "请解决冲突后完成或中止。");
                    new ConflictResolveDialog(project, root, session.branch()).show();
                } else {
                    changed("Cherry-pick 完成");
                }
            });
        }

        private void revertSelected() {
            Item item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            if (Messages.showYesNoDialog(project, "确认创建一个反向提交以 Revert 以下提交？\n" + item.label(),
                    "确认 Revert 提交", Messages.getQuestionIcon()) != Messages.YES) return;
            if (!saveEditors()) return;
            runTask("Revert 提交", () -> revertCommit(root, session, item.oid()), conflicts -> {
                if (conflicts) {
                    Notifier.warn(project, "Revert 出现冲突", "请解决冲突后完成或中止。");
                    new ConflictResolveDialog(project, root, session.branch()).show();
                } else {
                    changed("Revert 提交完成");
                }
            });
        }

        private void resetSelected() {
            Item item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            ResetMode[] modes = ResetMode.values();
            ResetMode mode = (ResetMode) JOptionPane.showInputDialog(list,
                    "将当前分支 " + session.branch() + " 重置到 " + item.oid().substring(0, 8) + "：",
                    "Reset 分支", JOptionPane.WARNING_MESSAGE, null, modes, ResetMode.MIXED);
            if (mode == null) return;
            if (mode == ResetMode.HARD && Messages.showYesNoDialog(project,
                    "HARD Reset 将永久丢弃当前工作区与暂存区的全部未提交修改！确认继续？",
                    "高危确认：Hard Reset", Messages.getWarningIcon()) != Messages.YES) return;
            if (!saveEditors()) return;
            runTask("Reset " + mode.flag, () -> {
                resetToCommit(root, session, item.oid(), mode);
                return "已执行 git reset " + mode.flag + " " + item.oid().substring(0, 8);
            }, this::changed);
        }

        private void saveWork(boolean includeUntracked) {
            String note = Messages.showInputDialog(project,
                    includeUntracked ? "说明可留空，将包含未跟踪新文件 (-u)。" : "说明可留空，仅包含已跟踪文件。",
                    "保存到 Stash", Messages.getQuestionIcon());
            if (note == null || !saveEditors()) return;
            var session = page.session();
            if (includeUntracked) {
                runTask("保存 Stash (含未跟踪)", () -> {
                    save(root, session, null, note, true);
                    return "已保存到 Stash (含未跟踪文件)。";
                }, this::changed);
                return;
            }
            runTask("核对已跟踪改动", () -> reviewSave(root, session), approved -> {
                var paths = approved.files().stream().map(f -> f.status + "  "
                        + (f.oldPath == null ? f.path : f.oldPath + " → " + f.path)).toList();
                if (!new FileReviewDialog(project, "核对 Stash 清单",
                        "保存后将从工作区和暂存区移出以下改动。", paths, "确认保存").showAndGet() || !saveEditors()) return;
                runTask("保存 Stash", () -> {
                    save(root, session, approved, note, false);
                    return "已保存到 Stash。";
                }, this::changed);
            });
        }
    }
}
