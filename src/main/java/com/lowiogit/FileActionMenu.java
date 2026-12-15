package com.lowiogit;

import javax.swing.JButton;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;

/** 文件操作菜单不额外占用表格高度。危险操作仍由各自的确认窗口复核。 */
final class FileActionMenu extends JButton {
    private final JPopupMenu menu = new JPopupMenu();

    FileActionMenu() {
        super("更多 ▾");
        setToolTipText("其他文件操作");
        addActionListener(e -> menu.show(this, 0, -menu.getPreferredSize().height));
    }

    void item(String label, Runnable action) {
        var item = new JMenuItem(label);
        item.addActionListener(e -> { if (isEnabled()) action.run(); });
        menu.add(item);
    }

    void separator() { menu.addSeparator(); }
}
