package com.lowiogit;

import com.intellij.ide.GeneralSettings;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.registry.Registry;
import com.intellij.openapi.util.registry.RegistryValue;

import java.lang.reflect.Method;

/**
 * 低 IO / 防 DLP 配置执行器。
 * 全部通过标准 API 与跨版本反射调用，兼容 IntelliJ IDEA 2023.3 ~ 2026+ 及 Rebased。
 */
public final class LowIoEnforcer {

    private LowIoEnforcer() {
    }

    private static final String SYNC = "syncOnActivation";
    private static final String BACKGROUND = "backgroundSync";

    public static synchronized void applyLowIo(Project project) {
        LowIoSettingsState.State cfg = safeGetState();
        if (cfg.disableSyncOnFrameActivation) {
            GeneralSettings gs = GeneralSettings.getInstance();
            cfg.originalSettings.putIfAbsent(SYNC, Boolean.toString(gs.isSyncOnFrameActivation()));
            gs.setSyncOnFrameActivation(false);
            Boolean bg = invokeBooleanGetter(gs, "isBackgroundSync");
            if (bg != null) {
                cfg.originalSettings.putIfAbsent(BACKGROUND, bg.toString());
                invokeBooleanSetter(gs, "setBackgroundSync", false);
            }
        }
        // 保留用户的失焦保存和空闲自动保存策略。
        if (cfg.disableBackgroundFetch) {
            String original = getIncomingCheckStrategy(project);
            if (original != null) {
                cfg.incomingByProject.putIfAbsent(project.getLocationHash(), original);
                setIncomingCheckStrategy(project, null);
            }
        }
        applyRegistry(cfg, "git.parallel.fetch.threads", "1");
        if (cfg.disableVcsLogIndexing) {
            applyRegistry(cfg, "vcs.log.index.enable", "false");
            applyRegistry(cfg, "vcs.log.index.force", "false");
        }
        applyRegistry(cfg, "git.refresh.vfs.total", "false");
        if (cfg.takeOverNativeGitActions) NativeActionTakeover.ensureInstalled();
    }

    private static void applyRegistry(LowIoSettingsState.State cfg, String key, String value) {
        try {
            RegistryValue setting = Registry.get(key);
            cfg.originalSettings.putIfAbsent(key, setting.asString());
            setting.setValue(value);
        } catch (RuntimeException ignored) {
            // 此 IDE 版本可能没有这个 Registry 选项。
        }
    }

    static synchronized void restoreProject(Project project) {
        var saved = safeGetState().incomingByProject;
        String key = project.getLocationHash();
        String strategy = saved.get(key);
        if (strategy != null && setIncomingCheckStrategy(project, strategy)) saved.remove(key);
    }

    public static synchronized int restoreDefaults(Project project) {
        var cfg = safeGetState();
        GeneralSettings gs = GeneralSettings.getInstance();
        cfg.originalSettings.entrySet().removeIf(entry -> {
            try {
                String key = entry.getKey();
                String value = entry.getValue();
                if (SYNC.equals(key)) gs.setSyncOnFrameActivation(Boolean.parseBoolean(value));
                else if (BACKGROUND.equals(key)) {
                    invokeBooleanSetter(gs, "setBackgroundSync", Boolean.parseBoolean(value));
                    return Boolean.valueOf(value).equals(invokeBooleanGetter(gs, "isBackgroundSync"));
                } else Registry.get(key).setValue(value);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        });
        restoreProject(project);
        for (Project open : com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects()) {
            if (open != project && !open.isDisposed()) restoreProject(open);
        }
        return cfg.originalSettings.size() + cfg.incomingByProject.size();
    }

    /**
     * 解析配置的 Git 可执行文件路径；优先读取 Git4Idea 配置，失败则回退到系统 PATH 中的 "git"。
     */
    public static String resolveSystemGitExecutable() {
        try {
            Class<?> appSettingsCls = Class.forName("git4idea.config.GitVcsApplicationSettings");
            Method getInstance = appSettingsCls.getMethod("getInstance");
            Object instance = getInstance.invoke(null);
            if (instance != null) {
                Method getPath = appSettingsCls.getMethod("getSavedPathToGit");
                Object pathObj = getPath.invoke(instance);
                if (pathObj instanceof String) {
                    String s = ((String) pathObj).trim();
                    if (!s.isEmpty()) {
                        return s;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "git";
    }

    public static String buildStatusReport(Project project) {
        StringBuilder sb = new StringBuilder();
        LowIoSettingsState.State cfg = safeGetState();
        sb.append("低 IO 开关: ").append(cfg.lowIoEnabled ? "已开启" : "已关闭").append('\n');
        sb.append("Git 自动维护抑制（保留 hooks 和签名）: ")
                .append(cfg.pureGitExeOnly ? "已开启" : "已关闭")
                .append('\n');
        sb.append("接管原生 Git 按钮与快捷键 (Ctrl+K 提交 / Ctrl+T 拉取 / Git.Add): ")
                .append(cfg.lowIoEnabled && cfg.takeOverNativeGitActions ? "已请求接管" : "未接管 (走原生)")
                .append('\n');
        sb.append("Git 可执行文件: ").append(resolveSystemGitExecutable()).append('\n');
        sb.append("Git 可调用钩子、签名或凭据助手。终端扫描由企业策略决定。\n");

        try {
            GeneralSettings gs = GeneralSettings.getInstance();
            if (gs != null) {
                sb.append("切窗口自动全盘同步 (SyncOnFrameActivation): ")
                        .append(gs.isSyncOnFrameActivation() ? "开启 (高IO风险)" : "已关闭 (低IO)")
                        .append('\n');
                sb.append("失焦自动保存 (SaveOnFrameDeactivation): ")
                        .append(gs.isSaveOnFrameDeactivation() ? "开启" : "已关闭")
                        .append('\n');
                Boolean bgSync = invokeBooleanGetter(gs, "isBackgroundSync");
                if (bgSync != null) {
                    sb.append("后台静默同步 (BackgroundSync): ")
                            .append(bgSync ? "开启" : "已关闭 (低IO)")
                            .append('\n');
                }
            }
        } catch (Throwable ignored) {
        }

        String strategy = getIncomingCheckStrategy(project);
        sb.append("后台 Incoming 提交检查策略: ").append(strategy == null ? "当前无法读取" : strategy).append('\n');

        sb.append("git.parallel.fetch.threads: ").append(getRegistryValue("git.parallel.fetch.threads")).append('\n');
        sb.append("vcs.log.index.enable: ").append(getRegistryValue("vcs.log.index.enable")).append('\n');
        sb.append("git.refresh.vfs.total: ").append(getRegistryValue("git.refresh.vfs.total"));
        return sb.append(GitActivity.report()).toString();
    }

    /**
     * 通过反射匹配 GitVcsSettings.setIncomingCommitsCheckStrategy(...) 枚举参数：
     * - 2023~2025: GitIncomingCheckStrategy.Never / Auto
     * - 2026 (262): GitIncomingRemoteCheckStrategy.NONE / FETCH / LS_REMOTE
     */
    static boolean setIncomingCheckStrategy(Project project, String original) {
        if (project == null) {
            return false;
        }
        try {
            Class<?> settingsCls = Class.forName("git4idea.config.GitVcsSettings");
            Method getInst = settingsCls.getMethod("getInstance", Project.class);
            Object settingsObj = getInst.invoke(null, project);
            if (settingsObj == null) {
                return false;
            }
            for (Method m : settingsCls.getMethods()) {
                if ("setIncomingCommitsCheckStrategy".equals(m.getName()) && m.getParameterCount() == 1) {
                    Class<?> enumType = m.getParameterTypes()[0];
                    Object targetConst = original == null ? pickStrategyEnum(enumType, false) :
                            java.util.Arrays.stream(enumType.getEnumConstants())
                                    .filter(v -> ((Enum<?>) v).name().equals(original)).findFirst().orElse(null);
                    if (targetConst != null) {
                        m.invoke(settingsObj, targetConst);
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 供单元测试与跨版本兼容测试直接调用的枚举匹配辅助方法。
     */
    public static Object pickStrategyEnum(Class<?> enumType, boolean restoreDefault) {
        if (enumType == null || !enumType.isEnum()) {
            return null;
        }
        Object[] constants = enumType.getEnumConstants();
        if (constants == null) {
            return null;
        }
        String[] preferred = restoreDefault
                ? new String[]{"AUTO", "LS_REMOTE", "FETCH"}
                : new String[]{"NONE", "NEVER"};
        for (String want : preferred) {
            for (Object c : constants) {
                if (want.equalsIgnoreCase(((Enum<?>) c).name())) {
                    return c;
                }
            }
        }
        return null;
    }

    private static String getIncomingCheckStrategy(Project project) {
        if (project == null) {
            return null;
        }
        try {
            Class<?> settingsCls = Class.forName("git4idea.config.GitVcsSettings");
            Method getInst = settingsCls.getMethod("getInstance", Project.class);
            Object settingsObj = getInst.invoke(null, project);
            if (settingsObj == null) {
                return null;
            }
            Method getter = settingsCls.getMethod("getIncomingCommitsCheckStrategy");
            Object val = getter.invoke(settingsObj);
            return val instanceof Enum<?> mode ? mode.name() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static LowIoSettingsState.State safeGetState() {
        try {
            LowIoSettingsState service = LowIoSettingsState.getInstance();
            if (service != null && service.getState() != null) {
                return service.getState();
            }
        } catch (Throwable ignored) {
        }
        return new LowIoSettingsState.State();
    }

    private static void invokeBooleanSetter(Object target, String methodName, boolean value) {
        try {
            Method m = target.getClass().getMethod(methodName, boolean.class);
            m.invoke(target, value);
        } catch (Throwable ignored) {
        }
    }

    private static Boolean invokeBooleanGetter(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            Object res = m.invoke(target);
            if (res instanceof Boolean) {
                return (Boolean) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String getRegistryValue(String key) {
        try {
            return Registry.get(key).asString();
        } catch (Throwable ignored) {
            return "(当前版本无此项)";
        }
    }
}
