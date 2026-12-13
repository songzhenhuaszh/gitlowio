package com.lowiogit;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/** 相同工作树的复合操作共用可重入监视器。空闲时可回收，统计不保存命令参数。 */
final class GitActivity {
    private static final Map<Path, WeakReference<GitActivity>> LOCKS = new WeakHashMap<>();
    private static final Map<String, long[]> STATS = new LinkedHashMap<>();
    private final Path root;

    private GitActivity(Path root) { this.root = root; }

    static synchronized GitActivity lock(Path root) {
        Path key = root.toAbsolutePath().normalize();
        var ref = LOCKS.get(key);
        var lock = ref == null ? null : ref.get();
        if (lock == null) {
            lock = new GitActivity(key);
            LOCKS.remove(key);
            LOCKS.put(lock.root, new WeakReference<>(lock));
        }
        return lock;
    }

    static synchronized void record(String command, long elapsedNanos) {
        long[] values = STATS.computeIfAbsent(command, ignored -> new long[3]);
        values[0]++;
        values[1] += elapsedNanos;
        values[2] = Math.max(values[2], elapsedNanos);
    }

    static synchronized String report() {
        var out = new StringBuilder("\n本次 IDE 会话的 Git 耗时（所有项目，不含排队）\n");
        if (STATS.isEmpty()) return out.append("暂无命令").toString();
        STATS.forEach((name, v) -> out.append(name).append("  ").append(v[0])
                .append(" 次，平均 ").append(v[1] / v[0] / 1_000_000)
                .append(" ms，最长 ").append(v[2] / 1_000_000).append(" ms\n"));
        return out.toString();
    }
}
