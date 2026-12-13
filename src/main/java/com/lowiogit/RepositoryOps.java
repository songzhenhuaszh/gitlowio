package com.lowiogit;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.lowiogit.GitCliRunner.*;

/** 仓库面板只在用户请求时读数据，所有命令经 GitCliRunner 执行。 */
final class RepositoryOps {
    static final int PAGE = 50;
    enum Mode {
        BRANCH("本地分支"), HISTORY("提交历史"), STASH("Stash");
        private final String label;
        Mode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }
    record Item(String oid, String label) {
        @Override public String toString() { return label; }
    }
    record Page(MergeSession session, List<Item> items, boolean more) {}

    private static String checked(Path root, String... args) throws IOException, InterruptedException {
        var result = runGit(root, 60, args);
        if (result.exitCode != 0) throw new IOException(GitErrors.describe(result.combinedOutput()));
        return result.stdout;
    }

    static Page load(Path root, Mode mode, int offset, MergeSession anchor) throws IOException, InterruptedException {
        return load(root, mode, offset, anchor, null);
    }

    static Page load(Path root, Mode mode, int offset, MergeSession anchor, String file)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            var session = anchor == null ? mergeSession(root) : anchor;
            String raw = switch (mode) {
                case BRANCH -> checked(root, "for-each-ref", "--sort=refname",
                        "--format=%(objectname)%00%(refname:lstrip=2)", "refs/heads/");
                case HISTORY -> file != null ? checked(root, "log", "--follow", "--no-color", "--no-show-signature",
                        "--skip=" + offset, "-n", String.valueOf(PAGE + 1),
                        "--format=%H%x00%h  %cs  %an  ·  %s", session.head(), "--", file)
                        : checked(root, "log", "--no-color", "--no-show-signature",
                        "--skip=" + offset, "-n", String.valueOf(PAGE + 1),
                        "--format=%H%x00%h  %cs  %an  ·  %s", session.head(), "--");
                case STASH -> checked(root, "stash", "list", "--no-color", "--format=%H%x00%gd  %cs  %gs");
            };
            List<Item> items = new ArrayList<>();
            for (String line : raw.split("\\r?\\n")) {
                if (line.isBlank()) continue;
                int split = line.indexOf('\0');
                if (split < 0 || !line.substring(0, split).matches("[0-9a-f]{40}|[0-9a-f]{64}"))
                    throw new IOException("Git 列表格式异常，请刷新。");
                items.add(new Item(line.substring(0, split), line.substring(split + 1)));
            }
            boolean more = mode == Mode.HISTORY && items.size() > PAGE;
            if (more) items.remove(items.size() - 1);
            return new Page(session, List.copyOf(items), more);
        }
    }

    private static void beforeWrite(Path root, MergeSession session, boolean clean)
            throws IOException, InterruptedException {
        requireNormalState(root);
        checkSession(root, session);
        if (clean && !readStatus(root, false).files().isEmpty())
            throw new IOException("当前有已跟踪改动，请先提交或保存到 Stash。");
    }

    static void switchBranch(Path root, MergeSession session, String name, Item existing)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            beforeWrite(root, session, true);
            if (name.isBlank() || name.startsWith("-") || name.equals("HEAD") || name.contains("@{"))
                throw new IOException("请输入有效的本地分支名。");
            checked(root, "check-ref-format", "--branch", name);
            if (existing == null) {
                checked(root, "switch", "--no-overwrite-ignore", "-c", name, session.head());
            } else {
                String current = checked(root, "rev-parse", "--verify", "refs/heads/" + name).strip();
                if (!name.equals(existing.label()) || !current.equals(existing.oid()))
                    throw new IOException("目标分支已变化，请刷新。");
                checked(root, "switch", "--no-guess", "--no-overwrite-ignore", "--", name);
            }
            refreshSpecificFilesInVfs(root, changedPaths(root, session.head()));
        }
    }

    static List<String> commitPaths(Path root, String oid) throws IOException, InterruptedException {
        if (!oid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效提交。");
        String paths = checked(root, "diff-tree", "--root", "--diff-merges=first-parent", "--no-commit-id",
                "--no-ext-diff", "--name-only", "-z", "-r", oid, "--");
        return paths.isEmpty() ? List.of() : List.of(paths.split("\0"));
    }

    static List<String> stashPaths(Path root, String oid) throws IOException, InterruptedException {
        if (!oid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效的 Stash 对象。");
        String paths = checked(root, "stash", "show", "--include-untracked", "--name-only",
                "--no-ext-diff", "--no-renames", "-z", oid);
        var all = new java.util.LinkedHashSet<String>();
        if (!paths.isEmpty()) all.addAll(List.of(paths.split("\0")));
        // 工作区可能已恢复到 HEAD，但 Stash 的第二个父提交仍保存着部分暂存内容。
        String index = checked(root, "diff", "--name-only", "--no-ext-diff", "--no-renames", "-z",
                oid + "^1", oid + "^2", "--");
        if (!index.isEmpty()) all.addAll(List.of(index.split("\0")));
        return List.copyOf(all);
    }

    static Status reviewSave(Path root, MergeSession session) throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            beforeWrite(root, session, false);
            Status status = readStatus(root, false);
            if (status.files().isEmpty()) throw new IOException("没有可保存的已跟踪改动。");
            if (status.files().stream().anyMatch(f -> f.isConflict() || f.isSubmodule()))
                throw new IOException("请先处理冲突或子模块改动。");
            for (var f : status.files()) {
                String removed = f.oldPath != null ? f.oldPath : f.status.startsWith("D") ? f.path : null;
                if (removed != null && !java.nio.file.Files.notExists(root.resolve(removed), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("已删除或重命名的原路径仍存在，请先核对该路径再保存 Stash。");
            }
            return status;
        }
    }

    static void save(Path root, MergeSession session, Status approved, String message)
            throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            var now = reviewSave(root, session);
            if (!now.oid().equals(approved.oid()) || !now.branch().equals(approved.branch())
                    || now.files().size() != approved.files().size()) throw new IOException("保存清单已变化，请刷新。");
            for (int i = 0; i < now.files().size(); i++) {
                if (!now.files().get(i).sameSnapshot(approved.files().get(i)))
                    throw new IOException("改动已变化，请重新确认保存清单。");
            }
            checked(root, "stash", "push", "-m", message.isBlank() ? "Low-IO Git " + now.branch() : message);
            var paths = new ArrayList<String>();
            for (var file : now.files()) {
                paths.add(file.path);
                if (file.oldPath != null) paths.add(file.oldPath);
            }
            refreshSpecificFilesInVfs(root, paths);
        }
    }

    static void restore(Path root, MergeSession session, Item item) throws IOException, InterruptedException {
        synchronized (GitActivity.lock(root)) {
            beforeWrite(root, session, true);
            if (!load(root, Mode.STASH, 0, session).items().contains(item))
                throw new IOException("Stash 列表已经变化，请刷新后重选。");
            var paths = stashPaths(root, item.oid());
            try {
                checked(root, "stash", "apply", "--index", item.oid());
            } catch (IOException e) {
                throw new IOException("Stash 条目已保留。请先核对工作区及冲突状态。\n" + e.getMessage(), e);
            } finally {
                refreshSpecificFilesInVfs(root, paths);
            }
        }
    }
}
