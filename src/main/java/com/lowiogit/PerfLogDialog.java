package com.lowiogit;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;

/**
 * 耗时监控日志窗口：实时查看每条 Git 命令、复合操作（pull/commit/push/fetch）、
 * 编辑器保存（editor-save）以及 IDEA 同步各阶段（ide-sync-vfs/dirty/repo/total）的毫秒级耗时。
 */
final class PerfLogDialog extends DialogWrapper {

    private final Project project;
    private final JTextArea logArea = new JTextArea();

    PerfLogDialog(Project project) {
        super(project, true);
        this.project = project;
        setTitle("Low-IO Git 耗时监控");
        setModal(false);
        init();
        refresh();
    }

    @Override
    protected Action[] createActions() {
        return new Action[]{getCancelAction()};
    }

    @Override
    protected JComponent createCenterPanel() {
        return createLogPanel(project, logArea, this::refresh);
    }

    private void refresh() {
        logArea.setText(GitActivity.formatLogText());
        logArea.setCaretPosition(0);
    }

    static JPanel createLogPanel(Project project, JTextArea area, Runnable onRefresh) {
        JPanel root = new JPanel(new BorderLayout(6, 6));
        root.setPreferredSize(new Dimension(920, 520));

        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        JButton refreshBtn = new JButton("刷新日志");
        JButton summary = new JButton("会话统计");
        summary.addActionListener(e -> {
            area.setText(GitActivity.report());
            area.setCaretPosition(0);
        });
        JButton copyBtn = new JButton("复制全部日志");
        JButton clearBtn = new JButton("清空明细");
        refreshBtn.addActionListener(e -> onRefresh.run());
        copyBtn.addActionListener(e -> {
            String text = GitActivity.formatLogText();
            area.setText(text);
            area.setCaretPosition(0);
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
                Notifier.info(project, "已复制耗时日志", "可直接粘贴用于排查慢操作。");
            } catch (Throwable ignored) {
            }
        });
        clearBtn.addActionListener(e -> {
            GitActivity.clearEvents();
            onRefresh.run();
        });
        bar.add(refreshBtn);
        bar.add(summary);
        bar.add(copyBtn);
        bar.add(clearBtn);
        bar.add(new JLabel("DIFF 和 LIST 仅保存在内存中，不记录路径、代码或列表名称。"));
        root.add(bar, BorderLayout.NORTH);

        area.setEditable(false);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        root.add(new JBScrollPane(area), BorderLayout.CENTER);
        return root;
    }
}
