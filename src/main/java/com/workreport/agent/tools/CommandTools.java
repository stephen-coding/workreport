package com.workreport.agent.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.workreport.agent.ui.CommandConfirmCard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

// run_command: execute one command inside the project and return its output.
// The Core decides whether a prompt is needed (command policy) or the call is
// refused; this class only asks for confirmation when told to and then runs the
// process. Two request shapes exist and they are not interchangeable:
// ``argv`` runs an executable directly and never passes through a shell, while
// ``shell`` hands the whole line to the platform shell and always needs a human.
// run_command：在项目内执行一条命令并回传输出。
// 是否需要确认由 Core 的命令策略判定，这里只负责弹窗与执行。两种请求形态不可混用：
// argv 直接启动可执行文件、不经过 shell；shell 把整行交给平台 shell，始终需要人工确认。
public final class CommandTools {

    private static final int DEFAULT_TIMEOUT_SEC = 120;
    private static final int MAX_TIMEOUT_SEC = 600;
    // Keep the tail: failures (stack traces, "BUILD FAILURE") sit at the end.
    // 保留尾部：失败堆栈与 BUILD FAILURE 都在输出末尾。
    private static final int MAX_OUTPUT_CHARS = 8000;
    private static final int HEAD_CHARS = 3200;

    private final Project project;
    private final FileTools fileTools;
    private final ExecutionJournal journal;

    public CommandTools(Project project, FileTools fileTools, ExecutionJournal journal) {
        this.project = project;
        this.fileTools = fileTools;
        this.journal = journal;
    }

    // ``execution`` is the Core's normalized decision (mode/executable/args/cwd);
    // it is authoritative when present, because the model's raw arguments are not
    // what the policy approved.
    // execution 是 Core 归一化后的决定（形式/可执行文件/参数/目录）；存在时以它为准，
    // 因为被批准的并不是模型原始的参数字符串。
    public ToolResult runCommand(JsonObject args, JsonObject execution, boolean needsApproval) {
        Launch launch = launch(args, execution);
        if (launch.error != null) {
            return ToolResult.fail(launch.errorCode, "not_executed", launch.error);
        }
        Path cwd = fileTools.projectRoot();
        if (cwd == null) {
            return ToolResult.fail("项目根目录不可用");
        }
        String cwdValue = launch.cwd.isEmpty() ? text(args, "cwd") : launch.cwd;
        if (!cwdValue.isBlank()) {
            Path resolved = fileTools.resolve(cwdValue);
            if (resolved == null) {
                return ToolResult.fail("工作目录无效或越出项目根目录");
            }
            if (!Files.isDirectory(resolved)) {
                return ToolResult.fail("工作目录不存在: " + cwdValue);
            }
            cwd = resolved;
        }
        int timeout = timeoutSeconds(args);
        if (needsApproval && !CommandConfirmCard.confirm(project, launch.display(), cwd)) {
            return ToolResult.fail("PERMISSION_DENIED", "not_executed", "用户拒绝：未执行命令 " + launch.display());
        }
        return execute(launch, execution, cwd, timeout);
    }

    // ---------------------------------------------------------------- request

    // One normalized launch: either a direct executable or one shell line.
    // 归一化后的启动方式：要么直接启动可执行文件，要么交给 shell 执行一整行。
    private record Launch(String mode, String executable, List<String> argv, String command,
                          String cwd, String errorCode, String error) {

        static Launch failure(String code, String message) {
            return new Launch("", "", List.of(), "", "", code, message);
        }

        String display() {
            return "argv".equals(mode) ? String.join(" ", argv) : command;
        }
    }

    private Launch launch(JsonObject args, JsonObject execution) {
        if (execution != null && !execution.isJsonNull()) {
            String mode = text(execution, "mode");
            String executable = text(execution, "executable");
            List<String> argv = strings(execution.get("args"));
            if ("argv".equals(mode) && !executable.isBlank()) {
                List<String> command = new ArrayList<>();
                command.add(executable);
                command.addAll(argv);
                return new Launch("argv", executable, List.copyOf(command), "", text(execution, "cwd"), null, null);
            }
            String command = text(execution, "command");
            if (!command.isBlank()) {
                return new Launch("shell", executable, argv, command, text(execution, "cwd"), null, null);
            }
        }
        // Older Core: the model's own arguments are all we have.
        // 旧 Core：只能用模型自己给的参数。
        List<String> argv = strings(args.get("argv"));
        if (!argv.isEmpty()) {
            return new Launch("argv", argv.get(0), List.copyOf(argv), "", text(args, "cwd"), null, null);
        }
        String command = text(args, "command").trim();
        if (command.isEmpty()) {
            return Launch.failure("INVALID_TOOL_ARGUMENTS", "缺少参数 command 或 argv");
        }
        return new Launch("shell", "", List.of(), command, text(args, "cwd"), null, null);
    }

    private int timeoutSeconds(JsonObject args) {
        if (!args.has("timeout_sec")) {
            return DEFAULT_TIMEOUT_SEC;
        }
        try {
            int value = args.get("timeout_sec").getAsInt();
            return Math.max(1, Math.min(value, MAX_TIMEOUT_SEC));
        } catch (RuntimeException e) {
            return DEFAULT_TIMEOUT_SEC;
        }
    }

    // --------------------------------------------------------------- execute

    private ToolResult execute(Launch launch, JsonObject execution, Path cwd, int timeoutSec) {
        ToolExecutionContext context = ToolExecutionContext.current();
        // Intent first: an attempt that dies between these two writes is reported
        // as unknown after a restart instead of disappearing. A journal that cannot
        // be written refuses the launch: running blind leaves nothing to reconcile.
        // 先写意图：两次写入之间崩溃的尝试会在重启后报为 unknown，而不是消失。
        // 写不进日志就拒绝启动：否则崩溃后没有任何记录可供核对。
        if (!journal.intent(context, executionDescriptor(launch, execution, cwd))) {
            return ToolResult.fail("RUNTIME_STORE_FAILED", "not_executed",
                    "无法写入执行日志（数据目录不可写或磁盘已满），已拒绝启动命令。请修复后重试。");
        }
        long startedAt = System.currentTimeMillis();
        CommandProcess.Result result;
        try {
            ProcessBuilder builder = new ProcessBuilder(commandLine(launch)).directory(cwd.toFile());
            result = CommandProcess.run(builder, timeoutSec, context);
        } catch (IOException e) {
            journal.settle(context, "not_executed", null, List.of());
            return ToolResult.fail("COMMAND_START_FAILED", "not_executed", "启动失败: " + e.getMessage());
        }
        long endedAt = System.currentTimeMillis();
        String output = render(result.output());
        if (!result.settled()) {
            journal.settle(context, ExecutionJournal.UNKNOWN, null, List.of());
            return ToolResult.fail("TOOL_RESULT_UNKNOWN", "unknown", "命令停止状态待核对，禁止自动重试。\n" + truncate(output));
        }
        if (result.cancelled() || result.timedOut()) {
            journal.settle(context, "cancelled", null, List.of());
            return ToolResult.fail(result.timedOut() ? "TOOL_TIMEOUT" : "CANCELLED", "cancelled",
                    "命令已停止；停止前产生的文件或外部变化未自动撤销。\n" + truncate(output));
        }
        int exitCode = result.exitCode();
        StringBuilder sb = new StringBuilder();
        sb.append(output.isEmpty() ? "（无输出）" : truncate(output));
        sb.append("\n退出码: ").append(exitCode);
        if (exitCode != 0) {
            sb.append("（命令未成功，请根据上面的输出定位原因）");
        }
        boolean ok = exitCode == 0;
        journal.settle(context, ok ? "succeeded" : "failed", exitCode, List.of());
        JsonObject facts = verificationFacts(launch, context, exitCode, startedAt, endedAt);
        ToolResult resultValue = ok
                ? new ToolResult(true, sb.toString(), null, "succeeded", null)
                : ToolResult.fail("COMMAND_FAILED", "failed", sb.toString());
        return facts == null ? resultValue : resultValue.withVerification(facts);
    }

    // The journal records what was launched, never the resolved interpreter or
    // environment values (they may carry credentials).
    // 日志只记启动了什么东西，不记解析后的解释器路径与环境值（可能含凭据）。
    private JsonObject executionDescriptor(Launch launch, JsonObject execution, Path cwd) {
        JsonObject descriptor = new JsonObject();
        descriptor.addProperty("mode", launch.mode());
        descriptor.addProperty("executable", launch.executable().isBlank() ? "shell" : launch.executable());
        JsonArray argv = new JsonArray();
        launch.argv().forEach(argv::add);
        descriptor.add("args", argv);
        descriptor.addProperty("cwd", cwd.toString());
        if (execution != null) {
            if (execution.has("requestHash")) {
                descriptor.add("requestHash", execution.get("requestHash").deepCopy());
            }
            if (execution.has("category")) {
                descriptor.add("category", execution.get("category").deepCopy());
            }
        }
        return descriptor;
    }

    // Structured facts for a run that matches a user-approved profile. Anything
    // else produces no facts at all: an unapproved command's exit code proves
    // nothing about the project's health.
    // 只有命中用户已批准档案的运行才附带结构化事实；其它情况什么都不报：
    // 未批准命令的退出码不能证明项目状况。
    private JsonObject verificationFacts(Launch launch, ToolExecutionContext context,
                                         int exitCode, long startedAt, long endedAt) {
        if (!"argv".equals(launch.mode())) {
            return null;
        }
        VerificationProfiles.Profile profile = VerificationProfiles.match(
                VerificationProfiles.configured(), launch.executable(), launch.argv());
        if (profile == null) {
            return null;
        }
        JsonObject facts = new JsonObject();
        facts.addProperty("profileId", profile.profileId());
        facts.addProperty("executable", launch.executable());
        JsonArray argv = new JsonArray();
        launch.argv().forEach(argv::add);
        facts.add("args", argv);
        facts.addProperty("exitCode", exitCode);
        facts.addProperty("startedAt", startedAt / 1000.0);
        facts.addProperty("endedAt", endedAt / 1000.0);
        // A check that ran while unsaved buffers differ cannot be called current.
        // 检查运行时存在未保存的编辑器内容，该结论不能算作当前状态。
        facts.addProperty("dirty", hasUnsavedDocuments());
        if (context != null && !context.sessionId.isEmpty()) {
            facts.addProperty("sessionId", context.sessionId);
        }
        return facts;
    }

    private boolean hasUnsavedDocuments() {
        try {
            return FileDocumentManager.getInstance().getUnsavedDocuments().length > 0;
        } catch (RuntimeException error) {
            // Unknown counts as dirty: never claim freshness that was not observed.
            // 未知按「有未保存改动」处理：没有观测到的一律不声称是最新的。
            return true;
        }
    }

    // argv is launched as-is; a shell line goes through the platform shell with a
    // UTF-8 code page on Windows so Chinese output stays readable.
    // argv 原样启动；shell 形态经平台 shell 执行，Windows 下先切 UTF-8 代码页，中文输出才不乱码。
    private List<String> commandLine(Launch launch) {
        if ("argv".equals(launch.mode())) {
            return launch.argv();
        }
        if (isWindows()) {
            return Arrays.asList("cmd.exe", "/d", "/s", "/c", "chcp 65001>nul & " + launch.command());
        }
        return Arrays.asList("/bin/sh", "-c", launch.command());
    }

    private boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    private String render(byte[] bytes) {
        if (bytes.length == 0) {
            return "";
        }
        return FileText.decode(bytes).text().stripTrailing();
    }

    private String truncate(String output) {
        if (output.length() <= MAX_OUTPUT_CHARS) {
            return output;
        }
        int tailChars = MAX_OUTPUT_CHARS - HEAD_CHARS;
        String head = output.substring(0, HEAD_CHARS);
        String tail = output.substring(output.length() - tailChars);
        String omitted = output.substring(HEAD_CHARS, output.length() - tailChars);
        int omittedLines = FileText.splitLines(omitted).size();
        int totalLines = FileText.splitLines(output).size();
        return head + "\n...（中间省略 " + omittedLines + " 行，共 " + totalLines + " 行）...\n" + tail;
    }

    private static String text(JsonObject object, String name) {
        if (object == null || !object.has(name) || object.get(name).isJsonNull()) {
            return "";
        }
        try {
            return object.get(name).getAsString();
        } catch (RuntimeException error) {
            return "";
        }
    }

    private static List<String> strings(JsonElement element) {
        if (element == null || element.isJsonNull() || !element.isJsonArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) {
            if (item != null && item.isJsonPrimitive()) {
                values.add(item.getAsString());
            }
        }
        return values;
    }

    // Approved verification profiles, read from the settings page. Parsing is
    // defensive: an invalid entry must not disable running commands.
    // 从设置页读取已批准的验证档案；解析是防御性的：一条非法条目不应导致无法运行命令。
    static final class VerificationProfiles {

        record Profile(String profileId, String executable, List<String> args, String label) {
        }

        static List<Profile> configured() {
            String json;
            try {
                json = com.workreport.plugin.settings.ReportSettingsState.getInstance().verificationProfilesJson;
            } catch (RuntimeException error) {
                return List.of();
            }
            return parse(json);
        }

        static List<Profile> parse(String json) {
            if (json == null || json.isBlank()) {
                return List.of();
            }
            JsonElement root;
            try {
                root = JsonParser.parseString(json);
            } catch (RuntimeException error) {
                return List.of();
            }
            if (!root.isJsonArray()) {
                return List.of();
            }
            List<Profile> profiles = new ArrayList<>();
            for (JsonElement item : root.getAsJsonArray()) {
                if (!item.isJsonObject()) {
                    continue;
                }
                JsonObject object = item.getAsJsonObject();
                String id = text(object, "profileId");
                String executable = text(object, "executable");
                if (id.isBlank() || executable.isBlank()) {
                    continue;
                }
                profiles.add(new Profile(id, executable, strings(object.get("args")), text(object, "label")));
            }
            return profiles;
        }

        // Exact identity only: same executable base name and the same arguments in
        // the same order. A prefix match would let a wrapper script borrow an
        // approved profile's authority.
        // 只认精确身份：可执行文件基名相同、参数逐项一致。前缀匹配会让包装脚本
        // 借用已批准档案的权限。
        static Profile match(List<Profile> profiles, String executable, List<String> argv) {
            String name = baseName(executable);
            for (Profile profile : profiles) {
                if (!name.equalsIgnoreCase(baseName(profile.executable()))) {
                    continue;
                }
                List<String> expected = new ArrayList<>();
                expected.add(baseName(profile.executable()));
                expected.addAll(profile.args());
                if (expected.size() == argv.size() && sameArguments(expected, argv)) {
                    return profile;
                }
            }
            return null;
        }

        private static boolean sameArguments(List<String> expected, List<String> actual) {
            for (int index = 0; index < expected.size(); index++) {
                String left = index == 0 ? baseName(expected.get(0)) : expected.get(index);
                String right = index == 0 ? baseName(actual.get(0)) : actual.get(index);
                if (!left.equals(right)) {
                    return false;
                }
            }
            return true;
        }

        private static String baseName(String value) {
            String text = value == null ? "" : value.trim().replace('\\', '/');
            int slash = text.lastIndexOf('/');
            String name = slash < 0 ? text : text.substring(slash + 1);
            if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".exe") && name.length() > 4) {
                return name.substring(0, name.length() - 4);
            }
            return name;
        }
    }
}
