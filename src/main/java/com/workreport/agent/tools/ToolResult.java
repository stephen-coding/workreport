package com.workreport.agent.tools;

import com.google.gson.JsonObject;

// Result of one shell-side tool execution.
// Shell 端单个工具的执行结果。
public record ToolResult(boolean ok, String content, String error, String state, String errorCode,
                         JsonObject verification) {

    public ToolResult(boolean ok, String content, String error) {
        this(ok, content, error, null, null, null);
    }

    public ToolResult(boolean ok, String content, String error, String state, String errorCode) {
        this(ok, content, error, state, errorCode, null);
    }

    public static ToolResult fail(String errorCode, String state, String error) {
        return new ToolResult(false, null, error, state, errorCode);
    }

    public static ToolResult ok(String content) {
        return new ToolResult(true, content, null);
    }

    public static ToolResult fail(String error) {
        return new ToolResult(false, null, error);
    }

    // Structured check facts the Core can compare against an approved profile.
    // A sentence such as "tests passed" is never carried here: only the host
    // observed executable identity, exit code and workspace state are.
    // 供 Core 与已批准档案比对的检查事实；这里绝不携带「测试通过了」这类句子，
    // 只带宿主观测到的可执行身份、退出码与工作区状态。
    public ToolResult withVerification(JsonObject facts) {
        return new ToolResult(ok, content, error, state, errorCode, facts);
    }
}
