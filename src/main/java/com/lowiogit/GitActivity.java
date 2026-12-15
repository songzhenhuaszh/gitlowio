package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** 相同工作树的复合操作共用可重入监视器。空闲时可回收，统计与耗时日志不保存文件路径或凭据。 */
final class GitActivity {
    private static final int MAX_EVENTS = 300;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final Map<Path, WeakReference<GitActivity>> LOCKS = new WeakHashMap<>();
    private static final Map<String, long[]> STATS = new LinkedHashMap<>();
    private static final Deque<Event> EVENTS = new ArrayDeque<>(MAX_EVENTS);
    private static long queued, waitNanos, maxWait;
    private final Path root;
    private final java.util.concurrent.locks.ReentrantLock gate = new java.util.concurrent.locks.ReentrantLock();

    record Event(String time, String category, String name, long elapsedNanos, String detail) {
        String format() {
            return time + "  [" + category + "]  " + name + "  " + duration(elapsedNanos)
                    + (detail == null || detail.isBlank() ? "" : "   (" + detail + ")");
        }
    }

    private static String duration(long nanos) {
        if (nanos >= 10_000_000) return nanos / 1_000_000 + " ms";
        if (nanos < 10_000) return "<0.01 ms";
        long fraction = nanos / 10_000 % 100;
        return nanos / 1_000_000 + "." + (fraction < 10 ? "0" : "") + fraction + " ms";
    }

    static final class Lease implements AutoCloseable {
        private final GitActivity owner;
        private Lease(GitActivity owner) { this.owner = owner; }
        @Override public void close() { owner.gate.unlock(); }
    }

    static Lease enter(Path root) {
        var owner = lock(root);
        if (!owner.gate.tryLock()) {
            long start = System.nanoTime();
            owner.gate.lock();
            long elapsed = System.nanoTime() - start;
            Event wait;
            synchronized (GitActivity.class) {
                queued++;
                waitNanos += elapsed;
                maxWait = Math.max(maxWait, elapsed);
                wait = appendEvent("LOCK", "worktree-wait", elapsed, "");
            }
            logToIdea(wait);
        }
        return new Lease(owner);
    }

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

    static void record(String command, long elapsedNanos) {
        record(command, elapsedNanos, null);
    }

    static void record(String command, long elapsedNanos, String detail) {
        recordPhase("GIT", command, elapsedNanos, detail);
    }

    static void recordPhase(String category, String name, long elapsedNanos, String detail) {
        // Never hold the statistics lock while calling the IDE logger.
        logToIdea(memory(category, name, elapsedNanos, detail));
    }

    /** High-frequency UI metrics stay in the bounded in-memory log. */
    static synchronized Event memory(String category, String name, long elapsedNanos, String detail) {
        long[] values = STATS.computeIfAbsent(name, ignored -> new long[4]);
        values[0]++;
        values[1] += elapsedNanos;
        values[2] = Math.max(values[2], elapsedNanos);
        if (elapsedNanos >= 1_000_000_000L) values[3]++;
        return appendEvent(category, name, elapsedNanos, detail);
    }

    private static Event appendEvent(String category, String name, long elapsedNanos, String detail) {
        Event ev = new Event(LocalTime.now().format(TIME_FMT), category, name, elapsedNanos, detail == null ? "" : detail);
        if (EVENTS.size() >= MAX_EVENTS) EVENTS.removeFirst();
        EVENTS.addLast(ev);
        return ev;
    }

    private static void logToIdea(Event ev) {
        try {
            if (ApplicationManager.getApplication() != null) {
                Logger.getInstance("LowIoGitGuard").info(ev.format());
            }
        } catch (Throwable ignored) {
        }
    }

    static synchronized long count(String command) {
        var values = STATS.get(command);
        return values == null ? 0 : values[0];
    }

    static synchronized List<Event> recentEvents() {
        return new ArrayList<>(EVENTS);
    }

    static synchronized void clearEvents() {
        EVENTS.clear();
    }

    static String formatLogText() {
        StringBuilder sb = new StringBuilder();
        List<Event> list = recentEvents();
        sb.append("========== 最近操作耗时明细（最多保留 ").append(MAX_EVENTS).append(" 条，DIFF 和 LIST 仅在内存记录） ==========\n");
        if (list.isEmpty()) {
            sb.append("暂无记录。执行拉取、提交、推送或刷新改动后会在此显示每步耗时。\n");
        } else {
            for (int i = list.size() - 1; i >= 0; i--) {
                sb.append(list.get(i).format()).append('\n');
            }
        }
        return sb.append(report()).toString();
    }

    static synchronized String report() {
        var out = new StringBuilder("\n本次 IDE 会话耗时统计（所有项目，总耗时与分段有重叠）\n");
        out.append("工作树锁排队 ").append(queued).append(" 次，共 ").append(waitNanos / 1_000_000)
                .append(" ms，最长 ").append(maxWait / 1_000_000).append(" ms\n");
        if (STATS.isEmpty()) return out.append("暂无命令").toString();
        STATS.forEach((name, v) -> out.append(name).append("  ").append(v[0])
                .append(" 次，平均 ").append(duration(v[1] / v[0]))
                .append("，最长 ").append(duration(v[2])).append("，≥1 秒 ").append(v[3]).append(" 次\n"));
        return out.toString();
    }
}
