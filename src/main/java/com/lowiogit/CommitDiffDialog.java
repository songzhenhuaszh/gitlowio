package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.*;
import java.awt.*;
import java.nio.file.Path;
import java.util.List;

/**
 * 提交 / Stash 文件清单与按需单文件 Diff 查看器（点击左侧文件才执行一次单文件 diff）。
 */
final class CommitDiffDialog extends DialogWrapper {

    private final Project project;
    private final Path root;
    private final String oid;
    private final boolean isStash;
    private final RepositoryOps.Item base;
    private final RepositoryOps.Item target;
    private final LatestSelection history = new LatestSelection(
            task -> ApplicationManager.getApplication().executeOnPooledThread(task));
    private final String prompt;
    private final List<String> paths;
    private final JBList<String> fileList = new JBList<>();
    private final JTextArea diffArea = new JTextArea();
    private final LatestSelection requests = new LatestSelection(
            task -> ApplicationManager.getApplication().executeOnPooledThread(task));

    CommitDiffDialog(Project project, Path root, String title, String prompt,
                     String oid, boolean isStash, List<String> paths, String okText) {
        this(project, root, title, prompt, oid, isStash, paths, okText, null, null);
    }

    static void compare(Project project, Path root, RepositoryOps.Item a, RepositoryOps.Item b, List<String> paths) {
        String prompt = a.label() + " [" + a.oid().substring(0, 10) + "] → "
                + b.label() + " [" + b.oid().substring(0, 10) + "]";
        new CommitDiffDialog(project, root, a.filePath() == null ? "分支对比" : "文件版本对比",
                prompt, b.oid(), false, paths, "关闭", a, b).show();
    }

    private CommitDiffDialog(Project project, Path root, String title, String prompt,
                     String oid, boolean isStash, List<String> paths, String okText,
                     RepositoryOps.Item base, RepositoryOps.Item target) {
        super(project, true);
        this.base = base;
        this.target = target;
        this.project = project;
        this.root = root;
        this.oid = oid;
        this.isStash = isStash;
        this.prompt = prompt;
        this.paths = List.copyOf(paths);
        setTitle(title);
        setOKButtonText(okText);
        setModal(!"关闭".equals(okText));
        init();
    }

    @Override
    protected Action[] createActions() {
        return "关闭".equals(getOKAction().getValue(Action.NAME))
                ? new Action[]{getCancelAction()}
                : new Action[]{getOKAction(), getCancelAction()};
    }

    @Override
    protected JComponent createCenterPanel() {
        JPanel rootPanel = new JPanel(new BorderLayout(8, 8));
        rootPanel.setPreferredSize(new Dimension(920, 520));
        rootPanel.add(new JLabel(prompt), BorderLayout.NORTH);

        DefaultListModel<String> model = new DefaultListModel<>();
        for (String p : paths) model.addElement(p);
        fileList.setModel(model);
        fileList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        fileList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                String path = fileList.getSelectedValue();
                if (path != null) loadDiff(path);
                else { requests.clear(); diffArea.setText(""); }
            }
        });

        diffArea.setEditable(false);
        diffArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        diffArea.setText(paths.isEmpty() ? "该条目没有文件差异。" : "点击左侧文件按需加载 Diff。");

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                new JBScrollPane(fileList), new JBScrollPane(diffArea));
        split.setDividerLocation(300);
        if (base != null && base.filePath() == null) {
            var views = new JTabbedPane();
            views.addTab("文件差异 (" + paths.size() + ")", split);
            var commits = new JPanel(new BorderLayout());
            var rows = new JBList<String>();
            var bar = new JPanel(new FlowLayout(FlowLayout.LEFT));
            var prev = new JButton("上一页");
            var next = new JButton("下一页");
            var label = new JLabel();
            bar.add(prev); bar.add(next); bar.add(label);
            commits.add(bar, BorderLayout.NORTH);
            commits.add(new JBScrollPane(rows), BorderLayout.CENTER);
            views.addTab("独有提交（< 基准 A，> 目标 B）", commits);
            class Pages {
                int start;
                boolean started;
                void load(int offset) {
                    started = true;
                    prev.setEnabled(false);
                    next.setEnabled(false);
                    label.setText("正在读取…");
                    history.submit(() -> RepositoryOps.compareCommits(root, base.oid(), oid, offset), values -> {
                        start = offset;
                        int n = Math.min(values.size(), RepositoryOps.PAGE);
                        rows.setListData(values.subList(0, n).toArray(String[]::new));
                        prev.setEnabled(offset > 0);
                        next.setEnabled(values.size() > n);
                        label.setText(n == 0 ? "没有独有提交" : "第 " + (offset / RepositoryOps.PAGE + 1) + " 页");
                    }, err -> { started = false; label.setText("加载失败，请切换标签重试。" + err); });
                }
            }
            var pages = new Pages();
            prev.addActionListener(e -> pages.load(pages.start - RepositoryOps.PAGE));
            next.addActionListener(e -> pages.load(pages.start + RepositoryOps.PAGE));
            views.addChangeListener(e -> { if (views.getSelectedIndex() == 1 && !pages.started) pages.load(0); });
            rootPanel.add(views, BorderLayout.CENTER);
        } else {
            rootPanel.add(split, BorderLayout.CENTER);
            if (base != null && !paths.isEmpty()) fileList.setSelectedIndex(0);
        }
        return rootPanel;
    }

    private void loadDiff(String path) {
        diffArea.setText("正在加载 " + path + " 的 Diff...");
        requests.submit(() -> base != null ? RepositoryOps.compareFile(root, base.oid(), oid,
                        base.filePath() == null ? path : base.filePath(), target.filePath() == null ? path : target.filePath())
                        : isStash ? RepositoryOps.stashFileDiff(root, oid, path)
                        : RepositoryOps.commitFileDiff(root, oid, path),
                text -> { if (!project.isDisposed()) DiffHighlight.apply(diffArea, text); },
                error -> { if (!project.isDisposed()) diffArea.setText("读取 Diff 失败: " + error); });
    }

    @Override protected void dispose() {
        requests.clear();
        history.clear();
        super.dispose();
    }
}
