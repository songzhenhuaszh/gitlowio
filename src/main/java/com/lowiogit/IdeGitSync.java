package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.newvfs.RefreshQueue;
import com.intellij.vcsUtil.VcsUtil;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 极低 IO、全异步的 IDEA 原生 Git 状态定向同步器（带分阶段耗时监控）：
 * 1. 全程异步投递到后台线程池，绝不阻塞 Git 写操作或占用工作树锁；
 * 2. 绝不触发全盘 VFS 扫描，也不调用 markEverythingDirty()；
 * 3. 分阶段记录 ide-sync-vfs / ide-sync-dirty / ide-sync-repo / ide-sync-total 耗时。
 */
final class IdeGitSync {

    private static final int MAX_VFS_REFRESH_FILES = 200;

    private IdeGitSync() {
    }

    /** 仅工作区/暂存区文件状态变化（stage / unstage / revert / hunk），不涉及 HEAD 或分支引用移动。 */
    static void syncFiles(Path repoRoot, List<String> relPaths) {
        sync(repoRoot, relPaths, false);
    }

    /** 涉及提交、推送、拉取、Fetch、切分支、合并、Reset、Stash、Tag 等引用或仓库状态变化。 */
    static void syncRepository(Path repoRoot, List<String> relPaths) {
        sync(repoRoot, relPaths, true);
    }

    static List<File> collectGitMetaFiles(Path repoRoot, boolean includeRefs) {
        Path gitDir = resolveLocalGitDir(repoRoot);
        if (gitDir == null) return List.of();
        LinkedHashSet<File> files = new LinkedHashSet<>();
        addIfExists(files, gitDir.resolve("index"));
        if (includeRefs) {
            addIfExists(files, gitDir.resolve("HEAD"));
            addIfExists(files, gitDir.resolve("packed-refs"));
            addIfExists(files, gitDir.resolve("FETCH_HEAD"));
            addIfExists(files, gitDir.resolve("MERGE_HEAD"));
            addIfExists(files, gitDir.resolve("ORIG_HEAD"));
            try {
                Path headFile = gitDir.resolve("HEAD");
                if (Files.isRegularFile(headFile)) {
                    String head = Files.readString(headFile).strip();
                    if (head.startsWith("ref: ")) {
                        String refRel = head.substring(5).trim();
                        addIfExists(files, gitDir.resolve(refRel));
                        if (refRel.startsWith("refs/heads/")) {
                            String branch = refRel.substring("refs/heads/".length());
                            addIfExists(files, gitDir.resolve("refs/remotes/origin/" + branch));
                            Path remotesDir = gitDir.resolve("refs/remotes");
                            if (Files.isDirectory(remotesDir)) {
                                try (var stream = Files.list(remotesDir)) {
                                    stream.filter(Files::isDirectory).limit(8).forEach(r ->
                                            addIfExists(files, r.resolve(branch)));
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return List.copyOf(files);
    }

    private static Path resolveLocalGitDir(Path repoRoot) {
        if (repoRoot == null) return null;
        Path dotGit = repoRoot.resolve(".git");
        if (Files.isDirectory(dotGit)) return dotGit;
        if (Files.isRegularFile(dotGit)) {
            try {
                String line = Files.readString(dotGit).strip();
                if (line.startsWith("gitdir:")) {
                    Path resolved = repoRoot.resolve(line.substring("gitdir:".length()).trim()).normalize();
                    if (Files.isDirectory(resolved)) return resolved;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void addIfExists(LinkedHashSet<File> target, Path p) {
        if (p != null && Files.exists(p)) {
            target.add(p.toAbsolutePath().normalize().toFile());
        }
    }

    private static void sync(Path repoRoot, List<String> relPaths, boolean refsChanged) {
        if (repoRoot == null) return;
        try {
            var app = ApplicationManager.getApplication();
            if (app == null) return;
            List<String> pathsCopy = (relPaths == null || relPaths.isEmpty()) ? List.of() : List.copyOf(relPaths);
            // 异步投递，避免在 Git 工作树锁内同步等待 VFS WriteLock
            app.executeOnPooledThread(() -> runSyncAsync(repoRoot, pathsCopy, refsChanged));
        } catch (Throwable ignored) {
        }
    }

    private static void runSyncAsync(Path repoRoot, List<String> relPaths, boolean refsChanged) {
        long totalStart = System.nanoTime();
        try {
            List<File> workFiles = relPaths.isEmpty() ? List.of() : GitCliRunner.refreshTargets(repoRoot, relPaths);
            long vfsStart = System.nanoTime();
            for (int i = 0; i < workFiles.size(); i += MAX_VFS_REFRESH_FILES) {
                int end = Math.min(i + MAX_VFS_REFRESH_FILES, workFiles.size());
                VfsUtil.markDirtyAndRefresh(true, false, false, workFiles.subList(i, end).toArray(File[]::new));
            }

            List<File> metaFiles = collectGitMetaFiles(repoRoot, refsChanged);
            LocalFileSystem lfs = LocalFileSystem.getInstance();
            List<VirtualFile> metaVfs = new ArrayList<>(metaFiles.size());
            for (File f : metaFiles) {
                VirtualFile vf = lfs.findFileByIoFile(f);
                if (vf != null) metaVfs.add(vf);
            }

            Runnable afterVfs = () -> {
                long vfsElapsed = System.nanoTime() - vfsStart;
                GitActivity.recordPhase("SYNC", "ide-sync-vfs", vfsElapsed,
                        "work=" + workFiles.size() + ", meta=" + metaVfs.size());

                if (!workFiles.isEmpty()) {
                    long dirtyStart = System.nanoTime();
                    markDirtyFiles(repoRoot, workFiles);
                    GitActivity.recordPhase("SYNC", "ide-sync-dirty", System.nanoTime() - dirtyStart,
                            "files=" + Math.min(workFiles.size(), MAX_VFS_REFRESH_FILES));
                }
                if (refsChanged) {
                    long repoStart = System.nanoTime();
                    updateGit4IdeaRepositories(repoRoot);
                    GitActivity.recordPhase("SYNC", "ide-sync-repo", System.nanoTime() - repoStart, "refs=true");
                }
                GitActivity.recordPhase("SYNC", "ide-sync-total", System.nanoTime() - totalStart,
                        "work=" + workFiles.size() + ", meta=" + metaVfs.size() + ", refs=" + refsChanged);
            };

            if (!metaVfs.isEmpty()) {
                var session = RefreshQueue.getInstance().createSession(true, false, afterVfs);
                session.addAllFiles(metaVfs);
                session.launch();
            } else {
                afterVfs.run();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void markDirtyFiles(Path repoRoot, List<File> workFiles) {
        if (workFiles.isEmpty()) return;
        try {
            List<FilePath> dirtyPaths = new ArrayList<>(Math.min(workFiles.size(), MAX_VFS_REFRESH_FILES));
            int limit = Math.min(workFiles.size(), MAX_VFS_REFRESH_FILES);
            for (int i = 0; i < limit; i++) {
                dirtyPaths.add(VcsUtil.getFilePath(workFiles.get(i), false));
            }
            Path normRoot = repoRoot.toAbsolutePath().normalize();
            for (Project project : ProjectManager.getInstance().getOpenProjects()) {
                if (project.isDisposed()) continue;
                if (!projectOwnsRepo(project, normRoot)) continue;
                VcsDirtyScopeManager manager = VcsDirtyScopeManager.getInstance(project);
                if (manager != null) {
                    manager.filePathsDirty(dirtyPaths, null);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void updateGit4IdeaRepositories(Path repoRoot) {
        try {
            VirtualFile rootVf = LocalFileSystem.getInstance().findFileByNioFile(repoRoot);
            if (rootVf == null) return;
            Class<?> mgrCls = Class.forName("git4idea.repo.GitRepositoryManager");
            Method getMgr = mgrCls.getMethod("getInstance", Project.class);
            Method getRepo = mgrCls.getMethod("getRepositoryForRootQuick", VirtualFile.class);
            Method updateRepo = mgrCls.getMethod("updateRepository", VirtualFile.class);

            Class<?> inOutCls = null;
            Method getInOut = null;
            Method repoChanged = null;
            try {
                inOutCls = Class.forName("git4idea.branch.GitBranchIncomingOutgoingManager");
                getInOut = inOutCls.getMethod("getInstance", Project.class);
                Class<?> gitRepoCls = Class.forName("git4idea.repo.GitRepository");
                repoChanged = inOutCls.getMethod("repositoryChanged", gitRepoCls);
            } catch (Throwable ignored) {
            }

            for (Project project : ProjectManager.getInstance().getOpenProjects()) {
                if (project.isDisposed()) continue;
                Object mgr = getMgr.invoke(null, project);
                if (mgr == null) continue;
                Object repo = getRepo.invoke(mgr, rootVf);
                if (repo == null) continue;
                updateRepo.invoke(mgr, rootVf);
                if (getInOut != null && repoChanged != null) {
                    try {
                        Object inOut = getInOut.invoke(null, project);
                        if (inOut != null) repoChanged.invoke(inOut, repo);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean projectOwnsRepo(Project project, Path normRoot) {
        String base = project.getBasePath();
        if (base == null) return true;
        try {
            Path p = Path.of(base).toAbsolutePath().normalize();
            return normRoot.startsWith(p) || p.startsWith(normRoot);
        } catch (Throwable ignored) {
            return true;
        }
    }
}
