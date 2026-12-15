package com.lowiogit;

import java.nio.file.Path;
import java.util.LinkedHashMap;

/** 仅保存在当前 IDE 进程内，不另写草稿文件。 */
final class CommitDrafts {
    record Key(Path root, String branch, String list) {}
    private static final LinkedHashMap<Key, String> messages = new LinkedHashMap<>();

    static synchronized void save(Path root, String branch, String message) {
        save(new Key(root, branch, ChangeLists.DEFAULT), message);
    }

    static synchronized void save(Key key, String message) {
        messages.remove(key);
        if (!message.isBlank()) messages.put(key, message);
        if (messages.size() > 24) messages.remove(messages.keySet().iterator().next());
    }

    static synchronized String restore(Path root, String branch) {
        return restore(new Key(root, branch, ChangeLists.DEFAULT));
    }

    static synchronized String restore(Key key) {
        return messages.getOrDefault(key, "");
    }

    static synchronized void submitted(Path root, String branch, String original) {
        submitted(new Key(root, branch, ChangeLists.DEFAULT), original);
    }

    static synchronized void submitted(Key key, String original) {
        messages.remove(key, original);
    }
}
