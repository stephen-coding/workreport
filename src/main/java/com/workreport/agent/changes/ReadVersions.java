package com.workreport.agent.changes;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static com.workreport.agent.changes.ChangeModel.*;

/** 读取凭证绑定本轮具体代理，不能在成员或任务之间转移。 */
public final class ReadVersions {
    private record Key(String taskId, String agentId, String pathKey) {}
    private record Version(boolean exists, String sha256, long byteLength) {
        boolean matches(FileState state) { return exists == state.exists && Objects.equals(sha256, state.sha256) && byteLength == state.byteLength; }
    }
    private final Map<Key, Version> entries = new HashMap<>();
    public synchronized void remember(String taskId, String agentId, String pathKey, FileState state) {
        entries.put(new Key(taskId, agentId, pathKey), new Version(state.exists, state.sha256, state.byteLength));
    }
    public synchronized void check(String taskId, String agentId, String pathKey, FileState current, String expectedHash) throws ChangeException {
        Version known = entries.get(new Key(taskId, agentId, pathKey));
        if (expectedHash != null) {
            if (!expectedHash.matches("[a-f0-9]{64}") || !current.exists || !expectedHash.equals(current.sha256)) {
                throw new ChangeException("FILE_CHANGED", "expected_hash 与当前文件不一致，请重新读取。");
            }
        } else if (current.exists && known == null) {
            throw new ChangeException("READ_REQUIRED", "修改已有文件前必须由当前代理重新 read_file。");
        } else if (known != null && !known.matches(current)) {
            throw new ChangeException("FILE_CHANGED", "文件已偏离本代理最近读取或成功编辑的版本。");
        }
    }
    public synchronized void forgetTask(String taskId) { entries.keySet().removeIf(key -> key.taskId.equals(taskId)); }
}
