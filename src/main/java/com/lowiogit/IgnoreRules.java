package com.lowiogit;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** 写入仓库根目录的字面量路径。已有规则只读一次，保留原始字节和换行风格。 */
final class IgnoreRules {
    private IgnoreRules() {}

    private static String literal(String path) throws IOException {
        if (path == null || path.isEmpty() || path.startsWith("/") || path.endsWith("/")
                || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0 || path.indexOf('\0') >= 0)
            throw new IOException("忽略规则需要单行的仓库相对文件路径。");
        for (String part : path.split("/"))
            if (part.isEmpty() || part.equals("..") || part.equals("."))
                throw new IOException("忽略路径含有无效目录。");
        StringBuilder rule = new StringBuilder("/");
        for (int i = 0; i < path.length(); i++) {
            char ch = path.charAt(i);
            if ("\\*?[]".indexOf(ch) >= 0 || (ch == ' ' && i == path.length() - 1)) rule.append('\\');
            rule.append(ch);
        }
        return rule.toString();
    }

    static int append(Path file, List<String> paths) throws IOException {
        Set<String> pending = new LinkedHashSet<>();
        for (String path : paths) pending.add(literal(path));
        if (pending.isEmpty()) return 0;
        var before = FileStamp.read(file);
        String eol = null;
        boolean needsSeparator = false;
        if (before != null) {
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException(".gitignore 必须是普通文件。");
            try (var in = new BufferedReader(new InputStreamReader(Files.newInputStream(file, NOFOLLOW_LINKS),
                    StandardCharsets.UTF_8.newDecoder()))) {
                var line = new StringBuilder();
                int c;
                while ((c = in.read()) != -1) {
                    if (c == '\n') {
                        boolean crlf = !line.isEmpty() && line.charAt(line.length() - 1) == '\r';
                        if (eol == null) eol = crlf ? "\r\n" : "\n";
                        if (crlf) line.setLength(line.length() - 1);
                        pending.remove(line.toString());
                        line.setLength(0);
                    } else line.append((char) c);
                }
                needsSeparator = !line.isEmpty();
                if (needsSeparator) pending.remove(line.toString());
            }
            if (!before.equals(FileStamp.read(file))) throw new IOException(".gitignore 在读取期间发生变化，请重试。");
        }
        if (pending.isEmpty()) return 0;
        if (eol == null) eol = "\n";
        String addition = (needsSeparator ? eol : "") + String.join(eol, pending) + eol;
        if (before == null) Files.writeString(file, addition, CREATE_NEW);
        else Files.writeString(file, addition, APPEND, NOFOLLOW_LINKS);
        return pending.size();
    }
}
