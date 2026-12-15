package com.lowiogit;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.text.AbstractDocument;
import javax.swing.text.AttributeSet;
import javax.swing.text.BadLocationException;
import javax.swing.text.DocumentFilter;
import java.awt.*;
import java.util.Arrays;
import java.util.List;

/** Plain Swing documents for one conflict at a time. File IO and parsing run outside this dialog. */
final class LightMergeDialog extends DialogWrapper {
    private final ConflictText text;
    private final String[] choices;
    private final String leftTitle, rightTitle;
    private final JTextArea left = area(false), result = area(true), right = area(false);
    private final JTextArea before = area(false), after = area(false);
    private final JBLabel progress = new JBLabel(), state = new JBLabel();
    private final JButton previous = new JButton("上一处"), next = new JButton("下一处");
    private final JButton useBase = new JButton("采用基线");
    private int index;
    private boolean updating;
    private int totalChars;

    LightMergeDialog(Project project, String path, ConflictText text, boolean rebasing) {
        super(project, true);
        this.text = text;
        this.choices = new String[text.blocks.size()];
        leftTitle = rebasing ? "变基基线 · Ours" : "我方 · Yours";
        rightTitle = rebasing ? "重放提交 · Theirs" : "对方 · Theirs";
        setTitle("轻量合并  ·  " + path);
        setOKButtonText("保存并暂存");
        init();
        showBlock(0);
    }

    private static JTextArea area(boolean editable) {
        var field = new JTextArea();
        field.setEditable(editable);
        field.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
        field.setTabSize(4);
        field.setMargin(new Insets(6, 8, 6, 8));
        return field;
    }

    private JPanel column(String name, JTextArea area, JButton button) {
        JPanel panel = new JPanel(new BorderLayout(0, 6));
        JBLabel heading = new JBLabel(name);
        heading.setFont(heading.getFont().deriveFont(Font.BOLD));
        panel.add(heading, BorderLayout.NORTH);
        panel.add(new JBScrollPane(area), BorderLayout.CENTER);
        panel.add(button, BorderLayout.SOUTH);
        return panel;
    }

    @Override protected JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setPreferredSize(new Dimension(980, 430));
        JPanel top = new JPanel(new BorderLayout(0, 6));
        JPanel nav = new JPanel(new BorderLayout());
        nav.add(progress, BorderLayout.WEST);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        previous.addActionListener(e -> showBlock(index - 1));
        next.addActionListener(e -> showBlock(index + 1));
        buttons.add(previous);
        buttons.add(next);
        nav.add(buttons, BorderLayout.EAST);
        top.add(nav, BorderLayout.NORTH);
        top.add(new JBScrollPane(before), BorderLayout.CENTER);
        before.setRows(1);
        after.setRows(1);
        root.add(top, BorderLayout.NORTH);

        JPanel columns = new JPanel(new GridLayout(1, 3, 8, 0));
        JButton yours = new JButton("采用左侧"), theirs = new JButton("采用右侧"), both = new JButton("保留两侧（先左后右）");
        yours.addActionListener(e -> choose(block().ours()));
        theirs.addActionListener(e -> choose(block().theirs()));
        both.addActionListener(e -> choose(block().ours() + block().theirs()));
        columns.add(column(leftTitle, left, yours));
        columns.add(column("合并结果 · 可编辑", result, both));
        columns.add(column(rightTitle, right, theirs));
        root.add(columns, BorderLayout.CENTER);

        JPanel bottom = new JPanel(new BorderLayout(0, 8));
        bottom.add(new JBScrollPane(after), BorderLayout.NORTH);
        JPanel options = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        JButton empty = new JButton("此处留空"), clear = new JButton("撤销本处选择");
        empty.addActionListener(e -> choose(""));
        clear.addActionListener(e -> choose(null));
        useBase.addActionListener(e -> choose(block().base()));
        options.add(useBase);
        options.add(empty);
        options.add(clear);
        options.add(state);
        bottom.add(options, BorderLayout.CENTER);
        bottom.add(new JBLabel("上下各显示一行上下文。只替换冲突块，保留其余内容。处理全部冲突后可保存当前文件。"), BorderLayout.SOUTH);
        root.add(bottom, BorderLayout.SOUTH);
        ((AbstractDocument) result.getDocument()).setDocumentFilter(new DocumentFilter() {
            @Override public void replace(FilterBypass fb, int offset, int length, String value, AttributeSet attrs)
                    throws BadLocationException {
                int size = fb.getDocument().getLength() - length + (value == null ? 0 : value.length());
                if (!updating && (size > ConflictText.MAX_BLOCK_CHARS ||
                        totalChars - currentLength() + size > ConflictBlobs.MAX_BYTES)) {
                    state.setText("内容过长，未插入。");
                    return;
                }
                super.replace(fb, offset, length, value, attrs);
            }
            @Override public void insertString(FilterBypass fb, int offset, String value, AttributeSet attrs)
                    throws BadLocationException {
                replace(fb, offset, 0, value, attrs);
            }
        });
        result.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent e) {
                if (!updating) {
                    String value = result.getText();
                    remember(value.isEmpty() ? null : block().edited(value));
                }
            }
        });
        return root;
    }

    private ConflictText.Block block() { return text.blocks.get(index); }
    private int currentLength() { return choices[index] == null ? 0 : choices[index].length(); }

    private void remember(String choice) {
        totalChars -= currentLength();
        choices[index] = choice;
        totalChars += currentLength();
        int remaining = 0;
        for (String item : choices) if (item == null) remaining++;
        progress.setText("冲突 " + (index + 1) + " / " + choices.length + "    ·    第 " + block().line()
                + " 行    ·    待处理 " + remaining);
        state.setText(choice == null ? "请选择一侧或编辑中间栏" : choice.isEmpty() ? "本处将留空" : "本处已处理");
        setOKActionEnabled(remaining == 0);
    }

    private static void display(JTextArea area, String value) {
        area.setText(value == null ? "" : value.replace("\r\n", "\n"));
        area.setCaretPosition(0);
    }

    private void choose(String choice) {
        updating = true;
        try { display(result, choice); }
        finally { updating = false; }
        remember(choice);
    }

    private void showBlock(int i) {
        index = i;
        previous.setEnabled(i > 0);
        next.setEnabled(i + 1 < choices.length);
        useBase.setVisible(block().base() != null);
        display(before, text.context(i, true));
        display(after, text.context(i, false));
        display(left, block().ours());
        display(right, block().theirs());
        choose(choices[i]);
    }

    List<String> decisions() { return List.copyOf(Arrays.asList(choices)); }
}
