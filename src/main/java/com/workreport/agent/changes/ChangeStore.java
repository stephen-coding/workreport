package com.workreport.agent.changes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.workreport.agent.changes.ChangeModel.*;

/** 本地字节仓库；不负责项目文件写入，也不把快照交给 Core。 */
public final class ChangeStore {
    private static final long MAX_MANIFEST_BYTES = 16L * 1024 * 1024;
    private final Path directory;
    private final String rootIdentity;
    private final long quota;

    public ChangeStore(Path dataDir, String rootIdentity) { this(dataDir, rootIdentity, MAX_STORE_BYTES); }
    public ChangeStore(Path dataDir, String rootIdentity, long quota) {
        directory = dataDir.toAbsolutePath().normalize().resolve("changes-v1");
        this.rootIdentity = rootIdentity; this.quota = quota;
    }
    public Path directory() { return directory; }
    public String rootIdentity() { return rootIdentity; }

    public synchronized Manifest load() throws IOException {
        initialize();
        byte[] raw = regularBytes(directory.resolve("manifest.json"), MAX_MANIFEST_BYTES);
        if (raw == null) {
            try (var blobs = Files.list(directory.resolve("blobs"))) {
                if (regularBytes(directory.resolve("initialized"), 0) != null || blobs.findAny().isPresent()) {
                    throw new ChangeException("MISSING_MANIFEST", "账本索引缺失，现有快照已保留，不能重新初始化。");
                }
            }
            return emptyManifest(rootIdentity);
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        if (!Arrays.equals(raw, text.getBytes(StandardCharsets.UTF_8))) { throw new ChangeException("CORRUPT_MANIFEST", "账本 UTF-8 编码损坏。"); }
        Manifest manifest = parse(text, rootIdentity);
        Set<String> checked = new HashSet<>();
        for (FileState state : allStates(manifest)) {
            if (state.exists && checked.add(state.blobRef + ":" + state.byteLength)) { bytes(state); }
        }
        return manifest;
    }

    public synchronized byte[] bytes(FileState state) throws IOException {
        initialize();
        if (!state.exists) { return null; }
        if (state.blobRef == null || !state.blobRef.matches("[a-f0-9]{64}") || !state.blobRef.equals(state.sha256)) {
            throw new ChangeException("CORRUPT_BLOB", "快照引用无效。");
        }
        byte[] bytes = regularBytes(directory.resolve("blobs").resolve(state.blobRef), MAX_SNAPSHOT_BYTES);
        if (bytes == null || bytes.length != state.byteLength || !hash(bytes).equals(state.sha256)) {
            throw new ChangeException("CORRUPT_BLOB", "快照缺失或校验失败：" + state.blobRef);
        }
        return bytes;
    }

    public synchronized Manifest save(Manifest next) throws IOException { return save(next, Map.of()); }
    public synchronized Manifest save(Manifest requested, Map<String, byte[]> blobs) throws IOException {
        Manifest current = load(), next = copy(requested);
        validate(next, rootIdentity);
        if (next.revision != current.revision + 1) { throw new ChangeException("STALE_REVISION", "变更记录已更新，请刷新后重试。"); }
        byte[] encoded = JSON.toJson(next).getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_MANIFEST_BYTES) { throw new ChangeException("STORE_QUOTA_EXCEEDED", "账本元数据超过上限。"); }
        Map<String, FileState> refs = new LinkedHashMap<>();
        for (Manifest manifest : new Manifest[]{current, next}) {
            for (FileState state : allStates(manifest)) {
                if (!state.exists) { continue; }
                FileState previous = refs.put(state.blobRef, state);
                if (previous != null && previous.byteLength != state.byteLength) {
                    throw new ChangeException("CORRUPT_BLOB", "同一快照引用的长度不一致。");
                }
            }
        }
        long total = refs.values().stream().mapToLong(state -> state.byteLength).sum();
        if (total > quota) { throw new ChangeException("STORE_QUOTA_EXCEEDED", "快照预算不足，请先处理旧变更。"); }
        Map<String, byte[]> frozen = new LinkedHashMap<>();
        for (var entry : refs.entrySet()) {
            byte[] staged = blobs.get(entry.getKey());
            if (staged != null) {
                staged = staged.clone();
                if (staged.length != entry.getValue().byteLength || !hash(staged).equals(entry.getKey())) {
                    throw new ChangeException("CORRUPT_BLOB", "待保存快照与引用不一致。");
                }
                frozen.put(entry.getKey(), staged);
            } else { bytes(entry.getValue()); }
        }
        // 失败时旧 manifest 的全部引用仍然可用。
        collect(current, refs.keySet());
        for (var entry : frozen.entrySet()) {
            Path path = directory.resolve("blobs").resolve(entry.getKey());
            if (regularBytes(path, MAX_SNAPSHOT_BYTES) != null) { bytes(refs.get(entry.getKey())); }
            else { atomicWrite(path, entry.getValue()); }
        }
        atomicWrite(directory.resolve("manifest.json"), encoded);
        if (regularBytes(directory.resolve("initialized"), 0) == null) { atomicWrite(directory.resolve("initialized"), new byte[0]); }
        return next;
    }

    public synchronized Manifest compact(long now) throws IOException {
        Manifest current = load();
        Set<String> expired = new HashSet<>();
        for (ChangeSet set : current.changeSets) {
            if (set.closedAt != null && set.closedAt <= now - RETENTION_MS) { expired.add(set.id); }
        }
        for (FileChange change : current.changes) { if (unresolved(change)) { expired.remove(change.changeSetId); } }
        for (EditOperation op : current.operations) {
            if (unsettled(op)) { expired.remove(op.changeSetId); }
        }
        for (ReviewAction action : current.reviewActions) { if (action.completedAt == null) { expired.remove(action.changeSetId); } }
        if (expired.isEmpty()) { collect(current, Set.of()); return current; }
        Manifest next = copy(current);
        next.revision++;
        next.changeSets.removeIf(set -> expired.contains(set.id));
        next.changes.removeIf(change -> expired.contains(change.changeSetId));
        next.operations.removeIf(op -> expired.contains(op.changeSetId));
        next.reviewActions.removeIf(action -> expired.contains(action.changeSetId));
        next = save(next);
        collect(next, Set.of());
        return next;
    }

    private void initialize() throws IOException {
        Files.createDirectories(directory);
        checkDirectory(directory);
        Files.createDirectories(directory.resolve("blobs"));
        checkDirectory(directory.resolve("blobs"));
    }
    private void checkDirectory(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || attrs.isSymbolicLink() || !path.toRealPath().equals(path)) {
            throw new ChangeException("UNSAFE_STORE_PATH", "快照目录不能是符号链接或重定向目录。");
        }
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        }
    }
    private byte[] regularBytes(Path path, long limit) throws IOException {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.size() > limit) {
                throw new ChangeException("CORRUPT_STORE_FILE", "账本文件类型或大小无效。");
            }
            // 有界读取，避免检查大小后外部扩容引起无界分配。
            try (var input = Files.newInputStream(path)) {
                byte[] bytes = input.readNBytes((int) limit + 1);
                if (bytes.length > limit) { throw new ChangeException("CORRUPT_STORE_FILE", "账本文件超过读取上限。"); }
                return bytes;
            }
        } catch (NoSuchFileException missing) { return null; }
    }
    private void collect(Manifest manifest, Set<String> extra) throws IOException {
        Set<String> refs = new HashSet<>(extra);
        for (FileState state : allStates(manifest)) { if (state.exists) { refs.add(state.blobRef); } }
        try (var files = Files.list(directory.resolve("blobs"))) {
            for (Path path : files.toList()) {
                String name = path.getFileName().toString();
                if (name.matches("[a-f0-9]{64}") && !refs.contains(name) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(path);
                }
            }
        }
    }
    private void atomicWrite(Path path, byte[] bytes) throws IOException {
        Path temporary = path.resolveSibling(path.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else { Files.createFile(temporary); }
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) { channel.write(buffer); }
                channel.force(true);
            }
            // 不支持原子替换时直接失败，不降级为删除原 manifest 后覆盖。
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                try (FileChannel directoryChannel = FileChannel.open(path.getParent(), StandardOpenOption.READ)) { directoryChannel.force(true); }
            }
        } finally { Files.deleteIfExists(temporary); }
    }
}
