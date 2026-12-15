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
    record Item(String oid, String label, String filePath) {
        Item(String oid, String label) { this(oid, label, null); }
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
        try (var lease = GitActivity.enter(root)) {
            var session = anchor == null ? mergeSession(root) : anchor;
            if (mode == Mode.HISTORY && file != null) return filePage(root, session, offset, file);
            String raw = switch (mode) {
                case BRANCH -> checked(root, "for-each-ref", "--sort=refname",
                        "--format=%(objectname)%00%(refname:lstrip=2)", "refs/heads/");
                case HISTORY -> checked(root, "log", "--no-color", "--no-show-signature",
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

    private static Page filePage(Path root, MergeSession session, int offset, String file)
            throws IOException, InterruptedException {
        String raw = checked(root, "log", "--follow", "--no-color", "--no-show-signature",
                "--skip=" + offset, "-n", String.valueOf(PAGE + 1), "--name-only", "-z",
                "--format=%x00%H%x00%h  %cs  %an  ·  %s", session.head(), "--", file);
        List<Item> rows = new ArrayList<>();
        for (String entry : raw.split("\\x00(?=[0-9a-f]{40}(?:[0-9a-f]{24})?\\x00)")) {
            if (entry.isEmpty()) continue;
            String[] parts = entry.split("\0");
            if (parts.length < 2) throw new IOException("无法解析文件历史。");
            String path = parts.length == 3 && parts[2].startsWith("\n") ? parts[2].substring(1) : null;
            rows.add(new Item(parts[0], parts[1], path));
        }
        boolean more = rows.size() > PAGE;
        if (more) rows.remove(rows.size() - 1);
        return new Page(session, List.copyOf(rows), more);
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
        long start = System.nanoTime();
        boolean ok = false;
        try (var lease = GitActivity.enter(root)) {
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
            IdeGitSync.syncRepository(root, changedPaths(root, session.head()));
            ok = true;
        } finally {
            GitActivity.recordPhase("OP", "op:switch", System.nanoTime() - start, ok ? "ok" : "failed");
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
        var cmd = stashLog(root, oid);
        cmd.addAll(List.of("--format=", "--name-only", "-z", "--"));
        String names = checked(root, cmd.toArray(String[]::new));
        var all = new java.util.LinkedHashSet<String>();
        for (String name : names.split("\0")) if (!name.isEmpty()) all.add(name);
        return List.copyOf(all);
    }

    // 依次比较工作树、暂存区、未跟踪文件各自的父提交。第三棵树是独立根提交。
    private static ArrayList<String> stashLog(Path root, String oid) throws IOException, InterruptedException {
        String[] ids = checked(root, "rev-list", "-1", "--parents", oid, "--").strip().split(" ");
        if (ids.length != 3 && ids.length != 4) throw new IOException("Stash 父提交不完整。");
        var args = new ArrayList<>(List.of("log", "--no-walk=unsorted", "--root", "--diff-merges=first-parent",
                "--no-show-signature", "--no-ext-diff", "--no-textconv", "--no-renames", "--no-color",
                oid, ids[2]));
        if (ids.length == 4) args.add(ids[3]);
        return args;
    }

    static Status reviewSave(Path root, MergeSession session) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            return reviewSave(root, session, false);
        }
    }

    private static Status reviewSave(Path root, MergeSession session, boolean includeUntracked)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, false);
            Status status = readStatus(root, includeUntracked);
            if (status.files().isEmpty()) throw new IOException("没有可保存的改动。");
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
        save(root, session, approved, message, false);
    }

    static void save(Path root, MergeSession session, Status approved, String message, boolean includeUntracked)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            var now = reviewSave(root, session, includeUntracked);
            if (!includeUntracked) {
                if (!now.oid().equals(approved.oid()) || !now.branch().equals(approved.branch())
                        || now.files().size() != approved.files().size()) throw new IOException("保存清单已变化，请刷新。");
                for (int i = 0; i < now.files().size(); i++) {
                    if (!now.files().get(i).sameSnapshot(approved.files().get(i)))
                        throw new IOException("改动已变化，请重新确认保存清单。");
                }
            }
            var args = new ArrayList<>(List.of("stash", "push"));
            if (includeUntracked) args.add("-u");
            args.add("-m");
            args.add(message.isBlank() ? "Low-IO Git " + now.branch() : message);
            checked(root, args.toArray(String[]::new));
            var paths = new ArrayList<String>();
            for (var file : now.files()) {
                paths.add(file.path);
                if (file.oldPath != null) paths.add(file.oldPath);
            }
            refreshSpecificFilesInVfs(root, paths);
        }
    }

    private static String stashRefOf(Item item) throws IOException {
        String label = item.label();
        int space = label.indexOf(' ');
        String ref = space > 0 ? label.substring(0, space) : label;
        if (!ref.matches("stash@\\{\\d+\\}")) throw new IOException("无法识别 Stash 编号: " + ref);
        return ref;
    }

    static void dropStash(Path root, MergeSession session, Item item) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, false);
            if (!load(root, Mode.STASH, 0, session).items().contains(item))
                throw new IOException("Stash 列表已经变化，请刷新后重选。");
            checked(root, "stash", "drop", stashRefOf(item));
        }
    }

    static void popStash(Path root, MergeSession session, Item item) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, true);
            if (!load(root, Mode.STASH, 0, session).items().contains(item))
                throw new IOException("Stash 列表已经变化，请刷新后重选。");
            var paths = stashPaths(root, item.oid());
            try {
                checked(root, "stash", "apply", "--index", item.oid());
            } catch (IOException e) {
                throw new IOException("恢复出现冲突，原 Stash 条目已保留。请先核对工作区。\n" + e.getMessage(), e);
            } finally {
                refreshSpecificFilesInVfs(root, paths);
            }
            dropAfterApply(root, item);
        }
    }

    static void dropAfterApply(Path root, Item item) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            String ref = stashRefOf(item);
            try {
                var actual = checked(root, "rev-parse", "--verify", ref).strip();
                if (!item.oid().equals(actual)) throw new IOException("Stash 编号已经变化。");
                checked(root, "stash", "drop", ref);
            } catch (IOException e) {
                throw new IOException("已恢复到工作区，未能确认删除原条目。请刷新 Stash，勿重复恢复。\n" + e.getMessage(), e);
            }
        }
    }

    static String commitFileDiff(Path root, String oid, String path) throws IOException, InterruptedException {
        if (!oid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效提交。");
        if (path == null || path.isEmpty()) throw new IOException("无效文件路径。");
        return HistoryCache.read(root, "commit", oid, path, () -> readBoundedDiff(root, "diff-tree", "-p",
                "--root", "--diff-merges=first-parent", "--no-commit-id", "--no-ext-diff",
                "--no-textconv", "--no-color", oid, "--", path));
    }

    static String stashFileDiff(Path root, String oid, String path) throws IOException, InterruptedException {
        if (!oid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效 Stash 对象。");
        if (path == null || path.isEmpty()) throw new IOException("无效文件路径。");
        return HistoryCache.read(root, "stash", oid, path, () -> {
            var args = stashLog(root, oid);
            args.addAll(List.of("--format=%x00", "-p", "--", path));
            String patches = readBoundedDiff(root, args.toArray(String[]::new));
            for (String patch : patches.split("\0")) {
                if (!patch.isBlank()) return patch.stripLeading();
            }
            return "(无文本差异)";
        });
    }

    // 独立的“设置上游”和“检出远端分支”只需远端列表。
    static List<Item> loadRemoteBranches(Path root) throws IOException, InterruptedException {
        String raw = checked(root, "for-each-ref", "--sort=refname",
                "--format=%(objectname)%00%(refname:lstrip=2)%00%(symref)", "refs/remotes/");
        var items = new ArrayList<Item>();
        for (String row : raw.split("\\r?\\n")) {
            String[] fields = row.split("\0", -1);
            if (fields.length == 3 && fields[2].isEmpty()) items.add(new Item(fields[0], fields[1]));
        }
        return List.copyOf(items);
    }

    record BranchLists(MergeSession session, List<Item> local, List<Item> remote, List<Item> tags) {}

    static BranchLists branchLists(Path root) throws IOException, InterruptedException {
        long start = System.nanoTime();
        boolean ok = false;
        try (var lease = GitActivity.enter(root)) {
            var state = mergeSession(root);
            var locals = new ArrayList<Item>();
            var remotes = new ArrayList<Item>();
            for (var tip : listMergeableBranches(root, null).values()) {
                var list = tip.ref().startsWith("refs/heads/") ? locals : remotes;
                list.add(new Item(tip.oid(), tip.label()));
            }
            // 仅标签按创建日期排序，避免 Git 为大量分支解析提交对象。
            var result = new BranchLists(state, List.copyOf(locals), List.copyOf(remotes), loadTags(root));
            ok = true;
            return result;
        } finally {
            GitActivity.recordPhase("OP", "op:branches", System.nanoTime() - start, ok ? "ok" : "failed");
        }
    }

    static void checkoutRemoteBranch(Path root, MergeSession session, Item remoteBranch, String localName)
            throws IOException, InterruptedException {
        long start = System.nanoTime();
        boolean ok = false;
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, true);
            if (remoteBranch == null || localName == null || localName.isBlank()
                    || localName.startsWith("-") || localName.equals("HEAD") || localName.contains("@{"))
                throw new IOException("请输入有效的本地分支名。");
            checked(root, "check-ref-format", "--branch", localName);
            String current = checked(root, "rev-parse", "--verify", "refs/remotes/" + remoteBranch.label()).strip();
            if (!current.equals(remoteBranch.oid()))
                throw new IOException("远端分支引用已变化，请刷新。");
            checked(root, "switch", "--no-overwrite-ignore", "-c", localName, "--track", "refs/remotes/" + remoteBranch.label());
            IdeGitSync.syncRepository(root, changedPaths(root, session.head()));
            ok = true;
        } finally {
            GitActivity.recordPhase("OP", "op:checkout-remote", System.nanoTime() - start, ok ? "ok" : "failed");
        }
    }

    static void deleteLocalBranch(Path root, MergeSession session, Item branch, boolean force)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, false);
            if (branch == null || branch.label().equals(session.branch()))
                throw new IOException("不能删除当前所在的分支。");
            String current = checked(root, "rev-parse", "--verify", "refs/heads/" + branch.label()).strip();
            if (!current.equals(branch.oid()))
                throw new IOException("目标分支已变化，请刷新后再删除。");
            checked(root, "branch", force ? "-D" : "-d", "--", branch.label());
            IdeGitSync.syncRepository(root, List.of());
        }
    }

    static void renameLocalBranch(Path root, MergeSession session, Item branch, String newName)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, false);
            if (branch == null || newName == null || newName.isBlank()
                    || newName.startsWith("-") || newName.equals("HEAD") || newName.contains("@{"))
                throw new IOException("请输入有效的新分支名。");
            checked(root, "check-ref-format", "--branch", newName);
            String current = checked(root, "rev-parse", "--verify", "refs/heads/" + branch.label()).strip();
            if (!current.equals(branch.oid()))
                throw new IOException("目标分支已变化，请刷新后再重命名。");
            checked(root, "branch", "-m", "--", branch.label(), newName);
            IdeGitSync.syncRepository(root, List.of());
        }
    }

    static void setUpstream(Path root, MergeSession session, String localBranch, String remoteRef)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, false);
            if (localBranch == null || localBranch.isBlank() || remoteRef == null || remoteRef.isBlank())
                throw new IOException("请指定本地分支与远端跟踪分支。");
            checked(root, "branch", "--set-upstream-to=" + remoteRef, "--", localBranch);
            IdeGitSync.syncRepository(root, List.of());
        }
    }

    record GraphRow(String graph, String oid, String summary) {
        boolean isCommit() { return oid != null && !oid.isEmpty(); }
        @Override public String toString() { return isCommit() ? graph + summary : graph; }
    }

    record GraphPage(MergeSession session, List<GraphRow> rows, boolean more) {}

    static GraphPage loadGraph(Path root, int offset, MergeSession anchor, boolean allBranches, String query)
            throws IOException, InterruptedException {
        return loadGraph(root, offset, anchor, allBranches, query, null);
    }

    static GraphPage loadGraph(Path root, int offset, MergeSession anchor, boolean allBranches, String query, String author)
            throws IOException, InterruptedException {
        return loadGraph(root, offset, anchor, new Filter(allBranches, query, author, "", "", "", ""));
    }

    record Filter(boolean all, String text, String author, String id, String since, String until, String path) {}

    static GraphPage loadGraph(Path root, int offset, MergeSession anchor, Filter filter)
            throws IOException, InterruptedException {
        String query = filter.text(), author = filter.author();
        String id = filter.id().strip().toLowerCase(java.util.Locale.ROOT);
        String file = filter.path().strip().replace('\\', '/');
        if (file.startsWith("/") || file.matches("^[A-Za-z]:.*") || List.of(file.split("/")).contains(".."))
            throw new IOException("请使用仓库内相对路径。");
        if (!id.isEmpty() && !id.matches("[a-f0-9]{4,64}")) throw new IOException("请输入至少 4 位十六进制提交 ID。");
        try (var lease = GitActivity.enter(root)) {
            var session = anchor == null ? mergeSession(root) : anchor;
            List<String> cmd = new ArrayList<>(List.of("log", "--graph", "--decorate=short", "--no-color",
                    "--no-show-signature", "--skip=" + offset, "-n", String.valueOf(PAGE + 1),
                    "--format=%x1f%H%x00%h  %cs  %an%d  ·  %s"));
            try {
                var from = filter.since().isBlank() ? null : java.time.LocalDate.parse(filter.since().strip());
                var to = filter.until().isBlank() ? null : java.time.LocalDate.parse(filter.until().strip());
                if (from != null && to != null && to.isBefore(from)) throw new IOException("结束日期早于开始日期。");
                if (from != null) cmd.add("--since-as-filter=" + from + " 00:00:00");
                if (to != null) cmd.add("--until=" + to + " 23:59:59");
            } catch (java.time.format.DateTimeParseException e) {
                throw new IOException("日期格式为 YYYY-MM-DD。");
            }
            cmd.add("--fixed-strings");
            if (query != null && !query.isBlank()) {
                cmd.add("--regexp-ignore-case");
                cmd.add("--grep=" + query.strip());
            }
            if (author != null && !author.isBlank()) {
                cmd.add("--regexp-ignore-case");
                cmd.add("--author=" + author.strip());
            }
            String match = null;
            if (!id.isEmpty()) {
                match = checked(root, "rev-parse", "--verify", "--end-of-options", id + "^{commit}").strip();
                if (!match.startsWith(id)) throw new IOException("提交 ID 有歧义，请使用更长的 ID。");
                if (!filter.all()) {
                    var ancestor = runGit(root, 30, "merge-base", "--is-ancestor", match, session.head());
                    if (ancestor.exitCode == 1) return new GraphPage(session, List.of(), false);
                    if (ancestor.exitCode != 0) throw new IOException(ancestor.combinedOutput());
                }
                cmd.add("--max-count=1");
                cmd.add(match);
                cmd.add("--not");
                cmd.add(match + "^@");
            } else if (filter.all()) cmd.add("--all");
            else cmd.add(session.head());
            cmd.add("--");
            if (!file.isEmpty()) cmd.add(file);
            String raw = checked(root, cmd.toArray(String[]::new));
            List<GraphRow> rows = new ArrayList<>();
            int commitCount = 0;
            boolean more = false;
            for (String line : raw.split("\\r?\\n")) {
                if (line.isEmpty()) continue;
                int sep = line.indexOf('\u001f');
                if (sep >= 0) {
                    if (commitCount >= PAGE) {
                        more = true;
                        break;
                    }
                    String graph = line.substring(0, sep);
                    String rest = line.substring(sep + 1);
                    int nul = rest.indexOf('\0');
                    if (nul < 0 || match != null && !match.equals(rest.substring(0, nul))) continue;
                    rows.add(new GraphRow(graph, rest.substring(0, nul), rest.substring(nul + 1)));
                    commitCount++;
                } else if (commitCount < PAGE) {
                    rows.add(new GraphRow(line, "", ""));
                }
            }
            return new GraphPage(session, List.copyOf(rows), more);
        }
    }

    private static void checkPair(String a, String b) throws IOException {
        for (String id : List.of(a, b))
            if (!id.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效的对比提交。");
    }

    static List<String> comparePaths(Path root, String a, String b) throws IOException, InterruptedException {
        checkPair(a, b);
        String names = checked(root, "diff", "--no-ext-diff", "--no-textconv", "--no-renames",
                "--name-only", "-z", a, b, "--");
        return names.isEmpty() ? List.of() : List.of(names.split("\0"));
    }

    static List<String> compareCommits(Path root, String a, String b, int start) throws IOException, InterruptedException {
        checkPair(a, b);
        String raw = checked(root, "log", "--no-color", "--no-show-signature", "--left-right",
                "--format=%m %h  %cs  %an  ·  %s", "--skip=" + start, "-n", String.valueOf(PAGE + 1), a + "..." + b, "--");
        return raw.lines().toList();
    }

    static String compareFile(Path root, String a, String b, String oldPath, String newPath)
            throws IOException, InterruptedException {
        checkPair(a, b);
        if (oldPath == null || newPath == null || oldPath.isEmpty() || newPath.isEmpty())
            throw new IOException("无法确定该提交的文件路径。");
        return HistoryCache.read(root, "pair:" + a, b, oldPath + "\0" + newPath, () -> {
            var args = new ArrayList<>(List.of("diff", "--no-color", "--no-ext-diff", "--no-textconv", "--no-renames"));
            if (oldPath.equals(newPath)) args.addAll(List.of(a, b, "--", oldPath));
            else args.addAll(List.of(a + ":" + oldPath, b + ":" + newPath, "--"));
            return readBoundedDiff(root, args.toArray(String[]::new));
        });
    }

    enum ResetMode {
        SOFT("--soft", "Soft（保留工作区与暂存区）"),
        MIXED("--mixed", "Mixed（保留工作区，清空暂存区）"),
        HARD("--hard", "Hard（丢弃工作区与暂存区改动）");
        final String flag;
        final String label;
        ResetMode(String flag, String label) { this.flag = flag; this.label = label; }
        @Override public String toString() { return label; }
    }

    static boolean cherryPick(Path root, MergeSession session, String oid) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, true);
            if (!oid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效提交。");
            ExecResult res = runGit(root, 60, "cherry-pick", oid);
            if (res.exitCode == 0) {
                IdeGitSync.syncRepository(root, changedPaths(root, session.head()));
                return false;
            }
            List<String> conflicts = listConflictedFiles(root);
            if (!conflicts.isEmpty()) {
                IdeGitSync.syncRepository(root, conflicts);
                return true;
            }
            throw new IOException("Cherry-pick 失败:\n" + GitErrors.describe(res.combinedOutput()));
        }
    }

    static boolean revertCommit(Path root, MergeSession session, String oid) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, true);
            if (!oid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效提交。");
            ExecResult res = runGit(root, 60, "revert", "--no-edit", oid);
            if (res.exitCode == 0) {
                IdeGitSync.syncRepository(root, changedPaths(root, session.head()));
                return false;
            }
            List<String> conflicts = listConflictedFiles(root);
            if (!conflicts.isEmpty()) {
                IdeGitSync.syncRepository(root, conflicts);
                return true;
            }
            throw new IOException("Revert 提交失败:\n" + GitErrors.describe(res.combinedOutput()));
        }
    }

    // 比较目标树与工作区。即使目标就是 HEAD，也要刷新将被覆盖的工作区内容。
    static List<String> hardResetPaths(Path root, String target) throws IOException, InterruptedException {
        String names = checked(root, "diff", "--no-ext-diff", "--no-textconv", "--no-renames",
                "--name-only", "-z", target, "--");
        return names.isEmpty() ? List.of() : List.of(names.split("\0"));
    }

    static void resetToCommit(Path root, MergeSession session, String oid, ResetMode mode)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, false);
            if (!oid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效提交。");
            List<String> affected = mode == ResetMode.HARD
                    ? hardResetPaths(root, oid) : List.of();
            checked(root, "reset", mode.flag, oid);
            IdeGitSync.syncRepository(root, affected);
        }
    }

    static boolean rebaseOnto(Path root, MergeSession session, Item target) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, true);
            if (target == null) throw new IOException("请指定变基目标分支。");
            String oid = BranchTip.local(target).verify(root);
            ExecResult res = runGit(root, 120, "rebase", oid);
            if (res.exitCode == 0) {
                IdeGitSync.syncRepository(root, changedPaths(root, session.head()));
                return false;
            }
            List<String> conflicts = listConflictedFiles(root);
            if (!conflicts.isEmpty() || isRebasing(root)) {
                IdeGitSync.syncRepository(root, conflicts);
                return true;
            }
            throw new IOException("Rebase 失败:\n" + GitErrors.describe(res.combinedOutput()));
        }
    }

    static boolean isRebasing(Path root) throws IOException, InterruptedException {
        Path dir = gitDirectory(root);
        return java.nio.file.Files.exists(dir.resolve("rebase-merge"))
                || java.nio.file.Files.exists(dir.resolve("rebase-apply"));
    }

    record StepResult(String output, MergeSession next) {}

    static StepResult finishOperation(Path root, MergeSession expected, MergeReview approved, boolean abort)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            checkSession(root, expected);
            var op = expected.pending();
            if (op == null) throw new IOException("没有待处理的变基、拣选或还原操作。");
            if (!abort && (approved == null || !approved.equals(reviewMerge(root, expected))))
                throw new IOException("暂存内容发生变化，请重新核对。");
            // 操作前包含未解决文件，操作后也可能在下一个提交停留。
            var dirty = new java.util.LinkedHashSet<>(hardResetPaths(root, "HEAD"));
            var result = abort ? runGit(root, 120, op.kind().command, "--abort")
                    : runGit(root, 120, "-c", "core.editor=:", op.kind().command, "--continue");
            var now = mergeSession(root);
            if (!expected.head().equals(now.head())) dirty.addAll(changedPaths(root, expected.head()));
            if (now.active()) dirty.addAll(hardResetPaths(root, "HEAD"));
            refreshSpecificFilesInVfs(root, List.copyOf(dirty));
            boolean nextConflict = !abort && now.pending() != null && now.pending().kind() == op.kind()
                    && !listConflictedFiles(root).isEmpty();
            if (result.exitCode != 0 && !nextConflict)
                throw new IOException(op.kind().label + " 未完成。\n" + GitErrors.describe(result.combinedOutput()));
            return new StepResult(result.combinedOutput(), now.active() ? now : null);
        }
    }

    static Page reflogPage(Path root, int limit) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            var before = mergeSession(root);
            var items = loadReflog(root, limit);
            checkSession(root, before);
            return new Page(before, items, false);
        }
    }

    static List<Item> loadReflog(Path root, int limit) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            String raw = checked(root, "reflog", "--no-color", "-n", String.valueOf(Math.max(1, limit)),
                    "--format=%H%x00%gd  %gs  (%cr)");
            List<Item> items = new ArrayList<>();
            for (String line : raw.split("\\r?\\n")) {
                if (line.isBlank()) continue;
                int split = line.indexOf('\0');
                if (split < 0) continue;
                items.add(new Item(line.substring(0, split), line.substring(split + 1)));
            }
            return List.copyOf(items);
        }
    }

    static void createBranchAt(Path root, MergeSession session, String branchName, String targetOid, boolean switchTo)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, switchTo);
            if (branchName == null || branchName.isBlank() || branchName.startsWith("-")
                    || branchName.equals("HEAD") || branchName.contains("@{"))
                throw new IOException("请输入有效的本地分支名。");
            if (!targetOid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效的目标提交。");
            checked(root, "check-ref-format", "--branch", branchName);
            if (switchTo) {
                checked(root, "switch", "--no-overwrite-ignore", "-c", branchName, targetOid);
                IdeGitSync.syncRepository(root, changedPaths(root, session.head()));
            } else {
                checked(root, "branch", "--", branchName, targetOid);
                IdeGitSync.syncRepository(root, List.of());
            }
        }
    }

    static List<Item> loadTags(Path root) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            String raw = checked(root, "for-each-ref", "--sort=-creatordate",
                    "--format=%(objectname)%00%(refname:lstrip=2)", "refs/tags/");
            List<Item> items = new ArrayList<>();
            for (String line : raw.split("\\r?\\n")) {
                if (line.isBlank()) continue;
                int split = line.indexOf('\0');
                if (split < 0) continue;
                items.add(new Item(line.substring(0, split), line.substring(split + 1)));
            }
            return List.copyOf(items);
        }
    }

    static void createTag(Path root, MergeSession session, String tagName, String targetOid, String message)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            beforeWrite(root, session, false);
            if (tagName == null || tagName.isBlank() || tagName.startsWith("-"))
                throw new IOException("请输入有效的 Tag 名称。");
            if (!targetOid.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("无效的目标提交。");
            checked(root, "check-ref-format", "refs/tags/" + tagName);
            if (message != null && !message.isBlank()) {
                checked(root, "tag", "-a", "-m", message.strip(), "--", tagName, targetOid);
            } else {
                checked(root, "tag", "--", tagName, targetOid);
            }
        }
    }

    private static String tagRef(Item item) throws IOException {
        if (item == null || item.label().isBlank() || item.label().startsWith("-")
                || item.label().contains(":") || !item.oid().matches("[0-9a-f]{40}|[0-9a-f]{64}"))
            throw new IOException("无效的 Tag。");
        return "refs/tags/" + item.label();
    }

    static void deleteLocalTag(Path root, Item item) throws IOException, InterruptedException {
        // Git 在同一个引用事务中比较旧值和删除，附注标签使用标签对象本身。
        checked(root, "update-ref", "--no-deref", "-d", tagRef(item), item.oid());
    }

    static String pushTag(Path root, String remote, Item item, java.util.function.BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
            String ref = tagRef(item);
            if (remote == null || remote.isBlank()) throw new IOException("请指定远端名称。");
            if (cancelled.getAsBoolean()) throw new IOException("推送已取消。");
            if (!checked(root, "rev-parse", "--verify", ref).strip().equals(item.oid()))
                throw new IOException("Tag 指向已变化，请刷新后重新选择。");
            var result = network(root, cancelled, "push", "--", remote.strip(), item.oid() + ":" + ref);
            if (result.exitCode != 0) throw new IOException(GitErrors.describe(result.combinedOutput()));
            return result.stdout;
        }
    }

    record BlameLine(int lineNo, String oid, String author, String date, String code) {}

    static final int BLAME_PAGE = 200;
    record BlamePage(int start, List<BlameLine> lines, boolean more, FileStamp stamp, String head) {}

    static BlamePage blamePage(Path root, String relPath, int start, BlamePage previous)
            throws IOException, InterruptedException {
        if (relPath == null || relPath.isBlank() || start < 1) throw new IOException("文件或起始行无效。");
        try (var lease = GitActivity.enter(root)) {
            var stamp = FileStamp.read(root.resolve(relPath));
            var head = mergeSession(root).head();
            if (stamp == null || previous != null && (!stamp.equals(previous.stamp()) || !head.equals(previous.head())))
                throw new IOException("文件或 HEAD 已变化，请重新打开 Blame。");
            String raw = stamp.size() == 0 ? "" : readBlame(root, start, BLAME_PAGE + 1, relPath);
            if (!stamp.equals(FileStamp.read(root.resolve(relPath))) || !head.equals(mergeSession(root).head()))
                throw new IOException("读取时文件或 HEAD 已变化，请重新打开 Blame。");
            List<BlameLine> result = new ArrayList<>();
            String curOid = "";
            String curAuthor = "";
            String curDate = "";
            int lineNo = start - 1;
            for (String line : raw.split("\\r?\\n")) {
                if (line.startsWith("\t")) {
                    result.add(new BlameLine(++lineNo, curOid, curAuthor, curDate, line.substring(1)));
                } else if (line.length() >= 40 && line.charAt(0) != ' ' && !line.contains(":")
                        && line.substring(0, 40).matches("[0-9a-f]{40}")) {
                    int sp = line.indexOf(' ');
                    curOid = sp > 0 ? line.substring(0, sp) : line;
                } else if (line.startsWith("author ")) {
                    curAuthor = line.substring("author ".length()).trim();
                } else if (line.startsWith("author-time ")) {
                    try {
                        long sec = Long.parseLong(line.substring("author-time ".length()).trim());
                        curDate = java.time.Instant.ofEpochSecond(sec)
                                .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString();
                    } catch (NumberFormatException ignored) {
                        curDate = "";
                    }
                }
            }
            boolean more = result.size() > BLAME_PAGE;
            if (more) result.remove(result.size() - 1);
            return new BlamePage(start, List.copyOf(result), more, stamp, head);
        }
    }

    static void restore(Path root, MergeSession session, Item item) throws IOException, InterruptedException {
        try (var lease = GitActivity.enter(root)) {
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
