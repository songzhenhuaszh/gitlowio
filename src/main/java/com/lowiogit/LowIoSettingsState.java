package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;

/**
 * 持久化保存低 IO / 防 DLP 保护开关与偏好设置。
 */
@State(
        name = "LowIoGitGuardSettings",
        storages = @Storage("lowio-git-guard.xml")
)
public class LowIoSettingsState implements PersistentStateComponent<LowIoSettingsState.State> {

    public static class State {
        public boolean lowIoEnabled = false;
        public java.util.Map<String, String> originalSettings = new java.util.LinkedHashMap<>();
        public java.util.Map<String, String> incomingByProject = new java.util.LinkedHashMap<>();
        public boolean pureGitExeOnly = true;
        public boolean takeOverNativeGitActions = false;
        public boolean disableSyncOnFrameActivation = true;
        public boolean disableVcsLogIndexing = true;
        public boolean disableBackgroundFetch = true;
        public String lastCommitPrefix = "";
    }

    private State myState = new State();

    public static LowIoSettingsState getInstance() {
        return ApplicationManager.getApplication().getService(LowIoSettingsState.class);
    }

    @Override
    public State getState() {
        return myState;
    }

    @Override
    public void loadState(State state) {
        if (state != null) {
            this.myState = state;
        }
    }
}
