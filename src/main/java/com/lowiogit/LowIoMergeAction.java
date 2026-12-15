package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;

import java.nio.file.Path;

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
            private GitCliRunner.ConflictView view;
            private GitCliRunner.MergeSession session;
            private java.util.Map<String, GitCliRunner.BranchTip> branches;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    repoRoot = QuickCommitAction.findRepoRootWithFallback(contextPath, project);
                    view = GitCliRunner.conflictView(repoRoot);
                    session = view.session();
                    currentBranch = session.branch();
                    if (view.files().isEmpty() && !session.active()) {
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
                if (session.active() || !view.files().isEmpty()) {
                    new ConflictResolveDialog(project, repoRoot, currentBranch, view).show();
                    return;
                }
                if (branches == null || branches.isEmpty()) {
                    Notifier.info(project, "没有可合并的分支", "当前仓库未找到除 " + currentBranch + " 之外的其他分支。");
                    return;
                }
                var dialog = new MergeBranchDialog(project, repoRoot, currentBranch, branches);
                if (!dialog.showAndGet()) {
                    return;
                }
                var tip = dialog.selectedBranch();
                if (tip == null) {
                    return;
                }
                runMergeAsync(project, repoRoot, session, tip, dialog.selectedOptions());
            }
        }.queue();
    }

    private void runMergeAsync(Project project, Path repoRoot, GitCliRunner.MergeSession session,
                               GitCliRunner.BranchTip source, GitCliRunner.MergeOptions options) {
        String sourceBranch = source.label();
        String currentBranch = session.branch();
        new Task.Backgroundable(project, "Git 合并 " + sourceBranch + " -> " + currentBranch + "...", false) {
            private GitCliRunner.MergeExecResult result;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    EditorSave.saveRepository(repoRoot);
                    result = GitCliRunner.mergeBranch(repoRoot, source, session, options);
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
                        new ConflictResolveDialog(project, repoRoot, currentBranch, result.view).show();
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
