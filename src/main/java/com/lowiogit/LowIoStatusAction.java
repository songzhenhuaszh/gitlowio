package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;

/**
 * 查看当前低 IO / 防 DLP 防护状态，支持一键重新应用或恢复已保存的 IDE 设置。
 */
public class LowIoStatusAction extends AnAction implements DumbAware {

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
        if (project == null) {
            return;
        }
        String report = LowIoEnforcer.buildStatusReport(project);
        String[] options = {"开启低 IO，保留原生快捷键", "开启并接管 Git 操作", "查看耗时日志…", "停用并恢复快照", "关闭"};
        int choice = Messages.showDialog(
                project,
                report,
                "Low-IO Git Guard 状态",
                options,
                4,
                Messages.getInformationIcon()
        );
        if (choice == 2) {
            new PerfLogDialog(project).show();
            return;
        }
        LowIoSettingsState service = LowIoSettingsState.getInstance();
        if (service == null) return;
        var state = service.getState();
        if (choice == 0 || choice == 1) {
            state.lowIoEnabled = true;
            state.pureGitExeOnly = true;
            state.takeOverNativeGitActions = choice == 1;
            LowIoEnforcer.applyLowIo(project);
            Notifier.info(project, "Low-IO Git Guard", "已应用低 IO 设置。保留自动保存、Git hooks 和签名配置。");
        } else if (choice == 3) {
            boolean saved = !state.originalSettings.isEmpty() || !state.incomingByProject.isEmpty();
            state.lowIoEnabled = false;
            state.pureGitExeOnly = false;
            state.takeOverNativeGitActions = false;
            int pending = LowIoEnforcer.restoreDefaults(project);
            String message = !saved ? "没有可恢复的快照。旧版修改过的设置请在 IDE 中核对。"
                    : pending == 0 ? "已恢复启用前保存的设置。"
                    : "仍有 " + pending + " 项待恢复。已关闭项目的设置将在重新打开时恢复。";
            Notifier.warn(project, "已停用低 IO", message);
        }
    }
}
