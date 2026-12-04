package com.workreport.agent.tools;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.workreport.agent.changes.ChangeExecutor;
import com.workreport.agent.changes.SafeFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static com.workreport.agent.changes.ChangeJournal.*;
import static com.workreport.agent.changes.ChangeModel.*;

/** 只在 EDT 写命令内提交 VFS；永不保存用户的 dirty buffer。 */
public final class IdeChangeFiles implements ChangeExecutor.Adapter<IdeChangeFiles.Ticket> {
    public record Ticket(Document document, long version) {}
    private final Project project;
    private final SafeFiles files;
    public IdeChangeFiles(Project project, SafeFiles files) { this.project = project; this.files = files; }
    @FunctionalInterface private interface Work<T> { T run() throws IOException; }
    private <T> T onEdt(Work<T> work) throws IOException {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        Runnable run = () -> {
            try {
                if (project.isDisposed()) { throw new ChangeException("PROJECT_CLOSED", "项目已关闭。"); }
                result.set(work.run());
            } catch (IOException | RuntimeException error) { failure.set(error); }
        };
        if (ApplicationManager.getApplication().isDispatchThread()) { run.run(); }
        else { ApplicationManager.getApplication().invokeAndWait(run); }
        if (failure.get() instanceof IOException io) { throw io; }
        if (failure.get() instanceof RuntimeException runtime) { throw runtime; }
        return result.get();
    }
    private Ticket ticket(SafeFiles.SafePath path) throws IOException {
        VirtualFile file = LocalFileSystem.getInstance().findFileByIoFile(path.absolute().toFile());
        var manager = FileDocumentManager.getInstance();
        Document document = file == null ? null : manager.getCachedDocument(file);
        if (document != null && manager.isDocumentUnsaved(document)) {
            throw new ChangeException("DIRTY_DOCUMENT", "目标文件有未保存修改，请保存后重新读取。");
        }
        return new Ticket(document, document == null ? -1 : document.getModificationStamp());
    }
    @Override public Ticket capture(SafeFiles.SafePath path) throws IOException { return onEdt(() -> ticket(path)); }
    private void checkNow(SafeFiles.SafePath path, Ticket original) throws IOException {
        Ticket current = ticket(path);
        if (current.document != original.document || current.version != original.version) {
            throw new ChangeException("FILE_CHANGED", "编辑器文档版本已变化，请重新读取。");
        }
    }
    @Override public void check(SafeFiles.SafePath path, Ticket original) throws IOException {
        onEdt(() -> { checkNow(path, original); return null; });
    }
    @Override public void commit(ChangeExecutor.Captured<Ticket> captured, FileVersion after, Runnable checkCancelled) throws IOException {
        byte[] bytes = after.bytes();
        onEdt(() -> {
            AtomicReference<IOException> failure = new AtomicReference<>();
            WriteCommandAction.runWriteCommandAction(project, () -> {
                try {
                    checkCancelled.run(); files.resolve(captured.path().path()); checkNow(captured.path(), captured.document());
                    VirtualFile parent = bytes == null ? null : VfsUtil.createDirectories(captured.path().absolute().getParent().toString().replace('\\', '/'));
                    FileVersion current = files.read(captured.path().path());
                    if (!Arrays.equals(current.bytes(), captured.version().bytes()) || !current.attributes().equals(captured.version().attributes())) {
                        throw new ChangeException("FILE_CHANGED", "提交前文件或属性已变化。");
                    }
                    VirtualFile file = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(captured.path().absolute().toFile());
                    checkNow(captured.path(), captured.document()); checkCancelled.run();
                    if (file != null && !file.isWritable()) { throw new ChangeException("READ_ONLY_FILE", "文件为只读，拒绝覆盖。"); }
                    if (bytes == null) {
                        if (file != null) { file.delete(this); }
                    } else {
                        if (file == null) { file = parent.createChildData(this, captured.path().absolute().getFileName().toString()); }
                        file.setBinaryContent(bytes);
                        if (after.attributes().containsKey("mode") && captured.path().absolute().getFileSystem().supportedFileAttributeViews().contains("unix")) {
                            Files.setAttribute(captured.path().absolute(), "unix:mode", Integer.parseInt(after.attributes().get("mode")));
                        } else if ("true".equals(after.attributes().get("readonly"))) {
                            Files.setAttribute(captured.path().absolute(), "dos:readonly", true);
                        }
                    }
                } catch (IOException error) { failure.set(error); }
            });
            if (failure.get() != null) { throw failure.get(); }
            return null;
        });
    }
    @Override public void checkAfter(ChangeExecutor.Captured<Ticket> captured, FileVersion after) throws IOException {
        String expected = after.bytes() == null ? null : FileText.decodeForEdit(after.bytes()).text().replace("\r\n", "\n").replace('\r', '\n');
        onEdt(() -> {
            Ticket current = ticket(captured.path());
            if (current.document != null && expected != null && !current.document.getText().equals(expected)) {
                throw new ChangeException("DOCUMENT_CHANGED", "提交后文档与目标内容不一致，请核对变更。");
            }
            return null;
        });
    }
}
