package com.lowiogit;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * 仿 IDEA 原生 Git → Merge 弹窗的低 IO 合并分支界面：
 * - 顶部显示目标仓库与当前分支，支持实时搜索本地/远端分支（纯内存过滤，0 进程）；
 * - 支持 IDEA 常用合并选项：--no-ff、--ff-only、--squash、--no-commit 及自定义提交说明 -m。
 */
final class MergeBranchDialog extends DialogWrapper {

    private record Entry(String key, GitCliRunner.BranchTip tip) {
        boolean isLocal() {
            return tip.ref().startsWith("refs/heads/");
        }

        @Override
        public String toString() {
            String tag = isLocal() ? "[Local]   " : "[Remote]  ";
            String shortOid = tip.oid().length() >= 8 ? tip.oid().substring(0, 8) : tip.oid();
            return tag + key + "   (" + shortOid + ")";
        }
    }

    private final Path repoRoot;
    private final String currentBranch;
    private final Map<String, GitCliRunner.BranchTip> allBranches;

    private final JTextField searchField = new JTextField();
    private final DefaultListModel<Entry> listModel = new DefaultListModel<>();
    private final JBList<Entry> branchList = new JBList<>(listModel);
    private final JCheckBox noFfBox = new JCheckBox("--no-ff（始终创建合并提交）");
    private final JCheckBox ffOnlyBox = new JCheckBox("--ff-only（仅快进合并）");
    private final JCheckBox squashBox = new JCheckBox("--squash（压缩为暂存改动，不自动提交）");
    private final JCheckBox noCommitBox = new JCheckBox("--no-commit（合并后暂不提交）");
    private final JTextField messageField = new JTextField();
    private final JBLabel previewCmd = new JBLabel();

    MergeBranchDialog(Project project, Path repoRoot, String currentBranch, Map<String, GitCliRunner.BranchTip> branches) {
        super(project, true);
        this.repoRoot = repoRoot;
        this.currentBranch = currentBranch;
        this.allBranches = branches;
        setTitle("Merge into " + currentBranch + "  (低 IO Git)");
        setOKButtonText("Merge");
        init();
        refilter();
        updateCommandPreview();
    }

    GitCliRunner.BranchTip selectedBranch() {
        Entry entry = branchList.getSelectedValue();
        return entry == null ? null : entry.tip();
    }

    GitCliRunner.MergeOptions selectedOptions() {
        return new GitCliRunner.MergeOptions(
                noFfBox.isSelected(),
                ffOnlyBox.isSelected(),
                squashBox.isSelected(),
                noCommitBox.isSelected(),
                messageField.getText() == null ? "" : messageField.getText().trim()
        );
    }

    @Override
    protected JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(8, 10));
        root.setPreferredSize(new Dimension(620, 440));

        JPanel header = new JPanel(new BorderLayout(6, 6));
        JBLabel targetLabel = new JBLabel("仓库: " + repoRoot.getFileName() + "   |   Merge into:  " + currentBranch);
        targetLabel.setFont(targetLabel.getFont().deriveFont(Font.BOLD));
        header.add(targetLabel, BorderLayout.NORTH);

        JPanel searchBar = new JPanel(new BorderLayout(6, 0));
        searchBar.add(new JBLabel("分支搜索:"), BorderLayout.WEST);
        searchField.setToolTipText("输入分支名关键字实时筛选本地和远端分支");
        searchBar.add(searchField, BorderLayout.CENTER);
        header.add(searchBar, BorderLayout.SOUTH);
        root.add(header, BorderLayout.NORTH);

        branchList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        branchList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        branchList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) updateCommandPreview();
        });
        branchList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && branchList.getSelectedValue() != null) {
                    doOKAction();
                }
            }
        });
        root.add(new JBScrollPane(branchList), BorderLayout.CENTER);

        JPanel optionsPanel = new JPanel();
        optionsPanel.setLayout(new BoxLayout(optionsPanel, BoxLayout.Y_AXIS));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        row1.add(noFfBox);
        row1.add(ffOnlyBox);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        row2.add(squashBox);
        row2.add(noCommitBox);

        JPanel msgRow = new JPanel(new BorderLayout(6, 0));
        msgRow.add(new JBLabel("提交说明 (-m，可留空):"), BorderLayout.WEST);
        msgRow.add(messageField, BorderLayout.CENTER);

        previewCmd.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));

        optionsPanel.add(row1);
        optionsPanel.add(row2);
        optionsPanel.add(Box.createVerticalStrut(4));
        optionsPanel.add(msgRow);
        optionsPanel.add(Box.createVerticalStrut(6));
        optionsPanel.add(previewCmd);
        root.add(optionsPanel, BorderLayout.SOUTH);

        noFfBox.addActionListener(e -> {
            if (noFfBox.isSelected()) {
                ffOnlyBox.setSelected(false);
                squashBox.setSelected(false);
            }
            updateCommandPreview();
        });
        ffOnlyBox.addActionListener(e -> {
            if (ffOnlyBox.isSelected()) {
                noFfBox.setSelected(false);
                squashBox.setSelected(false);
            }
            updateCommandPreview();
        });
        squashBox.addActionListener(e -> {
            if (squashBox.isSelected()) {
                noFfBox.setSelected(false);
                ffOnlyBox.setSelected(false);
            }
            updateCommandPreview();
        });
        noCommitBox.addActionListener(e -> updateCommandPreview());
        messageField.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent e) { updateCommandPreview(); }
        });
        searchField.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent e) { refilter(); }
        });

        return root;
    }

    @Override
    public JComponent getPreferredFocusedComponent() {
        return searchField;
    }

    private void refilter() {
        String term = searchField.getText() == null ? "" : searchField.getText().strip().toLowerCase(Locale.ROOT);
        listModel.clear();
        for (var entry : allBranches.entrySet()) {
            if (term.isEmpty() || entry.getKey().toLowerCase(Locale.ROOT).contains(term)) {
                listModel.addElement(new Entry(entry.getKey(), entry.getValue()));
            }
        }
        if (!listModel.isEmpty()) branchList.setSelectedIndex(0);
        updateCommandPreview();
    }

    private void updateCommandPreview() {
        boolean allowMsg = !squashBox.isSelected() && !noCommitBox.isSelected();
        messageField.setEnabled(allowMsg);
        Entry entry = branchList.getSelectedValue();
        setOKActionEnabled(entry != null);
        StringBuilder cmd = new StringBuilder("git merge");
        if (squashBox.isSelected()) cmd.append(" --squash");
        else {
            if (noFfBox.isSelected()) cmd.append(" --no-ff");
            if (ffOnlyBox.isSelected()) cmd.append(" --ff-only");
            if (noCommitBox.isSelected()) cmd.append(" --no-commit");
            else if (!messageField.getText().isBlank()) cmd.append(" -m \"...\"");
            else cmd.append(" --no-edit");
        }
        if (entry != null) cmd.append(' ').append(entry.key());
        previewCmd.setText("执行命令: " + cmd);
    }
}
