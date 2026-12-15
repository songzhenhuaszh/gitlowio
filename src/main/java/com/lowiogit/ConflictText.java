package com.lowiogit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Parse only the conflict regions Git left in the worktree. Outside text is never reconstructed from a side. */
final class ConflictText {
    static final int MAX_BLOCK_CHARS = 128 * 1024;
    private static final int MAX_BLOCKS = 4096;
    private static final String UNSUPPORTED = "无法可靠识别冲突标记，请使用 IDEA 原生三栏。";

    static final class Unsupported extends IOException {
        Unsupported(String message) { super(message); }
    }

    record Block(int start, int end, int line, String ours, String theirs, String base, String eol) {
        String edited(String text) {
            if (text.isEmpty()) return "";
            String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
            if (!normalized.endsWith("\n")) normalized += "\n";
            return normalized.replace("\n", eol);
        }
    }

    private final String source;
    final List<Block> blocks;

    private ConflictText(String source, List<Block> blocks) {
        this.source = source;
        this.blocks = List.copyOf(blocks);
    }

    private static char marker(String text, int pos) {
        char c = text.charAt(pos);
        if ("<|=>".indexOf(c) < 0 || pos + 7 > text.length()) return 0;
        for (int i = 1; i < 7; i++) if (text.charAt(pos + i) != c) return 0;
        return c;
    }

    static ConflictText parse(byte[] bytes) throws IOException {
        if (bytes.length > ConflictBlobs.MAX_BYTES) throw new Unsupported("工作区文件超过 4 MiB。");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalid) {
            throw new Unsupported("轻量模式仅支持 UTF-8 文本，请使用原生三栏核对编码。");
        }
        if (text.indexOf('\0') >= 0) throw new Unsupported("二进制文件请使用原生工具或选择一方。");
        var list = new ArrayList<Block>();
        int open = -1, line = 0, first = 0, ours = 0, base = -1, other = -1, oursEnd = 0, baseEnd = 0;
        String eol = "";
        for (int pos = text.startsWith("\ufeff") ? 1 : 0; pos < text.length();) {
            line++;
            int lf = text.indexOf('\n', pos);
            int next = lf < 0 ? text.length() : lf + 1;
            char c = marker(text, pos);
            if (c != 0) {
                int end = lf < 0 ? next : lf;
                if (text.charAt(end - 1) == '\r') end--;
                boolean bare = pos + 7 == end;
                if (!bare && text.charAt(pos + 7) != ' ') throw new Unsupported(UNSUPPORTED);
                if (c == '<' && open < 0 && !bare) {
                    open = pos;
                    first = line;
                    ours = next;
                    base = other = -1;
                    eol = end == lf ? "\n" : "\r\n";
                } else if (c == '|' && open >= 0 && base < 0 && other < 0) {
                    oursEnd = pos;
                    base = next;
                } else if (c == '=' && bare && open >= 0 && other < 0) {
                    if (base < 0) oursEnd = pos;
                    else baseEnd = pos;
                    other = next;
                } else if (c == '>' && !bare && other >= 0 && open >= 0) {
                    if (next - open > MAX_BLOCK_CHARS || list.size() >= MAX_BLOCKS)
                        throw new Unsupported("冲突块过大或过多，请使用原生三栏。");
                    list.add(new Block(open, next, first, text.substring(ours, oursEnd),
                            text.substring(other, pos), base < 0 ? null : text.substring(base, baseEnd), eol));
                    open = -1;
                } else throw new Unsupported(UNSUPPORTED);
            }
            pos = next;
        }
        if (open >= 0 || list.isEmpty()) throw new Unsupported(UNSUPPORTED);
        return new ConflictText(text, list);
    }

    // Bound the amount of surrounding text handed to Swing, even for minified files.
    String context(int index, boolean before) {
        Block b = blocks.get(index);
        int left = index == 0 ? 0 : blocks.get(index - 1).end();
        int right = index + 1 == blocks.size() ? source.length() : blocks.get(index + 1).start();
        int start = before ? Math.max(left, b.start() - 512) : b.end();
        int end = before ? b.start() : Math.min(right, b.end() + 512);
        String chunk = source.substring(start, end).replace("\r\n", "\n");
        if (chunk.endsWith("\n")) chunk = chunk.substring(0, chunk.length() - 1);
        int split = before ? chunk.lastIndexOf('\n') : chunk.indexOf('\n');
        return split < 0 ? chunk : before ? chunk.substring(split + 1) : chunk.substring(0, split);
    }

    byte[] render(List<String> decisions) throws IOException {
        if (decisions.size() != blocks.size()) throw new IOException("请处理全部冲突块。");
        StringBuilder output = new StringBuilder(source.length());
        int pos = 0;
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            String choice = decisions.get(i);
            if (choice == null || choice.indexOf('\0') >= 0) throw new IOException("存在未处理或无效的冲突块。");
            for (int k = 0; k < choice.length();) {
                if (marker(choice, k) != 0) throw new IOException("合并结果仍含冲突标记。");
                int lf = choice.indexOf('\n', k);
                if (lf < 0) break;
                k = lf + 1;
            }
            output.append(source, pos, b.start()).append(choice);
            if (output.length() > ConflictBlobs.MAX_BYTES) throw new IOException(ConflictBlobs.TOO_LARGE);
            pos = b.end();
        }
        output.append(source, pos, source.length());
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(output)) throw new IOException("合并结果编码无效。");
        byte[] result = output.toString().getBytes(StandardCharsets.UTF_8);
        if (result.length > ConflictBlobs.MAX_BYTES) throw new IOException(ConflictBlobs.TOO_LARGE);
        return result;
    }
}
