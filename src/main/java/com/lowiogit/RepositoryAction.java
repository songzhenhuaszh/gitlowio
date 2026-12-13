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
        new Panel(project, root, null).show();
    }

    static void history(Project project, Path root, String file) {
        new Panel(project, root, file).show();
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

        Panel(Project project, Path root, String file) {
            super(project, true);
            this.project = project;
            this.root = root;
            this.file = file;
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
                }
                case HISTORY -> {
                    button("上一页", () -> reload(offset - PAGE), offset > 0);
                    button("下一页", () -> reload(offset + PAGE), page.more());
                    button("查看提交文件", this::showFiles, true);
                }
                case STASH -> {
                    button("保存已跟踪改动…", this::saveWork, true);
                    button("查看文件", this::showFiles, true);
                    button("恢复并保留…", () -> showStash(true), true);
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
            Item item = create ? null : list.getSelectedValue();
            if (!create && item == null) return;
            String name = create ? Messages.showInputDialog(project, "从当前 HEAD 创建并切换到本地分支",
                    "新建分支", Messages.getQuestionIcon()) : item.label();
            if (name == null || name.isBlank()) return;
            var session = page.session();
            if (!create && Messages.showYesNoDialog(project, "从 " + session.branch() + " 切换到 " + name + "？",
                    "切换分支", Messages.getQuestionIcon()) != Messages.YES) return;
            if (!saveEditors()) return;
            runTask("切换分支", () -> {
                switchBranch(root, session, name, item);
                return name;
            }, branch -> changed("已切换到 " + branch));
        }

        private void showFiles() {
            if (mode() == Mode.STASH) { showStash(false); return; }
            var item = list.getSelectedValue();
            if (item == null) return;
            runTask("读取提交文件", () -> commitPaths(root, item.oid()), paths ->
                    new FileReviewDialog(project, "提交文件", "提交 " + item.oid(), paths, "关闭").show());
        }

        private void showStash(boolean apply) {
            var item = list.getSelectedValue();
            if (item == null) return;
            var session = page.session();
            runTask("读取 Stash 文件", () -> stashPaths(root, item.oid()), paths -> {
                var dialog = new FileReviewDialog(project, "Stash " + item.oid().substring(0, 10),
                        apply ? "将恢复文件和暂存状态，原条目仍保留。" : "此条目涉及以下文件。",
                        paths, apply ? "确认恢复" : "关闭");
                if (!dialog.showAndGet() || !apply || !saveEditors()) return;
                runTask("恢复 Stash", () -> {
                    restore(root, session, item);
                    return "已恢复改动，原 Stash 条目已保留。";
                }, this::changed);
            });
        }

        private void saveWork() {
            String note = Messages.showInputDialog(project, "说明可留空，不包含未跟踪文件。",
                    "保存到 Stash", Messages.getQuestionIcon());
            if (note == null || !saveEditors()) return;
            var session = page.session();
            runTask("核对已跟踪改动", () -> reviewSave(root, session), approved -> {
                var paths = approved.files().stream().map(f -> f.status + "  "
                        + (f.oldPath == null ? f.path : f.oldPath + " → " + f.path)).toList();
                if (!new FileReviewDialog(project, "核对 Stash 清单",
                        "保存后将从工作区和暂存区移出以下改动。", paths, "确认保存").showAndGet() || !saveEditors()) return;
                runTask("保存 Stash", () -> {
                    save(root, session, approved, note);
                    return "已保存到 Stash。";
                }, this::changed);
            });
        }
    }
}
