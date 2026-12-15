package com.lowiogit;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.DocumentAdapter;
import com.lowiogit.RepositoryOps.Item;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** A filter is never used as a Git argument. The choice retains its original reference and OID. */
final class BranchPicker extends DialogWrapper {
    record Selection(Item source, String localName) {}

    private final JTextField search = new JTextField();
    private final JComboBox<Item> choices = new JComboBox<>();
    private final JTextField localName = new JTextField();
    private final JLabel hint = new JLabel();
    private final List<Item> branches;
    private final String current;
    private final boolean remote;
    private final Set<String> locals;

    static Selection choose(Project project, String current, Collection<Item> locals, List<Item> branches,
                            Item selected, boolean remote) {
        if (branches.isEmpty()) {
            Notifier.warn(project, "没有可选分支", remote ? "请先 Fetch，再选择远端跟踪分支。" : "请先创建本地分支。");
            return null;
        }
        var picker = new BranchPicker(project, current, locals, branches, selected, remote);
        if (!picker.showAndGet()) return null;
        var item = (Item) picker.choices.getSelectedItem();
        return new Selection(item, remote ? picker.localName.getText().strip() : item.label());
    }

    private BranchPicker(Project project, String current, Collection<Item> locals, List<Item> branches,
                         Item selected, boolean remote) {
        super(project, true);
        this.current = current;
        this.remote = remote;
        this.branches = branches;
        this.locals = locals.stream().map(Item::label).collect(Collectors.toSet());
        setTitle(remote ? "检出远端分支" : "切换本地分支");
        setOKButtonText(remote ? "创建并切换" : "切换");
        init();
        filter(selected);
    }

    @Override protected JComponent createCenterPanel() {
        var panel = new JPanel(new BorderLayout(6, 10));
        panel.setPreferredSize(new Dimension(480, remote ? 244 : 182));
        panel.add(new JLabel("当前分支    " + current), BorderLayout.NORTH);
        var fields = new JPanel(new GridLayout(0, 1, 0, 3));
        fields.add(new JLabel("搜索分支（可选）"));
        fields.add(search);
        fields.add(new JLabel(remote ? "远端跟踪分支（使用上次 Fetch 的结果）" : "目标本地分支"));
        var renderer = new DefaultListCellRenderer();
        renderer.putClientProperty("html.disable", true);
        choices.setRenderer(renderer);
        choices.setMaximumRowCount(12);
        choices.setPrototypeDisplayValue(new Item("", "origin/feature/example"));
        fields.add(choices);
        if (remote) {
            fields.add(new JLabel("新本地分支名（自动填写，可修改）"));
            fields.add(localName);
        }
        panel.add(fields, BorderLayout.CENTER);
        panel.add(hint, BorderLayout.SOUTH);
        choices.addActionListener(e -> selectionChanged());
        search.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent e) { filter((Item) choices.getSelectedItem()); }
        });
        localName.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent e) { validateChoice(); }
        });
        return panel;
    }

    @Override public JComponent getPreferredFocusedComponent() { return search; }

    static List<Item> matches(List<Item> items, String search) {
        String term = search.strip().toLowerCase(Locale.ROOT);
        if (term.isEmpty()) return items;
        return items.stream().filter(i -> i.label().toLowerCase(Locale.ROOT).contains(term)).toList();
    }

    static String suggested(String remote) {
        return remote.substring(remote.indexOf('/') + 1);
    }

    private void filter(Item previous) {
        var result = matches(branches, search.getText());
        var model = new DefaultComboBoxModel<>(result.toArray(Item[]::new));
        if (previous != null && result.contains(previous)) model.setSelectedItem(previous);
        else if (result.size() > 1 && search.getText().isBlank()) model.setSelectedItem(null);
        choices.setModel(model);
        selectionChanged();
    }

    private Item last;
    private void selectionChanged() {
        var item = (Item) choices.getSelectedItem();
        if (remote && item != last) localName.setText(item == null ? "" : suggested(item.label()));
        last = item;
        validateChoice();
    }

    private void validateChoice() {
        var item = (Item) choices.getSelectedItem();
        String name = localName.getText().strip();
        String problem = null;
        if (item == null) problem = choices.getItemCount() == 0 ? "没有匹配的分支" : "请从下拉框选择分支";
        else if (!remote && current.equals(item.label())) problem = "已经在此分支上";
        else if (remote && name.isEmpty()) problem = "请输入新本地分支名";
        else if (remote && locals.contains(name)) problem = "本地同名分支已存在，请切换本地分支或修改名称。";
        hint.setText(problem == null ? "目标提交    " + item.oid().substring(0, 8) : problem);
        setOKActionEnabled(problem == null);
    }
}
