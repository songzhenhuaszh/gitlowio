package com.lowiogit;

import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.nio.file.Path;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/** 一个窗口只允许一个后台读取和一个可替换的待处理请求。调度状态由 EDT 管理。 */
final class PreviewLoader {
    private final Path root;
    private final Executor executor;
    private final BiConsumer<DiffPreview, DiffTiming> display;
    private final DiffCache cache = new DiffCache();
    private final Timer pause = new Timer(65, event -> startPending());
    private volatile long generation;
    private boolean busy;
    private Runnable pending;
    private long lastSelection;

    PreviewLoader(Path root, Executor executor, BiConsumer<DiffPreview, DiffTiming> display) {
        this.root = root;
        this.executor = executor;
        this.display = display;
        pause.setRepeats(false);
    }

    DiffCache cache() { return cache; }

    void clear() {
        cancelSelection();
        cache.clear();
    }

    // A change of filter/list invalidates the displayed selection, not the stamped cache.
    void cancelSelection() {
        ++generation;
        pending = null;
        lastSelection = 0;
        pause.stop();
    }

    void select(String branch, GitCliRunner.ChangedFile file) {
        select(branch, file, GitCliRunner.DiffKind.FULL);
    }

    void select(String branch, GitCliRunner.ChangedFile file, GitCliRunner.DiffKind kind) {
        long now = System.nanoTime();
        long request = ++generation;
        pending = () -> {
            if (request != generation) {
                SwingUtilities.invokeLater(() -> complete(request, null, null));
                return;
            }
            var timing = new DiffTiming(now, false, kind);
            DiffPreview result;
            try {
                result = cache.load(root, branch, file, kind, () -> request == generation, false, timing);
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                result = DiffPreview.text("读取 Diff 失败  " + ex.getMessage());
            }
            DiffPreview text = result;
            SwingUtilities.invokeLater(() -> complete(request, text, timing));
        };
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

    private void complete(long request, DiffPreview text, DiffTiming timing) {
        busy = false;
        if (request == generation && text != null) display.accept(text, timing);
        if (!pause.isRunning()) startPending();
    }
}
