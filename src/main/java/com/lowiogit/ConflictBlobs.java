package com.lowiogit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** 先检查三个不可变对象的大小，再解析 git cat-file --batch 的二进制协议。 */
final class ConflictBlobs {
    static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "." : path.substring(0, slash);
    }

    static final int MAX_BYTES = 4 * 1024 * 1024;
    static final String TOO_LARGE = "单个版本超过 4 MiB，请在编辑器中手动处理，或确认后采用一方。";

    static int checkedLength(List<String> ids, byte[] headers) throws IOException {
        var lines = new String(headers, StandardCharsets.US_ASCII).split("\n");
        if (lines.length != ids.size()) throw new IOException("冲突对象数量异常");
        int limit = 0;
        for (int i = 0; i < lines.length; i++) {
            limit += size(ids.get(i), lines[i]) + lines[i].length() + 2;
        }
        return limit;
    }

    private static int size(String id, String header) throws IOException {
        String[] parts = header.split(" ");
        if (parts.length != 3 || !id.equals(parts[0]) || !"blob".equals(parts[1]))
            throw new IOException("无法读取冲突文件，可能是子模块或对象缺失。");
        try {
            long bytes = Long.parseLong(parts[2]);
            if (bytes < 0 || bytes > MAX_BYTES) throw new IOException(TOO_LARGE);
            return (int) bytes;
        } catch (NumberFormatException error) {
            throw new IOException("冲突对象大小异常", error);
        }
    }

    static byte[][] parse(List<String> ids, byte[] data) throws IOException {
        byte[][] out = new byte[ids.size()][];
        int pos = 0;
        for (int i = 0; i < ids.size(); i++) {
            int end = pos;
            while (end < data.length && end - pos < 128 && data[end] != '\n') end++;
            if (end >= data.length || data[end] != '\n') throw new IOException("冲突对象头不完整");
            int bytes = size(ids.get(i), new String(data, pos, end - pos, StandardCharsets.US_ASCII));
            pos = end + 1;
            if (pos + bytes >= data.length || data[pos + bytes] != '\n') throw new IOException("冲突版本内容不完整");
            out[i] = Arrays.copyOfRange(data, pos, pos + bytes);
            pos += bytes + 1;
        }
        if (pos != data.length) throw new IOException("冲突版本长度不匹配");
        return out;
    }
}
