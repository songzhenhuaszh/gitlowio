package com.lowiogit;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 字节级 Unified Diff Hunk / 行级补丁解析器：
 * - 保留原始字节（含 GB18030 / CRLF），避免编码转换破坏 git apply；
 * - 支持构造单个 Hunk 或选中行（Line-level）的合法补丁并通过 stdin 管道交给 git apply，零临时文件。
 */
final class HunkPatch {

    private static final Pattern RANGE_PATTERN = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*");

    private HunkPatch() {
    }

    record DiffLine(int index, char kind, String text, byte[] rawBytes) {
        boolean isChange() {
            return kind == '+' || kind == '-';
        }

        @Override
        public String toString() {
            return text;
        }
    }

    record Hunk(int index, String header, String preview, byte[] fileHeader, byte[] body) {
        byte[] patchBytes() {
            byte[] out = new byte[fileHeader.length + body.length];
            System.arraycopy(fileHeader, 0, out, 0, fileHeader.length);
            System.arraycopy(body, 0, out, fileHeader.length, body.length);
            return out;
        }

        List<DiffLine> lines() {
            List<int[]> spans = splitLines(body);
            if (spans.size() <= 1) return List.of();
            List<DiffLine> result = new ArrayList<>(spans.size() - 1);
            for (int i = 1; i < spans.size(); i++) {
                int[] span = spans.get(i);
                byte[] raw = Arrays.copyOfRange(body, span[0], span[1]);
                char kind = raw.length > 0 ? (char) (raw[0] & 0xFF) : ' ';
                String text = GitCliRunner.decodeSmartText(raw, raw.length).replaceAll("[\\r\\n]+$", "");
                result.add(new DiffLine(i - 1, kind, text, raw));
            }
            return List.copyOf(result);
        }

        /**
         * 构造仅包含选中增删行的子补丁：
         * - reverse=false（暂存到索引）：未选中的 '+' 丢弃，未选中的 '-' 转为上下文行 ' '；
         * - reverse=true（取消暂存或丢弃工作区，配合 git apply --reverse）：未选中的 '-' 丢弃，未选中的 '+' 转为上下文行 ' '。
         */
        byte[] selectLinesPatch(Set<Integer> selectedIndices, boolean reverse) throws IOException {
            if (selectedIndices == null || selectedIndices.isEmpty()) {
                throw new IOException("请至少选中 1 行增删代码（+ / -）。");
            }
            Matcher m = RANGE_PATTERN.matcher(header);
            if (!m.matches()) {
                throw new IOException("无法解析 Hunk 行号范围: " + header);
            }
            int oldStart = Integer.parseInt(m.group(1));
            int newStart = Integer.parseInt(m.group(3));

            List<DiffLine> all = lines();
            ByteArrayOutputStream bodyOut = new ByteArrayOutputStream();
            int oldCount = 0;
            int newCount = 0;
            int keptChanges = 0;
            boolean lastEmitted = false;

            for (DiffLine line : all) {
                boolean selected = selectedIndices.contains(line.index());
                if (line.kind() == ' ') {
                    bodyOut.write(line.rawBytes());
                    oldCount++;
                    newCount++;
                    lastEmitted = true;
                } else if (line.kind() == '\\') {
                    if (lastEmitted) bodyOut.write(line.rawBytes());
                } else if (!reverse) {
                    if (line.kind() == '+') {
                        if (selected) {
                            bodyOut.write(line.rawBytes());
                            newCount++;
                            keptChanges++;
                            lastEmitted = true;
                        } else {
                            lastEmitted = false;
                        }
                    } else if (line.kind() == '-') {
                        if (selected) {
                            bodyOut.write(line.rawBytes());
                            oldCount++;
                            keptChanges++;
                            lastEmitted = true;
                        } else {
                            byte[] ctx = line.rawBytes().clone();
                            ctx[0] = ' ';
                            bodyOut.write(ctx);
                            oldCount++;
                            newCount++;
                            lastEmitted = true;
                        }
                    }
                } else {
                    if (line.kind() == '-') {
                        if (selected) {
                            bodyOut.write(line.rawBytes());
                            oldCount++;
                            keptChanges++;
                            lastEmitted = true;
                        } else {
                            lastEmitted = false;
                        }
                    } else if (line.kind() == '+') {
                        if (selected) {
                            bodyOut.write(line.rawBytes());
                            newCount++;
                            keptChanges++;
                            lastEmitted = true;
                        } else {
                            byte[] ctx = line.rawBytes().clone();
                            ctx[0] = ' ';
                            bodyOut.write(ctx);
                            oldCount++;
                            newCount++;
                            lastEmitted = true;
                        }
                    }
                }
            }
            if (keptChanges == 0) {
                throw new IOException("选中行中不包含可操作的增删行（+ / -）。");
            }
            String newHeader = "@@ -" + oldStart + "," + oldCount + " +" + newStart + "," + newCount + " @@\n";
            ByteArrayOutputStream full = new ByteArrayOutputStream(fileHeader.length + newHeader.length() + bodyOut.size());
            full.write(fileHeader);
            full.write(newHeader.getBytes(StandardCharsets.US_ASCII));
            full.write(bodyOut.toByteArray());
            return full.toByteArray();
        }

        @Override
        public String toString() {
            return "Hunk #" + (index + 1) + "  " + header;
        }
    }

    static List<Hunk> parse(byte[] rawDiff) {
        if (rawDiff == null || rawDiff.length == 0) {
            return List.of();
        }
        List<int[]> lines = splitLines(rawDiff);
        int firstHunkLine = -1;
        for (int i = 0; i < lines.size(); i++) {
            int[] span = lines.get(i);
            if (startsWith(rawDiff, span[0], span[1], "@@ ")) {
                firstHunkLine = i;
                break;
            }
            if (startsWith(rawDiff, span[0], span[1], "Binary files ")
                    || startsWith(rawDiff, span[0], span[1], "GIT binary patch")) {
                return List.of();
            }
        }
        if (firstHunkLine <= 0) {
            return List.of();
        }
        int headerEnd = lines.get(firstHunkLine)[0];
        byte[] fileHeader = Arrays.copyOfRange(rawDiff, 0, headerEnd);

        List<Hunk> hunks = new ArrayList<>();
        int i = firstHunkLine;
        while (i < lines.size()) {
            int startOffset = lines.get(i)[0];
            int headerLineEnd = lines.get(i)[1];
            String rangeHeader = new String(rawDiff, startOffset, headerLineEnd - startOffset, StandardCharsets.UTF_8).strip();
            int next = i + 1;
            while (next < lines.size()) {
                int[] span = lines.get(next);
                if (startsWith(rawDiff, span[0], span[1], "@@ ")
                        || startsWith(rawDiff, span[0], span[1], "diff --git ")) {
                    break;
                }
                next++;
            }
            int endOffset = next < lines.size() ? lines.get(next)[0] : rawDiff.length;
            byte[] body = ensureTrailingNewline(rawDiff, startOffset, endOffset);
            String preview = GitCliRunner.decodeSmartText(body, body.length);
            hunks.add(new Hunk(hunks.size(), rangeHeader, preview, fileHeader, body));
            if (next < lines.size() && startsWith(rawDiff, lines.get(next)[0], lines.get(next)[1], "diff --git ")) {
                break;
            }
            i = next;
        }
        return List.copyOf(hunks);
    }

    private static byte[] ensureTrailingNewline(byte[] data, int start, int end) {
        if (end > start && data[end - 1] == '\n') {
            return Arrays.copyOfRange(data, start, end);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(end - start + 1);
        out.write(data, start, end - start);
        out.write('\n');
        return out.toByteArray();
    }

    private static List<int[]> splitLines(byte[] data) {
        List<int[]> lines = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == '\n') {
                lines.add(new int[]{start, i + 1});
                start = i + 1;
            }
        }
        if (start < data.length) {
            lines.add(new int[]{start, data.length});
        }
        return lines;
    }

    private static boolean startsWith(byte[] data, int start, int end, String prefix) {
        int len = prefix.length();
        if (end - start < len) return false;
        for (int i = 0; i < len; i++) {
            if ((data[start + i] & 0xFF) != prefix.charAt(i)) return false;
        }
        return true;
    }
}
