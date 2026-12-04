package com.workreport.agent.changes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static com.workreport.agent.changes.ChangeModel.*;

/** 项目内真实祖先校验和有界读取；提交时仍需再次调用 resolve 并核对文档。 */
public final class SafeFiles {
    public record SafePath(Path absolute, String path, String pathKey) {}
    private final Path root, configuredRoot;
    private final boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    public SafeFiles(Path root) throws IOException {
        configuredRoot = root.toAbsolutePath().normalize(); this.root = configuredRoot.toRealPath();
        if (!Files.isDirectory(this.root)) { throw unsafe("项目根目录无效。"); }
    }
    public Path root() { return root; }
    public SafePath resolve(String raw) throws IOException {
        BasicFileAttributes rootAttributes = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!rootAttributes.isDirectory() || rootAttributes.isSymbolicLink() || !root.toRealPath().equals(root)
                || !configuredRoot.toRealPath().equals(root)) {
            throw unsafe("项目根目录已被替换或重定向。");
        }
        if (raw == null || raw.isEmpty() || raw.chars().anyMatch(c -> c < 32)) { throw unsafe("文件路径无效。"); }
        Path candidate;
        try { candidate = configuredRoot.resolve(raw).normalize(); }
        catch (InvalidPathException error) { throw unsafe("文件路径无效。"); }
        Path local;
        if (candidate.startsWith(configuredRoot)) { local = configuredRoot.relativize(candidate); }
        else if (candidate.startsWith(root)) { local = root.relativize(candidate); }
        else { throw unsafe("路径越出项目根目录。"); }
        if (local.toString().isEmpty()) { throw unsafe("不能把项目根目录作为文件操作目标。"); }
        Path path = root;
        for (int index = 0; index < local.getNameCount(); index++) {
            String part = local.getName(index).toString();
            if (part.contains(":") || part.contains("\\") || part.endsWith(".") || part.endsWith(" ")
                    || part.matches("(?i)(con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(\\..*)?")) {
                throw unsafe("路径含设备名、数据流或非规范名称。");
            }
            path = path.resolve(part);
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !path.toRealPath().equals(path)
                        || (index < local.getNameCount() - 1 ? !attrs.isDirectory() : !attrs.isRegularFile())) {
                    throw unsafe("拒绝符号链接、junction、目录或特殊文件路径。");
                }
                if (attrs.isRegularFile() && path.getFileSystem().supportedFileAttributeViews().contains("unix")
                        && ((Number) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).longValue() > 1) {
                    throw unsafe("拒绝可能修改其他路径内容的硬链接文件。");
                }
            } catch (NoSuchFileException missing) { /* 新建路径允许祖先尚不存在，提交前必须再次验证。 */ }
        }
        String display = local.toString().replace(path.getFileSystem().getSeparator(), "/");
        return new SafePath(path, display, windows ? display.toLowerCase(Locale.ROOT) : display);
    }
    public ChangeJournal.FileVersion read(String raw) throws IOException {
        SafePath safe = resolve(raw);
        boolean existed = false;
        try {
            BasicFileAttributes before = Files.readAttributes(safe.absolute, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            existed = true;
            if (before.size() > MAX_SNAPSHOT_BYTES) { throw new ChangeException("SNAPSHOT_TOO_LARGE", "文件超过 4 MiB。"); }
            byte[] bytes;
            try (FileChannel channel = FileChannel.open(safe.absolute, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.allocate((int) before.size() + 1);
                while (buffer.hasRemaining() && channel.read(buffer) >= 0) { }
                bytes = Arrays.copyOf(buffer.array(), buffer.position());
            }
            resolve(raw);
            BasicFileAttributes after = Files.readAttributes(safe.absolute, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (bytes.length != before.size() || after.size() != before.size() || !after.lastModifiedTime().equals(before.lastModifiedTime())
                    || !Objects.equals(after.fileKey(), before.fileKey())) {
                throw new ChangeException("FILE_CHANGED", "文件在读取期间发生变化，请重新读取。");
            }
            Map<String, String> attrs = new LinkedHashMap<>();
            if (safe.absolute.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                attrs.put("mode", String.valueOf(((Number) Files.getAttribute(safe.absolute, "unix:mode")).intValue() & 0777));
            } else if (safe.absolute.getFileSystem().supportedFileAttributeViews().contains("dos")) {
                attrs.put("readonly", String.valueOf(Files.readAttributes(safe.absolute, DosFileAttributes.class).isReadOnly()));
            }
            return new ChangeJournal.FileVersion(bytes, null, "", attrs);
        } catch (NoSuchFileException missing) {
            if (existed) { throw new ChangeException("FILE_CHANGED", "文件在读取期间被删除，请重新读取。"); }
            return new ChangeJournal.FileVersion(null);
        }
    }
    private ChangeException unsafe(String message) { return new ChangeException("UNSAFE_PATH", message); }
}
