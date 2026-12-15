package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;

import javax.swing.*;
import java.awt.GridLayout;
import java.nio.file.Path;
import java.util.ArrayList;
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
        var scope = new JComboBox<>(new String[]{"仅当前仓库", "全局（所有仓库）", "不修改缓存参数"});
        var helper = new JComboBox<>(new String[]{"保持现有凭据助手", "切换到 Wincred（全局）",
                WincredConfig.hasBackup() ? "恢复本次切换前的全局助手" : "移除全局 Wincred 覆盖"});
        var panel = new JPanel(new GridLayout(0, 1, 0, 4));
        panel.add(new JLabel("启用 untrackedCache、fscache、preloadindex"));
        panel.add(scope);
        if (WincredConfig.windows()) {
            panel.add(new JLabel("Windows 凭据助手（独立于缓存范围，影响当前用户的所有仓库）"));
            panel.add(helper);
            panel.add(new JLabel("切换会清除全局旧助手，再依次添加空值和 wincred。"));
            panel.add(new JLabel("原值仅在本次 IDE 会话保留。重启后移除覆盖只会清除全局助手。"));
            helper.addActionListener(event -> {
                boolean restoreOnly = helper.getSelectedIndex() == 2;
                if (restoreOnly) scope.setSelectedIndex(2);
                scope.setEnabled(!restoreOnly);
            });
        }
        if (JOptionPane.showConfirmDialog(e.getInputEvent() == null ? null : e.getInputEvent().getComponent(),
                panel, "配置本机 Git 低 IO 参数", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
        boolean global = scope.getSelectedIndex() == 1;
        boolean cache = scope.getSelectedIndex() != 2;
        int mode = helper.getSelectedIndex();
        if (!cache && mode == 0) return;
        Path basePath = Path.of(project.getBasePath());
        new Task.Backgroundable(project, "正在优化 Git 低 IO 参数...", false) {
            private final List<String> applied = new ArrayList<>();
            private String errorMsg;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    if (mode == 1) WincredConfig.requireInstalled(basePath);
                    if (cache) applied.addAll(GitCliRunner.applyWindowsLowIoGitConfig(basePath, global));
                    if (mode != 0) applied.add(WincredConfig.change(basePath, mode == 2));
                } catch (Throwable t) {
                    errorMsg = t.getMessage() == null ? "操作未完成，请核对 Git 配置。" : t.getMessage();
                }
            }

            @Override
            public void onSuccess() {
                if (project.isDisposed()) return;
                if (errorMsg != null) {
                    Notifier.error(project, applied.isEmpty() ? "Git 配置未完成" : "缓存已配置，凭据助手设置未完成", errorMsg);
                } else {
                    Notifier.info(project, !cache ? "Git 凭据助手已核对" : global ? "全局 Git 缓存已配置" : "当前仓库 Git 缓存已配置",
                            String.join("\n", applied));
                }
            }
        }.queue();
    }
}
