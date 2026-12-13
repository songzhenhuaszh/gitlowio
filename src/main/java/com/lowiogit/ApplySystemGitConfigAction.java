package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;

import java.nio.file.Path;
import java.util.List;

/**
 * 一键为系统 git.exe 开启 Windows 低 IO 加速参数 (fscache / untrackedCache)。
 */
public class ApplySystemGitConfigAction extends AnAction implements DumbAware {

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
        int choice = com.intellij.openapi.ui.Messages.showDialog(project,
                "将开启 untrackedCache、fscache 和 preloadindex。保留现有文件监视器、自动 GC 和证书设置。",
                "选择 Git 缓存配置范围", new String[]{"仅当前仓库", "全局（所有仓库）", "取消"}, 2,
                com.intellij.openapi.ui.Messages.getQuestionIcon());
        if (choice != 0 && choice != 1) return;
        boolean global = choice == 1;
        Path basePath = Path.of(project.getBasePath());
        new Task.Backgroundable(project, "正在优化 Git 低 IO 参数...", false) {
            private List<String> applied;
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    applied = GitCliRunner.applyWindowsLowIoGitConfig(basePath, global);
                } catch (Throwable t) {
                    errorMsg = t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (errorMsg != null) {
                    Notifier.error(project, "Git 配置写入失败", errorMsg);
                } else if (applied != null) {
                    Notifier.info(
                            project,
                            global ? "全局 Git 缓存配置已写入" : "当前仓库 Git 缓存配置已写入",
                            String.join("\n", applied)
                    );
                }
            }
        }.queue();
    }
}
