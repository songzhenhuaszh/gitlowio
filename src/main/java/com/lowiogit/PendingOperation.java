package com.lowiogit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 在冲突面板打开期间绑定操作类型、原始分支、当前步骤和操作文件身份。 */
record PendingOperation(Kind kind, String branch, String step, FileStamp stamp) {
    enum Kind {
        PICK("cherry-pick", "Cherry-pick"), REVERT("revert", "Revert"), REBASE("rebase", "Rebase");
        final String command;
        final String label;
        Kind(String command, String label) { this.command = command; this.label = label; }
    }

    static PendingOperation read(Path dir) throws IOException {
        for (String name : new String[]{"rebase-merge", "rebase-apply"}) {
            Path state = dir.resolve(name);
            if (Files.notExists(state)) continue;
            if (name.equals("rebase-apply") && !Files.exists(state.resolve("rebasing"))) continue;
            Path origin = state.resolve("head-name");
            String ref = Files.readString(origin).strip();
            String branch = ref.startsWith("refs/heads/") ? ref.substring(11) : "HEAD";
            String step = name + ":" + Files.readString(state.resolve("orig-head")).strip()
                    + ":" + Files.readString(state.resolve("onto")).strip();
            for (String key : new String[]{"msgnum", "next", "stopped-sha"}) {
                Path path = state.resolve(key);
                if (Files.isRegularFile(path)) step += ":" + key + "=" + Files.readString(path).strip();
            }
            return new PendingOperation(Kind.REBASE, branch, step, FileStamp.read(origin));
        }
        for (Kind kind : new Kind[]{Kind.PICK, Kind.REVERT}) {
            Path marker = dir.resolve(kind == Kind.PICK ? "CHERRY_PICK_HEAD" : "REVERT_HEAD");
            FileStamp stamp = FileStamp.read(marker);
            if (stamp != null) return new PendingOperation(kind, null, Files.readString(marker).strip(), stamp);
        }
        return null;
    }
}
