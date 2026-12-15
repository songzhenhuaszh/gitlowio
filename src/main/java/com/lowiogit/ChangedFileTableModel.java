package com.lowiogit;

import javax.swing.table.AbstractTableModel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

import com.lowiogit.GitCliRunner.ChangedFile;

/** 勾选状态跨筛选保留。所有批量按钮只操作可见行。 */
final class ChangedFileTableModel extends AbstractTableModel {
    enum Group {
        ALL("全部"), WORKING("工作区"), STAGED("暂存区"), NEW("新文件");
        private final String label;
        Group(String label) { this.label = label; }
        @Override public String toString() { return label; }
        boolean matches(ChangedFile f) {
            return switch (this) {
                case ALL -> true;
                case NEW -> f.isUntracked();
                case WORKING -> f.isUntracked() || f.status.charAt(1) != '.';
                case STAGED -> !f.isUntracked() && !f.isConflict() && f.status.charAt(0) != '.';
            };
        }
    }
    private static final class Row {
        final ChangedFile file;
        final String path;
        final String search;
        boolean checked;
        Row(ChangedFile f, boolean checked) {
            file = f;
            this.checked = checked;
            path = f.oldPath == null ? f.path : f.oldPath + " → " + f.path;
            search = path.toLowerCase(Locale.ROOT);
        }
    }

    private final List<Row> rows = new ArrayList<>();
    private final List<Row> visible = new ArrayList<>();
    private final String[] cols = {"选", "状态", "文件路径", "变更列表"};
    private ChangeLists.Board board;
    private String listId = ChangeLists.DEFAULT;
    private java.util.Map<String, String> names = java.util.Map.of();
    private Group group = Group.ALL;
    private String query = "";
    private int checkedCount;
    int checkedCount() { return checkedCount; }

    void changeList(ChangeLists.Board next, String id, List<ChangedFile> updated) {
        if (board != next) {
            rows.clear();
            board = next;
        }
        listId = id;
        names = board.names();
        if (updated == null) filter(group, query);
        else setFiles(updated);
    }

    boolean multipleLists() { return names.size() > 1; }

    java.util.Map<String, Integer> listCounts() {
        var result = new HashMap<String, Integer>();
        for (Row row : rows) result.merge(board.owner(row.file.path), 1, Integer::sum);
        result.put(ChangeLists.ALL, rows.size());
        return result;
    }

    void setFiles(List<ChangedFile> files) {
        var previous = new HashMap<String, Boolean>();
        for (Row row : rows) previous.put(row.file.path, row.checked);
        boolean initial = rows.isEmpty();
        rows.clear();
        for (ChangedFile f : files) {
            boolean selected = previous.getOrDefault(f.path, initial && !f.isUntracked());
            rows.add(new Row(f, !f.isConflict() && selected));
        }
        filter(group, query);
    }

    void filter(Group group, String text) {
        this.group = group;
        query = text.strip().toLowerCase(Locale.ROOT).replace('\\', '/');
        visible.clear();
        checkedCount = 0;
        for (Row row : rows) {
            if (board != null && !ChangeLists.ALL.equals(listId) && !listId.equals(board.owner(row.file.path))) continue;
            if (!group.matches(row.file) || !row.search.contains(query)) continue;
            visible.add(row);
            if (row.checked) checkedCount++;
        }
        fireTableDataChanged();
    }

    List<ChangedFile> approvedIndex() {
        var result = getCheckedFiles().stream().filter(ChangedFile::staged).toList();
        if (result.isEmpty() || result.size() != rows.stream().filter(r -> r.file.staged()).count()) return List.of();
        return result;
    }

    List<ChangedFile> allFiles() { return rows.stream().map(r -> r.file).toList(); }
    ChangedFile at(int index) { return visible.get(index).file; }
    boolean hasConflicts() { return rows.stream().anyMatch(r -> r.file.isConflict()); }
    List<ChangedFile> getCheckedFiles() {
        return visible.stream().filter(r -> r.checked).map(r -> r.file).toList();
    }

    void setAllChecked(boolean checked) {
        checkedCount = 0;
        for (Row r : visible) {
            r.checked = checked && !r.file.isConflict();
            if (r.checked) checkedCount++;
        }
        if (!visible.isEmpty()) fireTableRowsUpdated(0, visible.size() - 1);
    }

    @Override public int getRowCount() { return visible.size(); }
    @Override public int getColumnCount() { return cols.length; }
    @Override public String getColumnName(int col) { return cols[col]; }
    @Override public Class<?> getColumnClass(int col) { return col == 0 ? Boolean.class : String.class; }
    @Override public boolean isCellEditable(int row, int col) { return col == 0 && !at(row).isConflict(); }
    @Override public Object getValueAt(int row, int col) {
        Row r = visible.get(row);
        if (col == 3) return board == null ? ChangeLists.DEFAULT_NAME : names.get(board.owner(r.file.path));
        return col == 0 ? r.checked : col == 1 ? r.file.status : r.path;
    }
    @Override public void setValueAt(Object value, int row, int col) {
        if (isCellEditable(row, col) && value instanceof Boolean checked) {
            if (visible.get(row).checked == checked) return;
            checkedCount += checked ? 1 : -1;
            visible.get(row).checked = checked;
            fireTableCellUpdated(row, col);
        }
    }
}
