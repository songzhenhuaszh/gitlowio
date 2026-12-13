package com.lowiogit;

import com.intellij.notification.Notification;
import com.intellij.notification.NotificationGroup;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.project.Project;

/**
 * 轻量气球通知封装。
 */
public final class Notifier {
    private static final String GROUP_ID = "Low-IO Git Guard";

    private Notifier() {
    }

    public static void info(Project project, String title, String content) {
        notify(project, title, content, NotificationType.INFORMATION);
    }

    public static void warn(Project project, String title, String content) {
        notify(project, title, content, NotificationType.WARNING);
    }

    public static void error(Project project, String title, String content) {
        notify(project, title, content, NotificationType.ERROR);
    }

    private static void notify(Project project, String title, String content, NotificationType type) {
        try {
            NotificationGroup group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID);
            if (group != null) {
                Notification n = group.createNotification(title, content, type);
                n.notify(project);
            }
        } catch (Throwable ignored) {
            // 忽略极端环境下的通知异常，不影响主流程
        }
    }
}
