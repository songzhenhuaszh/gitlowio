package com.lowiogit;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import java.nio.file.Path;

public final class FileHistoryAction extends AnAction implements DumbAware {
    @Override public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }
    @Override public void update(AnActionEvent event) {
        var file = event.getData(CommonDataKeys.VIRTUAL_FILE);
        event.getPresentation().setEnabledAndVisible(event.getProject() != null && file != null
                && file.isInLocalFileSystem() && !file.isDirectory());
    }
    @Override public void actionPerformed(AnActionEvent event) {
        var project = event.getProject();
        var file = event.getData(CommonDataKeys.VIRTUAL_FILE);
        if (project == null || file == null || !file.isInLocalFileSystem() || file.isDirectory()) return;
        Path path = Path.of(file.getPath()).toAbsolutePath().normalize();
        new Task.Backgroundable(project, "定位文件仓库", false) {
            private Path root;
            private String error;
            @Override public void run(ProgressIndicator indicator) {
                try {
                    root = GitCliRunner.findGitRepoRoot(path);
                    if (!path.startsWith(root)) error = "文件不在仓库中。";
                } catch (Exception e) { error = e.toString(); }
            }
            @Override public void onSuccess() {
                if (project.isDisposed()) return;
                if (error != null) Notifier.error(project, "无法读取历史", error);
                else RepositoryAction.history(project, root, root.relativize(path).toString()
                        .replace(java.io.File.separatorChar, '/'));
            }
        }.queue();
    }
}
