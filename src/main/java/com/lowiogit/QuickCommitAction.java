package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;

import java.nio.file.Path;

/**
 * 后台定位当前文件/项目所属 Git 仓库并打开低 IO 快速提交面板（零 EDT 主线程阻塞）。
 */
public class QuickCommitAction extends AnAction implements DumbAware {

    @Override
    public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(AnActionEvent e) {
        e.getPresentation().setEnabledAndVisible(e.getProject() != null);
    }

    static Path resolveContextPath(AnActionEvent e, Project project) {
        VirtualFile vf = e.getData(CommonDataKeys.VIRTUAL_FILE);
        if (vf != null && vf.isInLocalFileSystem()) {
            return Path.of(vf.getPath());
        }
        return project.getBasePath() != null ? Path.of(project.getBasePath()) : null;
    }

    static Path findRepoRootWithFallback(Path contextPath, Project project) throws Exception {
        if (contextPath != null) {
            try {
                return GitCliRunner.findGitRepoRoot(contextPath);
            } catch (Exception ignored) {
            }
        }
        if (project.getBasePath() != null) {
            return GitCliRunner.findGitRepoRoot(Path.of(project.getBasePath()));
        }
        throw new IllegalStateException("无法定位当前项目的 Git 仓库根目录。");
    }

    @Override
    public void actionPerformed(AnActionEvent e) {
        Project project = e.getProject();
        if (project == null) {
            return;
        }
        Path contextPath = resolveContextPath(e, project);
        new Task.Backgroundable(project, "定位 Git 仓库...", false) {
            private Path repoRoot;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    repoRoot = findRepoRootWithFallback(contextPath, project);
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (errorMsg != null) {
                    Notifier.error(project, "无法打开低 IO 提交面板", errorMsg);
                } else if (repoRoot != null) {
                    new QuickCommitDialog(project, repoRoot).show();
                }
            }
        }.queue();
    }
}
