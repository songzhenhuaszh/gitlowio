package com.lowiogit;

import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.nio.file.Path;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 一个窗口只允许一个后台读取和一个可替换的待处理请求。调度状态由 EDT 管理。 */
final class PreviewLoader {
    private final Path root;
    private final Executor executor;
    private final Consumer<String> display;
    private final DiffCache cache = new DiffCache();
    private final Timer pause = new Timer(65, event -> startPending());
    private volatile long generation;
    private boolean busy;
    private Runnable pending;
    private long lastSelection;

    PreviewLoader(Path root, Executor executor, Consumer<String> display) {
        this.root = root;
        this.executor = executor;
        this.display = display;
        pause.setRepeats(false);
    }

    void clear() {
        ++generation;
        pending = null;
        lastSelection = 0;
        pause.stop();
        cache.clear();
    }

    void select(String branch, GitCliRunner.ChangedFile file) {
        select(branch, file, GitCliRunner.DiffKind.FULL);
    }

    void select(String branch, GitCliRunner.ChangedFile file, GitCliRunner.DiffKind kind) {
        long request = ++generation;
        pending = () -> {
            if (request != generation) {
                SwingUtilities.invokeLater(() -> complete(request, null));
                return;
            }
            String result;
            try {
                result = cache.preview(root, branch, file, kind, () -> request == generation);
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                result = "读取 Diff 失败: " + ex.getMessage();
            }
            String text = result;
            SwingUtilities.invokeLater(() -> complete(request, text));
        };
        long now = System.nanoTime();
        boolean rapid = lastSelection != 0 && now - lastSelection < TimeUnit.MILLISECONDS.toNanos(125);
        lastSelection = now;
        pause.stop();
        if (rapid) pause.start();
        else startPending();
    }

    private void startPending() {
        if (busy || pending == null) return;
        Runnable task = pending;
        pending = null;
        busy = true;
        executor.execute(task);
    }

    private void complete(long request, String text) {
        busy = false;
        if (request == generation && text != null) display.accept(text);
        if (!pause.isRunning()) startPending();
    }
}
