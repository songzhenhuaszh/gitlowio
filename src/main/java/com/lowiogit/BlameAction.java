package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.table.JBTable;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.List;

/**
 * 低 IO Git Blame / 逐行追溯（按页 git blame -L --line-porcelain，双击任意行可查看对应提交的 Diff）。
 */
public final class BlameAction extends AnAction implements DumbAware {

    @Override
    public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(AnActionEvent e) {
        VirtualFile vf = e.getData(CommonDataKeys.VIRTUAL_FILE);
        e.getPresentation().setEnabledAndVisible(e.getProject() != null && vf != null && !vf.isDirectory() && vf.isInLocalFileSystem());
    }

    @Override
    public void actionPerformed(AnActionEvent e) {
        Project project = e.getProject();
        VirtualFile vf = e.getData(CommonDataKeys.VIRTUAL_FILE);
        if (project == null || vf == null || vf.isDirectory() || !vf.isInLocalFileSystem()) return;
        Path filePath = Path.of(vf.getPath()).toAbsolutePath().normalize();
        new Task.Backgroundable(project, "低 IO 读取文件 Blame...", false) {
            private Path root;
            private String rel;
            private RepositoryOps.BlamePage page;
            private String error;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    root = GitCliRunner.findGitRepoRoot(filePath);
                    rel = root.relativize(filePath).toString().replace('\\', '/');
                    page = RepositoryOps.blamePage(root, rel, 1, null);
                } catch (Throwable t) {
                    error = t.getMessage() == null ? t.toString() : t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (project.isDisposed()) return;
                if (error != null) {
                    Notifier.error(project, "读取 Blame 失败", error);
                } else {
                    new BlameDialog(project, root, rel, page).show();
                }
            }
        }.queue();
    }

    private static final class BlameDialog extends DialogWrapper {
        private final Project project;
        private final Path root;
        private final String relPath;
        private RepositoryOps.BlamePage page;
        private final JButton prev = new JButton("上一页");
        private final JButton next = new JButton("下一页");
        private final JLabel range = new JLabel();
        private final JBTable table;

        BlameDialog(Project project, Path root, String relPath, RepositoryOps.BlamePage page) {
            super(project, true);
            this.project = project;
            this.root = root;
            this.relPath = relPath;
            this.page = page;
            this.table = new JBTable(new BlameTableModel(page.lines()));
            setTitle("Low-IO Git Blame  ·  " + relPath);
            updateRange();
            setModal(false);
            init();
        }

        @Override
        protected Action[] createActions() {
            return new Action[]{getCancelAction()};
        }

        @Override
        protected JComponent createCenterPanel() {
            JPanel panel = new JPanel(new BorderLayout(6, 6));
            panel.setPreferredSize(new Dimension(1020, 580));
            table.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
            table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            table.getColumnModel().getColumn(0).setMaxWidth(55);
            table.getColumnModel().getColumn(1).setMaxWidth(80);
            table.getColumnModel().getColumn(2).setPreferredWidth(110);
            table.getColumnModel().getColumn(2).setMaxWidth(150);
            table.getColumnModel().getColumn(3).setMaxWidth(95);
            table.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() == 2) openCommitForSelected();
                }
            });
            panel.add(new JBScrollPane(table), BorderLayout.CENTER);
            JButton openBtn = new JButton("查看选中行所属提交的文件与 Diff");
            openBtn.addActionListener(e -> openCommitForSelected());
            JPanel bottom = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
            prev.addActionListener(e -> loadPage(page.start() - RepositoryOps.BLAME_PAGE));
            next.addActionListener(e -> loadPage(page.start() + RepositoryOps.BLAME_PAGE));
            bottom.add(prev);
            bottom.add(next);
            bottom.add(range);
            bottom.add(openBtn);
            panel.add(bottom, BorderLayout.SOUTH);
            return panel;
        }

        private void updateRange() {
            prev.setEnabled(page.start() > 1);
            next.setEnabled(page.more());
            range.setText(page.lines().isEmpty() ? "空文件" : "第 " + page.start() + "–"
                    + (page.start() + page.lines().size() - 1) + " 行" + (page.more() ? "" : "（末页）"));
        }

        private void loadPage(int start) {
            var old = page;
            prev.setEnabled(false);
            next.setEnabled(false);
            range.setText("读取中…");
            new Task.Backgroundable(project, "读取 Blame", false) {
                RepositoryOps.BlamePage loaded;
                String error;
                @Override public void run(ProgressIndicator indicator) {
                    try { loaded = RepositoryOps.blamePage(root, relPath, start, old); }
                    catch (Exception ex) { error = ex.toString(); }
                }
                @Override public void onSuccess() {
                    if (project.isDisposed() || BlameDialog.this.isDisposed()) return;
                    if (loaded == null) Notifier.error(project, "读取 Blame 失败", error);
                    else {
                        page = loaded;
                        table.clearSelection();
                        ((BlameTableModel) table.getModel()).replace(page.lines());
                        table.scrollRectToVisible(table.getCellRect(0, 0, true));
                    }
                    updateRange();
                }
            }.queue();
        }

        private void openCommitForSelected() {
            var lines = page.lines();
            int row = table.getSelectedRow();
            if (row < 0 || row >= lines.size()) return;
            String oid = lines.get(row).oid();
            if (oid.isEmpty() || oid.matches("0+")) {
                Notifier.warn(project, "未提交行", "该行尚未提交到 Git 历史。");
                return;
            }
            new Task.Backgroundable(project, "读取提交文件清单", false) {
                private List<String> paths;
                private String error;
                @Override public void run(ProgressIndicator indicator) {
                    try { paths = RepositoryOps.commitPaths(root, oid); }
                    catch (Throwable t) { error = t.getMessage(); }
                }
                @Override public void onSuccess() {
                    if (project.isDisposed()) return;
                    if (error != null) Notifier.error(project, "读取提交失败", error);
                    else new CommitDiffDialog(project, root, "提交 " + oid.substring(0, 8),
                            "提交 " + oid, oid, false, paths, "关闭").show();
                }
            }.queue();
        }
    }

    private static final class BlameTableModel extends AbstractTableModel {
        private static final String[] COLS = {"行号", "提交", "作者", "日期", "代码"};
        private List<RepositoryOps.BlameLine> lines;
        void replace(List<RepositoryOps.BlameLine> values) {
            lines = values;
            fireTableDataChanged();
        }

        BlameTableModel(List<RepositoryOps.BlameLine> lines) {
            this.lines = lines;
        }

        @Override public int getRowCount() { return lines.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int column) { return COLS[column]; }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            var l = lines.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> l.lineNo();
                case 1 -> l.oid().length() >= 8 ? l.oid().substring(0, 8) : l.oid();
                case 2 -> l.author();
                case 3 -> l.date();
                case 4 -> l.code();
                default -> "";
            };
        }
    }
}
