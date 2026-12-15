package com.lowiogit;

import com.lowiogit.GitCliRunner.DiffKind;
import java.util.regex.Pattern;

/** Only a complete single-file, full-context patch can supply both editor documents. */
record DiffPreview(String path, DiffKind kind, String left, String right, String fallback) {
    static final int MAX_BYTES = 256 * 1024;
    private static final int MAX_LINES = 12000;
    private static final Pattern HEADER = Pattern.compile("@@ -(0,0|1(?:,\\d{1,6})?) \\+(0,0|1(?:,\\d{1,6})?) @@.*");

    static DiffPreview text(String message) {
        return new DiffPreview(null, null, null, null, message);
    }

    boolean paired() { return left != null; }

    static DiffPreview added(String path, DiffKind kind, String text) {
        return suitable(text) ? new DiffPreview(path, kind, "", text, null) : null;
    }

    private static boolean suitable(String value) {
        return value.indexOf('\0') < 0 && value.indexOf('\r') < 0 && value.indexOf('\uFFFD') < 0
                && value.lines().limit(MAX_LINES + 1).count() <= MAX_LINES;
    }

    private static int count(String range) {
        return range.length() == 1 ? 1 : Integer.parseInt(range.substring(2));
    }

    // Caller supplies --unified greater than the entire output byte limit. Even a file
    // made only of empty lines cannot have an omitted tail within that limit.
    static DiffPreview fromPatch(String path, DiffKind kind, String patch) {
        int header = patch.indexOf("\n@@ ");
        if (header < 0 || !patch.endsWith("\n") || patch.contains("\ndiff --git ")) return null;
        int start = patch.indexOf('\n', header + 1);
        var match = HEADER.matcher(patch.substring(header + 1, start));
        if (!match.matches()) return null;
        int before = count(match.group(1)), after = count(match.group(2));
        if (Math.max(before, after) > MAX_LINES) return null;
        var left = new StringBuilder();
        var right = new StringBuilder();
        char previous = 0;
        boolean changedLF = false, changedCRLF = false;
        for (int i = start + 1, end; i < patch.length(); i = end + 1) {
            end = patch.indexOf('\n', i);
            if (end == i) return null;
            char sign = patch.charAt(i);
            if (sign == '\\') { // Git's localized "No newline at end of file" marker
                if (previous == 0) return null;
                if (previous != '+') left.setLength(left.length() - 1);
                if (previous != '-') right.setLength(right.length() - 1);
                previous = 0;
                continue;
            }
            if (sign != ' ' && sign != '+' && sign != '-') return null;
            if (sign != ' ') {
                if (patch.charAt(end - 1) == '\r') changedCRLF = true;
                else changedLF = true;
            }
            if (sign != '+') { left.append(patch, i + 1, end + 1); before--; }
            if (sign != '-') { right.append(patch, i + 1, end + 1); after--; }
            previous = sign;
        }
        if (before != 0 || after != 0) return null;
        String l = left.toString(), r = right.toString();
        if (l.contains("\r\n") || r.contains("\r\n")) {
            // Don't hide a change in line separators.
            if (changedLF && changedCRLF) return null;
            l = l.replace("\r\n", "\n");
            r = r.replace("\r\n", "\n");
        }
        if (!suitable(l) || !suitable(r)) return null;
        return new DiffPreview(path, kind, l, r, null);
    }
}
