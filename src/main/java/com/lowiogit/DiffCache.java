package com.lowiogit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 每个提交窗口最多缓存 12 个预览。工作树的 .git 为指针文件时不缓存。 */
final class DiffCache {
    private record Key(GitCliRunner.DiffKind kind, String path, String status, FileStamp file, FileStamp index, FileStamp head, FileStamp ref) {}
    private record Entry(long time, String text) {}
    private final Map<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, DiffCache.Entry> eldest) {
            return size() > 12;
        }
    };
    private int generation;

    synchronized void clear() {
        generation++;
        entries.clear();
    }

    private Key key(Path root, String branch, GitCliRunner.ChangedFile file, GitCliRunner.DiffKind kind) throws IOException {
        Path dir = root.resolve(".git");
        if (!Files.isDirectory(dir)) return null;
        FileStamp ref = FileStamp.read(dir.resolve("refs/heads").resolve(branch));
        if (ref == null && !"HEAD".equals(branch)) return null;
        return new Key(kind, file.path, file.status, FileStamp.read(root.resolve(file.path)),
                FileStamp.read(dir.resolve("index")), FileStamp.read(dir.resolve("HEAD")), ref);
    }

    String preview(Path root, String branch, GitCliRunner.ChangedFile file) throws IOException, InterruptedException {
        return preview(root, branch, file, GitCliRunner.DiffKind.FULL, () -> true);
    }

    String preview(Path root, String branch, GitCliRunner.ChangedFile file,
                   GitCliRunner.DiffKind kind, java.util.function.BooleanSupplier current) throws IOException, InterruptedException {
        if (!current.getAsBoolean()) return null;
        Key key = key(root, branch, file, kind);
        int version;
        synchronized (this) {
            version = generation;
            Entry hit = entries.get(key);
            if (hit != null && System.nanoTime() - hit.time() < TimeUnit.SECONDS.toNanos(15)) return hit.text();
        }
        String text = GitCliRunner.getFileDiff(root, file, kind, current);
        if (text == null) return null;
        if (key != null && key.equals(key(root, branch, file, kind))) {
            synchronized (this) {
                if (version == generation) entries.put(key, new Entry(System.nanoTime(), text));
            }
        }
        return text;
    }
}
