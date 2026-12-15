package com.lowiogit;

import com.intellij.ui.JBColor;

import javax.swing.JTextArea;
import javax.swing.text.DefaultHighlighter;

/** 轻量统一 Diff 语法高亮（最多着色前 800 行变化，避免大文件卡顿）。 */
final class DiffHighlight {

    private DiffHighlight() {
    }

    static void apply(JTextArea area, String text) {
        var highlighter = area.getHighlighter();
        highlighter.removeAllHighlights();
        String safe = text == null ? "" : text;
        area.setText(safe);
        area.setCaretPosition(0);
        if (!safe.startsWith("diff ") && !safe.startsWith("@@ ")) return;
        var added = new DefaultHighlighter.DefaultHighlightPainter(new JBColor(0xd9f4df, 0x244635));
        var removed = new DefaultHighlighter.DefaultHighlightPainter(new JBColor(0xfbe1e2, 0x532d35));
        var hunk = new DefaultHighlighter.DefaultHighlightPainter(new JBColor(0xdeecfb, 0x26384d));
        int colored = 0;
        for (int start = 0; start < safe.length() && colored < 800; ) {
            int end = safe.indexOf('\n', start);
            if (end < 0) end = safe.length();
            char sign = start < safe.length() ? safe.charAt(start) : 0;
            DefaultHighlighter.DefaultHighlightPainter painter = null;
            if (safe.startsWith("@@ ", start)) {
                painter = hunk;
            } else if ((sign == '+' || sign == '-') && !safe.startsWith("+++ ", start) && !safe.startsWith("--- ", start)) {
                painter = sign == '+' ? added : removed;
            }
            if (painter != null) {
                try {
                    highlighter.addHighlight(start, end, painter);
                    colored++;
                } catch (javax.swing.text.BadLocationException ignored) {
                    break;
                }
            }
            start = end + 1;
        }
    }
}
