package com.lowiogit;

import java.nio.file.Path;
import java.util.LinkedHashMap;

/** 仅保存在当前 IDE 进程内，不另写草稿文件。 */
final class CommitDrafts {
    private record Key(Path root, String branch) {}
    private static final LinkedHashMap<Key, String> messages = new LinkedHashMap<>();

    static synchronized void save(Path root, String branch, String message) {
        var key = new Key(root, branch);
        messages.remove(key);
        if (!message.isBlank()) messages.put(key, message);
        if (messages.size() > 24) messages.remove(messages.keySet().iterator().next());
    }

    static synchronized String restore(Path root, String branch) {
        return messages.getOrDefault(new Key(root, branch), "");
    }

    static synchronized void submitted(Path root, String branch, String original) {
        messages.remove(new Key(root, branch), original);
    }
}
