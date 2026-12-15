package com.lowiogit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.lowiogit.GitCliRunner.runGit;

/** Only reads and writes Git configuration. Never calls a credential helper or reads stored passwords. */
final class WincredConfig {
    private static final String KEY = "credential.helper";
    private static final List<String> WINCRED = List.of("", "wincred");
    private static List<String> previous;
    private static String changedOrigin;

    private record Entry(String scope, String origin, String value) {}

    static boolean windows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }

    static void requireInstalled(Path root) throws IOException, InterruptedException {
        if (!windows()) throw new IOException("Wincred 仅支持 Windows 版 Git。");
        var result = runGit(root, 15, "--exec-path");
        if (result.exitCode != 0 || result.stdout.isBlank()
                || !Files.isRegularFile(Path.of(result.stdout.strip()).resolve("git-credential-wincred.exe")))
            throw new IOException("当前 Git 安装目录中没有找到 git-credential-wincred.exe，未修改凭据助手。");
    }

    private static List<Entry> read(Path root, boolean global) throws IOException, InterruptedException {
        var args = new ArrayList<>(List.of("config", "--show-origin", "--show-scope", "--null", "--get-all"));
        if (global) args.add("--global");
        args.add(KEY);
        var result = runGit(root, 15, args.toArray(String[]::new));
        if (result.exitCode == 1 && result.stdout.isEmpty()) return List.of();
        if (result.exitCode != 0 || !result.stdout.endsWith("\0") || result.stdout.indexOf('\uFFFD') >= 0)
            throw new IOException("无法可靠读取 Git 凭据助手配置。");
        String[] fields = result.stdout.split("\0", -1);
        if (fields.length % 3 != 1) throw new IOException("Git 凭据助手配置格式异常。");
        var entries = new ArrayList<Entry>();
        for (int i = 0; i + 2 < fields.length; i += 3)
            entries.add(new Entry(fields[i], fields[i + 1], fields[i + 2]));
        return entries;
    }

    private static List<String> values(List<Entry> entries) {
        return entries.stream().map(Entry::value).toList();
    }

    private static boolean verified(List<Entry> effective, List<Entry> global) {
        int n = effective.size();
        return n >= 2 && WINCRED.equals(values(global)) && global.stream().allMatch(e -> e.scope.equals("global"))
                && effective.subList(n - 2, n).equals(global);
    }

    static synchronized boolean hasBackup() { return previous != null; }

    // Serialize across projects: --global is shared even when the worktree locks differ.
    static synchronized String change(Path root, boolean restore) throws IOException, InterruptedException {
        long start = System.nanoTime();
        boolean ok = false;
        try (var lease = GitActivity.enter(root)) {
            var effective = read(root, false);
            var global = read(root, true);
            var old = values(global);
            if (restore && !old.equals(WINCRED))
                throw new IOException("全局助手已变化，未清除。请先核对 git config --show-origin --get-all credential.helper。");
            if (!restore && effective.stream().anyMatch(e -> !e.scope.equals("system") && !e.scope.equals("global")))
                throw new IOException("仓库或命令行另有 credential.helper 覆盖，请先核对配置来源。未修改凭据助手。");
            if (!restore && verified(effective, global)) {
                ok = true;
                return "已核对全局助手顺序为空值 → wincred，无需重复写入。";
            }
            if (restore && previous != null && !global.get(0).origin.equals(changedOrigin))
                throw new IOException("全局配置文件来源已变化，未覆盖。");
            List<String> target = !restore ? WINCRED : previous == null ? List.of() : previous;
            // Each element is a ProcessBuilder argument. The first value has length zero, not two quotes.
            var written = new ArrayList<String>();
            unset(root);
            try {
                for (String value : target) {
                    add(root, value);
                    written.add(value);
                }
                var after = read(root, false);
                var direct = read(root, true);
                if (!values(direct).equals(target) || (!restore && !verified(after, direct)))
                    throw new IOException("写入后配置来源或顺序与预期不符。");
                if (!restore) {
                    previous = old;
                    changedOrigin = direct.get(0).origin;
                } else {
                    previous = null;
                    changedOrigin = null;
                }
            } catch (IOException | InterruptedException failure) {
                try {
                    if (!values(read(root, true)).equals(written)) throw new IOException("配置已被其他程序改动");
                    unset(root);
                    for (String value : old) add(root, value);
                    if (!values(read(root, true)).equals(old)) throw new IOException("回滚校验失败");
                } catch (IOException | InterruptedException rollback) {
                    if (failure instanceof InterruptedException || rollback instanceof InterruptedException)
                        Thread.currentThread().interrupt();
                    throw new IOException("助手设置未完成，无法确认回滚。请用 git config --show-origin --get-all credential.helper 核对。");
                }
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IOException("助手设置未完成，已恢复原全局助手值。");
            }
            ok = true;
            if (restore) return target.isEmpty() ? "已移除全局 Wincred 覆盖，继承其他层级的配置。" : "已恢复本次会话切换前的全局助手。";
            return "已验证全局 credential.helper 顺序为空值 → wincred。首次认证请在仓库终端执行 git fetch --no-tags。";
        } finally {
            GitActivity.recordPhase("OP", "op:config-helper", System.nanoTime() - start, ok ? "ok" : "failed");
        }
    }

    private static void unset(Path root) throws IOException, InterruptedException {
        var result = runGit(root, 15, "config", "--global", "--unset-all", KEY);
        if (result.exitCode != 0 && result.exitCode != 5)
            throw new IOException("无法清除全局 credential.helper，请检查全局配置是否可写。");
    }

    private static void add(Path root, String value) throws IOException, InterruptedException {
        if (runGit(root, 15, "config", "--global", "--add", KEY, value).exitCode != 0)
            throw new IOException("无法写入全局 credential.helper。");
    }
}
