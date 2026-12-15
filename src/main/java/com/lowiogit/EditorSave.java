package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.WriteIntentReadAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;

import java.util.function.Consumer;

/** Swing 按钮回调在新版 IDE 的 EDT 上不一定持有写意图锁。只在保存文档期间申请。 */
final class EditorSave {
    private EditorSave() {}

    private static Consumer<Runnable> saveContext() {
        try {
            return WriteIntentReadAction::run;
        } catch (NoClassDefFoundError | NoSuchMethodError legacyPlatform) {
            // 较早的平台由 EDT 隐式持锁。只在解析 API 时回退，避免重复执行保存。
            return Runnable::run;
        }
    }

    // 工具窗口从后台任务调用。先在 EDT 完成文档操作，再进入 Git 工作树锁。
    private static void onEditorThread(Runnable task) {
        var app = ApplicationManager.getApplication();
        if (app.isDispatchThread()) saveContext().accept(task);
        else app.invokeAndWait(() -> saveContext().accept(task), ModalityState.defaultModalityState());
    }

    static void saveRepository(java.nio.file.Path root) {
        save(root, null);
    }

    static void saveSelected(java.util.Collection<java.nio.file.Path> selected) {
        save(null, new java.util.HashSet<>(selected));
    }

    private static void save(java.nio.file.Path root, java.util.Set<java.nio.file.Path> selected) {
        long start = System.nanoTime();
        int[] savedCount = {0};
        onEditorThread(() -> {
            var manager = FileDocumentManager.getInstance();
            for (var doc : manager.getUnsavedDocuments()) {
                var file = manager.getFile(doc);
                if (file == null || !file.isInLocalFileSystem()) continue;
                if (selected == null ? !file.toNioPath().startsWith(root) : !selected.contains(file.toNioPath())) continue;
                manager.saveDocument(doc);
                if (manager.isDocumentUnsaved(doc)) throw new IllegalStateException("文件未保存: " + file.getPath());
                savedCount[0]++;
            }
        });
        long elapsed = System.nanoTime() - start;
        if (savedCount[0] > 0 || elapsed >= 50_000_000L) {
            GitActivity.recordPhase("SAVE", "editor-save", elapsed, "saved=" + savedCount[0]);
        }
    }

    static void requireSaved(java.nio.file.Path root, java.util.List<String> selected) {
        var paths = new java.util.HashSet<java.nio.file.Path>();
        selected.forEach(p -> paths.add(root.resolve(p)));
        onEditorThread(() -> {
            var manager = FileDocumentManager.getInstance();
            for (var doc : manager.getUnsavedDocuments()) {
                var file = manager.getFile(doc);
                if (file != null && file.isInLocalFileSystem() && paths.contains(file.toNioPath()))
                    throw new IllegalStateException("文件有未保存的内容: " + file.getPath());
            }
        });
    }

    static void mergedFile(VirtualFile file) {
        onEditorThread(() -> {
            FileDocumentManager manager = FileDocumentManager.getInstance();
            var doc = manager.getCachedDocument(file);
            if (doc == null) return;
            manager.saveDocument(doc);
            if (manager.isDocumentUnsaved(doc)) {
                throw new IllegalStateException("请先保存文件后再处理冲突。");
            }
        });
    }
}
