package com.lowiogit;

import java.util.Locale;

final class GitErrors {
    static boolean isNonFastForward(String error) {
        if (error == null || error.isBlank()) return false;
        String s = error.toLowerCase(Locale.ROOT);
        return s.contains("non-fast-forward") || s.contains("fetch first")
                || s.contains("updates were rejected")
                || s.contains("tip of your current branch is behind")
                || error.contains("远端有更新");
    }

    static String describe(String error) {
        if (error == null || error.isBlank()) return "Git 操作未完成，请核对仓库状态。";
        String s = error.toLowerCase(Locale.ROOT);
        String hint;
        if (s.contains("authentication failed") || s.contains("could not read username") ||
                s.contains("permission denied (publickey)") || s.contains("returned error: 403"))
            hint = "认证失败或权限不足，请检查远端访问权限及凭据。";
        else if (s.contains("timed out") || s.contains("timeout") || s.contains("could not resolve host") ||
                s.contains("failed to connect") || s.contains("connection reset"))
            hint = "网络连接失败，请检查远端地址和网络后再试。";
        else if (s.contains("non-fast-forward") || s.contains("fetch first"))
            hint = "远端有更新，请先核对并同步分支。";
        else if (s.contains("conflict") || s.contains("unmerged"))
            hint = "请先在冲突面板中核对未合并的文件。";
        else if (s.contains("would be overwritten"))
            hint = "本地改动可能被覆盖，请先提交或保存改动。";
        else if (s.contains("index.lock"))
            hint = "暂存区被锁定，请确认其他 Git 操作是否仍在运行。";
        else return error;
        return hint + "\n" + error;
    }
}
