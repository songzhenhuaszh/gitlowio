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
import java.util.ArrayList;
import java.util.List;

/**
 * 暂存当前打开或选中的文件。
 */
public class StageCurrentFileAction extends AnAction implements DumbAware {

    @Override
    public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(AnActionEvent e) {
        boolean ok = e.getProject() != null
                && (e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY) != null
                || e.getData(CommonDataKeys.VIRTUAL_FILE) != null);
        e.getPresentation().setEnabledAndVisible(ok);
    }

    @Override
    public void actionPerformed(AnActionEvent e) {
        Project project = e.getProject();
        if (project == null || project.getBasePath() == null) {
            return;
        }
        List<Path> selected = new ArrayList<>();
        VirtualFile[] arr = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY);
        if (arr != null && arr.length > 0) {
            for (VirtualFile vf : arr) {
                if (vf != null && vf.isInLocalFileSystem()) {
                    if (vf.isDirectory()) { Notifier.warn(project, "未暂存目录", "请直接选择文件。"); return; }
                    selected.add(Path.of(vf.getPath()));
                }
            }
        } else {
            VirtualFile vf = e.getData(CommonDataKeys.VIRTUAL_FILE);
            if (vf != null && vf.isInLocalFileSystem()) {
                if (vf.isDirectory()) { Notifier.warn(project, "未暂存目录", "请直接选择文件。"); return; }
                selected.add(Path.of(vf.getPath()));
            }
        }
        if (selected.isEmpty()) {
            Notifier.warn(project, "未选中本地文件", "请先在编辑器或项目树中选中本地文件。");
            return;
        }

        try {
            EditorSave.saveSelected(selected);
        } catch (RuntimeException failure) {
            Notifier.error(project, "暂存前保存失败", failure.toString());
            return;
        }
        Path basePath = selected.get(0);
        new Task.Backgroundable(project, "Git 暂存文件 (git add)...", false) {
            private int count;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    Path repoRoot = GitCliRunner.findGitRepoRoot(basePath);
                    count = GitCliRunner.stageFilePaths(repoRoot, selected);
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (errorMsg != null) {
                    Notifier.error(project, "低 IO git add 失败", errorMsg);
                } else {
                    Notifier.info(project, "git add 成功", "已通过 Git 暂存 " + count + " 个文件。");
                }
            }
        }.queue();
    }
}
