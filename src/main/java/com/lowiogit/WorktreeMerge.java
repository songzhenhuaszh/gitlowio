package com.lowiogit;

import com.lowiogit.GitCliRunner.ConflictEntry;
import com.lowiogit.GitCliRunner.MergeSession;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.Arrays;
import java.util.List;

/** One bounded worktree snapshot, owned by the open editor only. No Git objects or IDE documents are cached. */
final class WorktreeMerge {
    private final Path root;
    private final String path;
    private final MergeSession session;
    private final ConflictEntry entry;
    private final byte[] original;
    final ConflictText text;

    private WorktreeMerge(Path root, String path, MergeSession session, ConflictEntry entry,
                          byte[] original, ConflictText text) {
        this.root = root;
        this.path = path;
        this.session = session;
        this.entry = entry;
        this.original = original;
        this.text = text;
    }

    private static Path target(Path root, String path, ConflictEntry entry) throws IOException {
        Path file = root.resolve(path).normalize();
        if (!file.startsWith(root) || !file.equals(root.resolve(path)) || file.equals(root))
            throw new IOException("冲突路径无效。");
        if (entry == null || !entry.stages().containsKey(2) || !entry.stages().containsKey(3)
                || entry.stages().values().stream().anyMatch(s -> !s.startsWith("100644 ") && !s.startsWith("100755 ")))
            throw new ConflictText.Unsupported("删除冲突、链接或子模块请核对后单独处理。");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !file.toRealPath().equals(root.toRealPath().resolve(path)))
            throw new IOException("文件已移动或路径包含链接，请检查后刷新。");
        GitCliRunner.checkConflictFile(root, path, entry);
        if (entry.stamp() == null || entry.stamp().size() > ConflictBlobs.MAX_BYTES)
            throw new ConflictText.Unsupported("工作区文件超过 4 MiB。");
        return file;
    }

    private static byte[] read(Path file) throws IOException {
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(ConflictBlobs.MAX_BYTES + 1);
            if (bytes.length > ConflictBlobs.MAX_BYTES) throw new IOException(ConflictBlobs.TOO_LARGE);
            return bytes;
        }
    }

    static WorktreeMerge open(Path root, String path, MergeSession session, ConflictEntry entry)
            throws IOException, InterruptedException {
        long start = System.nanoTime();
        byte[] bytes;
        try (var lease = GitActivity.enter(root)) {
            GitCliRunner.checkSession(root, session);
            bytes = read(target(root, path, entry));
            GitCliRunner.checkConflictFile(root, path, entry);
        }
        long parsed = System.nanoTime();
        GitActivity.recordPhase("MERGE", "merge-read", parsed - start, "bytes=" + bytes.length);
        ConflictText text = ConflictText.parse(bytes);
        GitActivity.recordPhase("MERGE", "merge-parse", System.nanoTime() - parsed, "blocks=" + text.blocks.size());
        return new WorktreeMerge(root, path, session, entry, bytes, text);
    }

    void save(List<String> decisions) throws IOException, InterruptedException {
        long start = System.nanoTime();
        String outcome = "failed";
        boolean replaced = false;
        try {
            byte[] result = text.render(decisions);
            try (var lease = GitActivity.enter(root)) {
                GitCliRunner.checkSession(root, session);
                Path file = target(root, path, entry);
                if (!Files.isWritable(file)) throw new IOException("文件为只读，请先检查权限。");
                GitCliRunner.requireConflict(root, path, entry.stages());
                Path temp = Files.createTempFile(file.getParent(), ".lowio-merge-", ".tmp");
                try {
                    Files.write(temp, result);
                    if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null)
                        Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(file));
                    GitCliRunner.checkSession(root, session);
                    if (!Arrays.equals(original, read(target(root, path, entry))))
                        throw new IOException("文件内容已变化，未覆盖。请刷新冲突列表。");
                    GitCliRunner.checkConflictFile(root, path, entry);
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    replaced = true;
                } finally {
                    if (!replaced) Files.deleteIfExists(temp);
                }
                GitCliRunner.checkSession(root, session);
                var add = GitCliRunner.runGit(root, 20, "add", "--", path);
                if (add.exitCode != 0) throw new IOException("文件已保存但暂存失败，请核对工作区。\n" + add.combinedOutput());
                outcome = "staged";
            }
        } finally {
            if (replaced) GitCliRunner.refreshSpecificFilesInVfs(root, List.of(path));
            GitActivity.recordPhase("MERGE", "merge-save", System.nanoTime() - start, outcome);
        }
    }
}
