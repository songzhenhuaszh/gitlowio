package com.lowiogit;

import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;

/** 历史和 Stash 的只读请求共用一个执行位和一个可替换的等待位，所有界面状态只在 EDT 改动。 */
final class LatestSelection {
    private final Executor executor;
    private volatile long generation;
    private boolean running;
    private Runnable waiting;

    LatestSelection(Executor executor) { this.executor = executor; }

    void clear() {
        generation++;
        waiting = null;
    }

    <T> void submit(Callable<T> read, Consumer<T> display, Consumer<String> error) {
        long id = ++generation;
        waiting = () -> {
            try {
                if (generation != id) {
                    complete(id, () -> {});
                    return;
                }
                T value = read.call();
                complete(id, () -> display.accept(value));
            } catch (Exception e) {
                complete(id, () -> error.accept(e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        };
        start();
    }

    private void start() {
        if (running || waiting == null) return;
        running = true;
        Runnable task = waiting;
        waiting = null;
        executor.execute(task);
    }

    private void complete(long id, Runnable display) {
        SwingUtilities.invokeLater(() -> {
            running = false;
            try {
                if (generation == id) display.run();
            } finally {
                start();
            }
        });
    }
}
