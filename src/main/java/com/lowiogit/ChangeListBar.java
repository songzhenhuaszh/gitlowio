package com.lowiogit;

import com.intellij.openapi.ui.Messages;
import com.intellij.ui.components.JBLabel;
import com.lowiogit.GitCliRunner.ChangedFile;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.lowiogit.ChangeLists.*;

/** Shared by the tool window and quick commit. Highlighted rows and commit checkboxes are independent. */
final class ChangeListBar extends JPanel {
    private record Item(String id, String name, int count) {
        @Override public String toString() { return name + "  (" + count + ")"; }
    }

    private final JComboBox<Item> selector = new JComboBox<>();
    private final JButton create = new JButton("新建…");
    private final JButton move = new JButton("移动 ▾");
    private final JButton manage = new JButton("管理 ▾");
    private final ChangedFileTableModel model;
    private final JTable table;
    private final JTextArea message;
    private final JCheckBox amend;
    private final Runnable resetPreview;
    private final Runnable listener = this::boardChanged;
    private Board board;
    private String selected = DEFAULT;
    private CommitDrafts.Key draft;
    private boolean updating, busy, pending;
    private final javax.swing.table.TableColumn listColumn;

    ChangeListBar(JTable table, JTextArea message, JCheckBox amend, Runnable resetPreview) {
        super(new BorderLayout(4, 0));
        this.table = table;
        this.message = message;
        this.amend = amend;
        this.resetPreview = resetPreview;
        model = (ChangedFileTableModel) table.getModel();
        listColumn = table.getColumnModel().getColumn(3);
        listColumn.setPreferredWidth(90);
        listColumn.setMaxWidth(130);
        table.removeColumn(listColumn);
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        add(new JBLabel("变更列表"), BorderLayout.WEST);
        selector.setPrototypeDisplayValue(new Item("", "默认列表", 99));
        selector.setToolTipText("按工作树和分支保存在本机。未分配的改动进入默认列表。");
        selector.addActionListener(e -> {
            if (!updating && !busy && selector.getSelectedItem() instanceof Item item) switchTo(item.id());
        });
        add(selector, BorderLayout.CENTER);
        var actions = new JPanel(new GridLayout(1, 3, 2, 0));
        for (var button : List.of(create, move, manage)) actions.add(button);
        create.setToolTipText("新建空列表。要同时分配文件，请用移动菜单。");
        create.addActionListener(e -> createList(List.of()));
        move.setToolTipText("移动高亮行或可见勾选项。Ctrl+Shift+M 移动高亮行。");
        move.addActionListener(e -> {
            var menu = new JPopupMenu();
            var rows = highlighted();
            var checked = model.getCheckedFiles();
            addTargets(menu, rows, "移动高亮行");
            menu.addSeparator();
            var submenu = new JMenu("移动勾选项 (" + checked.size() + ")");
            submenu.setEnabled(!checked.isEmpty());
            addTargets(submenu.getPopupMenu(), checked, "仅可见勾选项");
            menu.add(submenu);
            menu.show(move, 0, move.getHeight());
        });
        manage.addActionListener(e -> {
            var menu = new JPopupMenu();
            action(menu, "重命名当前列表…", this::rename);
            action(menu, "删除列表，文件归回默认列表…", this::removeList);
            menu.show(manage, 0, manage.getHeight());
        });
        add(actions, BorderLayout.EAST);
        table.addMouseListener(new MouseAdapter() {
            private void showMenu(MouseEvent e) {
                if (!e.isPopupTrigger() || !move.isEnabled()) return;
                int row = table.rowAtPoint(e.getPoint());
                if (row < 0) return;
                if (!table.isRowSelected(row)) table.setRowSelectionInterval(row, row);
                targetsAt(e.getX(), e.getY());
            }
            @Override public void mousePressed(MouseEvent e) { showMenu(e); }
            @Override public void mouseReleased(MouseEvent e) { showMenu(e); }
        });
        table.getInputMap().put(KeyStroke.getKeyStroke("ctrl shift M"), "moveToList");
        table.getActionMap().put("moveToList", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) {
                if (move.isEnabled() && table.getSelectedRow() >= 0) {
                    Rectangle cell = table.getCellRect(table.getSelectedRow(), 1, true);
                    targetsAt(cell.x, cell.y + cell.height);
                }
            }
        });
        busy(true);
    }

    private void targetsAt(int x, int y) {
        var menu = new JPopupMenu();
        addTargets(menu, highlighted(), "移动高亮行");
        menu.show(table, x, y);
    }

    private List<ChangedFile> highlighted() {
        return Arrays.stream(table.getSelectedRows()).map(table::convertRowIndexToModel).mapToObj(model::at).toList();
    }

    private void action(JPopupMenu menu, String label, Runnable task) {
        var item = new JMenuItem(label);
        item.addActionListener(e -> {
            if (busy || board == null) return;
            try { task.run(); }
            catch (IllegalArgumentException invalid) { Messages.showErrorDialog(this, invalid.getMessage(), "变更列表"); }
        });
        menu.add(item);
    }

    private void addTargets(JPopupMenu menu, List<ChangedFile> files, String label) {
        menu.add(new JMenuItem(label + " (" + files.size() + ")")).setEnabled(false);
        if (files.isEmpty()) return;
        action(menu, "新建列表并移入…", () -> createList(files));
        board.names().forEach((id, name) -> {
            if (!id.equals(selected)) action(menu, "移到  " + name, () -> {
                updating = true;
                try { board.move(files, id); }
                finally { updating = false; }
                switchTo(id);
            });
        });
    }

    private void createList(List<ChangedFile> files) {
        String name = Messages.showInputDialog(this, files.isEmpty() ? "新列表名称" : "将 " + files.size() + " 个文件移入新列表",
                "新建变更列表", null);
        if (name == null) return;
        String id;
        updating = true;
        try { id = board.create(name, files); }
        catch (IllegalArgumentException invalid) { Messages.showErrorDialog(this, invalid.getMessage(), "变更列表"); return; }
        finally { updating = false; }
        switchTo(id);
    }

    private void rename() {
        String name = Messages.showInputDialog(this, "输入新名称", "重命名变更列表", null,
                board.names().get(selected), null);
        if (name != null) board.rename(selected, name);
    }

    private void removeList() {
        String id = selected;
        if (Messages.showYesNoDialog(this, "删除列表「" + board.names().get(id)
                + "」？其中的文件将回到默认列表，工作区和暂存区保持不变。",
                "删除变更列表", Messages.getQuestionIcon()) == Messages.YES) board.remove(id);
    }

    private void switchTo(String id) {
        long start = System.nanoTime();
        if (!board.names().containsKey(id) && !ALL.equals(id)) id = DEFAULT;
        selected = id;
        board.activate(id);
        rebuild(null);
        GitActivity.memory("LIST", "list-switch", System.nanoTime() - start, "visible=" + model.getRowCount());
    }

    void busy(boolean value) {
        busy = value;
        if (!busy && pending) boardChanged();
        boolean ready = !busy && board != null;
        selector.setEnabled(ready);
        create.setEnabled(ready);
        move.setEnabled(ready);
        manage.setEnabled(ready && !DEFAULT.equals(selected) && !ALL.equals(selected));
    }

    void display(Path root, GitCliRunner.Status status, boolean includeNew) {
        var next = ChangeLists.instance().board(root, status.branch());
        if (board != null) board.detach(listener);
        if (board != next) {
            board = next;
            selected = board.active();
        }
        board.reconcile(status.files(), includeNew);
        board.listen(listener);
        rebuild(status.files());
    }

    private void boardChanged() {
        if (updating) return;
        pending = busy;
        if (!busy) rebuild(null);
    }

    private void rebuild(List<ChangedFile> updated) {
        long start = System.nanoTime();
        Map<String, String> names = board.names();
        if (!names.containsKey(selected) && !ALL.equals(selected)) selected = DEFAULT;
        var key = new CommitDrafts.Key(board.scope.root(), board.scope.branch(), selected);
        if (!key.equals(draft)) {
            if (draft != null) CommitDrafts.save(draft, message.getText());
            if (draft != null || message.getText().isEmpty()) message.setText(CommitDrafts.restore(key));
            amend.setSelected(false);
            draft = key;
        }
        resetPreview.run();
        model.changeList(board, selected, updated);
        var counts = model.listCounts();
        boolean showColumn = ALL.equals(selected);
        if (showColumn && table.getColumnCount() == 3) table.addColumn(listColumn);
        if (!showColumn && table.getColumnCount() == 4) table.removeColumn(listColumn);
        updating = true;
        try {
            var items = new DefaultComboBoxModel<Item>();
            names.forEach((id, name) -> items.addElement(new Item(id, name, counts.getOrDefault(id, 0))));
            items.addElement(new Item(ALL, ALL_NAME, counts.get(ALL)));
            selector.setModel(items);
            for (int i = 0; i < items.getSize(); i++) if (items.getElementAt(i).id().equals(selected)) {
                selector.setSelectedIndex(i);
                break;
            }
        } finally { updating = false; }
        busy(busy);
        GitActivity.memory("LIST", "list-refresh", System.nanoTime() - start, "visible=" + model.getRowCount());
    }

    boolean confirmMixed(List<ChangedFile> files) {
        if (board == null || files.isEmpty()) return true;
        if (!ALL.equals(selected)) return files.stream().allMatch(f -> selected.equals(board.owner(f.path)));
        if (files.stream().map(f -> board.owner(f.path)).distinct().limit(2).count() < 2) return true;
        return Messages.showYesNoDialog(this, "勾选了多个变更列表的文件，共 " + files.size()
                + " 项。确认合并为一次提交？", "跨列表提交", Messages.getQuestionIcon()) == Messages.YES;
    }

    Runnable onSubmitted(List<ChangedFile> files, boolean indexOnly) {
        Board original = board;
        CommitDrafts.Key key = draft;
        String text = message.getText();
        return () -> {
            CommitDrafts.submitted(key, text);
            if (Objects.equals(key, draft) && message.getText().equals(text)) message.setText("");
            original.submitted(files, indexOnly);
        };
    }

    void close() {
        if (board != null) board.detach(listener);
        if (draft != null) CommitDrafts.save(draft, message.getText());
    }
}
