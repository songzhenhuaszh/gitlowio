package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.vfs.VfsUtil;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 极速低 IO Git CLI 执行器：
 * 1. 按工作树串行处理 Git 操作；
 * 2. 全部调用配置的 Git 可执行文件；
 * 3. 统一强制 UTF-8 编码与禁用八进制路径转义，确保 Windows 中文路径/提交信息无乱码。
 */
public final class GitCliRunner {

    private static final int DEFAULT_TIMEOUT_SEC = 120;
    static final long AUTO_PREVIEW_BYTES = 2L * 1024 * 1024;
    private static final int MAX_DIFF_CHARS = 120 * 1024;
    private static final int MAX_VFS_REFRESH_FILES = 200;
    private static final int PREVIEW_BYTES = MAX_DIFF_CHARS * 3;

    private GitCliRunner() {
    }

    public static final class ChangedFile {
        public final String status;
        public final String path;
        public final String oldPath;
        private final String revision;
        private final String indexEntry;
        private final FileStamp stamp;

        public ChangedFile(String status, String path, String oldPath) {
            this(status, path, oldPath, null, null, null);
        }

        private ChangedFile(String status, String path, String oldPath, String revision,
                            String indexEntry, FileStamp stamp) {
            this.revision = revision;
            this.indexEntry = indexEntry;
            this.stamp = stamp;
            this.status = status;
            this.path = path;
            this.oldPath = oldPath;
        }

        public boolean isConflict() {
            return status.contains("U") || "AA".equals(status) || "DD".equals(status);
        }

        boolean sameSnapshot(ChangedFile other) {
            return path.equals(other.path) && status.equals(other.status)
                    && java.util.Objects.equals(oldPath, other.oldPath)
                    && java.util.Objects.equals(stamp, other.stamp)
                    && java.util.Objects.equals(indexEntry, other.indexEntry);
        }

        boolean isSubmodule() {
            return indexEntry != null && indexEntry.length() > 5 && indexEntry.charAt(5) == 'S';
        }

        boolean staged() {
            return !isUntracked() && !isConflict() && status.charAt(0) != '.';
        }

        public boolean isPartial() {
            return !isUntracked() && !isConflict() && status.length() == 2 && !status.contains(".");
        }

        boolean needsExplicitPreview() {
            return stamp != null && stamp.size() > AUTO_PREVIEW_BYTES && !stamp.directory();
        }

        public boolean isUntracked() {
            return "??".equals(status);
        }
    }

    public static final class ExecResult {
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public ExecResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        public String combinedOutput() {
            String out = stdout == null ? "" : stdout.trim();
            String err = stderr == null ? "" : stderr.trim();
            if (out.isEmpty()) return err;
            if (err.isEmpty()) return out;
            return out + "\n" + err;
        }
    }

    public static final class CommitResult {
        public final String branch;
        public final int fileCount;
        public final boolean pushed;
        public final String output;

        public CommitResult(String branch, int fileCount, boolean pushed, String output) {
            this.branch = branch;
            this.fileCount = fileCount;
            this.pushed = pushed;
            this.output = output;
        }
    }

    public static final class PullResult {
        public final String branch;
        public final int changedFileCount;
        public final String output;
        public final boolean hasConflicts;

        public PullResult(String branch, int changedFileCount, String output, boolean hasConflicts) {
            this.branch = branch;
            this.changedFileCount = changedFileCount;
            this.output = output;
            this.hasConflicts = hasConflicts;
        }
    }

    public static final class MergeExecResult {
        public final String targetBranch;
        public final boolean hasConflicts;
        public final List<String> conflictedFiles;
        public final String output;

        public MergeExecResult(String targetBranch, boolean hasConflicts, List<String> conflictedFiles, String output) {
            this.targetBranch = targetBranch;
            this.hasConflicts = hasConflicts;
            this.conflictedFiles = conflictedFiles;
            this.output = output;
        }
    }

    public static final class ConflictStages {
        public final byte[] ours;
        public final byte[] base;
        public final byte[] theirs;
        final Map<Integer, String> snapshot;

        public ConflictStages(byte[] ours, byte[] base, byte[] theirs, Map<Integer, String> snapshot) {
            this.snapshot = snapshot;
            this.ours = ours;
            this.base = base;
            this.theirs = theirs;
        }
    }

    private static final class RawExecResult {
        final int exitCode;
        final byte[] stdoutBytes;
        final byte[] stderrBytes;

        RawExecResult(int exitCode, byte[] stdoutBytes, byte[] stderrBytes) {
            this.exitCode = exitCode;
            this.stdoutBytes = stdoutBytes;
            this.stderrBytes = stderrBytes;
        }
    }

    private static boolean suppressAutoMaintenance() {
        try {
            LowIoSettingsState service = LowIoSettingsState.getInstance();
            if (service != null && service.getState() != null) {
                return service.getState().pureGitExeOnly;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    static ExecResult runGit(Path workDir, int timeoutSec, String... gitArgs)
            throws IOException, InterruptedException {
        RawExecResult raw = runGitRaw(workDir, timeoutSec, gitArgs);
        return new ExecResult(
                raw.exitCode,
                new String(raw.stdoutBytes, StandardCharsets.UTF_8),
                new String(raw.stderrBytes, StandardCharsets.UTF_8)
        );
    }

    private static RawExecResult runGitRaw(Path workDir, int timeoutSec, String... gitArgs)
            throws IOException, InterruptedException {
        return runGitLimited(workDir, timeoutSec, Integer.MAX_VALUE, gitArgs);
    }

    private static RawExecResult runGitLimited(Path workDir, int timeoutSec, int limit, String... gitArgs)
            throws IOException, InterruptedException {
        return runWithInput(workDir, timeoutSec, limit, null, gitArgs);
    }

    private static RawExecResult runWithInput(Path workDir, int timeoutSec, int limit, byte[] input, String... gitArgs)
            throws IOException, InterruptedException {
        return execute(workDir, timeoutSec, limit, input, () -> false, gitArgs);
    }

    private static ExecResult network(Path root, BooleanSupplier cancelled, String... args)
            throws IOException, InterruptedException {
        var raw = execute(root, DEFAULT_TIMEOUT_SEC, 256 * 1024, null, cancelled, args);
        return new ExecResult(raw.exitCode, new String(raw.stdoutBytes, StandardCharsets.UTF_8),
                new String(raw.stderrBytes, StandardCharsets.UTF_8));
    }

    private static RawExecResult execute(Path workDir, int timeoutSec, int limit, byte[] input,
                                         BooleanSupplier cancelled, String... gitArgs)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(workDir)) {
            if (cancelled.getAsBoolean()) throw new IOException("已取消，尚未启动网络操作。");
            String gitExe = LowIoEnforcer.resolveSystemGitExecutable();
            requireGitName(gitExe);
            List<String> cmd = new ArrayList<>();
            cmd.add(gitExe);
            cmd.add("--literal-pathspecs");
            cmd.add("-c");
            cmd.add("core.quotepath=false");
            cmd.add("-c");
            cmd.add("i18n.commitencoding=utf-8");
            cmd.add("-c");
            cmd.add("i18n.logoutputencoding=utf-8");

            // 保留仓库的 hooks、签名和认证策略。
            if (suppressAutoMaintenance()) {
                cmd.add("-c");
                cmd.add("gc.auto=0");
                cmd.add("-c");
                cmd.add("maintenance.auto=false");
            }

            for (String a : gitArgs) {
                cmd.add(a);
            }

            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (workDir != null) {
                pb.directory(workDir.toFile());
            }
            pb.environment().put("GIT_TERMINAL_PROMPT", "0");
            pb.environment().put("GIT_PAGER", "");

            long started = System.nanoTime();
            Process proc = pb.start();
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

            AtomicReference<IOException> failure = new AtomicReference<>();
            Thread tOut = pumpStream(proc.getInputStream(), outBuf, limit, failure);
            Thread tErr = pumpStream(proc.getErrorStream(), errBuf, 64 * 1024, failure);
            AtomicReference<IOException> inputFailure = new AtomicReference<>();
            Thread sender = input == null ? null : new Thread(() -> {
                try (var stream = proc.getOutputStream()) {
                    stream.write(input);
                } catch (IOException e) {
                    inputFailure.set(e);
                }
            }, "lowio-git-stdin");
            if (sender != null) sender.setDaemon(true);
            try {
                if (sender == null) proc.getOutputStream().close();
                else sender.start();
                long deadline = started + TimeUnit.SECONDS.toNanos(timeoutSec);
                while (!proc.waitFor(150, TimeUnit.MILLISECONDS)) {
                    if (cancelled.getAsBoolean())
                        throw new IOException("已请求取消 Git 操作，请核对工作区和远端状态后再重试。");
                    if (System.nanoTime() >= deadline)
                        throw new IOException("Git 命令执行超时 (" + timeoutSec + "s): " + gitArgs[0]);
                }
                if (sender != null) {
                    sender.join(2000);
                    if (sender.isAlive()) throw new IOException("Git 输入未完成");
                    if (proc.exitValue() == 0 && inputFailure.get() != null) throw inputFailure.get();
                }
                tOut.join(2000);
                tErr.join(2000);
                if (tOut.isAlive() || tErr.isAlive()) throw new IOException("Git 输出读取未完成");
                if (failure.get() != null) throw failure.get();
                return new RawExecResult(proc.exitValue(), outBuf.toByteArray(), errBuf.toByteArray());
            } finally {
                GitActivity.record("--no-optional-locks".equals(gitArgs[0]) ? "status" : gitArgs[0],
                        System.nanoTime() - started);
                if (proc.isAlive()) {
                    proc.descendants().forEach(ProcessHandle::destroyForcibly);
                    proc.destroyForcibly();
                    proc.waitFor(2, TimeUnit.SECONDS);
                }
            }
        }
    }

    static void requireGitName(String path) throws IOException {
        var name = Path.of(path).getFileName();
        if (name == null || !("git".equalsIgnoreCase(name.toString()) || "git.exe".equalsIgnoreCase(name.toString())))
            throw new IOException("仅支持 git 或 git.exe，请核对 IDE 中的 Git 路径。");
    }

    // 达到预览上限后继续排空管道，避免 Git 被写满的管道阻塞。
    private static Thread pumpStream(InputStream in, ByteArrayOutputStream target, int limit,
                                     AtomicReference<IOException> failure) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            try (in) {
                int len;
                while ((len = in.read(buf)) != -1) {
                    target.write(buf, 0, Math.min(len, limit - target.size()));
                }
            } catch (IOException e) {
                failure.compareAndSet(null, e);
            }
        }, "lowio-git-io");
        t.setDaemon(true);
        t.start();
        return t;
    }

    public static Path findGitRepoRoot(Path startDir) throws IOException, InterruptedException {
        if (startDir == null || !Files.exists(startDir)) {
            throw new IOException("项目路径不存在: " + startDir);
        }
        Path dir = Files.isDirectory(startDir) ? startDir : startDir.getParent();
        ExecResult res = runGit(dir, 15, "rev-parse", "--show-toplevel");
        if (res.exitCode != 0) {
            throw new IOException("当前目录不是有效的 Git 仓库: " + res.combinedOutput());
        }
        String top = res.stdout.trim();
        if (top.isEmpty()) {
            throw new IOException("无法识别 Git 根目录");
        }
        return Path.of(top).toAbsolutePath().normalize();
    }

    public static String getCurrentBranch(Path repoRoot) throws IOException, InterruptedException {
        ExecResult sym = runGit(repoRoot, 15, "symbolic-ref", "--short", "HEAD");
        if (sym.exitCode == 0 && !sym.stdout.trim().isEmpty()) {
            return sym.stdout.trim();
        }
        ExecResult res = runGit(repoRoot, 15, "rev-parse", "--abbrev-ref", "HEAD");
        if (res.exitCode != 0) {
            throw new IOException("获取当前分支失败: " + res.combinedOutput());
        }
        return res.stdout.trim();
    }

    public record Status(String branch, String oid, String tracking, List<ChangedFile> files) {}

    public static Status readStatus(Path root, boolean includeUntracked) throws IOException, InterruptedException {
        return readStatus(root, includeUntracked, null);
    }

    private static Status readStatus(Path root, boolean includeUntracked, Set<String> requested)
            throws IOException, InterruptedException {
        ExecResult res = runGit(root, 30, "--no-optional-locks", "status", "--porcelain=v2",
                "--branch", "--no-ahead-behind", "-z", includeUntracked ? "-uall" : "-uno");
        if (res.exitCode != 0) throw new IOException("查询 Git 状态失败: " + res.combinedOutput());
        return parseStatus(root, res.stdout, requested);
    }

    static Status parseStatus(Path root, String output, Set<String> requested) throws IOException {
        List<ChangedFile> files = new ArrayList<>();
        String branch = null;
        String oid = null;
        String tracking = null;
        String[] records = output.split("\0");
        for (int i = 0; i < records.length; i++) {
            String line = records[i];
            if (line.startsWith("# branch.oid ")) {
                oid = line.substring("# branch.oid ".length());
            } else if (line.startsWith("# branch.head ")) {
                branch = line.substring("# branch.head ".length());
                if ("(detached)".equals(branch)) branch = "HEAD";
            } else if (line.startsWith("# branch.upstream ")) {
                tracking = line.substring("# branch.upstream ".length());
            } else if (line.startsWith("? ")) {
                String path = line.substring(2);
                files.add(new ChangedFile("??", path, null, branch + ":" + oid, null, FileStamp.read(root.resolve(path))));
            } else if (!line.startsWith("# ") && !line.startsWith("! ")) {
                int count = line.startsWith("1 ") ? 9 : line.startsWith("2 ") ? 10 : line.startsWith("u ") ? 11 : 0;
                String[] fields = line.split(" ", count);
                if (count == 0 || fields.length != count || fields[1].length() != 2)
                    throw new IOException("Git 文件状态格式错误");
                String old = null;
                if (count == 10) {
                    if (++i >= records.length) throw new IOException("缺少重命名源路径");
                    if (fields[1].contains("R")) old = records[i];
                }
                String path = fields[count - 1];
                // 写入前仍检查整个仓库的冲突，只为选中的文件重新取工作区元数据。
                if (requested != null && !requested.contains(path) && count != 11
                        && (old == null || !requested.contains(old))) continue;
                files.add(new ChangedFile(fields[1], path, old, branch + ":" + oid,
                        line.substring(0, line.length() - path.length()), FileStamp.read(root.resolve(path))));
            }
        }
        if (oid == null || branch == null || branch.isBlank()) throw new IOException("无法识别当前分支");
        return new Status(branch, oid, tracking, files);
    }

    public static List<ChangedFile> listChangedFiles(Path root, boolean untracked) throws IOException, InterruptedException {
        return readStatus(root, untracked).files();
    }

    // 路径限定会影响 Git 的重命名识别。只有普通修改才局部刷新，其他情况回到完整列表。
    static Status afterStage(Path root, List<ChangedFile> selected, List<ChangedFile> previous, boolean untracked)
            throws IOException, InterruptedException {
        if (selected.isEmpty() || selected.stream().anyMatch(f -> !".M".equals(f.status) && !"MM".equals(f.status))
                || selected.stream().mapToLong(f -> f.path.getBytes(StandardCharsets.UTF_8).length + 4L).sum() > 6000)
            return readStatus(root, untracked);
        List<String> args = new ArrayList<>(List.of("--no-optional-locks", "status", "--porcelain=v2",
                "--branch", "--no-ahead-behind", "-z", "-uno", "--"));
        Set<String> names = new LinkedHashSet<>();
        for (var f : selected) names.add(f.path);
        args.addAll(names);
        ExecResult result = runGit(root, 30, args.toArray(String[]::new));
        if (result.exitCode != 0) return readStatus(root, untracked);
        Status update = parseStatus(root, result.stdout, null);
        if (!selected.get(0).revision.equals(update.branch() + ":" + update.oid()))
            return readStatus(root, untracked);
        Map<String, ChangedFile> byPath = new LinkedHashMap<>();
        for (var f : update.files()) {
            if (!names.contains(f.path) || !"M.".equals(f.status)) return readStatus(root, untracked);
            byPath.put(f.path, f);
        }
        if (byPath.size() != names.size()) return readStatus(root, untracked);
        return new Status(update.branch(), update.oid(), update.tracking(),
                previous.stream().map(f -> byPath.getOrDefault(f.path, f)).toList());
    }

    /**
     * 智能文本解码：优先严格 UTF-8，若遇到老项目 GBK/GB18030 中文文件字节则自动回退 GB18030，杜绝 Diff 乱码。
     */
    public static String decodeSmartText(byte[] bytes, int length) {
        if (bytes == null || length <= 0) {
            return "";
        }
        int len = Math.min(bytes.length, length);
        try {
            CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return utf8.decode(ByteBuffer.wrap(bytes, 0, len)).toString();
        } catch (CharacterCodingException e) {
            try {
                return new String(bytes, 0, len, Charset.forName("GB18030"));
            } catch (Throwable ignored) {
                return new String(bytes, 0, len, StandardCharsets.UTF_8);
            }
        }
    }

    private record Upstream(String remote, String ref) {}

    record Divergence(long ahead, long behind) {}

    // 上游名称来自状态快照。读取完整引用，避免同名分支或标签造成歧义。
    static Divergence divergence(Path root, String branch, String head, String tracking)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            if (tracking == null || "HEAD".equals(branch) || !head.matches("[a-f0-9]{40}|[a-f0-9]{64}"))
                throw new IOException("请先设置上游并创建本地提交。");
            var ref = runGit(root, 15, "for-each-ref", "--format=%(objectname)%00%(upstream:short)%00%(upstream)",
                    "refs/heads/" + branch);
            var fields = ref.stdout.stripTrailing().split("\0", -1);
            if (ref.exitCode != 0 || fields.length != 3 || !fields[0].equals(head)
                    || !fields[1].equals(tracking) || !fields[2].startsWith("refs/"))
                throw new IOException("分支或上游发生变化，请刷新改动。");
            var res = runGit(root, 15, "rev-list", "--left-right", "--count", head + "..." + fields[2], "--");
            if (res.exitCode != 0) throw new IOException("无法比较上游，请检查本地跟踪引用。");
            var counts = res.stdout.strip().split("\\s+");
            if (counts.length != 2) throw new IOException("无法解析分支差距。");
            return new Divergence(Long.parseLong(counts[0]), Long.parseLong(counts[1]));
        }
    }

    static String pushExisting(Path root, String branch, String oid, String tracking, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            if (cancelled.getAsBoolean()) throw new IOException("推送已取消。");
            requireNormalState(root);
            var target = upstream(root, branch);
            if (!java.util.Objects.equals(tracking, target.remote() + "/" + target.ref().substring("refs/heads/".length())))
                throw new IOException("上游已变化或存在自定义映射，请重新核对。");
            checkPushRemote(root, branch, target);
            var live = mergeSession(root);
            if (!live.branch().equals(branch) || !live.head().equals(oid))
                throw new IOException("分支或提交已经变化，请刷新后重新确认。");
            var result = network(root, cancelled, "push", "--no-follow-tags", "--", target.remote(), oid + ":" + target.ref());
            if (result.exitCode != 0) throw new IOException(GitErrors.describe(result.combinedOutput()));
            return result.combinedOutput();
        }
    }

    static int unstage(Path root, List<ChangedFile> selected) throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            if (selected.isEmpty() || selected.stream().anyMatch(f -> !f.staged()))
                throw new IOException("请勾选要取消暂存的文件。");
            requireNormalState(root);
            var paths = collectStagePaths(selected);
            var status = readStatus(root, false, new LinkedHashSet<>(paths));
            var live = new LinkedHashMap<String, ChangedFile>();
            for (var f : status.files()) {
                if (f.isConflict()) throw new IOException("请先处理冲突。");
                live.put(f.path, f);
            }
            for (var f : selected) {
                var current = live.get(f.path);
                if (current == null || !current.revision.equals(f.revision) || !current.sameSnapshot(f))
                    throw new IOException("暂存内容或文件已变化，请刷新后重新选择。");
                if (f.oldPath != null && live.containsKey(f.oldPath))
                    throw new IOException("重命名源路径还有其他改动，请单独核对。");
            }
            if ("(initial)".equals(status.oid()))
                runPathCommand(root, paths, "rm", "--cached");
            else
                runPathCommand(root, paths, "reset", "-q", "--no-refresh", "HEAD");
            return selected.size();
        }
    }

    private static Upstream upstream(Path root, String branch) throws IOException, InterruptedException {
        if ("HEAD".equals(branch)) throw new IOException("游离 HEAD 无法同步，请先切换到分支。");
        ExecResult result = runGit(root, 10, "for-each-ref",
                "--format=%(upstream:remotename)%00%(upstream:remoteref)", "refs/heads/" + branch);
        String[] parts = result.stdout.stripTrailing().split("\0", -1);
        if (result.exitCode != 0 || parts.length != 2 || parts[0].isBlank() ||
                !parts[1].startsWith("refs/heads/") || parts[0].startsWith("-")) {
            throw new IOException("未能确定 " + branch + " 的上游分支，请先设置跟踪关系。");
        }
        return new Upstream(parts[0], parts[1]);
    }

    enum DiffKind {
        FULL("整文件  ·  相对 HEAD"), STAGED("已暂存  ·  相对 HEAD"), WORKING("未暂存  ·  相对暂存区");
        private final String title;
        DiffKind(String title) { this.title = title; }
        @Override public String toString() { return title; }
    }

    public static String getFileDiff(Path repoRoot, ChangedFile file)
            throws IOException, InterruptedException {
        return getFileDiff(repoRoot, file, DiffKind.FULL, () -> true);
    }

    static String getFileDiff(Path repoRoot, ChangedFile file, DiffKind kind, BooleanSupplier current)
            throws IOException, InterruptedException {
        return diffText(repoRoot, file, kind, current, false);
    }

    static String reviewDiff(Path root, ChangedFile file, DiffKind kind) throws IOException, InterruptedException {
        return diffText(root, file, kind, () -> true, true);
    }

    private static String diffText(Path repoRoot, ChangedFile file, DiffKind kind, BooleanSupplier current, boolean review)
            throws IOException, InterruptedException {
        int cap = review ? 8 * 1024 * 1024 : PREVIEW_BYTES;
        if (!current.getAsBoolean()) return null;
        if (file == null) {
            return "";
        }
        if (Files.isDirectory(repoRoot.resolve(file.path), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            return "(目录或子模块，跳过内容预览)";
        if (kind == DiffKind.STAGED && file.isUntracked()) return "该文件尚未暂存。";
        boolean initial = file.revision != null && file.revision.endsWith(":(initial)");
        if (file.isUntracked() || (initial && kind == DiffKind.FULL && file.isPartial())) {
            Path p = repoRoot.resolve(file.path);
            if (!Files.isRegularFile(p)) {
                return "(目录或非普通文件，跳过内容预览)";
            }
            if (Files.isSymbolicLink(p)) return "(符号链接，跳过内容预览)";
            byte[] all;
            try (InputStream in = Files.newInputStream(p)) {
                all = in.readNBytes((review ? cap : 64 * 1024) + 1);
            }
            if (review && all.length > cap) throw new IOException("文件超过 8 MiB，未展示全文，请单独核对。");
            int limit = review ? all.length : Math.min(all.length, 64 * 1024);
            for (int i = 0; i < limit; i++) {
                if (all[i] == 0) {
                    return "(二进制文件，跳过文本预览，大小: " + Files.size(p) + " bytes)";
                }
            }
            String preview = decodeSmartText(all, limit);
            if (all.length > limit) {
                preview += "\n\n... (未跟踪文件过大，仅展示前 64KB) ...";
            }
            return (file.isUntracked() ? "[未跟踪新文件] " : "[首次提交的工作区内容] ") + file.path + "\n----------------------------------------\n" + preview;
        }

        RawExecResult diff;
        synchronized (GitActivity.lock(repoRoot)) {
            // 可能在等待其他 Git 操作时已切换选中行，过期请求不再启动进程。
            if (!current.getAsBoolean()) return null;
            var args = new ArrayList<>(List.of("diff", "--no-ext-diff", "--no-textconv", "--no-color"));
            if (kind == DiffKind.STAGED || (kind == DiffKind.FULL && initial)) args.add("--cached");
            else if (kind == DiffKind.FULL) args.add("HEAD");
            args.add("--");
            if (file.oldPath != null && kind != DiffKind.WORKING) args.add(file.oldPath);
            args.add(file.path);
            diff = runGitLimited(repoRoot, 20, cap + 1, args.toArray(String[]::new));
        }
        if (diff.exitCode != 0) throw new IOException(new String(diff.stderrBytes, StandardCharsets.UTF_8));
        byte[] rawBytes = diff.stdoutBytes;
        if (rawBytes == null || rawBytes.length == 0) {
            return "(无文本差异或仅文件权限/空变更，状态: " + file.status + ")";
        }
        if (review) {
            if (rawBytes.length > cap) throw new IOException("单文件差异超过 8 MiB，未展示全文，请单独核对。");
            return decodeSmartText(rawBytes, rawBytes.length);
        }
        String out = decodeSmartText(rawBytes, Math.min(rawBytes.length, MAX_DIFF_CHARS * 3));
        if (out.trim().isEmpty()) {
            return "(无文本差异或仅文件权限/空变更，状态: " + file.status + ")";
        }
        if (out.length() > MAX_DIFF_CHARS || rawBytes.length > PREVIEW_BYTES) {
            return out.substring(0, Math.min(out.length(), MAX_DIFF_CHARS)) + "\n\n... (Diff 超过 120KB，已截断以防卡顿) ...";
        }
        return out;
    }

    /**
     * 仅暂存勾选的文件。
     */
    public static int stageOnly(Path repoRoot, List<ChangedFile> selectedFiles)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(repoRoot)) {
            if (selectedFiles == null || selectedFiles.isEmpty()) {
                throw new IOException("请至少勾选 1 个需要暂存 (git add) 的文件。");
            }
            validateSelection(repoRoot, selectedFiles);
            List<String> pathsToAdd = selectedFiles.stream().map(f -> f.path).distinct().toList();
            if (selectedFiles.stream().anyMatch(ChangedFile::isConflict)) throw new IOException("请通过冲突解决面板处理。");
            runPathCommand(repoRoot, pathsToAdd, "add", "-A");
            // git add 只写索引，工作区内容没有变化，无需强制刷新 IDEA 的文件缓存。
            return selectedFiles.size();
        }
    }

    /**
     * 仅暂存指定的绝对/相对文件路径列表（供编辑器右键“低 IO git add 当前文件”使用）。
     */
    public static int stageFilePaths(Path repoRoot, List<Path> files)
            throws IOException, InterruptedException {
        if (files == null || files.isEmpty()) {
            throw new IOException("未选中任何文件。");
        }
        Path normRoot = repoRoot.toAbsolutePath().normalize();
        List<String> relPaths = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Path f : files) {
            Path normF = f.toAbsolutePath().normalize();
            if (!normF.startsWith(normRoot)) {
                throw new IOException("所选文件不属于同一仓库，请分别暂存。");
            }
            String rel = normRoot.relativize(normF).toString().replace('\\', '/');
            if (!rel.isEmpty() && seen.add(rel)) {
                relPaths.add(rel);
            }
        }
        if (relPaths.isEmpty()) {
            throw new IOException("当前文件不在该 Git 仓库范围内。");
        }
        synchronized (GitActivity.lock(normRoot)) {
            Set<String> paths = File.separatorChar == '\\' ? new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER)
                    : new java.util.HashSet<>();
            paths.addAll(relPaths);
            for (var f : readStatus(normRoot, false, paths).files()) {
                if (f.isConflict()) throw new IOException("请先处理仓库冲突。");
                if ((f.isPartial() || (f.status.startsWith("D") && f.stamp != null))
                        && (paths.contains(f.path) || (f.oldPath != null && paths.contains(f.oldPath))))
                    throw new IOException(f.path + " 已部分暂存。请在快速提交窗口核对差异后确认整文件暂存。");
            }
            runPathCommand(normRoot, relPaths, "add", "-A");
        }
        return relPaths.size();
    }

    private static List<String> collectStagePaths(List<ChangedFile> files) throws IOException {
        Set<String> paths = new LinkedHashSet<>();
        for (ChangedFile file : files) {
            if (file.isConflict()) throw new IOException("请通过冲突解决面板处理 " + file.path);
            if (file.oldPath != null) paths.add(file.oldPath);
            paths.add(file.path);
        }
        return new ArrayList<>(paths);
    }

    private static void runPathCommand(Path root, List<String> paths, String... args)
            throws IOException, InterruptedException {
        if (paths.isEmpty()) throw new IOException("未指定文件");
        for (String path : paths) {
            if (path.isEmpty() || Files.isDirectory(root.resolve(path), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new IOException("仅支持文件，不能递归操作目录或子模块: " + path);
        }
        byte[] input = (String.join("\0", paths) + "\0").getBytes(StandardCharsets.UTF_8);
        List<String> command = new ArrayList<>(List.of(args));
        command.add("--pathspec-from-file=-");
        command.add("--pathspec-file-nul");
        checkedInput(root, command, input);
    }

    private static void checkedInput(Path root, List<String> command, byte[] input)
            throws IOException, InterruptedException {
        RawExecResult result = runWithInput(root, 60, 128 * 1024, input, command.toArray(String[]::new));
        if (result.exitCode != 0) {
            String error = new String(result.stderrBytes, StandardCharsets.UTF_8).strip();
            if (error.isEmpty()) error = new String(result.stdoutBytes, StandardCharsets.UTF_8).strip();
            throw new IOException("git " + command.get(0) + " 失败: " + GitErrors.describe(error));
        }
    }

    private static void commitFiles(Path root, List<String> paths, String message) throws IOException, InterruptedException {
        byte[] body = message.strip().getBytes(StandardCharsets.UTF_8);
        // 短路径列表直接传参，说明经管道写入。超过保守命令行上限时，路径列表改走管道。
        if (paths.stream().mapToLong(p -> p.getBytes(StandardCharsets.UTF_8).length + 4L).sum() <= 6000) {
            List<String> command = new ArrayList<>(List.of("commit", "--only", "-F", "-", "--"));
            command.addAll(paths);
            checkedInput(root, command, body);
            return;
        }
        Path msg = Files.createTempFile("lowio-commit-", ".txt");
        try {
            Files.write(msg, body);
            runPathCommand(root, paths, "commit", "--only", "-F", msg.toAbsolutePath().toString());
        } finally {
            Files.deleteIfExists(msg);
        }
    }

    /** 只提交已确认的整个索引。提交前检查增删、重命名、分支、HEAD 及每个索引对象。 */
    static CommitResult commitIndex(Path root, List<ChangedFile> approved, String message)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            if (message == null || message.isBlank() || approved.isEmpty())
                throw new IOException("请勾选暂存文件并填写提交说明。");
            requireNormalState(root);
            Status status = readStatus(root, false);
            Map<String, ChangedFile> staged = new LinkedHashMap<>();
            for (var f : status.files()) {
                if (f.isConflict()) throw new IOException("请先处理冲突。");
                if (f.staged()) staged.put(f.path, f);
            }
            for (var original : approved) {
                var now = staged.remove(original.path);
                if (now == null || !original.staged() || !now.revision.equals(original.revision)
                        || !now.indexEntry.equals(original.indexEntry)
                        || !java.util.Objects.equals(now.oldPath, original.oldPath))
                    throw new IOException("暂存内容或分支已变化，请刷新后重新核对。");
            }
            if (!staged.isEmpty()) throw new IOException("暂存区还有未确认的文件，未提交。");
            checkedInput(root, List.of("commit", "-F", "-"), message.strip().getBytes(StandardCharsets.UTF_8));
            return new CommitResult(status.branch(), approved.size(), false, "");
        }
    }

    private static void requireNoConflicts(Path root) throws IOException, InterruptedException {
        if (!listConflictedFiles(root).isEmpty())
            throw new IOException("存在未解决冲突，请先打开“合并分支 / 解决冲突”。");
    }

    public static CommitResult stageAndCommit(Path root, List<ChangedFile> selected, String message,
                                              boolean push) throws IOException, InterruptedException {
        return stageAndCommit(root, selected, message, push, null);
    }

    public static CommitResult stageAndCommit(Path root, List<ChangedFile> selected, String message,
                                              boolean push, String expectedBranch)
            throws IOException, InterruptedException {
        return stageAndCommit(root, selected, message, push, expectedBranch, null);
    }

    static CommitResult stageAndCommit(Path root, List<ChangedFile> selected, String message,
                                       boolean push, String expectedBranch, String expectedUpstream)
            throws IOException, InterruptedException {
        return stageAndCommit(root, selected, message, push, expectedBranch, expectedUpstream, () -> false);
    }

    static final class PushFailed extends IOException {
        PushFailed(IOException cause) { super("本地提交已完成，推送未确认，请勿重复提交。\n" + cause.getMessage(), cause); }
    }

    static CommitResult stageAndCommit(Path root, List<ChangedFile> selected, String message,
                                       boolean push, String expectedBranch, String expectedUpstream,
                                       BooleanSupplier cancelled) throws IOException, InterruptedException {
        if (selected == null || selected.isEmpty() || message == null || message.isBlank())
            throw new IOException("请勾选文件并填写提交说明。");
        synchronized (GitActivity.lock(root)) {
            requireNormalState(root);
            if (selected.stream().anyMatch(ChangedFile::isPartial))
                throw new IOException("有部分暂存的文件。请使用“仅提交暂存区”，或先确认整文件暂存。");
            Status status = validateSelection(root, selected);
            String branch = status.branch();
            if (expectedBranch != null && !branch.equals(expectedBranch))
                throw new IOException("当前分支已变更，请刷新后重新提交。");
            Upstream target = push ? upstream(root, branch) : null;
            if (push) {
                if (expectedUpstream != null && (!expectedUpstream.equals(status.tracking())
                        || !expectedUpstream.equals(target.remote() + "/" + target.ref().substring("refs/heads/".length()))))
                    throw new IOException("上游已经变化或存在自定义映射，请核对后单独推送。");
                checkPushRemote(root, branch, target);
            }
            if (cancelled.getAsBoolean()) throw new IOException("已取消，未创建提交。");
            List<String> paths = collectStagePaths(selected);
            List<String> untracked = selected.stream().filter(ChangedFile::isUntracked).map(f -> f.path).toList();
            // --only 直接读取工作区，已跟踪文件无需预先覆盖暂存区。
            if (!untracked.isEmpty()) runPathCommand(root, untracked, "add", "-A");
            commitFiles(root, paths, message);
            refreshSpecificFilesInVfs(root, paths);
            String output = "";
            if (push) {
                try {
                    checkPushRemote(root, branch, target);
                    if (!branch.equals(getCurrentBranch(root)) || !target.equals(upstream(root, branch)))
                        throw new IOException("分支或上游已变更");
                    ExecResult result = network(root, cancelled, "push", "--", target.remote(),
                            "HEAD:" + target.ref());
                    if (result.exitCode != 0) throw new IOException(GitErrors.describe(result.combinedOutput()));
                    output = result.combinedOutput();
                } catch (IOException e) {
                    throw new PushFailed(e);
                }
            }
            return new CommitResult(branch, selected.size(), push, output);
        }
    }

    // 非模态对话框可能在切换分支、暂存或解决冲突后仍保持打开。
    private static Status validateSelection(Path root, List<ChangedFile> selected)
            throws IOException, InterruptedException {
        Set<String> requested = new java.util.HashSet<>();
        for (ChangedFile file : selected) requested.add(file.path);
        Status status = readStatus(root, false, requested);
        Map<String, ChangedFile> current = new LinkedHashMap<>();
        for (ChangedFile file : status.files()) {
            if (file.isConflict()) throw new IOException("存在未解决冲突，请先通过冲突解决面板处理。");
            current.put(file.path, file);
        }
        for (ChangedFile file : selected) {
            ChangedFile actual = current.get(file.path);
            Path path = root.resolve(file.path);
            if (file.revision == null || !file.revision.equals(status.branch() + ":" + status.oid()))
                throw new IOException("分支或 HEAD 已变化，请刷新并重新选择文件。");
            boolean changed = file.isUntracked()
                    ? actual != null || file.stamp == null || !file.stamp.equals(FileStamp.read(path))
                    : actual == null || !actual.status.equals(file.status)
                      || !java.util.Objects.equals(actual.indexEntry, file.indexEntry)
                      || !java.util.Objects.equals(actual.stamp, file.stamp)
                      || !java.util.Objects.equals(actual.oldPath, file.oldPath);
            boolean directory = Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (changed || directory
                    || (file.status.startsWith("D") && Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    || (file.oldPath != null && Files.exists(root.resolve(file.oldPath), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSameFile(path, root.resolve(file.oldPath)))) {
                throw new IOException("选中文件状态已变化，请刷新并核对: " + file.path);
            }
        }
        return status;
    }

    private static void checkPushRemote(Path root, String branch, Upstream target)
            throws IOException, InterruptedException {
        // 一次读取与推送相关的设置，不读取或记录凭据和远程 URL。
        ExecResult config = runGit(root, 10, "config", "-z", "--get-regexp",
                "^(push\\.default|branch\\..*\\.pushremote|remote\\.(pushdefault|.*\\.push))$");
        if (config.exitCode != 0 && config.exitCode != 1)
            throw new IOException("无法确定 Git 推送配置，已停止推送。");
        Map<String, String> settings = new LinkedHashMap<>();
        if (config.exitCode == 0) {
            for (String record : config.stdout.split("\0")) {
                int newline = record.indexOf('\n');
                if (newline < 0) throw new IOException("推送配置缺少值，请检查 Git 设置。");
                settings.put(record.substring(0, newline), record.substring(newline + 1));
            }
        }
        String mode = settings.get("push.default");
        if (mode != null) {
            String policy = mode.strip().toLowerCase(java.util.Locale.ROOT);
            boolean sameName = target.ref().equals("refs/heads/" + branch);
            if (!(policy.equals("upstream") || policy.equals("tracking")
                    || (sameName && (policy.equals("current") || policy.equals("simple")))))
                throw new IOException("push.default=" + policy + " 与单分支上游推送不匹配，请仅提交后单独推送。");
        }
        String remote = settings.getOrDefault("branch." + branch + ".pushremote",
                settings.getOrDefault("remote.pushdefault", target.remote()));
        if (!remote.equals(target.remote()) || ".".equals(remote) || settings.containsKey("remote." + remote + ".push"))
            throw new IOException("推送目标与上游不同、为本地分支或设有推送映射，请仅提交后单独推送。");
    }

    private static Path gitDirectory(Path root) throws IOException, InterruptedException {
        // 普通工作树直接检查本地标记。独立工作树、子模块和自定义 Git 目录仍交给 Git 定位。
        Path local = root.resolve(".git");
        if (System.getenv("GIT_DIR") == null && System.getenv("GIT_WORK_TREE") == null
                && System.getenv("GIT_COMMON_DIR") == null
                && Files.isDirectory(local, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(local.resolve("HEAD"))
                && Files.isDirectory(local.resolve("objects")) && Files.isDirectory(local.resolve("refs"))) {
            return local;
        }
        ExecResult gitDir = runGit(root, 10, "rev-parse", "--absolute-git-dir");
        if (gitDir.exitCode != 0) throw new IOException(gitDir.combinedOutput());
        if (gitDir.stdout.isBlank()) throw new IOException("无法确认仓库状态。");
        return Path.of(gitDir.stdout.stripTrailing());
    }

    static void requireNormalState(Path root) throws IOException, InterruptedException {
        Path dir = gitDirectory(root);
        for (String marker : List.of("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD",
                "rebase-merge", "rebase-apply", "sequencer")) {
            if (!Files.notExists(dir.resolve(marker)))
                throw new IOException("仓库存在未完成的合并、变基或拣选，请先通过对应流程完成或中止。");
        }
    }

    /**
     * 撤销选中的已跟踪文件改动（Git CLI）：
     * - 对 HEAD 中存在的文件执行 git checkout HEAD -- <path> 彻底回滚；
     * - 对仅在暂存区的新增文件执行 git reset HEAD -- <path> 取消暂存（不误删磁盘新文件）；
     * - 对未跟踪文件 (??) 跳过以防误删。
     */
    public static int revertTrackedFiles(Path repoRoot, List<ChangedFile> selectedFiles)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(repoRoot)) {
            if (selectedFiles == null || selectedFiles.isEmpty()) {
                throw new IOException("请至少勾选 1 个需要撤销改动的文件。");
            }
            requireNormalState(repoRoot);
            validateSelection(repoRoot, selectedFiles);
            List<String> trackedPaths = new ArrayList<>();
            List<String> newlyAddedPaths = new ArrayList<>();
            for (ChangedFile cf : selectedFiles) {
                if (cf.isUntracked()) {
                    continue;
                }
                if (cf.isConflict() || cf.oldPath != null) throw new IOException("冲突或重命名文件请单独处理。");
                if (cf.status.startsWith("A")) {
                    newlyAddedPaths.add(cf.path);
                } else {
                    trackedPaths.add(cf.path);
                }
            }
            if (trackedPaths.isEmpty() && newlyAddedPaths.isEmpty()) {
                throw new IOException("所选文件均为未跟踪新文件 (??)，为防止误删不会自动删除磁盘文件。");
            }
            if (!newlyAddedPaths.isEmpty()) {
                runPathCommand(repoRoot, newlyAddedPaths, "reset", "HEAD");
            }
            if (!trackedPaths.isEmpty()) {
                runPathCommand(repoRoot, trackedPaths, "checkout", "HEAD");
            }
            List<String> allRefreshed = new ArrayList<>(trackedPaths);
            allRefreshed.addAll(newlyAddedPaths);
            refreshSpecificFilesInVfs(repoRoot, allRefreshed);
            return allRefreshed.size();
        }
    }

    public static PullResult singleBranchPull(Path repoRoot) throws IOException, InterruptedException {
        return singleBranchPull(repoRoot, () -> false);
    }

    static PullResult singleBranchPull(Path repoRoot, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(repoRoot)) {
            if (cancelled.getAsBoolean()) throw new IOException("已取消拉取。");
            String branch = getCurrentBranch(repoRoot);
            if (branch.isEmpty() || "HEAD".equals(branch)) {
                throw new IOException("当前处于游离 HEAD 状态，请先切换到具体分支后再拉取。");
            }

            requireNormalState(repoRoot);
            Upstream target = upstream(repoRoot, branch);
            String beforeSha = null;
            ExecResult headRes = runGit(repoRoot, 15, "rev-parse", "HEAD");
            if (headRes.exitCode == 0) {
                beforeSha = headRes.stdout.trim();
            }

            ExecResult pullRes = network(repoRoot, cancelled, "pull", "--no-tags", "--no-edit", "--", target.remote(), target.ref());
            if (pullRes.exitCode != 0) {
                List<String> conflicts = listConflictedFiles(repoRoot);
                if (!conflicts.isEmpty()) {
                    refreshSpecificFilesInVfs(repoRoot, conflicts);
                    return new PullResult(branch, conflicts.size(), pullRes.combinedOutput(), true);
                }
                throw new IOException("拉取当前分支失败 (git pull --no-tags " + target.remote() + " " + target.ref() + "):\n" + GitErrors.describe(pullRes.combinedOutput()));
            }

            List<String> updatedPaths = changedPaths(repoRoot, beforeSha);
            refreshSpecificFilesInVfs(repoRoot, updatedPaths);
            return new PullResult(branch, updatedPaths.size(), pullRes.combinedOutput(), false);
        }
    }

    /**
     * 列出可合并进当前分支的本地与远端分支（Git CLI）。
     */
    static List<String> listMergeableBranches(Path repoRoot, String current) throws IOException, InterruptedException {
        ExecResult res = runGit(repoRoot, 20, "branch", "-a", "--format=%(refname:short)");
        if (res.exitCode != 0) {
            throw new IOException("获取分支列表失败: " + res.combinedOutput());
        }
        List<String> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String ln : res.stdout.split("\\r?\\n")) {
            String b = ln.trim();
            if (b.isEmpty() || b.equals(current) || "HEAD".equals(b) || b.endsWith("/HEAD")) {
                continue;
            }
            if (seen.add(b)) {
                list.add(b);
            }
        }
        return list;
    }

    static List<String> changedPaths(Path root, String before) throws IOException, InterruptedException {
        if (before == null) return List.of();
        ExecResult names = runGit(root, 20, "diff", "--name-only", "--no-renames", "-z", before, "HEAD");
        if (names.exitCode != 0 || names.stdout.isEmpty()) return List.of();
        return List.of(names.stdout.split("\0"));
    }

    // 以索引中的实际阶段和对象 ID 判断冲突，命令错误不能解释为文件删除。
    static Map<String, Map<Integer, String>> conflicts(Path root) throws IOException, InterruptedException {
        ExecResult result = runGit(root, 20, "ls-files", "-u", "-z");
        if (result.exitCode != 0) throw new IOException("读取冲突索引失败: " + result.combinedOutput());
        Map<String, Map<Integer, String>> entries = new LinkedHashMap<>();
        if (result.stdout.isEmpty()) return entries;
        for (String record : result.stdout.split("\0")) {
            int tab = record.indexOf('\t');
            if (tab < 3 || record.charAt(tab - 2) != ' ') throw new IOException("冲突索引格式异常");
            int stage = record.charAt(tab - 1) - '0';
            if (stage < 1 || stage > 3) throw new IOException("冲突索引阶段错误");
            entries.computeIfAbsent(record.substring(tab + 1), k -> new LinkedHashMap<>())
                    .put(stage, record.substring(0, tab - 2));
        }
        return entries;
    }

    public static List<String> listConflictedFiles(Path root) throws IOException, InterruptedException {
        return new ArrayList<>(conflicts(root).keySet());
    }

    // 绑定工作树、分支、当前提交和本次 MERGE_HEAD 的内容与文件身份。
    record MergeSession(Path directory, String branchRef, String head, String target, FileStamp marker) {
        boolean merging() { return marker != null; }
        String branch() {
            return branchRef.startsWith("ref: refs/heads/") ? branchRef.substring("ref: refs/heads/".length()) : "HEAD";
        }
    }

    static MergeSession mergeSession(Path root) throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            ExecResult info = runGit(root, 10, "rev-parse", "--absolute-git-dir", "HEAD");
            String[] parts = info.stdout.stripTrailing().split("\\r?\\n");
            if (info.exitCode != 0 || parts.length != 2) throw new IOException("无法确定当前合并状态。");
            Path dir = Path.of(parts[0]);
            Path marker = dir.resolve("MERGE_HEAD");
            FileStamp stamp = FileStamp.read(marker);
            return new MergeSession(dir, Files.readString(dir.resolve("HEAD")).strip(), parts[1],
                    stamp == null ? "" : Files.readString(marker).strip(), stamp);
        }
    }

    static void checkSession(Path root, MergeSession expected) throws IOException, InterruptedException {
        if (expected == null || !expected.equals(mergeSession(root)))
            throw new IOException("当前合并或分支已经变化，请关闭旧窗口并重新打开。");
    }

    record ConflictEntry(Map<Integer, String> stages, FileStamp stamp) {}

    static Map<String, ConflictEntry> conflictEntries(Path root, MergeSession session)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            checkSession(root, session);
            Map<String, ConflictEntry> files = new LinkedHashMap<>();
            for (var entry : conflicts(root).entrySet()) {
                files.put(entry.getKey(), new ConflictEntry(Map.copyOf(entry.getValue()),
                        FileStamp.read(root.resolve(entry.getKey()))));
            }
            return files;
        }
    }

    private static void checkConflictFile(Path root, String path, ConflictEntry entry) throws IOException {
        if (entry == null || !java.util.Objects.equals(entry.stamp(), FileStamp.read(root.resolve(path))))
            throw new IOException("文件已被编辑，未覆盖。请先保留手动修改，再刷新列表: " + path);
    }

    private static Map<Integer, String> requireConflict(Path root, String path, Map<Integer, String> expected)
            throws IOException, InterruptedException {
        Map<Integer, String> current = conflicts(root).get(path);
        if (current == null || (expected != null && !expected.equals(current)))
            throw new IOException("冲突已变更或已解决，请刷新列表: " + path);
        return current;
    }

    /**
     * Git CLI 合并指定分支到当前分支；若产生冲突则返回 hasConflicts=true 及冲突文件清单。
     */
    static MergeExecResult mergeBranch(Path repoRoot, String branchName, MergeSession expected)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(repoRoot)) {
            if (branchName == null || branchName.trim().isEmpty()) {
                throw new IOException("请指定要合并的分支名。");
            }
            String target = branchName.trim();
            requireNormalState(repoRoot);
            checkSession(repoRoot, expected);
            if ("HEAD".equals(expected.branch())) throw new IOException("请先切换到本地分支再合并。");
            ExecResult res = runGit(repoRoot, DEFAULT_TIMEOUT_SEC, "merge", "--no-edit", "--no-overwrite-ignore", "--", target);
            if (res.exitCode == 0) {
                refreshSpecificFilesInVfs(repoRoot, changedPaths(repoRoot, expected.head()));
                return new MergeExecResult(target, false, new ArrayList<>(), res.combinedOutput());
            }
            List<String> conflicts = listConflictedFiles(repoRoot);
            if (!conflicts.isEmpty()) {
                refreshSpecificFilesInVfs(repoRoot, conflicts);
                return new MergeExecResult(target, true, conflicts, res.combinedOutput());
            }
            throw new IOException("合并分支失败 (git merge " + target + "):\n" + res.combinedOutput());
        }
    }

    /**
     * 通过Git CLI 读取冲突文件的三方原始字节：:2: (Ours)、:1: (Base)、:3: (Theirs)，保留原文件编码（UTF-8/GBK）。
     */
    static ConflictStages readConflictStages(Path repoRoot, String relPath, MergeSession session,
                                                         ConflictEntry expected) throws IOException, InterruptedException {
        synchronized (GitActivity.lock(repoRoot)) {
            checkSession(repoRoot, session);
            checkConflictFile(repoRoot, relPath, expected);
            Map<Integer, String> snapshot = requireConflict(repoRoot, relPath, expected.stages());
            if (!snapshot.containsKey(2) || !snapshot.containsKey(3))
                throw new IOException("此冲突涉及删除，请明确选择保留或删除的一方。");
            if (expected.stamp() != null && expected.stamp().size() > ConflictBlobs.MAX_BYTES)
                throw new IOException(ConflictBlobs.TOO_LARGE);
            List<String> ids = new ArrayList<>();
            for (int stage : new int[]{2, 1, 3}) {
                String entry = snapshot.get(stage);
                if (entry == null) continue;
                String id = entry.substring(entry.lastIndexOf(' ') + 1);
                if (!id.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("冲突对象 ID 无效");
                ids.add(id);
            }
            byte[] input = (String.join("\n", ids) + "\n").getBytes(StandardCharsets.US_ASCII);
            byte[] headers = readObjects(repoRoot, input, 1024, "--batch-check");
            int length = ConflictBlobs.checkedLength(ids, headers);
            byte[][] bodies = ConflictBlobs.parse(ids, readObjects(repoRoot, input, length, "--batch"));
            checkSession(repoRoot, session);
            requireConflict(repoRoot, relPath, snapshot);
            checkConflictFile(repoRoot, relPath, expected);
            return new ConflictStages(bodies[0], bodies.length == 3 ? bodies[1] : new byte[0],
                    bodies[bodies.length - 1], snapshot);
        }
    }

    private static byte[] readObjects(Path root, byte[] input, int length, String mode)
            throws IOException, InterruptedException {
        var raw = runWithInput(root, 20, length + 1, input, "cat-file", mode);
        if (raw.exitCode != 0 || raw.stdoutBytes.length > length) throw new IOException("读取冲突对象失败或大小异常");
        return raw.stdoutBytes;
    }

    static void resolveConflictBySide(Path root, String path, boolean ours, MergeSession session,
                                      ConflictEntry expected, boolean confirmedDelete) throws IOException, InterruptedException {
        resolveBatch(root, List.of(path), ours, session, Map.of(path, expected),
                confirmedDelete ? Set.of(path) : Set.of());
    }

    static void resolveBatch(Path root, List<String> paths, boolean ours, MergeSession session,
                             Map<String, ConflictEntry> expected, Set<String> confirmedDeletes)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            if (paths.isEmpty() || new LinkedHashSet<>(paths).size() != paths.size())
                throw new IOException("请选择有效的冲突文件。");
            checkSession(root, session);
            var before = conflicts(root);
            List<String> keep = new ArrayList<>(), remove = new ArrayList<>();
            for (String path : paths) {
                ConflictEntry entry = expected.get(path);
                checkConflictFile(root, path, entry);
                if (!entry.stages().equals(before.get(path))) throw new IOException("冲突已变化，请刷新: " + path);
                if (entry.stages().containsKey(ours ? 2 : 3)) keep.add(path);
                else if (confirmedDeletes.contains(path) && entry.stages().containsKey(ours ? 3 : 2)) remove.add(path);
                else throw new IOException("未确认删除，已停止: " + path);
            }
            try {
                if (!keep.isEmpty()) {
                    runPathCommand(root, keep, "checkout", ours ? "--ours" : "--theirs");
                    var saved = new LinkedHashMap<String, FileStamp>();
                    for (String path : keep) saved.put(path, FileStamp.read(root.resolve(path)));
                    checkSession(root, session);
                    var current = conflicts(root);
                    for (String path : paths) {
                        if (!expected.get(path).stages().equals(current.get(path)))
                            throw new IOException("冲突索引已变化，请核对并刷新: " + path);
                    }
                    for (String path : keep) {
                        var stamp = saved.get(path);
                        if (stamp == null || stamp.directory() || !stamp.equals(FileStamp.read(root.resolve(path))))
                            throw new IOException("检出后文件发生变化，未暂存: " + path);
                    }
                    runPathCommand(root, keep, "add");
                }
                if (!remove.isEmpty()) {
                    if (!keep.isEmpty()) {
                        checkSession(root, session);
                        var current = conflicts(root);
                        for (String path : remove) {
                            if (!expected.get(path).stages().equals(current.get(path)))
                                throw new IOException("冲突索引已变化，未删除: " + path);
                        }
                    }
                    for (String path : remove) checkConflictFile(root, path, expected.get(path));
                    runPathCommand(root, remove, "rm");
                }
            } finally {
                refreshSpecificFilesInVfs(root, paths);
            }
        }
    }

    static void markConflictResolved(Path root, String path, MergeSession session, Map<Integer, String> expected)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            checkSession(root, session);
            requireConflict(root, path, expected);
            if (!Files.isRegularFile(root.resolve(path))) throw new IOException("冲突文件不存在: " + path);
            ExecResult add = runGit(root, 20, "add", "--", path);
            if (add.exitCode != 0) throw new IOException("标记冲突已解决失败: " + add.combinedOutput());
            refreshSpecificFilesInVfs(root, List.of(path));
        }
    }

    record MergeReview(MergeSession session, String raw, List<String> paths) {}

    static MergeReview reviewMerge(Path root, MergeSession session)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            checkSession(root, session);
            if (!session.merging()) throw new IOException("当前不在合并中。");
            requireNoConflicts(root);
            ExecResult result = runGit(root, 20, "diff", "--cached", "--raw", "--no-abbrev",
                    "--no-ext-diff", "--no-renames", "-z", "HEAD");
            if (result.exitCode != 0) throw new IOException("无法核对暂存区: " + result.combinedOutput());
            List<String> paths = new ArrayList<>();
            if (!result.stdout.isEmpty()) {
                String[] fields = result.stdout.split("\0");
                if (fields.length % 2 != 0) throw new IOException("无法解析合并文件清单。");
                for (int i = 0; i < fields.length; i += 2) {
                    String type = fields[i].substring(fields[i].lastIndexOf(' ') + 1);
                    if ("U".equals(type)) throw new IOException("合并仍有冲突，请先刷新。");
                    paths.add(type + "  " + fields[i + 1].replace("\n", "\\n").replace("\r", "\\r"));
                }
            }
            return new MergeReview(session, result.stdout, List.copyOf(paths));
        }
    }

    static String finishMergeCommit(Path repoRoot, MergeReview approved)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(repoRoot)) {
            if (approved == null || !approved.equals(reviewMerge(repoRoot, approved.session())))
                throw new IOException("暂存区已经变化，未提交。请重新核对合并清单。");
            ExecResult res = runGit(repoRoot, 60, "commit", "--no-edit");
            if (res.exitCode != 0) {
                throw new IOException("完成合并提交失败 (git commit --no-edit):\n" + res.combinedOutput());
            }
            return res.combinedOutput();
        }
    }

    /**
     * 安全中止当前合并（git merge --abort）。
     */
    static String abortMerge(Path repoRoot, MergeSession session) throws IOException, InterruptedException {
        synchronized (GitActivity.lock(repoRoot)) {
            checkSession(repoRoot, session);
            if (!session.merging()) throw new IOException("当前不在合并中。");
            ExecResult paths = runGit(repoRoot, 20, "diff", "--name-only", "--no-renames", "-z", "HEAD");
            checkSession(repoRoot, session);
            ExecResult res = runGit(repoRoot, 30, "merge", "--abort");
            if (res.exitCode != 0) {
                throw new IOException("中止合并失败 (git merge --abort):\n" + res.combinedOutput());
            }
            if (paths.exitCode == 0 && !paths.stdout.isEmpty()) refreshSpecificFilesInVfs(repoRoot, List.of(paths.stdout.split("\0")));
            return res.combinedOutput();
        }
    }

    public static List<String> applyWindowsLowIoGitConfig(Path repoRoot, boolean globalScope)
            throws IOException, InterruptedException {
        String scopeFlag = globalScope ? "--global" : "--local";
        Path workDir = repoRoot;
        String[][] entries = new String[][]{
                {"core.untrackedCache", "true"},
                {"core.fscache", "true"},
                {"core.preloadindex", "true"}
        };
        List<String> applied = new ArrayList<>();
        for (String[] kv : entries) {
            ExecResult res = runGit(workDir, 15, "config", scopeFlag, kv[0], kv[1]);
            if (res.exitCode != 0) {
                throw new IOException("写入 Git 配置失败 (" + kv[0] + "): " + res.combinedOutput());
            }
            applied.add(kv[0] + " = " + kv[1]);
        }
        return applied;
    }

    static void refreshSpecificFilesInVfs(Path repoRoot, List<String> relPaths) {
        if (relPaths == null || relPaths.isEmpty()) {
            return;
        }
        try {
            if (ApplicationManager.getApplication() == null) {
                return;
            }
            List<File> files = new ArrayList<>(relPaths.size());
            for (String rel : relPaths) {
                files.add(repoRoot.resolve(rel).toFile());
            }
            for (int i = 0; i < files.size(); i += MAX_VFS_REFRESH_FILES) {
                int end = Math.min(i + MAX_VFS_REFRESH_FILES, files.size());
                VfsUtil.markDirtyAndRefresh(true, false, false, files.subList(i, end).toArray(File[]::new));
            }
        } catch (Throwable ignored) {
        }
    }
}
