package com.lowiogit;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import static com.lowiogit.GitCliRunner.*;

/** Standalone integration tests. Run via build.ps1 -Test, with an isolated Git configuration. */
public final class GitRegressionTest {
    private static Path root;
    private static Path temp;
    private static int checks;

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        System.out.println("OK " + (++checks) + " " + name);
    }

    interface Operation { void run() throws Exception; }

    private static void refused(Operation op, String name) throws Exception {
        try {
            op.run();
        } catch (IOException e) {
            check(true, name);
            return;
        }
        throw new AssertionError("Expected refusal: " + name);
    }

    private static String git(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process s = new ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(true).start();
        String result = new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (s.waitFor() != 0) throw new AssertionError(cmd + " " + result);
        return result.strip();
    }

    private static void write(String file, String value) throws IOException {
        Files.writeString(root.resolve(file), value);
    }

    private static void init(boolean initial) throws Exception {
        root = Files.createTempDirectory(temp, "repo");
        git("init", "-q", "-b", "main");
        if (!initial) {
            write("old", "original\n");
            write("other", "original other\n");
            git("add", ".");
            git("commit", "-qm", "base");
        }
        write("other", "staged extra");
        git("add", "other");
    }

    private static void selection(String mode, int n) throws Exception {
        init(mode.equals("initial"));
        switch (mode) {
            case "rename" -> git("mv", "old", "新 文件[1]");
            case "delete" -> Files.delete(root.resolve("old"));
            case "staged delete" -> git("rm", "old");
            case "partial" -> {
                write("old", "staged");
                git("add", "old");
                write("old", "whole");
            }
        }
        for (int i = 0; i < n; i++) write("selected " + i, "change");
        var status = readStatus(root, true);
        var chosen = status.files().stream().filter(f -> !f.path.equals("other")).toList();
        if (mode.equals("partial")) check(chosen.get(0).isPartial(), "detect partial");
        if (mode.equals("rename")) check("old".equals(chosen.get(0).oldPath), "rename parsed");
        if (mode.equals("partial")) {
            refused(() -> stageAndCommit(root, chosen, "bad", false), "partial requires explicit stage");
            stageOnly(root, chosen);
            var refreshed = readStatus(root, false).files().stream().filter(f -> f.path.equals("old")).toList();
            stageAndCommit(root, refreshed, "测试提交", false, status.branch());
        } else stageAndCommit(root, chosen, "测试提交", false, status.branch());
        String changed = git("show", "--format=", "--name-only", "HEAD");
        check(!changed.contains("other") && git("diff", "--cached", "--name-only").equals("other")
                && changed.lines().count() == Math.max(1, n), mode + " selection");
        if (mode.equals("partial")) check(git("show", "HEAD:old").equals("whole"), "whole file");
    }

    private static void conflict(boolean deleted) throws Exception {
        init(false);
        git("commit", "-qm", "extra");
        git("switch", "-qc", "side");
        if (deleted) git("rm", "old");
        else write("old", "incoming\n");
        git("commit", "-qam", "side");
        git("switch", "-q", "main");
        write("old", "ours\n");
        git("commit", "-qam", "ours");
        check(mergeBranch(root, tip("side"), mergeSession(root)).hasConflicts, "merge conflict");
        var files = listChangedFiles(root, false);
        check(files.get(0).isConflict(), "conflict parsed");
        var session = mergeSession(root);
        var entries = conflictEntries(root, session).get("old");
        refused(() -> stageAndCommit(root, files, "bad", false), "no conflict commit");
        refused(() -> stageOnly(root, files), "no accidental add");
        if (deleted) {
            refused(() -> resolveConflictBySide(root, "old", false, session, entries, false), "confirmation required");
            resolveConflictBySide(root, "old", false, session, entries, true);
            check(!Files.exists(root.resolve("old")), "confirmed deletion");
        } else {
            var inputs = readConflictStages(root, "old", session, entries);
            check(new String(inputs.ours).strip().equals("ours") && new String(inputs.theirs).strip().equals("incoming")
                    && new String(inputs.base).strip().equals("original"), "batch merge input order");
            resolveConflictBySide(root, "old", true, session, entries, false);
            write("old", "preserve me");
            refused(() -> resolveConflictBySide(root, "old", false, session, entries, true), "reject stale resolution");
            check(Files.readString(root.resolve("old")).equals("preserve me"), "preserve local edits");
        }
        refused(() -> stageAndCommit(root, files, "bad", false), "no partial merge");
        var review = reviewMerge(root, session);
        finishMergeCommit(root, review);
        refused(() -> finishMergeCommit(root, review), "no stray merge commit");
    }

    private static void changeLists() throws Exception {
        init(false);
        write("old", "edited\n");
        git("add", "old");
        write("extra", "pending");
        var files = readStatus(root, true).files();
        var old = files.stream().filter(f -> f.path.equals("old")).findFirst().orElseThrow();
        var extra = files.stream().filter(ChangedFile::isUntracked).findFirst().orElseThrow();
        long reads = GitActivity.count("status");
        var state = new ChangeLists();
        var board = state.board(root, "main");
        String id = board.create("登录审计", List.of(old));
        var table = new ChangedFileTableModel();
        table.changeList(board, id, files);
        check(table.getCheckedFiles().equals(List.of(old)) && table.approvedIndex().isEmpty(), "list excludes hidden staged paths");
        board.rename(id, "修复");
        check(board.names().get(id).equals("修复"), "list rename preserves id");
        try { board.create(" 修复 ", List.of()); throw new AssertionError("duplicate list"); }
        catch (IllegalArgumentException ok) { check(true, "reject duplicate list"); }
        board.move(List.of(extra), id);
        board.reconcile(List.of(old), false);
        check(board.owner(extra.path).equals(id), "tracked scan retains untracked groups");
        var restored = new ChangeLists();
        restored.loadState(state.getState());
        var copy = restored.board(root, "main");
        check(id.equals(copy.active()) && id.equals(copy.owner(old.path)), "persist active list and paths");
        check(!id.equals(restored.board(root, "other").owner(old.path))
                && !id.equals(restored.board(root.resolve("second"), "main").owner(old.path)), "list scope");
        var key = new CommitDrafts.Key(root, "main", id);
        CommitDrafts.save(key, "separate");
        check(CommitDrafts.restore(root, "main").isEmpty() && CommitDrafts.restore(key).equals("separate"), "draft per list");
        table.changeList(board, ChangeLists.ALL, null);
        check(table.approvedIndex().size() == 2 && table.listCounts().get(id) == 2, "all lists count and index");
        table.changeList(board, id, null);
        table.filter(ChangedFileTableModel.Group.NEW, "");
        check(table.checkedCount() == 0 && table.getRowCount() == 1, "list intersects file filters");
        table.filter(ChangedFileTableModel.Group.ALL, "");
        check(reads == GitActivity.count("status") && git("diff", "--cached", "--name-only").equals("old\nother"),
                "grouping needs no status or index changes");
        var selected = table.getCheckedFiles();
        stageAndCommit(root, selected, "group", false, "main");
        board.submitted(selected, false);
        check(git("show", "--name-only", "--format=", "HEAD").equals("old")
                && git("diff", "--cached", "--name-only").equals("other"), "commit one list keeps other index entries");
        check(board.owner(old.path).equals(ChangeLists.DEFAULT) && board.owner(extra.path).equals(id), "submitted paths only");
        copy.submitted(List.of(new ChangedFile("MM", old.path, null)), true);
        check(copy.owner(old.path).equals(id), "partial index commit keeps membership");
        copy.reconcile(List.of(new ChangedFile("R.", "moved", old.path)), true);
        check(copy.owner("moved").equals(id) && copy.owner(extra.path).equals(ChangeLists.DEFAULT), "follow rename and prune on complete scan");
        copy.remove(id);
        check(copy.owner("moved").equals(ChangeLists.DEFAULT) && copy.active().equals(ChangeLists.DEFAULT), "delete list returns files to default");
    }

    private static void nativeComparisons() throws Exception {
        init(false);
        write("old", "new\n+literal\n-中文\nlast");
        var f = readStatus(root, false).files().stream().filter(file -> file.path.equals("old")).findFirst().orElseThrow();
        var cache = new DiffCache();
        long count = GitActivity.count("diff");
        var full = cache.preview(root, "main", f);
        check(full.left().equals("original\n") && full.right().equals(Files.readString(root.resolve("old"))), "complete sides and missing final newline");
        check(full == cache.load(root, "main", f, DiffKind.FULL, () -> true, true)
                && GitActivity.count("diff") == count + 1, "preview and review share one diff");
        cache.clear();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var inline = pool.submit(() -> cache.preview(root, "main", f));
            var review = pool.submit(() -> cache.load(root, "main", f, DiffKind.FULL, () -> true, true));
            check(inline.get(5, TimeUnit.SECONDS) == review.get(5, TimeUnit.SECONDS)
                    && GitActivity.count("diff") == count + 2, "overlapping preview and double-click share one read");
        } finally {
            pool.shutdownNow();
        }
        git("add", "old");
        write("old", "other text");
        var working = cache.preview(root, "main", f, DiffKind.WORKING, () -> true);
        check(working.left().equals(full.right()) && working.right().equals("other text"), "two missing newlines and partial staging");
        write("new", "new file\r\n");
        check(cache.preview(root, "main", new ChangedFile("??", "new", null)).right().equals("new file\n"), "new CRLF file paired");
        write("old", "a\0b");
        check(!cache.preview(root, "main", f).paired(), "binary is not shown as text pair");
        Files.delete(root.resolve("old"));
        var deleted = cache.preview(root, "main", f);
        check(deleted.left().equals("original\n") && deleted.right().isEmpty(), "deleted file paired");
        write("old", "a\n".repeat(14000) + "tail");
        check(!cache.preview(root, "main", f).paired(), "large line count uses bounded patch");
        check(DiffPreview.fromPatch("old", DiffKind.FULL, "diff --git a/old b/old\n@@ -1 +1 @@\n-a\n") == null,
                "incomplete context refused");
        String patch = "diff --git a/x b/x\n@@ -1,2 +1,2 @@\n-a\n+b\n context\r\n";
        var mixed = DiffPreview.fromPatch("x", DiffKind.FULL, patch);
        check(mixed != null && mixed.right().equals("b\ncontext\n"), "unchanged mixed EOL context still paired");
        check(DiffPreview.fromPatch("x", DiffKind.FULL, patch.replace("+b\n", "+a\r\n")) == null,
                "line-ending-only change not hidden");
        init(true);
        var added = readStatus(root, false).files().get(0);
        var first = new DiffCache().preview(root, "main", added);
        check(first.left().isEmpty() && first.right().equals("staged extra"), "initial commit paired");
    }

    private static void timingMetrics() throws Exception {
        var events = GitActivity.recentEvents();
        for (var name : List.of("list-create", "list-rename", "list-move", "list-delete", "list-reconcile",
                "list-snapshot", "list-restore", "list-submitted", "diff-cache-hit", "diff-cache-miss", "diff-parse", "diff-load"))
            check(events.stream().anyMatch(e -> e.name().equals(name)), "in-memory timings " + name);
        check(events.stream().filter(e -> e.category().equals("LIST") || e.category().equals("DIFF"))
                .noneMatch(e -> e.format().contains("登录审计") || e.format().contains("old") || e.format().contains(root.toString())),
                "no file paths or list names in UI measurements");
        var timing = new DiffTiming(System.nanoTime(), true, DiffKind.WORKING);
        long total = GitActivity.count("diff-total");
        timing.prepared(System.nanoTime(), true);
        check(GitActivity.count("diff-total") == total, "request submission isn't first paint");
        timing.firstPaint();
        timing.firstPaint();
        check(GitActivity.count("diff-total") == total + 1 && GitActivity.count("diff-paint") == 1,
                "no duplicate frame measurements");
        var ui = GitActivity.recentEvents().stream().filter(e -> e.detail().contains("review WORKING")).toList();
        check(ui.size() == 3 && ui.get(0).detail().equals(ui.get(2).detail())
                && ui.get(2).elapsedNanos() >= ui.get(1).elapsedNanos(), "correlated first paint timing");
        for (int i = 0; i < 310; i++) GitActivity.memory("LIST", "list-switch", 61_000, "visible=" + i);
        check(GitActivity.recentEvents().size() == 300 && GitActivity.recentEvents().get(0).detail().equals("visible=10")
                && GitActivity.formatLogText().contains("0.06 ms"), "bounded event ring and submillisecond display");
        GitActivity.clearEvents();
        check(GitActivity.recentEvents().isEmpty() && GitActivity.count("list-switch") == 310, "clear keeps session totals");
    }

    private static void lightMerge() throws Exception {
        String multi = "\ufeff头\r\n<<<<<<< HEAD\r\n左\r\n||||||| base\r\n原\r\n=======\r\n右\r\n>>>>>>> side\r\n"
                + "中间\n<<<<<<< HEAD\n=======\nadded\n>>>>>>> side\n尾";
        var parsed = ConflictText.parse(multi.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var first = parsed.blocks.get(0);
        check(parsed.blocks.size() == 2 && first.line() == 2 && first.base().equals("原\r\n")
                && parsed.blocks.get(1).ours().isEmpty(), "diff3 and empty side");
        check(parsed.context(0, false).equals("中间") && parsed.context(1, true).equals("中间"),
                "adjacent context excludes other conflicts");
        check(new String(parsed.render(List.of(first.edited("手动\n合并"), "")), java.nio.charset.StandardCharsets.UTF_8)
                .equals("\ufeff头\r\n手动\r\n合并\r\n中间\n尾"), "custom UTF-8, BOM, CRLF and no trailing newline");
        refused(() -> parsed.render(List.of("only\n")), "require all decisions");
        refused(() -> parsed.render(List.of("<<<<<<< HEAD\n", "")), "no marker in result");
        refused(() -> ConflictText.parse(new byte[]{-1, -2}), "no lossy decoding");
        refused(() -> ConflictText.parse(new byte[]{65, 0, 66}), "no binary text");
        refused(() -> ConflictText.parse("<<<<<<< HEAD\nx\n=======\n".getBytes()), "incomplete conflict");
        refused(() -> ConflictText.parse("<<<<<<< HEAD\n<<<<<<< inner\n=======\nx\n>>>>>>> side\n".getBytes()),
                "ambiguous nested markers");
        refused(() -> ConflictText.parse("already edited".getBytes()), "no guessed conflict boundaries");
        refused(() -> ConflictText.parse(new byte[ConflictBlobs.MAX_BYTES + 1]), "limit worktree file size");
        init(false);
        git("commit", "-qm", "extra");
        git("switch", "-qc", "incoming");
        write("old", "right\n");
        write("other", "right two\n");
        git("commit", "-qam", "incoming");
        git("switch", "-q", "main");
        write("old", "left\n");
        write("other", "left two\n");
        git("commit", "-qam", "main changes");
        long ls = GitActivity.count("ls-files");
        var merged = mergeBranch(root, tip("incoming"), mergeSession(root));
        var view = merged.view;
        check(view.files().size() == 2 && GitActivity.count("ls-files") == ls + 1, "one conflict query supplies dialog");
        var session = view.session();
        long cat = GitActivity.count("cat-file");
        var old = WorktreeMerge.open(root, "old", session, view.files().get("old"));
        var other = WorktreeMerge.open(root, "other", session, view.files().get("other"));
        check(GitActivity.count("ls-files") == ls + 1 && GitActivity.count("cat-file") == cat,
                "open two lightweight editors without object or index queries");
        var b = old.text.blocks.get(0);
        old.save(List.of(b.ours() + b.theirs()));
        check(GitActivity.count("ls-files") == ls + 2 && git("show", ":old").equals("left\nright")
                && listConflictedFiles(root).equals(List.of("other")), "stage only edited file, one scoped check");
        refused(() -> old.save(List.of("stale\n")), "no repeat save");
        var stamp = Files.getLastModifiedTime(root.resolve("other"));
        String edited = Files.readString(root.resolve("other")).replace("left", "kept");
        write("other", edited);
        Files.setLastModifiedTime(root.resolve("other"), stamp);
        refused(() -> other.save(List.of("stale\n")), "same length and timestamp cannot bypass content check");
        check(edited.equals(Files.readString(root.resolve("other"))), "preserve edited content");
        var fresh = WorktreeMerge.open(root, "other", session, conflictEntries(root, session).get("other"));
        git("add", "other");
        refused(() -> fresh.save(List.of("stale\n")), "index changed after open");
        check(edited.equals(Files.readString(root.resolve("other"))), "preserve externally staged file");
        abortMerge(root, session);
        refused(() -> fresh.save(List.of("stale\n")), "abort invalidates lightweight editor");
        try (var paths = Files.list(root)) {
            check(paths.noneMatch(p -> p.getFileName().toString().startsWith(".lowio-merge-")), "no leftover temp files");
        }
    }

    private static void upstreamTest() throws Exception {
        init(false);
        var files = listChangedFiles(root, false);
        refused(() -> stageAndCommit(root, files, "test", true), "no guessed upstream");
        refused(() -> stageAndCommit(root, files, "test", false, "wrong"), "stale branch");
        Path remote = temp.resolve("bare");
        git("init", "--bare", "-q", remote.toString());
        git("remote", "add", "origin", remote.toString());
        git("push", "-qu", "origin", "main:release");
        singleBranchPull(root);
        git("config", "remote.pushDefault", "different");
        refused(() -> stageAndCommit(root, files, "test", true), "separate push remote");
        git("config", "--unset", "remote.pushDefault");
        git("config", "remote.origin.push", "refs/heads/main:refs/heads/side");
        refused(() -> stageAndCommit(root, files, "test", true), "respect custom push mapping");
        git("config", "--unset", "remote.origin.push");
        git("config", "branch.main.pushRemote", "alternative");
        refused(() -> stageAndCommit(root, files, "test", true), "respect custom branch push remote");
        git("config", "--unset", "branch.main.pushRemote");
        git("config", "push.default", "nothing");
        refused(() -> stageAndCommit(root, files, "test", true), "respect push.default=nothing");
        git("config", "push.default", "current");
        refused(() -> stageAndCommit(root, files, "test", true), "respect different current push target");
        git("config", "push.default", "upstream");
        refused(() -> stageAndCommit(root, files, "test", true, "main", "origin/old"), "stale upstream");
        var fresh = readStatus(root, false);
        check("origin/release".equals(fresh.tracking()), "preview upstream");
        stageAndCommit(root, files, "test", true, fresh.branch(), fresh.tracking());
        check(git("rev-parse", "--abbrev-ref", "@{upstream}").equals("origin/release")
                && git("ls-remote", "--heads", "origin").equals(git("rev-parse", "HEAD") + "\trefs/heads/release"),
                "upstream unchanged and no new branch");
    }

    private static void staleSelection() throws Exception {
        init(false);
        var selected = listChangedFiles(root, false);
        write("other", "now partially staged");
        refused(() -> stageAndCommit(root, selected, "bad", false), "stale partial selection");
        check(git("show", ":other").equals("staged extra"), "partial index preserved");
        write("new", "new file");
        var untracked = listChangedFiles(root, true).stream().filter(ChangedFile::isUntracked).toList();
        Files.delete(root.resolve("new"));
        Files.createDirectory(root.resolve("new"));
        write("new/child", "not selected");
        refused(() -> stageAndCommit(root, untracked, "bad", false), "file replaced with directory");
        refused(() -> stageOnly(root, untracked), "reject stale stage path");
        refused(() -> stageFilePaths(root, List.of(root.resolve("new"))), "reject directory via context menu");
        check(git("diff", "--cached", "--name-only").equals("other"), "no recursive add");
    }

    private static void changedBranch() throws Exception {
        init(false);
        git("commit", "-qm", "start");
        write("old", "working");
        var selection = listChangedFiles(root, false);
        git("switch", "-qc", "next");
        refused(() -> revertTrackedFiles(root, selection), "stale branch revert, same HEAD");
        refused(() -> stageOnly(root, selection), "stale branch stage");
        selectionOnSameBranch();
        check(git("diff", "--cached", "--name-only").isBlank() &&
                Files.readString(root.resolve("old")).equals("new unsaved draft"), "no lost edits");
    }

    private static void selectionOnSameBranch() throws Exception {
        var selected = listChangedFiles(root, false);
        write("old", "new unsaved draft");
        refused(() -> revertTrackedFiles(root, selected), "same status but changed content");
        var next = listChangedFiles(root, false);
        git("commit", "--allow-empty", "-qm", "moved head");
        refused(() -> stageOnly(root, next), "moved HEAD");
    }

    private static void staleMerge() throws Exception {
        init(false);
        git("commit", "-qm", "start");
        for (String branch : List.of("one", "two")) {
            git("switch", "-qc", branch, "main");
            write("old", branch + "\n");
            git("commit", "-qam", branch);
        }
        git("switch", "-q", "main");
        write("old", "ours\n");
        git("commit", "-qam", "ours");
        mergeBranch(root, tip("one"), mergeSession(root));
        var first = mergeSession(root);
        var snapshot = conflictEntries(root, first).get("old");
        write("old", "hand edited");
        refused(() -> resolveConflictBySide(root, "old", true, first, snapshot, false), "manual edit preserved");
        check(Files.readString(root.resolve("old")).equals("hand edited"), "no overwrite");
        abortMerge(root, first);
        check(mergeBranch(root, tip("two"), mergeSession(root)).hasConflicts, "second merge");
        var second = mergeSession(root);
        refused(() -> abortMerge(root, first), "old window cannot abort new merge");
        check(mergeSession(root).equals(second), "second merge remains active");
        var entry = conflictEntries(root, second).get("old");
        resolveConflictBySide(root, "old", false, second, entry, false);
        var reviewed = reviewMerge(root, second);
        write("extra", "other work");
        git("add", "extra");
        refused(() -> finishMergeCommit(root, reviewed), "changed merge manifest");
        var next = reviewMerge(root, second);
        check(next.paths().contains("A  extra"), "show unrelated staged paths");
        write("extra", "different contents");
        git("add", "extra");
        refused(() -> finishMergeCommit(root, next), "changed staged blob");
        git("restore", "--staged", "extra");
        finishMergeCommit(root, reviewMerge(root, second));
        check(!git("ls-tree", "--name-only", "HEAD").contains("extra"), "only reviewed merge");
    }

    private static void cacheAndPaths() throws Exception {
        init(false);
        write("old", "updated\n");
        var cache = new DiffCache();
        var item = listChangedFiles(root, false).stream().filter(f -> f.path.equals("old")).findFirst().orElseThrow();
        var first = cache.preview(root, "main", item);
        check(first == cache.preview(root, "main", item), "preview reused");
        write("old", "updated again\n");
        check(cache.preview(root, "main", item).right().contains("updated again"), "edited file invalidates cache");
        cache.clear();
        for (int i = 0; i < 100; i++) write("长路径-" + "x".repeat(75) + i, "new");
        var big = listChangedFiles(root, true).stream().filter(ChangedFile::isUntracked).toList();
        stageAndCommit(root, big, "修复管道\n\n测试长路径", false);
        check(git("show", "--format=", "--name-only").lines().count() == 100, "long pathspec stdin");
        check(git("log", "-1", "--format=%B").contains("修复管道"), "UTF-8 long list message");
        check(git("diff", "--cached", "--name-only").equals("other"), "unselected staged file retained");
    }

    private static void hookAndRevert() throws Exception {
        init(false);
        write("old", "edited");
        var chosen = listChangedFiles(root, false).stream().filter(f -> f.path.equals("old")).toList();
        Path hook = root.resolve(".git/hooks/pre-commit");
        Files.createDirectories(hook.getParent());
        Files.writeString(hook, "#!/bin/sh\necho blocked-test-hook >&2\nexit 1\n");
        hook.toFile().setExecutable(true);
        try {
            stageAndCommit(root, chosen, "must fail", false);
            throw new AssertionError("hook skipped");
        } catch (IOException e) {
            check(e.getMessage().contains("blocked-test-hook"), "pre-commit hook respected");
        }
        check(git("log", "-1", "--format=%s").equals("base"), "commit blocked");
        revertTrackedFiles(root, chosen);
        check(Files.readString(root.resolve("old")).strip().equals("original"), "revert tracked");
        write("added", "keep");
        git("add", "added");
        revertTrackedFiles(root, listChangedFiles(root, false).stream().filter(f -> f.path.equals("added")).toList());
        check(Files.readString(root.resolve("added")).equals("keep") &&
                git("diff", "--cached", "--name-only").equals("other"), "unstage preserves file");
    }

    private static void previewScheduling() throws Exception {
        init(false);
        write("old", "edited preview");
        var files = listChangedFiles(root, false);
        var first = files.stream().filter(f -> f.path.equals("old")).findFirst().orElseThrow();
        var last = files.stream().filter(f -> f.path.equals("other")).findFirst().orElseThrow();
        var tasks = new LinkedBlockingQueue<Runnable>();
        var shown = new LinkedBlockingQueue<DiffPreview>();
        var loader = new PreviewLoader(root, tasks::add, (value, timing) -> shown.add(value));
        SwingUtilities.invokeAndWait(() -> {
            loader.select("main", first);
            check(tasks.size() == 1, "single preview enqueued immediately");
            for (int i = 0; i < 50; i++) loader.select("main", i % 2 == 0 ? first : last);
            check(tasks.size() == 1, "fast selections do not queue workers");
        });
        tasks.remove().run();
        var next = tasks.poll(3, TimeUnit.SECONDS);
        check(next != null && shown.isEmpty(), "obsolete preview suppressed");
        next.run();
        var result = shown.poll(3, TimeUnit.SECONDS);
        check(result != null && result.right().contains("staged extra") && tasks.isEmpty(), "latest preview shown");
        SwingUtilities.invokeAndWait(() -> {
            loader.clear();
            loader.select("main", first);
            loader.clear();
        });
        tasks.remove().run();
        SwingUtilities.invokeAndWait(() -> {});
        check(shown.isEmpty() && tasks.isEmpty(), "no preview after window closes");
    }

    private static void filteredValidation() throws Exception {
        init(false);
        write("old", "new value");
        var picked = listChangedFiles(root, false).stream().filter(f -> f.path.equals("old")).toList();
        String output = git("status", "--porcelain=v2", "--branch", "-z", "-uno");
        var filtered = parseStatus(root, output, Set.of("old"));
        check(filtered.files().size() == 1 && filtered.files().get(0).path.equals("old"), "recheck selected entries only");
        String blob = git("rev-parse", "HEAD:other");
        var cmd = new ProcessBuilder("git", "update-index", "--index-info").directory(root.toFile()).start();
        try (var stream = cmd.getOutputStream()) {
            stream.write(("0 " + "0".repeat(blob.length()) + "\tother\n100644 " + blob + " 2\tother\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if (cmd.waitFor() != 0) throw new AssertionError("cannot create unmerged index");
        refused(() -> stageOnly(root, picked), "unselected conflict blocks stage");
        refused(() -> stageAndCommit(root, picked, "bad", false), "unselected conflict blocks commit");
        check(!git("ls-files", "-u").isEmpty(), "unselected conflict preserved");
    }

    private static void preview() throws Exception {
        init(false);
        try (var f = new RandomAccessFile(root.resolve("large.bin").toFile(), "rw")) {
            f.setLength(80L * 1024 * 1024);
        }
        check(getFileDiff(root, new ChangedFile("??", "large.bin", null)).contains("83886080"), "bounded binary");
        write("old", "long line\n".repeat(100000));
        check(getFileDiff(root, new ChangedFile(".M", "old", null)).contains("截断"), "bounded diff");
    }

    private static void reviewAndStage() throws Exception {
        init(false);
        git("commit", "-qm", "index");
        git("branch", "same");
        git("switch", "-qc", "feature");
        write("feature", "feature");
        git("add", "feature");
        git("commit", "-qm", "feature");
        git("switch", "-q", "main");
        var chosen = mergeSession(root);
        check(listMergeableBranches(root, chosen.branch()).containsKey("feature"), "offer feature branch");
        git("switch", "-q", "same");
        refused(() -> mergeBranch(root, tip("feature"), chosen), "stop wrong merge destination with same HEAD");
        check(git("rev-parse", "HEAD").equals(chosen.head()), "wrong branch untouched");
        git("switch", "-q", "main");
        git("commit", "-q", "--allow-empty", "-m", "changed");
        refused(() -> mergeBranch(root, tip("feature"), chosen), "stop merge after HEAD moves");
        write("fresh", "before");
        var fresh = listChangedFiles(root, true);
        check(getFileDiff(root, fresh.get(0)).contains("before"), "initial untracked preview");
        write("fresh", "edited elsewhere");
        refused(() -> stageOnly(root, fresh), "changed untracked file cannot be staged");
        refused(() -> stageAndCommit(root, fresh, "bad", false), "changed untracked file cannot be committed");
        check(git("diff", "--cached", "--name-only").isEmpty(), "untracked untouched");
        write("old", "new content");
        write("other", "other change");
        var before = listChangedFiles(root, true);
        var pick = before.stream().filter(f -> f.path.equals("old")).toList();
        stageOnly(root, pick);
        var after = afterStage(root, pick, before, true);
        var staged = after.files().stream().filter(f -> f.path.equals("old")).toList();
        check(staged.get(0).status.equals("M.") && after.files().size() == 3, "incremental stage preserves other rows");
        stageAndCommit(root, staged, "only staged file", false);
        check(git("show", "HEAD:old").equals("new content") && git("diff", "--name-only").equals("other"),
                "commit using refreshed selection");
        var newFile = listChangedFiles(root, true).stream().filter(ChangedFile::isUntracked).toList();
        stageOnly(root, newFile);
        check(afterStage(root, newFile, before, true).files().stream().anyMatch(f -> f.status.equals("A.")),
                "new paths use full refresh");
        git("init", "--bare", "-q", temp.resolve("cancel.git").toString());
        git("remote", "add", "origin", temp.resolve("cancel.git").toString());
        git("push", "-qu", "origin", "main");
        String remote = git("rev-parse", "origin/main");
        var selected = listChangedFiles(root, false);
        refused(() -> singleBranchPull(root, () -> true), "cancel pull");
        refused(() -> stageAndCommit(root, selected, "stop", true, "main", "origin/main", () -> true),
                "cancel before commit");
        check(git("rev-parse", "HEAD").equals(remote), "no commit after early cancellation");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try {
            stageAndCommit(root, selected, "local work", true, "main", "origin/main", () -> calls.incrementAndGet() > 1);
            throw new AssertionError("expected push cancellation");
        } catch (PushFailed expected) {
            check(git("log", "-1", "--format=%s").equals("local work") && git("rev-parse", "origin/main").equals(remote),
                    "push cancellation keeps local commit");
        }
    }

    private static void controlsAndLimits() throws Exception {
        init(false);
        var table = new ChangedFileTableModel();
        var both = new ChangedFile("MM", "path/ab", null);
        table.setFiles(List.of(both, new ChangedFile(".M", "other", null),
                new ChangedFile("A.", "added", null), new ChangedFile("??", "fresh", null)));
        table.filter(ChangedFileTableModel.Group.WORKING, "PATH/AB");
        check(table.getCheckedFiles().equals(List.of(both)), "filter excludes hidden checked rows");
        table.setAllChecked(false);
        table.filter(ChangedFileTableModel.Group.STAGED, "");
        check(table.getRowCount() == 2 && table.getCheckedFiles().size() == 1, "partial in both groups");
        table.filter(ChangedFileTableModel.Group.NEW, "");
        table.setValueAt(true, 0, 0);
        check(table.getCheckedFiles().get(0).path.equals("fresh"), "toggle visible new file");
        CommitDrafts.save(root, "main", "draft");
        check(CommitDrafts.restore(root, "main").equals("draft") && CommitDrafts.restore(root, "other").isEmpty(),
                "branch draft isolation");
        CommitDrafts.submitted(root, "main", "draft");
        check(CommitDrafts.restore(root, "main").isEmpty(), "clear submitted draft");
        var lock = GitActivity.lock(root);
        check(lock == GitActivity.lock(root.resolve(".")) && lock != GitActivity.lock(temp), "worktree lock identity");
        check(GitActivity.report().contains("status") && !GitActivity.report().contains(root.toString()), "path-free timings");
        requireGitName("git");
        requireGitName("git.exe");
        refused(() -> requireGitName("helper.exe"), "reject alternate executable");
        refused(() -> requireGitName("git.cmd"), "reject shell wrapper");
        write("old", "a".repeat((int) AUTO_PREVIEW_BYTES + 1));
        check(listChangedFiles(root, false).stream().anyMatch(ChangedFile::needsExplicitPreview), "large diff is opt-in");
        refused(() -> ConflictBlobs.checkedLength(List.of("abc"), "abc blob 4194305\n".getBytes()), "large object rejected");
        refused(() -> ConflictBlobs.parse(List.of("abc"), "abc blob 4\nab\n".getBytes()), "incomplete object rejected");
        check(Arrays.equals(ConflictBlobs.parse(List.of("abc"), "abc blob 3\na\0b\n".getBytes())[0], new byte[]{97,0,98}),
                "batch preserves binary bytes");
        var applied = applyWindowsLowIoGitConfig(root, false);
        check(applied.size() == 3 && applied.stream().noneMatch(x -> x.contains("fsmonitor")), "no monitor enabled");
    }

    private static void indexProtection() throws Exception {
        init(false);
        git("commit", "-qm", "base2");
        write("old", "saved version\n");
        git("add", "old");
        write("old", "original\n");
        write("other", "working\n");
        var files = listChangedFiles(root, false);
        var chosen = files.stream().filter(ChangedFile::isPartial).findFirst().orElseThrow();
        var cache = new DiffCache();
        check(cache.preview(root, "main", chosen, DiffKind.STAGED, () -> true).right().equals("saved version\n"), "index diff");
        check(cache.preview(root, "main", chosen, DiffKind.WORKING, () -> true).left().equals("saved version\n"), "working diff");
        check(!cache.preview(root, "main", chosen).fallback().contains("saved version"), "no misleading diff fallback");
        refused(() -> stageAndCommit(root, files, "bad", false), "no implicit replacement of staged edits");
        refused(() -> stageFilePaths(root, List.of(root.resolve("old"))), "right click partial blocked");
        check(git("show", ":old").equals("saved version"), "index preserved");
        var table = new ChangedFileTableModel();
        table.setFiles(files);
        table.filter(ChangedFileTableModel.Group.ALL, "other");
        check(table.approvedIndex().isEmpty() && table.checkedCount() == 1, "hidden index blocked");
        table.filter(ChangedFileTableModel.Group.STAGED, "");
        check(table.approvedIndex().equals(List.of(chosen)), "complete index selection");
        git("add", "other");
        refused(() -> commitIndex(root, List.of(chosen), "bad"), "new staged file blocks index commit");
        git("restore", "--staged", "other");
        write("old", "different stage");
        git("add", "old");
        write("old", "original\n");
        refused(() -> commitIndex(root, List.of(chosen), "bad"), "changed blob blocks index commit");
        var approved = listChangedFiles(root, false).stream().filter(ChangedFile::staged).toList();
        commitIndex(root, approved, "提交暂存内容");
        check(git("show", "HEAD:old").equals("different stage") && Files.readString(root.resolve("old")).equals("original\n")
                && git("diff", "--name-only").contains("other"), "index only preserves unstaged content");
        init(true);
        commitIndex(root, listChangedFiles(root, false), "first");
        check(git("show", "HEAD:other").equals("staged extra"), "index on unborn branch");
    }

    private static void batchConflicts() throws Exception {
        init(false);
        git("commit", "-qm", "before");
        git("switch", "-qc", "feature");
        git("rm", "old");
        for (int i = 0; i < 10; i++) write("文件 [" + i + "]", "theirs");
        git("add", ".");
        git("commit", "-qm", "feature");
        git("switch", "main");
        write("old", "ours");
        for (int i = 0; i < 10; i++) write("文件 [" + i + "]", "ours");
        git("add", ".");
        git("commit", "-qm", "main");
        mergeBranch(root, tip("feature"), mergeSession(root));
        var session = mergeSession(root);
        var entries = conflictEntries(root, session);
        var paths = new ArrayList<>(entries.keySet());
        check(paths.size() == 11, "mixed batch fixture");
        refused(() -> resolveBatch(root, paths, false, session, entries, Set.of()), "unapproved batch deletion");
        String edited = "文件 [9]";
        write(edited, "manual edit");
        refused(() -> resolveBatch(root, paths, false, session, entries, Set.of("old")), "stale batch aborts before checkout");
        check(listConflictedFiles(root).size() == 11 && Files.exists(root.resolve("old")), "no partial batch updates");
        resolveBatch(root, paths, false, session, conflictEntries(root, session), Set.of("old"));
        check(listConflictedFiles(root).isEmpty() && !Files.exists(root.resolve("old"))
                && git("show", ":文件 [9]").equals("theirs"), "mixed delete and checkout");
    }

    private static void repoTools() throws Exception {
        init(false);
        git("commit", "-qm", "stable");
        var session = mergeSession(root);
        var branches = RepositoryOps.load(root, RepositoryOps.Mode.BRANCH, 0, null);
        var main = branches.items().get(0);
        check(main.label().equals("main"), "local branches");
        refused(() -> RepositoryOps.switchBranch(root, session, "-bad", null), "bad branch name");
        RepositoryOps.switchBranch(root, session, "topic/test", null);
        check(getCurrentBranch(root).equals("topic/test"), "create and switch");
        refused(() -> RepositoryOps.switchBranch(root, session, "other", null), "stale branch panel");
        var topic = mergeSession(root);
        write("old", "index");
        git("add", "old");
        write("old", "working after add");
        write("extra", "untracked");
        refused(() -> RepositoryOps.switchBranch(root, topic, "main", main), "dirty switch blocked");
        var approved = RepositoryOps.reviewSave(root, topic);
        write("old", "another changed value");
        refused(() -> RepositoryOps.save(root, topic, approved, "bad"), "save snapshot validation");
        RepositoryOps.save(root, topic, RepositoryOps.reviewSave(root, topic), "检查");
        var stash = RepositoryOps.load(root, RepositoryOps.Mode.STASH, 0, null).items().get(0);
        check(stash.label().contains("检查") && Files.exists(root.resolve("extra")), "stash keeps untracked");
        check(RepositoryOps.stashPaths(root, stash.oid()).equals(List.of("old")), "stash file list");
        RepositoryOps.restore(root, topic, stash);
        check(git("show", ":old").equals("index") && Files.readString(root.resolve("old")).equals("another changed value")
                && !git("stash", "list").isBlank(), "restore preserves index worktree and stash");
        refused(() -> RepositoryOps.restore(root, topic, stash), "no apply over dirty tree");
        RepositoryOps.save(root, topic, RepositoryOps.reviewSave(root, topic), "again");
        refused(() -> RepositoryOps.restore(root, topic, stash), "moved stash blocked");
        write("old", "index only");
        git("add", "old");
        write("old", "original\n");
        RepositoryOps.save(root, topic, RepositoryOps.reviewSave(root, topic), "staged only");
        var stagedOnly = RepositoryOps.load(root, RepositoryOps.Mode.STASH, 0, null).items().get(0);
        check(RepositoryOps.stashPaths(root, stagedOnly.oid()).equals(List.of("old")), "stash lists index-only edits");
        RepositoryOps.switchBranch(root, topic, "main", main);
        check(getCurrentBranch(root).equals("main"), "switch to local branch");
        var history = RepositoryOps.load(root, RepositoryOps.Mode.HISTORY, 0, null);
        check(history.items().size() == 2 && !history.more(), "history list");
        check(RepositoryOps.commitPaths(root, history.items().get(0).oid()).contains("other"), "history changed paths");
        var next = RepositoryOps.load(root, RepositoryOps.Mode.HISTORY, 1, history.session());
        check(next.items().get(0).equals(history.items().get(1)), "history skip offset");
        var table = new ChangedFileTableModel();
        var large = new ArrayList<ChangedFile>();
        for (int i = 0; i < 10000; i++) large.add(new ChangedFile(".M", "src/unit" + i, null));
        table.setFiles(large);
        table.filter(ChangedFileTableModel.Group.ALL, "unit99");
        check(table.checkedCount() == 111, "large filtered count");
        table.setAllChecked(false);
        table.setValueAt(true, 0, 0);
        table.setValueAt(true, 0, 0);
        check(table.checkedCount() == 1, "constant time checkbox count");
        table.filter(ChangedFileTableModel.Group.ALL, "");
        check(table.checkedCount() == 9890, "hidden rows retain check state");
        check(GitErrors.describe("fatal: Authentication failed").contains("认证") &&
                GitErrors.describe("non-fast-forward").contains("同步") &&
                GitErrors.describe("connection timed out").contains("网络"), "error categories");
    }

    private static void extraTools() throws Exception {
        init(false);
        var staged = readStatus(root, false).files();
        write("other", "new text");
        refused(() -> unstage(root, staged), "unstage rejects stale file");
        check(unstage(root, readStatus(root, false).files()) == 1 && git("diff", "--cached").isEmpty()
                && Files.readString(root.resolve("other")).equals("new text"), "unstage preserves edited worktree");
        git("mv", "old", "new [1]");
        var renamed = readStatus(root, false).files().stream().filter(ChangedFile::staged).toList();
        check(unstage(root, renamed) == 1 && git("diff", "--cached").isEmpty()
                && Files.exists(root.resolve("new [1]")), "unstage rename pair");
        init(true);
        check(unstage(root, readStatus(root, false).files()) == 1 && git("ls-files").isEmpty()
                && Files.exists(root.resolve("other")), "unstage first addition");

        init(false);
        String bare = temp.resolve("pushonly.git").toString();
        git("init", "-q", "--bare", bare);
        git("remote", "add", "origin", bare);
        git("push", "-qu", "origin", "main:main");
        git("mv", "old", "new [1]");
        git("commit", "-qm", "rename");
        var history = RepositoryOps.load(root, RepositoryOps.Mode.HISTORY, 0, null, "new [1]");
        check(history.items().size() == 2 && history.items().get(1).label().contains("base"),
                "literal file history follows rename");
        write("other", "staged local change");
        git("add", "other");
        var status = readStatus(root, false);
        String oid = status.oid(), upstream = status.tracking();
        refused(() -> divergence(root, "main", oid, "wrong"), "comparison refuses changed tracking");
        var before = divergence(root, "main", oid, upstream);
        check(before.ahead() == 1 && before.behind() == 0, "local comparison before push");
        refused(() -> pushExisting(root, "main", oid, "wrong", () -> false), "push refuses wrong upstream");
        refused(() -> pushExisting(root, "main", "1".repeat(40), upstream, () -> false), "push refuses stale head");
        refused(() -> pushExisting(root, "main", oid, upstream, () -> true), "push cancelled");
        pushExisting(root, "main", oid, upstream, () -> false);
        check(git("--git-dir", bare, "rev-parse", "refs/heads/main").equals(oid)
                && git("show", ":other").equals("staged local change"), "standalone push preserves index");
        check(divergence(root, "main", oid, upstream).ahead() == 0, "local comparison after push");
        write("other", "z".repeat(156000) + "final line");
        var file = readStatus(root, false).files().get(0);
        check(!getFileDiff(root, file).contains("final line") && reviewDiff(root, file, DiffKind.FULL).contains("final line")
                && !reviewDiff(root, file, DiffKind.STAGED).contains("final line"), "review beyond preview and index separation");
        check(ConflictBlobs.parent("afile").equals(".") && ConflictBlobs.parent("a/b/c").equals("a/b"),
                "conflict parent grouping");
        init(false);
        git("rm", "old");
        write("old", "untracked replacement");
        refused(() -> RepositoryOps.reviewSave(root, mergeSession(root)), "stash refuses untracked replacement");
    }

    private static void v108Features() throws Exception {
        // 1. P2: Fast local .git root discovery from nested subdir
        init(false);
        Path nested = root.resolve("a/b/c");
        Files.createDirectories(nested);
        check(findGitRepoRoot(nested).equals(root.toAbsolutePath().normalize()), "fast local git root discovery");

        // 2. P1: Hunk-level stage / unstage / discard
        StringBuilder baseContent = new StringBuilder();
        for (int i = 1; i <= 30; i++) baseContent.append("line-").append(i).append("\n");
        write("multi.txt", baseContent.toString());
        git("add", "multi.txt");
        git("commit", "-qm", "base multi");
        String edited = baseContent.toString()
                .replace("line-2\n", "line-2-edited\n")
                .replace("line-28\n", "line-28-edited\n");
        write("multi.txt", edited);
        var multiFile = readStatus(root, false).files().stream().filter(f -> f.path.equals("multi.txt")).findFirst().orElseThrow();
        var hunks = loadHunks(root, multiFile, false);
        check(hunks.size() == 2, "parse two separated hunks");
        applyHunk(root, multiFile, hunks.get(0), HunkAction.STAGE);
        String stagedDiff = git("diff", "--cached", "--", "multi.txt");
        String workDiff = git("diff", "--", "multi.txt");
        check(stagedDiff.contains("line-2-edited") && !stagedDiff.contains("line-28-edited"), "hunk 1 staged only");
        check(workDiff.contains("line-28-edited") && !workDiff.contains("line-2-edited"), "hunk 2 remains unstaged");
        var partialFile = readStatus(root, false).files().stream().filter(f -> f.path.equals("multi.txt")).findFirst().orElseThrow();
        var stagedHunks = loadHunks(root, partialFile, true);
        check(stagedHunks.size() == 1, "load staged hunk");
        applyHunk(root, partialFile, stagedHunks.get(0), HunkAction.UNSTAGE);
        check(git("diff", "--cached", "--", "multi.txt").isEmpty(), "hunk 1 unstaged");
        var afterUnstage = readStatus(root, false).files().stream().filter(f -> f.path.equals("multi.txt")).findFirst().orElseThrow();
        var unstagedHunks = loadHunks(root, afterUnstage, false);
        applyHunk(root, afterUnstage, unstagedHunks.get(1), HunkAction.DISCARD);
        String afterDiscard = Files.readString(root.resolve("multi.txt"));
        check(afterDiscard.contains("line-2-edited") && !afterDiscard.contains("line-28-edited"), "hunk 2 discarded only");

        // 3. P0: Amend commit & readHeadCommitMessage
        String beforeAmendCount = git("rev-list", "--count", "HEAD");
        String beforeAmendHead = git("rev-parse", "HEAD");
        check(readHeadCommitMessage(root).equals("base multi"), "read head commit message");
        var toAmend = readStatus(root, false).files();
        long statusCalls = GitActivity.count("status");
        amendCommit(root, toAmend, false, "amended multi-needle", "main", beforeAmendHead);
        check(GitActivity.count("status") - statusCalls == 0, "whole-file amend skips redundant status when unchanged");
        check(git("rev-list", "--count", "HEAD").equals(beforeAmendCount)
                && !git("rev-parse", "HEAD").equals(beforeAmendHead)
                && readHeadCommitMessage(root).equals("amended multi-needle"), "amend replaces head without adding commit");

        // 4. P0: Commit file diff & Stash file diff & Pop / Drop / Save -u
        String headOid = git("rev-parse", "HEAD");
        check(RepositoryOps.commitFileDiff(root, headOid, "multi.txt").contains("line-2-edited"), "commit file diff");
        write("untracked-stash.txt", "brand new\n");
        write("multi.txt", afterDiscard.replace("line-10\n", "line-10-stashed\n"));
        RepositoryOps.save(root, mergeSession(root), null, "with untracked", true);
        check(!Files.exists(root.resolve("untracked-stash.txt")), "stash -u removes untracked");
        var stashes = RepositoryOps.load(root, RepositoryOps.Mode.STASH, 0, null).items();
        check(RepositoryOps.stashFileDiff(root, stashes.get(0).oid(), "multi.txt").contains("line-10-stashed"), "stash file diff");
        RepositoryOps.popStash(root, mergeSession(root), stashes.get(0));
        check(Files.exists(root.resolve("untracked-stash.txt")) && git("stash", "list").isBlank(), "stash pop restores and drops");
        RepositoryOps.save(root, mergeSession(root), null, "to drop", true);
        var toDrop = RepositoryOps.load(root, RepositoryOps.Mode.STASH, 0, null).items().get(0);
        RepositoryOps.dropStash(root, mergeSession(root), toDrop);
        check(git("stash", "list").isBlank(), "stash drop removes entry");

        // 5. P0: Remote branch fetch, checkout, rename, delete, setUpstream
        String bare = temp.resolve("v108-remote.git").toString();
        git("init", "-q", "--bare", bare);
        git("remote", "add", "origin", bare);
        git("push", "-qu", "origin", "main:main");
        git("push", "-q", "origin", "main:feature/remote-one");
        fetch(root, false, () -> false);
        long refCalls = GitActivity.count("for-each-ref");
        var lists = RepositoryOps.branchLists(root);
        var remotes = lists.remote();
        check(GitActivity.count("for-each-ref") - refCalls == 2 && lists.local().stream().anyMatch(i -> i.label().equals("main")),
                "branch view combines local and remote reference queries");
        check(remotes.equals(RepositoryOps.loadRemoteBranches(root)), "combined and remote-only views agree");
        var remoteFeature = remotes.stream().filter(r -> r.label().equals("origin/feature/remote-one")).findFirst().orElseThrow();
        long beforeSearch = GitActivity.count("for-each-ref");
        check(BranchPicker.matches(remotes, " REMOTE-ONE ").equals(List.of(remoteFeature))
                && BranchPicker.matches(remotes, "unmatched").isEmpty()
                && BranchPicker.suggested(remoteFeature.label()).equals("feature/remote-one")
                && GitActivity.count("for-each-ref") == beforeSearch, "in-memory branch search preserves full tracked branch name");
        RepositoryOps.checkoutRemoteBranch(root, mergeSession(root), remoteFeature, "local-one");
        check(GitActivity.count("op:checkout-remote") > 0 && GitActivity.count("op:branches") > 0
                && GitActivity.count("op:switch") > 0, "branch operation timings");
        check(getCurrentBranch(root).equals("local-one"), "checkout remote branch");
        var localItems = RepositoryOps.load(root, RepositoryOps.Mode.BRANCH, 0, null).items();
        var localOne = localItems.stream().filter(b -> b.label().equals("local-one")).findFirst().orElseThrow();
        refused(() -> RepositoryOps.deleteLocalBranch(root, mergeSession(root), localOne, false), "cannot delete current branch");
        RepositoryOps.renameLocalBranch(root, mergeSession(root), localOne, "local-renamed");
        check(getCurrentBranch(root).equals("local-renamed"), "rename local branch");
        var mainItem = RepositoryOps.load(root, RepositoryOps.Mode.BRANCH, 0, null).items().stream()
                .filter(b -> b.label().equals("main")).findFirst().orElseThrow();
        RepositoryOps.setUpstream(root, mergeSession(root), "local-renamed", "origin/main");
        check(readStatus(root, false).tracking().equals("origin/main"), "set upstream");
        fetch(root, true, () -> false);
        RepositoryOps.switchBranch(root, mergeSession(root), "main", mainItem);
        var renamedItem = RepositoryOps.load(root, RepositoryOps.Mode.BRANCH, 0, null).items().stream()
                .filter(b -> b.label().equals("local-renamed")).findFirst().orElseThrow();
        RepositoryOps.deleteLocalBranch(root, mergeSession(root), renamedItem, false);
        check(RepositoryOps.load(root, RepositoryOps.Mode.BRANCH, 0, null).items().stream()
                .noneMatch(b -> b.label().equals("local-renamed")), "delete local branch");

        // 6. P1: Graph, Search, Cherry-pick, Revert commit, Reset, Rebase, Reflog
        RepositoryOps.switchBranch(root, mergeSession(root), "side-work", null);
        write("side.txt", "side change\n");
        git("add", "side.txt");
        git("commit", "-qm", "unique-needle-side");
        String sideCommit = git("rev-parse", "HEAD");
        var mainBack = RepositoryOps.load(root, RepositoryOps.Mode.BRANCH, 0, null).items().stream()
                .filter(b -> b.label().equals("main")).findFirst().orElseThrow();
        RepositoryOps.switchBranch(root, mergeSession(root), "main", mainBack);
        var graphAll = RepositoryOps.loadGraph(root, 0, null, true, "");
        check(graphAll.rows().stream().anyMatch(r -> r.oid().equals(sideCommit)), "graph --all includes side branch");
        var graphFiltered = RepositoryOps.loadGraph(root, 0, null, true, "unique-needle-side");
        check(graphFiltered.rows().stream().filter(RepositoryOps.GraphRow::isCommit).count() == 1, "graph search filters commits");
        check(!RepositoryOps.cherryPick(root, mergeSession(root), sideCommit), "cherry-pick clean");
        check(Files.exists(root.resolve("side.txt")), "cherry-pick applied file");
        String pickedHead = git("rev-parse", "HEAD");
        check(!RepositoryOps.revertCommit(root, mergeSession(root), pickedHead), "revert commit clean");
        check(!Files.exists(root.resolve("side.txt")), "revert commit removed file");
        String beforeReset = git("rev-parse", "HEAD");
        RepositoryOps.resetToCommit(root, mergeSession(root), pickedHead, RepositoryOps.ResetMode.HARD);
        check(git("rev-parse", "HEAD").equals(pickedHead) && Files.exists(root.resolve("side.txt")), "hard reset restored state");
        var reflog = RepositoryOps.loadReflog(root, 10);
        check(reflog.stream().anyMatch(r -> r.oid().equals(beforeReset)), "reflog records pre-reset head");
        var sideItem = RepositoryOps.load(root, RepositoryOps.Mode.BRANCH, 0, null).items().stream()
                .filter(b -> b.label().equals("side-work")).findFirst().orElseThrow();
        RepositoryOps.switchBranch(root, mergeSession(root), "side-work", sideItem);
        check(!RepositoryOps.rebaseOnto(root, mergeSession(root), branch("main")), "rebase clean");
    }

    private static void v109Features() throws Exception {
        init(false);
        // 1. Line-level stage / unstage / discard inside a single hunk
        write("lines.txt", "a\nb\nc\n");
        git("add", "lines.txt");
        git("commit", "-qm", "base lines");
        write("lines.txt", "a\nadd-1\nadd-2\nb\nc\n");
        var lf = readStatus(root, false).files().stream().filter(f -> f.path.equals("lines.txt")).findFirst().orElseThrow();
        var hunk = loadHunks(root, lf, false).get(0);
        var addedLines = hunk.lines().stream().filter(l -> l.kind() == '+').toList();
        check(addedLines.size() == 2, "single hunk has 2 added lines");
        applySelectedLines(root, lf, hunk, Set.of(addedLines.get(0).index()), HunkAction.STAGE);
        String staged = git("diff", "--cached", "--", "lines.txt");
        String unstaged = git("diff", "--", "lines.txt");
        check(staged.contains("add-1") && !staged.contains("add-2"), "line-level stage selects only line 1");
        check(unstaged.contains("add-2") && !unstaged.contains("+add-1"), "line 2 stays unstaged");
        var lfPartial = readStatus(root, false).files().stream().filter(f -> f.path.equals("lines.txt")).findFirst().orElseThrow();
        var stagedHunk = loadHunks(root, lfPartial, true).get(0);
        var stagedLine = stagedHunk.lines().stream().filter(l -> l.kind() == '+').findFirst().orElseThrow();
        applySelectedLines(root, lfPartial, stagedHunk, Set.of(stagedLine.index()), HunkAction.UNSTAGE);
        check(git("diff", "--cached", "--", "lines.txt").isEmpty(), "line-level unstage clears staged line");
        var lfWork = readStatus(root, false).files().stream().filter(f -> f.path.equals("lines.txt")).findFirst().orElseThrow();
        var workHunk = loadHunks(root, lfWork, false).get(0);
        var secondAdded = workHunk.lines().stream().filter(l -> l.kind() == '+').toList().get(1);
        applySelectedLines(root, lfWork, workHunk, Set.of(secondAdded.index()), HunkAction.DISCARD);
        String afterLineDiscard = Files.readString(root.resolve("lines.txt"));
        check(afterLineDiscard.contains("add-1") && !afterLineDiscard.contains("add-2"), "line-level discard removes only line 2");

        // 2. Zero-process .gitignore append & safe deleteUntrackedFiles
        write("junk.tmp", "temp\n");
        write("keep.log", "log\n");
        check(addToGitIgnore(root, List.of("keep.log", "keep.log")) == 1, "gitignore deduplicates entries");
        check(Files.readString(root.resolve(".gitignore")).contains("/keep.log"), "gitignore contains pattern");
        var junkFile = readStatus(root, true).files().stream().filter(f -> f.path.equals("junk.tmp")).findFirst().orElseThrow();
        check(deleteUntrackedFiles(root, List.of(junkFile)) == 1 && !Files.exists(root.resolve("junk.tmp")), "delete untracked file");
        refused(() -> deleteUntrackedFiles(root, List.of(new ChangedFile("??", "lines.txt", null))), "refuse deleting tracked file");

        // 3. Blame
        git("add", "lines.txt");
        git("commit", "-qm", "commit lines");
        var blame = RepositoryOps.blamePage(root, "lines.txt", 1, null).lines();
        check(blame.size() == 4 && blame.get(1).code().equals("add-1") && blame.get(1).author().equals("Test")
                && blame.get(1).date().matches("\\d{4}-\\d{2}-\\d{2}"), "blame parses line, author, date");

        // 4. Tags (create, list, push, delete) & createBranchAt & Graph author filter
        String bare = temp.resolve("v109-tags.git").toString();
        git("init", "-q", "--bare", bare);
        git("remote", "add", "origin", bare);
        git("push", "-qu", "origin", "main:main");
        var session = mergeSession(root);
        RepositoryOps.createTag(root, session, "v1.0.9-test", session.head(), "release note");
        check(RepositoryOps.loadTags(root).stream().anyMatch(t -> t.label().equals("v1.0.9-test")), "create and list tag");
        var tagItem = RepositoryOps.loadTags(root).stream().filter(i -> i.label().equals("v1.0.9-test")).findFirst().orElseThrow();
        RepositoryOps.pushTag(root, "origin", tagItem, () -> false);
        check(!git("--git-dir", bare, "tag", "-l", "v1.0.9-test").isBlank(), "push tag to remote");
        RepositoryOps.deleteLocalTag(root, tagItem);
        check(RepositoryOps.loadTags(root).stream().noneMatch(t -> t.label().equals("v1.0.9-test")), "delete local tag");
        String firstCommit = git("rev-list", "--max-parents=0", "HEAD");
        RepositoryOps.createBranchAt(root, mergeSession(root), "from-root", firstCommit, false);
        check(RepositoryOps.load(root, RepositoryOps.Mode.BRANCH, 0, null).items().stream()
                .anyMatch(b -> b.label().equals("from-root") && b.oid().equals(firstCommit)), "create branch at historical commit");
        var authorGraph = RepositoryOps.loadGraph(root, 0, null, false, "", "Test");
        check(authorGraph.rows().stream().anyMatch(RepositoryOps.GraphRow::isCommit), "graph author filter matches");
        var noAuthorGraph = RepositoryOps.loadGraph(root, 0, null, false, "", "nonexistent-author-xyz");
        check(noAuthorGraph.rows().stream().noneMatch(RepositoryOps.GraphRow::isCommit), "graph author filter excludes non-match");
    }

    private static void writeGuards() throws Exception {
        init(false);
        var first = readStatus(root, false);
        amendCommit(root, List.of(), false, "message only", "main", first.oid());
        check(git("show", "HEAD:other").equals("original other")
                && git("show", ":other").equals("staged extra"), "message-only amend preserves unselected index");
        var staged = readStatus(root, false);
        refused(() -> amendCommit(root, List.of(), true, "bad", "main", staged.oid()), "amend requires approved index");
        write("old", "extra");
        git("add", "old");
        refused(() -> amendCommit(root, staged.files(), true, "bad", "main", staged.oid()), "amend rejects newly staged file");
        git("reset", "-q", "HEAD", "--", "old");
        write("other", "different object");
        git("add", "other");
        refused(() -> amendCommit(root, staged.files(), true, "bad", "main", staged.oid()), "amend rejects changed index blob");
        check(git("rev-parse", "HEAD").equals(staged.oid()), "rejected amends keep head");
        var index = readStatus(root, false).files().stream().filter(ChangedFile::staged).toList();
        amendCommit(root, index, true, "index", "main", staged.oid());
        check(git("show", "HEAD:other").equals("different object")
                && git("show", "HEAD:old").equals("original"), "amend commits approved index only");

        init(true);
        var unborn = readStatus(root, false);
        refused(() -> amendCommit(root, unborn.files(), true, "unborn", "main", unborn.oid()), "amend requires an existing commit");
        init(false);
        for (int i = 0; i < 80; i++) write("long-" + i + "-" + "a".repeat(76), "content");
        var many = readStatus(root, true);
        var additions = many.files().stream().filter(ChangedFile::isUntracked).toList();
        amendCommit(root, additions, false, "batch", "main", many.oid());
        check(git("ls-tree", "--name-only", "HEAD").lines().count() == 82
                && git("show", "HEAD:other").equals("original other")
                && git("show", ":other").equals("staged extra"), "long amend paths preserve unrelated staged edits");

        init(false);
        write("a.txt", "a");
        write("b.txt", "b");
        var batch = readStatus(root, true).files().stream().filter(ChangedFile::isUntracked).toList();
        write("b.txt", "replaced before confirmation");
        refused(() -> deleteUntrackedFiles(root, batch), "reject modified untracked file");
        check(Files.exists(root.resolve("a.txt")) && Files.exists(root.resolve("b.txt")), "preflight before deleting batch");
        var updated = readStatus(root, true).files().stream().filter(ChangedFile::isUntracked).toList();
        git("add", "b.txt");
        refused(() -> deleteUntrackedFiles(root, updated), "batch rejects newly tracked file");
        check(Files.exists(root.resolve("a.txt")), "tracked second file leaves first intact");
        git("switch", "-qc", "alternate");
        refused(() -> deleteUntrackedFiles(root, List.of(updated.get(0))), "deletion rejects changed branch");
        var fresh = readStatus(root, true).files().stream().filter(ChangedFile::isUntracked).toList();
        refused(() -> deleteUntrackedFiles(root, List.of(fresh.get(0), fresh.get(0))), "reject duplicate deletion");
        check(Files.exists(root.resolve("a.txt")), "duplicate rejection preserves file");
        write("file[1].txt", "literal");
        write("file1.txt", "unrelated");
        var literal = readStatus(root, true).files().stream().filter(f -> f.path.equals("file[1].txt")).toList();
        long calls = GitActivity.count("status");
        check(deleteUntrackedFiles(root, literal) == 1 && Files.exists(root.resolve("file1.txt"))
                && GitActivity.count("status") - calls == 1, "literal deletion uses one status");
        var filtered = parseStatus(root, "# branch.oid (initial)\0# branch.head main\0? file1.txt\0? a.txt\0", Set.of("a.txt"));
        check(filtered.files().size() == 1 && filtered.files().get(0).path.equals("a.txt"), "filter unrelated untracked metadata");

        write(".gitignore", "# header\r\n/previous");
        write("item[1].txt", "x");
        write("item1.txt", "y");
        check(addToGitIgnore(root, List.of("item[1].txt", "item[1].txt")) == 1
                && addToGitIgnore(root, List.of("item[1].txt")) == 0, "literal ignore deduplication");
        check(git("check-ignore", "item[1].txt", "item1.txt").equals("item[1].txt"), "literal ignore only affects selected name");
        String rules = Files.readString(root.resolve(".gitignore"));
        check(rules.startsWith("# header\r\n/previous\r\n") && rules.endsWith("\r\n"), "ignore preserves CRLF and final separator");
        refused(() -> addToGitIgnore(root, List.of("valid", "bad\n*.txt")), "refuse multiline ignore");
        refused(() -> addToGitIgnore(root, List.of("../outside")), "refuse invalid ignore path");
        check(Files.readString(root.resolve(".gitignore")).equals(rules), "ignore rejects entire invalid batch");
    }

    private static BranchTip tip(String name) throws Exception {
        return listMergeableBranches(root, getCurrentBranch(root)).get(name);
    }

    private static RepositoryOps.Item branch(String name) throws Exception {
        return new RepositoryOps.Item(git("rev-parse", "refs/heads/" + name), name);
    }

    private static void sequence(PendingOperation.Kind kind, boolean abort) throws Exception {
        init(false);
        git("commit", "-qm", "clean");
        git("switch", "-qc", "side");
        write("old", "side\n");
        git("commit", "-qam", "side");
        String other = git("rev-parse", "HEAD");
        git("switch", "-q", "main");
        if (kind == PendingOperation.Kind.REVERT) git("merge", "--ff-only", "side");
        write("old", "main\n");
        git("commit", "-qam", "main");
        var before = mergeSession(root);
        boolean conflict = switch (kind) {
            case PICK -> RepositoryOps.cherryPick(root, before, other);
            case REVERT -> RepositoryOps.revertCommit(root, before, other);
            case REBASE -> RepositoryOps.rebaseOnto(root, before, branch("side"));
        };
        var state = mergeSession(root);
        check(conflict && state.active() && state.pending().kind() == kind
                && state.acceptsBranch("main") && !state.acceptsBranch("unrelated"), kind + " validates conflict origin");
        if (kind == PendingOperation.Kind.REBASE)
            check(state.branch().equals("HEAD") && state.rebasing(), "rebase recognizes detached head");
        refused(() -> reviewMerge(root, state), kind + " unresolved conflict blocks approval");
        if (abort) {
            RepositoryOps.finishOperation(root, state, null, true);
            check(before.equals(mergeSession(root)) && Files.readString(root.resolve("old")).strip().equals("main"),
                    kind + " abort restores original branch and content");
        } else {
            var snapshot = conflictEntries(root, state).get("old");
            resolveConflictBySide(root, "old", false, state, snapshot, false);
            var review = reviewMerge(root, state);
            write("old", "resolved\n");
            git("add", "old");
            refused(() -> RepositoryOps.finishOperation(root, state, review, false), kind + " rejects unreviewed index");
            var result = RepositoryOps.finishOperation(root, state, reviewMerge(root, state), false);
            check(result.next() == null && !mergeSession(root).active() && getCurrentBranch(root).equals("main")
                    && git("show", "HEAD:old").equals("resolved"), kind + " continue preserves reviewed file");
        }
        refused(() -> RepositoryOps.finishOperation(root, state, null, true), kind + " rejects stale panel");
    }

    private static void v111Features() throws Exception {
        init(false);
        git("commit", "-qm", "clean");
        git("branch", "side");
        var source = tip("side");
        var target = branch("side");
        var expected = mergeSession(root);
        git("switch", "-q", "side");
        write("old", "changed");
        git("commit", "-qam", "new tip");
        git("switch", "-q", "main");
        refused(() -> mergeBranch(root, source, expected), "merge rejects changed source");
        refused(() -> RepositoryOps.rebaseOnto(root, expected, target), "rebase rejects changed target");
        check(expected.equals(mergeSession(root)), "changed source leaves main intact");
        var page = RepositoryOps.reflogPage(root, 10);
        git("switch", "-qc", "identical");
        refused(() -> RepositoryOps.resetToCommit(root, page.session(), git("rev-parse", "side"), RepositoryOps.ResetMode.HARD),
                "reflog reset rejects branch switch at same commit");
        write("old", "dirty");
        write("other", "dirty index");
        git("add", "other");
        check(RepositoryOps.hardResetPaths(root, "HEAD").containsAll(List.of("old", "other")),
                "hard reset refreshes staged and unstaged edits even at HEAD");
        RepositoryOps.resetToCommit(root, mergeSession(root), expected.head(), RepositoryOps.ResetMode.HARD);
        check(git("status", "--porcelain").isEmpty(), "hard reset restores both edits");
        write("x[1].txt", "only in third parent\n");
        RepositoryOps.save(root, mergeSession(root), null, "untracked", true);
        String oid = git("rev-parse", "stash");
        check(RepositoryOps.stashFileDiff(root, oid, "x[1].txt").contains("+only in third parent"),
                "untracked stash literal diff from third parent");
        for (var kind : PendingOperation.Kind.values()) {
            sequence(kind, true);
            sequence(kind, false);
        }
        init(false);
        git("commit", "-qm", "clean");
        git("switch", "-qc", "base");
        write("old", "upstream\n");
        git("commit", "-qam", "upstream");
        git("switch", "-q", "main");
        write("old", "first\n");
        git("commit", "-qam", "first");
        write("old", "second\n");
        git("commit", "-qam", "second");
        check(RepositoryOps.rebaseOnto(root, mergeSession(root), branch("base")), "first conflict of multi-step rebase");
        var first = mergeSession(root);
        write("old", "resolved first\n");
        git("add", "old");
        var next = RepositoryOps.finishOperation(root, first, reviewMerge(root, first), false).next();
        check(next != null && !first.equals(next) && next.acceptsBranch("main") && !conflictEntries(root, next).isEmpty(),
                "second conflict receives new session");
        refused(() -> RepositoryOps.finishOperation(root, first, null, true), "old step cannot abort new conflict");
        write("old", "resolved second\n");
        git("add", "old");
        check(RepositoryOps.finishOperation(root, next, reviewMerge(root, next), false).next() == null
                && getCurrentBranch(root).equals("main") && git("show", "HEAD:old").equals("resolved second"),
                "multi-step rebase completes with reviewed edits");

        var jobs = new LinkedBlockingQueue<Runnable>();
        var preview = new LatestSelection(jobs::add);
        var shown = new ArrayList<String>();
        SwingUtilities.invokeAndWait(() -> {
            preview.submit(() -> "first", shown::add, shown::add);
            for (int i = 0; i < 100; i++) preview.submit(() -> "obsolete", shown::add, shown::add);
            preview.submit(() -> "last", shown::add, shown::add);
        });
        check(jobs.size() == 1, "rapid history selections queue one worker");
        jobs.remove().run();
        SwingUtilities.invokeAndWait(() -> {});
        jobs.remove().run();
        SwingUtilities.invokeAndWait(() -> {});
        check(jobs.isEmpty() && shown.equals(List.of("last")), "history only displays last selection");
        SwingUtilities.invokeAndWait(() -> {
            preview.<String>submit(() -> { throw new IOException("old failure"); }, shown::add, shown::add);
            jobs.remove().run();
            preview.clear();
        });
        SwingUtilities.invokeAndWait(() -> {});
        check(shown.equals(List.of("last")), "clearing history discards late failure");
    }

    private static void v112Features() throws Exception {
        init(false);
        git("reset", "--hard");
        git("rm", "--cached", "old");
        write("old", "replacement\n");
        refused(() -> RepositoryOps.save(root, mergeSession(root), null, "collision", true), "stash -u guards replacement");
        check(git("stash", "list").isEmpty() && Files.readString(root.resolve("old")).equals("replacement\n"),
                "stash collision changes nothing");
        git("reset", "--hard");
        write("x[1].txt", "extra\n");
        write("old", "staged edit\n");
        git("add", "old");
        write("old", "working edit\n");
        RepositoryOps.save(root, mergeSession(root), null, "snapshot", true);
        var item = RepositoryOps.load(root, RepositoryOps.Mode.STASH, 0, null).items().get(0);
        check(new HashSet<>(RepositoryOps.stashPaths(root, item.oid())).equals(Set.of("old", "x[1].txt")),
                "stash paths combine three trees without duplicates");
        long before = GitActivity.count("rev-list") + GitActivity.count("log");
        String diff = RepositoryOps.stashFileDiff(root, item.oid(), "x[1].txt");
        check(diff.contains("+extra") && GitActivity.count("rev-list") + GitActivity.count("log") == before + 2,
                "stash third parent preview in two commands");
        check(RepositoryOps.stashFileDiff(root, item.oid(), "x[1].txt").equals(diff)
                && GitActivity.count("rev-list") + GitActivity.count("log") == before + 2, "stash preview cache hit");
        var patch = RepositoryOps.stashFileDiff(root, item.oid(), "old");
        check(patch.contains("+working edit") && !patch.contains("+staged edit"), "stash prefers worktree patch");
        write("other", "second\n");
        git("stash", "push", "-m", "concurrent");
        refused(() -> RepositoryOps.dropAfterApply(root, item), "changed stash number blocks final drop");
        check(git("stash", "list").lines().count() == 2, "both stashes retained after renumber");
        git("tag", "-a", "-m", "original", "release");
        var release = RepositoryOps.loadTags(root).get(0);
        String bare = temp.resolve("v112.git").toString();
        git("init", "--bare", bare);
        git("remote", "add", "origin", bare);
        long pushes = GitActivity.count("push");
        refused(() -> RepositoryOps.pushTag(root, "origin", release, () -> true), "tag cancellation before push");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        refused(() -> RepositoryOps.pushTag(root, "origin", release, () -> calls.incrementAndGet() > 1),
                "tag cancellation reaches network runner");
        check(GitActivity.count("push") == pushes, "cancelled tag never launched push");
        git("tag", "-f", "-a", "-m", "moved", "release");
        refused(() -> RepositoryOps.pushTag(root, "origin", release, () -> false), "reject stale tag on same commit");
        refused(() -> RepositoryOps.deleteLocalTag(root, release), "atomic delete rejects stale tag");
        var moved = RepositoryOps.loadTags(root).get(0);
        check(!moved.oid().equals(release.oid()) && git("--git-dir", bare, "tag").isBlank(), "stale tag leaves both refs intact");
        RepositoryOps.pushTag(root, "origin", moved, () -> false);
        check(git("--git-dir", bare, "rev-parse", "refs/tags/release").equals(moved.oid()), "push exact annotated object");
        RepositoryOps.deleteLocalTag(root, moved);
        check(git("tag").isBlank(), "delete approved tag");
        String a = git("rev-parse", "HEAD");
        git("mv", "old", "new [1]");
        git("commit", "-qm", "rename");
        write("new [1]", "changed\n");
        git("commit", "-qam", "unique subject");
        String b = git("rev-parse", "HEAD");
        var rows = RepositoryOps.load(root, RepositoryOps.Mode.HISTORY, 0, null, "new [1]").items();
        check(rows.size() == 3 && "old".equals(rows.get(2).filePath()) && "new [1]".equals(rows.get(0).filePath()),
                "history remembers both sides of rename");
        String comparison = RepositoryOps.compareFile(root, a, b, rows.get(2).filePath(), rows.get(0).filePath());
        check(comparison.contains("-original") && comparison.contains("+changed"), "compare versions across rename");
        check(RepositoryOps.comparePaths(root, a, b).containsAll(List.of("old", "new [1]")), "compare branch snapshots");
        check(RepositoryOps.compareCommits(root, a, b, 0).size() == 2
                && RepositoryOps.compareCommits(root, b, a, 0).get(0).startsWith("<"), "left and right unique commits");
        check(RepositoryOps.compareCommits(root, a, b, 1).size() == 1, "paged branch comparison");
        check(RepositoryOps.compareFile(root, a, b, "new [1]", "new [1]").contains("+changed"), "compare literal path");
        long trees = GitActivity.count("diff-tree");
        var first = RepositoryOps.commitFileDiff(root, b, "new [1]");
        check(first.contains("+changed") && first.equals(RepositoryOps.commitFileDiff(root, b, "new [1]"))
                && GitActivity.count("diff-tree") == trees + 1, "commit diff cache hit");
        Path second = Files.createTempDirectory(temp, "second");
        git("init", "-q", second.toString());
        refused(() -> RepositoryOps.commitFileDiff(second, b, "new [1]"), "history cache isolated between repositories");
        check(!GitActivity.lock(root).equals(GitActivity.lock(second)) && findGitRepoRoot(second).equals(second),
                "repository selector resolves separate worktrees");
        String today = java.time.LocalDate.now().toString();
        var filter = new RepositoryOps.Filter(false, "unique", "Test", b.substring(0, 10), today, today, "new [1]");
        var graph = RepositoryOps.loadGraph(root, 0, null, filter);
        check(graph.rows().stream().anyMatch(i -> i.oid().equals(b)), "graph combines id path author dates and subject");
        check(RepositoryOps.loadGraph(root, 0, null, new RepositoryOps.Filter(false, "", "", a, "", "", "old"))
                .rows().stream().anyMatch(i -> i.oid().equals(a)), "root commit ID search");
        check(RepositoryOps.loadGraph(root, 0, null, new RepositoryOps.Filter(true, "", "missing", b, "", "", ""))
                .rows().stream().noneMatch(RepositoryOps.GraphRow::isCommit), "ID combined with mismatch returns no commits");
        check(RepositoryOps.loadGraph(root, 0, null, new RepositoryOps.Filter(true, "", "", "", "", "2000-01-01", ""))
                .rows().isEmpty(), "past end date excludes recent commits");
        refused(() -> RepositoryOps.loadGraph(root, 0, null, new RepositoryOps.Filter(true, "", "", "", "2026-02-30", "", "")),
                "invalid search date blocked");
        refused(() -> RepositoryOps.loadGraph(root, 0, null, new RepositoryOps.Filter(true, "", "", "", "", "", "../old")),
                "outside path blocked");
        refused(() -> RepositoryOps.loadGraph(root, 0, null, new RepositoryOps.Filter(true, "", "", "--all", "", "", "")),
                "invalid ID blocked");
        write("many", "sample line\n".repeat(2000));
        git("add", "many");
        git("commit", "-qm", "many");
        RepositoryOps.BlamePage prev = null;
        int count = 0;
        do {
            var current = RepositoryOps.blamePage(root, "many", count + 1, prev);
            check(current.lines().size() == 200 && current.lines().get(0).lineNo() == count + 1
                    && current.lines().get(199).lineNo() == count + 200, "blame page starting at " + (count + 1));
            count += current.lines().size();
            prev = current;
        } while (prev.more() && count < 2200);
        check(count == 2000 && !prev.more(), "blame exact last page");
        var last = prev;
        write("many", "edited\n");
        refused(() -> RepositoryOps.blamePage(root, "many", 1, last), "blame changed file stops old paging");
        var paths = refreshTargets(root, List.of("old", "many", "./many", "old"));
        check(paths.size() == 2 && paths.get(0).equals(root.resolve("old").toFile()), "deduplicate VFS refresh paths");
        try (var lease = GitActivity.enter(root)) {
            var other = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (var next = GitActivity.enter(second)) { return true; }
            });
            check(other.get(3, TimeUnit.SECONDS), "second worktree may progress independently");
        }
        GitActivity.record("sample", 1_200_000_000L);
        check(GitActivity.report().contains("工作树锁排队") && GitActivity.report().contains("≥1 秒 1 次"),
                "slow command and lock wait statistics");
    }

    private static void ideSyncMeta() throws Exception {
        init(false);
        String bare = temp.resolve("sync-meta.git").toString();
        git("init", "-q", "--bare", bare);
        git("remote", "add", "origin", bare);
        git("push", "-qu", "origin", "main:main");
        var filesOnly = IdeGitSync.collectGitMetaFiles(root, false).stream().map(f -> f.getName()).toList();
        check(filesOnly.equals(List.of("index")), "syncFiles only touches .git/index");
        var withRefs = IdeGitSync.collectGitMetaFiles(root, true).stream()
                .map(f -> root.relativize(f.toPath()).toString().replace('\\', '/')).toList();
        check(withRefs.contains(".git/HEAD") && withRefs.contains(".git/index")
                && withRefs.contains(".git/refs/heads/main")
                && withRefs.contains(".git/refs/remotes/origin/main"), "syncRepository locates local and remote tracking refs");

        // Diverged branch pull without pull.rebase configured must auto-merge cleanly like Git Extensions
        Path peer = temp.resolve("peer-diverge");
        check(new ProcessBuilder("git", "clone", "-q", "-b", "main", bare, peer.toString()).start().waitFor() == 0, "clone peer");
        Files.writeString(peer.resolve("remote-only.txt"), "from remote\n");
        check(new ProcessBuilder("git", "-C", peer.toString(), "add", "remote-only.txt").start().waitFor() == 0, "peer add");
        check(new ProcessBuilder("git", "-C", peer.toString(), "commit", "-qm", "remote commit").start().waitFor() == 0, "peer commit");
        check(new ProcessBuilder("git", "-C", peer.toString(), "push", "-q", "origin", "main").start().waitFor() == 0, "peer push");
        write("local-only.txt", "from local\n");
        git("add", "local-only.txt");
        git("commit", "-qm", "local commit");
        long forEachBefore = GitActivity.count("for-each-ref");
        var pulled = singleBranchPull(root);
        check(!pulled.hasConflicts && Files.exists(root.resolve("remote-only.txt"))
                && Files.exists(root.resolve("local-only.txt")), "diverged pull merges cleanly without pull.rebase");
        check(GitActivity.count("for-each-ref") == forEachBefore, "singleBranchPull reads upstream from .git/config without for-each-ref");
        var localSnapshot = readStatus(root, false);
        long beforeLog = GitActivity.count("log");
        check(commitStatus(root, localSnapshot, false).outOfSync() && GitActivity.count("log") == beforeLog, "detects unpushed local commits without git process");
        var outgoing = commitStatus(root, localSnapshot, true).outgoing();
        check(outgoing.size() >= 1 && outgoing.stream().anyMatch(s -> s.contains("local commit")), "lists outgoing unpushed commits");

        // Remote advances again -> push rejected (non-fast-forward) -> pullAndPush merges and pushes cleanly
        Files.writeString(peer.resolve("remote-2.txt"), "second remote\n");
        check(new ProcessBuilder("git", "-C", peer.toString(), "add", "remote-2.txt").start().waitFor() == 0, "peer add 2");
        check(new ProcessBuilder("git", "-C", peer.toString(), "commit", "-qm", "remote commit 2").start().waitFor() == 0, "peer commit 2");
        check(new ProcessBuilder("git", "-C", peer.toString(), "push", "-q", "origin", "main").start().waitFor() == 0, "peer push 2");
        String headBeforePush = git("rev-parse", "HEAD");
        String pushErr = null;
        try {
            pushExisting(root, "main", headBeforePush, "origin/main", () -> false);
        } catch (IOException ex) {
            pushErr = ex.getMessage();
        }
        check(GitErrors.isNonFastForward(pushErr), "detects non-fast-forward push rejection");
        var recovered = pullAndPush(root, "main", "origin/main", () -> false);
        check(recovered.pushed() && !recovered.pull().hasConflicts
                && git("--git-dir", bare, "rev-parse", "refs/heads/main").equals(git("rev-parse", "HEAD"))
                && !commitStatus(root, readStatus(root, false), true).outOfSync(), "pullAndPush merges remote updates and pushes cleanly");
        String perfLog = GitActivity.formatLogText();
        check(perfLog.contains("op:pull") && perfLog.contains("op:push") && perfLog.contains("exit=0"),
                "perf monitor logs op:pull, op:push, and git exit status");

        // Verify commit+push skips redundant status & config processes when stamps are unchanged
        write("local-only.txt", "fast path commit\n");
        var fastSel = readStatus(root, false).files();
        long statusBefore = GitActivity.count("status");
        long configBefore = GitActivity.count("config");
        stageAndCommit(root, fastSel, "fast commit+push", true, "main", "origin/main", () -> false);
        check(GitActivity.count("status") == statusBefore && GitActivity.count("config") == configBefore,
                "commit+push skips redundant status and config processes when unchanged");

        // MergeOptions: --no-ff with custom message, --squash, and mutually exclusive flag guard
        init(false);
        git("commit", "-qm", "base");
        git("switch", "-qc", "feat-merge");
        write("feat.txt", "feature content\n");
        git("add", "feat.txt");
        git("commit", "-qm", "feat commit");
        git("switch", "-q", "main");
        var featTip = tip("feat-merge");
        refused(() -> mergeBranch(root, featTip, mergeSession(root), new MergeOptions(true, true, false, false, "")),
                "reject mutually exclusive --no-ff and --ff-only");
        var noFf = mergeBranch(root, featTip, mergeSession(root), new MergeOptions(true, false, false, false, "custom merge msg"));
        check(!noFf.hasConflicts && readHeadCommitMessage(root).equals("custom merge msg")
                && git("rev-list", "--parents", "-n", "1", "HEAD").split(" ").length == 3,
                "merge --no-ff creates merge commit with custom message");
        git("reset", "--hard", "HEAD~1");
        var squashed = mergeBranch(root, tip("feat-merge"), mergeSession(root), new MergeOptions(false, false, true, false, ""));
        check(!squashed.hasConflicts && !git("diff", "--cached", "--name-only").isBlank(),
                "merge --squash stages changes without creating commit");
    }

    private static void isolatedHelpers() throws Exception {
        init(false);
        var system = root.resolve("test-system");
        var global = root.resolve("test-global");
        Files.writeString(system, "[credential]\n\thelper = manager\n");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx64m", "-cp", System.getProperty("java.class.path"), GitRegressionTest.class.getName(),
                "test-helpers", root.toString()).inheritIO();
        child.environment().remove("GIT_CONFIG_NOSYSTEM");
        child.environment().put("GIT_CONFIG_SYSTEM", system.toString());
        child.environment().put("GIT_CONFIG_GLOBAL", global.toString());
        check(child.start().waitFor() == 0, "isolated global Wincred configuration and recovery");
    }

    private static void helperChecks(Path fixture) throws Exception {
        root = fixture;
        if (!fixture.resolve("test-global").toString().equals(System.getenv("GIT_CONFIG_GLOBAL"))
                || !fixture.resolve("test-system").toString().equals(System.getenv("GIT_CONFIG_SYSTEM")))
            throw new IllegalStateException("isolated helper config required");
        String key = "credential.helper";
        check(git("config", "--get-all", key).equals("manager"), "inherited system manager");
        applyWindowsLowIoGitConfig(root, false);
        check(git("config", "--get-all", key).equals("manager"), "cache-only leaves helpers alone");
        WincredConfig.change(root, false);
        check(git("config", "--null", "--get-all", key).equals("manager\0\0wincred\0"),
                "system manager then true empty reset then wincred");
        WincredConfig.change(root, false);
        check(git("config", "--global", "--null", "--get-all", key).equals("\0wincred\0"), "no duplicate helpers");
        WincredConfig.change(root, true);
        check(git("config", "--get-all", key).equals("manager"), "restore inherited manager");
        git("config", "--global", "--add", key, "manager-core");
        git("config", "--global", "--add", key, "cache --timeout=20");
        WincredConfig.change(root, false);
        WincredConfig.change(root, true);
        check(git("config", "--global", "--null", "--get-all", key).equals("manager-core\0cache --timeout=20\0"),
                "restore custom helpers in original order");
        WincredConfig.change(root, false);
        git("config", "--global", "--add", key, "local-extra");
        refused(() -> WincredConfig.change(root, true), "preserve external changes before restore");
        git("config", "--local", key, "another-helper");
        refused(() -> WincredConfig.change(root, false), "local override prevents misleading success");
        check(!GitActivity.formatLogText().contains("another-helper"), "no helper details logged");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("test-helpers")) {
            helperChecks(Path.of(args[1]));
            return;
        }
        if (!"1".equals(System.getenv("GIT_CONFIG_NOSYSTEM")) || System.getenv("GIT_CONFIG_GLOBAL") == null)
            throw new IllegalStateException("Run build.ps1 -Test for an isolated Git environment");
        temp = Files.createTempDirectory("lowio-test-");
        try {
            isolatedHelpers();
            changeLists();
            nativeComparisons();
            timingMetrics();
            lightMerge();
            v112Features();
            selection("initial", 1);
            selection("limit", 100);
            selection("over", 101);
            selection("rename", 0);
            selection("delete", 0);
            selection("staged delete", 0);
            selection("partial", 0);
            conflict(false);
            conflict(true);
            upstreamTest();
            staleSelection();
            changedBranch();
            staleMerge();
            cacheAndPaths();
            hookAndRevert();
            preview();
            filteredValidation();
            previewScheduling();
            reviewAndStage();
            controlsAndLimits();
            indexProtection();
            batchConflicts();
            repoTools();
            extraTools();
            v108Features();
            v109Features();
            writeGuards();
            v111Features();
            ideSyncMeta();
            System.out.println("PASS " + checks);
        } finally {
            try (var paths = Files.walk(temp)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                    if (!Files.isDirectory(file)) file.toFile().setWritable(true);
                    Files.deleteIfExists(file);
                }
            }
        }
    }
}
