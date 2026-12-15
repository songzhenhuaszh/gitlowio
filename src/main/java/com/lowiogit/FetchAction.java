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
 * 低 IO 单分支 Fetch（git fetch --no-tags），不拉全量 Tag，支持取消。
 */
public class FetchAction extends AnAction implements DumbAware {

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
        if (project == null) return;
        Path context = QuickCommitAction.resolveContextPath(e, project);
        new Task.Backgroundable(project, "低 IO Fetch (--no-tags)...", true) {
            private String output;
            private String error;
            private long elapsedMs;

            @Override
            public void run(ProgressIndicator indicator) {
                long t0 = System.nanoTime();
                try {
                    Path root = QuickCommitAction.findRepoRootWithFallback(context, project);
                    output = GitCliRunner.fetch(root, true, indicator::isCanceled);
                } catch (Throwable t) {
                    error = t.getMessage() == null ? t.toString() : t.getMessage();
                } finally {
                    elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                }
            }

            @Override
            public void onCancel() {
                if (!project.isDisposed()) {
                    Notifier.warn(project, "Fetch 已取消", "已请求停止网络拉取。");
                }
            }

            @Override
            public void onSuccess() {
                if (project.isDisposed()) return;
                if (error != null) {
                    Notifier.error(project, "低 IO Fetch 失败", error);
                } else {
                    String base = (output == null || output.isBlank()) ? "远端引用已更新。" : output;
                    String timing = String.format(" (耗时 %.1fs)", elapsedMs / 1000.0);
                    String hint = elapsedMs >= 5000
                            ? "\n提示：若内网 HTTP Fetch 持续偏慢，多为凭据助手 (GCM) 遭 DLP 扫描或 IPv6 解析超时所致。"
                            : "";
                    Notifier.info(project, "低 IO Fetch 完成" + timing, base + hint);
                }
            }
        }.queue();
    }
}
