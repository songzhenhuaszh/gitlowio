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
import java.util.List;

/**
 * Git 合并分支 & 冲突解决统一入口：
 * - 若当前已有未解决冲突，直接弹出「低 IO 冲突解决面板」；
 * - 否则列出分支供选择并执行Git merge，有冲突自动弹出三栏冲突解决面板。
 */
public class LowIoMergeAction extends AnAction implements DumbAware {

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
        new Task.Backgroundable(project, "低 IO 检查分支与合并状态...", false) {
            private Path repoRoot;
            private String currentBranch;
            private List<String> conflicts;
            private boolean merging;
            private GitCliRunner.MergeSession session;
            private List<String> branches;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    repoRoot = QuickCommitAction.findRepoRootWithFallback(contextPath, project);
                    session = GitCliRunner.mergeSession(repoRoot);
                    currentBranch = session.branch();
                    conflicts = GitCliRunner.listConflictedFiles(repoRoot);
                    merging = session.merging();
                    if (conflicts.isEmpty() && !merging) {
                        branches = GitCliRunner.listMergeableBranches(repoRoot, currentBranch);
                    }
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (errorMsg != null) {
                    Notifier.error(project, "无法启动低 IO 合并", errorMsg);
                    return;
                }
                if (merging || (conflicts != null && !conflicts.isEmpty())) {
                    new ConflictResolveDialog(project, repoRoot, currentBranch).show();
                    return;
                }
                if (branches == null || branches.isEmpty()) {
                    Notifier.info(project, "没有可合并的分支", "当前仓库未找到除 " + currentBranch + " 之外的其他分支。");
                    return;
                }
                String[] arr = branches.toArray(new String[0]);
                String chosen = Messages.showEditableChooseDialog(
                        "请选择或输入要合并到当前分支 [" + currentBranch + "] 的来源分支（Git 执行）：",
                        "低 IO 合并分支 (git merge)",
                        Messages.getQuestionIcon(),
                        arr,
                        arr[0],
                        null
                );
                if (chosen == null || chosen.trim().isEmpty()) {
                    return;
                }
                runMergeAsync(project, repoRoot, session, chosen.trim());
            }
        }.queue();
    }

    private void runMergeAsync(Project project, Path repoRoot, GitCliRunner.MergeSession session, String sourceBranch) {
        String currentBranch = session.branch();
        new Task.Backgroundable(project, "Git 合并 " + sourceBranch + " -> " + currentBranch + "...", false) {
            private GitCliRunner.MergeExecResult result;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    result = GitCliRunner.mergeBranch(repoRoot, sourceBranch, session);
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (errorMsg != null) {
                    Notifier.error(project, "合并失败", errorMsg);
                } else if (result != null) {
                    if (result.hasConflicts) {
                        Notifier.warn(
                                project,
                                "合并产生 " + result.conflictedFiles.size() + " 个冲突",
                                "已为你打开低 IO 三栏冲突解决面板。"
                        );
                        new ConflictResolveDialog(project, repoRoot, currentBranch).show();
                    } else {
                        Notifier.info(
                                project,
                                "合并成功 (" + sourceBranch + " -> " + currentBranch + ")",
                                result.output
                        );
                    }
                }
            }
        }.queue();
    }
}
