package com.lowiogit;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

/** 只缓存按对象 ID 读取的有界文本，不缓存 HEAD、工作区或失败结果。 */
final class HistoryCache {
    private record Key(Path root, String kind, String oid, String path) {}
    private record Entry(String text, long time) {}
    private static final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    interface Loader { String get() throws IOException, InterruptedException; }

    static String read(Path root, String kind, String oid, String path, Loader loader)
            throws IOException, InterruptedException {
        Key key = new Key(root.toAbsolutePath().normalize(), kind, oid, path);
        try (var lease = GitActivity.enter(root)) {
            synchronized (entries) {
                Entry hit = entries.get(key);
                if (hit != null && System.nanoTime() - hit.time() < TimeUnit.SECONDS.toNanos(60))
                    return hit.text();
            }
            String text = loader.get();
            synchronized (entries) {
                entries.put(key, new Entry(text, System.nanoTime()));
                if (entries.size() > 16) entries.remove(entries.keySet().iterator().next());
            }
            return text;
        }
    }
}
