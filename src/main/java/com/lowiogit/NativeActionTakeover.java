package com.lowiogit;

import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.DumbAware;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 可开关式接管 IDEA / Rebased 原生 Git 按钮与快捷键：
 * - CheckinProject (Ctrl+K / 原生提交按钮)  -> QuickCommitAction (Git CLI)
 * - Vcs.UpdateProject (Ctrl+T / 原生拉取按钮) -> SingleBranchPullAction (Git CLI --no-tags)
 * - Git.Add (原生 git add)                   -> StageCurrentFileAction (Git CLI add)
 *
 * 当用户关闭开关时，自动原样委托回原始 IDEA/Rebased 原生动作，无需重启即可实时切换。
 */
public final class NativeActionTakeover {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private NativeActionTakeover() {
    }

    public static void ensureInstalled() {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        try {
            ActionManager am = ActionManager.getInstance();
            if (am == null) {
                INSTALLED.set(false);
                return;
            }
            QuickCommitAction quickCommit = new QuickCommitAction();
            wrapAction(am, "CheckinProject", quickCommit);
            wrapAction(am, "Vcs.Push", quickCommit);
            wrapAction(am, "Vcs.UpdateProject", new SingleBranchPullAction());
            wrapAction(am, "Git.Fetch", new FetchAction());
            wrapAction(am, "Git.Add", new StageCurrentFileAction());
            RepositoryAction repoAction = new RepositoryAction();
            wrapAction(am, "Git.Branches", repoAction);
            wrapAction(am, "Git.Stash", repoAction);
            wrapAction(am, "Git.Unstash", repoAction);
            LowIoMergeAction mergeAction = new LowIoMergeAction();
            wrapAction(am, "Git.Merge", mergeAction);
            wrapAction(am, "Git.ResolveConflicts", mergeAction);
            wrapAction(am, "Annotate", new BlameAction());
        } catch (Throwable ignored) {
            INSTALLED.set(false);
        }
    }

    private static void wrapAction(ActionManager am, String actionId, AnAction lowIoDelegate) {
        try {
            AnAction original = am.getAction(actionId);
            if (original == null || original instanceof SwitchableTakeoverAction) {
                return;
            }
            am.replaceAction(actionId, new SwitchableTakeoverAction(original, lowIoDelegate));
        } catch (Throwable ignored) {
        }
    }

    public static boolean isTakeoverActive() {
        try {
            LowIoSettingsState service = LowIoSettingsState.getInstance();
            if (service != null && service.getState() != null) {
                LowIoSettingsState.State st = service.getState();
                return st.lowIoEnabled && st.takeOverNativeGitActions;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static final class SwitchableTakeoverAction extends AnAction implements DumbAware {
        private final AnAction original;
        private final AnAction lowIoDelegate;

        SwitchableTakeoverAction(AnAction original, AnAction lowIoDelegate) {
            this.original = original;
            this.lowIoDelegate = lowIoDelegate;
            copyFrom(original);
        }

        @Override
        public ActionUpdateThread getActionUpdateThread() {
            return isTakeoverActive() ? ActionUpdateThread.BGT : original.getActionUpdateThread();
        }

        @Override
        public void update(AnActionEvent e) {
            if (isTakeoverActive()) {
                lowIoDelegate.update(e);
            } else {
                original.update(e);
            }
        }

        @Override
        public void actionPerformed(AnActionEvent e) {
            if (isTakeoverActive()) {
                lowIoDelegate.actionPerformed(e);
            } else {
                original.actionPerformed(e);
            }
        }
    }
}
