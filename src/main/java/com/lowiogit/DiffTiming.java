package com.lowiogit;

import java.util.concurrent.atomic.AtomicLong;
import com.lowiogit.GitCliRunner.DiffKind;

/** One identity per request, never cached with the documents. No user-supplied strings. */
final class DiffTiming {
    private static final AtomicLong NEXT = new AtomicLong();
    private final long start;
    private final String tag;
    private long ready;
    private boolean painted;

    DiffTiming(long start, boolean review, DiffKind kind) {
        this.start = start;
        tag = "#" + NEXT.incrementAndGet() + (review ? " review " : " inline ") + kind.name();
    }

    void phase(String name, long since) {
        GitActivity.memory("DIFF", name, System.nanoTime() - since, tag);
    }

    void prepared(long since, boolean nativeViewer) {
        ready = System.nanoTime();
        GitActivity.memory("DIFF", nativeViewer ? "diff-ui" : "diff-text-ui", ready - since, tag);
    }

    // EDT only. Count just the first completed paint of this result, not scrolls or cursor repaints.
    void firstPaint() {
        if (painted) return;
        painted = true;
        long now = System.nanoTime();
        GitActivity.memory("DIFF", "diff-paint", now - ready, tag);
        GitActivity.memory("DIFF", "diff-total", now - start, tag);
    }
}
