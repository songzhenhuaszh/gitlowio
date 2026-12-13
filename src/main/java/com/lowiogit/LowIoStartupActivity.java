package com.lowiogit;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.StartupActivity;

/**
 * 项目打开后静默执行低 IO / 防 DLP 配置（DumbAware 保证无需等待索引完成）。
 */
public class LowIoStartupActivity implements StartupActivity.DumbAware {

    @Override
    public void runActivity(Project project) {
        try {
            LowIoSettingsState service = LowIoSettingsState.getInstance();
            if (service == null) return;
            if (service.getState().lowIoEnabled) {
                LowIoEnforcer.applyLowIo(project);
            } else {
                LowIoEnforcer.restoreProject(project);
            }
        } catch (Throwable ignored) {
        }
    }
}
