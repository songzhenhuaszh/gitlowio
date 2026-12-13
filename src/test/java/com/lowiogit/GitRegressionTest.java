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
        check(mergeBranch(root, "side", mergeSession(root)).hasConflicts, "merge conflict");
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
        mergeBranch(root, "one", mergeSession(root));
        var first = mergeSession(root);
        var snapshot = conflictEntries(root, first).get("old");
        write("old", "hand edited");
        refused(() -> resolveConflictBySide(root, "old", true, first, snapshot, false), "manual edit preserved");
        check(Files.readString(root.resolve("old")).equals("hand edited"), "no overwrite");
        abortMerge(root, first);
        check(mergeBranch(root, "two", mergeSession(root)).hasConflicts, "second merge");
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
        String first = cache.preview(root, "main", item);
        check(first == cache.preview(root, "main", item), "preview reused");
        write("old", "updated again\n");
        check(cache.preview(root, "main", item).contains("updated again"), "edited file invalidates cache");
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
        var shown = new LinkedBlockingQueue<String>();
        var loader = new PreviewLoader(root, tasks::add, shown::add);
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
        String result = shown.poll(3, TimeUnit.SECONDS);
        check(result != null && result.contains("staged extra") && tasks.isEmpty(), "latest preview shown");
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
        check(listMergeableBranches(root, chosen.branch()).contains("feature"), "offer feature branch");
        git("switch", "-q", "same");
        refused(() -> mergeBranch(root, "feature", chosen), "stop wrong merge destination with same HEAD");
        check(git("rev-parse", "HEAD").equals(chosen.head()), "wrong branch untouched");
        git("switch", "-q", "main");
        git("commit", "-q", "--allow-empty", "-m", "changed");
        refused(() -> mergeBranch(root, "feature", chosen), "stop merge after HEAD moves");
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
        check(cache.preview(root, "main", chosen, DiffKind.STAGED, () -> true).contains("+saved version"), "index diff");
        check(cache.preview(root, "main", chosen, DiffKind.WORKING, () -> true).contains("-saved version"), "working diff");
        check(!cache.preview(root, "main", chosen).contains("saved version"), "no misleading diff fallback");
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
        mergeBranch(root, "feature", mergeSession(root));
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

    public static void main(String[] args) throws Exception {
        if (!"1".equals(System.getenv("GIT_CONFIG_NOSYSTEM")) || System.getenv("GIT_CONFIG_GLOBAL") == null)
            throw new IllegalStateException("Run build.ps1 -Test for an isolated Git environment");
        temp = Files.createTempDirectory("lowio-test-");
        try {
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
