package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;

import java.nio.file.Path;

/**
 * 仅拉取当前分支配置的上游（git pull --no-tags），避免扫描全量分支与 Tag。
 */
public class SingleBranchPullAction extends AnAction implements DumbAware {

    @Override
    public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(AnActionEvent e) {
        e.getPresentation().setEnabledAndVisible(e.getProject() != null);
    }

    @Override
    public void actionPerformed(AnActionEvent e) {
        Project project = e.getProject();
        if (project == null || project.getBasePath() == null) {
            return;
        }
        Path contextPath = QuickCommitAction.resolveContextPath(e, project);
        new Task.Backgroundable(project, "低 IO 拉取当前分支 (--no-tags)...", true) {
            private Path repoRoot;
            private GitCliRunner.PullResult result;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    repoRoot = QuickCommitAction.findRepoRootWithFallback(contextPath, project);
                    EditorSave.saveRepository(repoRoot);
                    result = GitCliRunner.singleBranchPull(repoRoot, indicator::isCanceled);
                } catch (Throwable t) {
                    errorMsg = t.getMessage() == null ? t.toString() : t.getMessage();
                }
            }

            @Override
            public void onCancel() {
                if (result != null) onSuccess();
                else Notifier.warn(project, "拉取已取消", "请核对工作区和合并状态后再重试。");
            }

            @Override
            public void onSuccess() {
                if (project.isDisposed()) return;
                if (errorMsg != null) {
                    Notifier.error(project, "低 IO 拉取失败", errorMsg);
                    Messages.showErrorDialog(project, errorMsg, "低 IO 拉取失败");
                } else if (result != null) {
                    if (result.hasConflicts) {
                        Notifier.warn(
                                project,
                                "拉取产生 " + result.changedFileCount + " 个合并冲突",
                                "已为你打开低 IO 三栏冲突解决面板。"
                        );
                        new ConflictResolveDialog(project, repoRoot, result.branch).show();
                    } else {
                        Notifier.info(
                                project,
                                "当前分支拉取完成 (" + result.branch + ")",
                                "更新文件数: " + result.changedFileCount + "\n" + result.output
                        );
                    }
                }
            }
        }.queue();
    }
}
