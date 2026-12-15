package com.lowiogit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 每个提交窗口最多缓存 24 个预览。工作树的 .git 为指针文件时不缓存。 */
final class DiffCache {
    private record Key(GitCliRunner.DiffKind kind, String path, String oldPath, String status, FileStamp file, FileStamp index, FileStamp head, FileStamp ref) {}
    private record Entry(long time, DiffPreview result) {}
    private final Map<Key, Entry> entries = new LinkedHashMap<>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, DiffCache.Entry> eldest) {
            return size() > 24;
        }
    };
    // A double-click may request the same content while its inline preview is loading.
    // Serialize background reads only. clear() on the EDT never waits for Git.
    private final Object reads = new Object();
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
        return new Key(kind, file.path, file.oldPath, file.status, FileStamp.read(root.resolve(file.path)),
                FileStamp.read(dir.resolve("index")), FileStamp.read(dir.resolve("HEAD")), ref);
    }

    DiffPreview preview(Path root, String branch, GitCliRunner.ChangedFile file) throws IOException, InterruptedException {
        return preview(root, branch, file, GitCliRunner.DiffKind.FULL, () -> true);
    }

    DiffPreview preview(Path root, String branch, GitCliRunner.ChangedFile file,
                   GitCliRunner.DiffKind kind, java.util.function.BooleanSupplier current) throws IOException, InterruptedException {
        return load(root, branch, file, kind, current, false);
    }

    DiffPreview load(Path root, String branch, GitCliRunner.ChangedFile file, GitCliRunner.DiffKind kind,
                     java.util.function.BooleanSupplier current, boolean review) throws IOException, InterruptedException {
        return load(root, branch, file, kind, current, review, new DiffTiming(System.nanoTime(), review, kind));
    }

    DiffPreview load(Path root, String branch, GitCliRunner.ChangedFile file, GitCliRunner.DiffKind kind,
                     java.util.function.BooleanSupplier current, boolean review, DiffTiming timing)
            throws IOException, InterruptedException {
        long start = System.nanoTime();
        DiffPreview result;
        try {
            synchronized (reads) {
                result = read(root, branch, file, kind, current, review, timing);
            }
        } catch (IOException | InterruptedException | RuntimeException error) {
            timing.phase("diff-load-error", start);
            throw error;
        }
        if (result != null) timing.phase("diff-load", start);
        return result;
    }

    private DiffPreview read(Path root, String branch, GitCliRunner.ChangedFile file, GitCliRunner.DiffKind kind,
                             java.util.function.BooleanSupplier current, boolean review, DiffTiming timing) throws IOException, InterruptedException {
        if (!current.getAsBoolean()) return null;
        long lookup = System.nanoTime();
        Key key = key(root, branch, file, kind);
        int version;
        Entry hit;
        synchronized (this) {
            version = generation;
            hit = entries.get(key);
        }
        if (hit != null && (!review || hit.result().paired()) && System.nanoTime() - hit.time() < TimeUnit.SECONDS.toNanos(120)) {
            timing.phase("diff-cache-hit", lookup);
            return hit.result();
        }
        timing.phase(key == null ? "diff-cache-skip" : "diff-cache-miss", lookup);
        var result = GitCliRunner.comparison(root, file, kind, current, review, timing);
        if (result == null || !current.getAsBoolean()) return null;
        if (review && !result.paired()) return result;
        if (key != null && key.equals(key(root, branch, file, kind))) {
            synchronized (this) {
                if (version == generation) entries.put(key, new Entry(System.nanoTime(), result));
            }
        }
        return result;
    }
}
