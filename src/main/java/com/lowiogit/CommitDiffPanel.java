package com.lowiogit;

import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.DiffRequestPanel;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.diff.util.DiffUserDataKeys;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.*;
import java.awt.*;

import static com.lowiogit.GitCliRunner.DiffKind.*;

/** Lazily create one embedded viewer per open panel. No VirtualFile, VCS refresh or temporary files. */
final class CommitDiffPanel extends JPanel {
    private final Project project;
    private final CardLayout cards = new CardLayout();
    private final JTextArea text = new JTextArea();
    private final Disposable lifetime = Disposer.newDisposable();
    private DiffRequestPanel viewer;
    private boolean closed;
    private DiffTiming pendingPaint;
    private boolean assigned;

    CommitDiffPanel(Project project) {
        this.project = project;
        setLayout(cards);
        text.setEditable(false);
        text.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        add(new JBScrollPane(text), "text");
        setMinimumSize(new Dimension(140, 80));
    }

    void setText(String message) {
        if (closed) return;
        pendingPaint = null;
        cards.show(this, "text");
        DiffHighlight.apply(text, message);
    }

    void display(DiffPreview result, DiffTiming timing) {
        if (closed || project.isDisposed()) return;
        long start = System.nanoTime();
        if (!result.paired()) {
            displayText(result.fallback(), timing);
            return;
        }
        pendingPaint = timing;
        assigned = false;
        if (viewer == null) {
            viewer = DiffManager.getInstance().createRequestPanel(project, lifetime, null);
            add(viewer.getComponent(), "idea");
        }
        String name = result.path().substring(result.path().lastIndexOf('/') + 1);
        var type = FileTypeManager.getInstance().getFileTypeByFileName(name);
        var factory = DiffContentFactory.getInstance();
        var request = new SimpleDiffRequest(result.path(),
                factory.create(project, result.left(), type), factory.create(project, result.right(), type),
                result.kind() == WORKING ? "暂存区" : "HEAD", result.kind() == STAGED ? "暂存区" : "工作区") {
            @Override public void onAssigned(boolean value) {
                super.onAssigned(value);
                // setRequest can be asynchronous. Ignore paints from the previous request.
                if (pendingPaint == timing) assigned = value;
            }
        };
        request.putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true);
        viewer.setRequest(request);
        cards.show(this, "idea");
        timing.prepared(start, true);
    }

    void displayText(String content, DiffTiming timing) {
        if (closed) return;
        long start = System.nanoTime();
        setText(content);
        pendingPaint = timing;
        assigned = true;
        timing.prepared(start, false);
    }

    @Override protected void paintChildren(Graphics g) {
        var timing = pendingPaint;
        super.paintChildren(g);
        if (timing != null && timing == pendingPaint && assigned && isShowing()) {
            pendingPaint = null;
            timing.firstPaint();
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        pendingPaint = null;
        Disposer.dispose(lifetime);
    }
}
