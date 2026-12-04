package com.workreport.agent.changes;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.workreport.agent.tools.FileText;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

import static com.workreport.agent.changes.ChangeModel.*;
import static org.junit.jupiter.api.Assertions.*;

class ChangeSafetyTest {
    @TempDir Path directory;
    private void error(String code, Executable work) { assertEquals(code, assertThrows(ChangeException.class, work).code); }
    private byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    @TestFactory List<DynamicTest> sharedEncodingContract() throws IOException {
        JsonObject fixture;
        try (var input = getClass().getResourceAsStream("/change-ledger-v1.json")) {
            assertNotNull(input); fixture = JsonParser.parseString(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
        List<DynamicTest> cases = new ArrayList<>();
        for (JsonElement value : fixture.getAsJsonArray("snapshots")) {
            JsonObject item = value.getAsJsonObject();
            if (item.get("hex").isJsonNull()) { continue; }
            cases.add(DynamicTest.dynamicTest(item.get("name").getAsString(), () -> {
                byte[] raw = HexFormat.of().parseHex(item.get("hex").getAsString());
                FileText.Decoded decoded = FileText.decodeForEdit(raw);
                assertEquals(item.get("charset").getAsString(), decoded.charsetName());
                assertEquals(item.get("bom").getAsString(), decoded.bomHex());
                assertArrayEquals(raw, FileText.encode(decoded.text(), decoded));
                String changed = decoded.text().replace("中", "文");
                assertEquals(changed, FileText.decodeForEdit(FileText.encode(changed, decoded)).text());
                if (decoded.text().contains("\r\n")) { assertTrue(changed.endsWith("\r\n")); }
            }));
        }
        return cases;
    }

    @Test void rejectsBinaryBrokenBomAndUnencodableCharacters() throws IOException {
        for (String hex : List.of("0061", "fffe00", "feffd800", "efbbbfff", "ff")) {
            assertThrows(IOException.class, () -> FileText.decodeForEdit(HexFormat.of().parseHex(hex)));
        }
        FileText.Decoded gbk = FileText.decodeForEdit(HexFormat.of().parseHex("d6d0cec4"));
        assertThrows(CharacterCodingException.class, () -> FileText.encode("😀", gbk));
        assertThrows(CharacterCodingException.class, () -> FileText.encode("\ud800", null));
        assertArrayEquals(bytes("新文件"), FileText.encode("新文件", null));
    }

    @Test void rejectsBinaryAndOversizedTextBeforeWriting() throws IOException {
        for (String text : List.of("\0", "hello\u0007", "\u000b", "\u001f")) {
            error("BINARY_FILE", () -> FileText.encodeForEdit(text, null));
        }
        error("SNAPSHOT_TOO_LARGE", () -> FileText.encodeForEdit("x".repeat(MAX_SNAPSHOT_BYTES + 1), null));
        assertArrayEquals(bytes("\t\n\r\f"), FileText.encodeForEdit("\t\n\r\f", null));
        assertEquals("\u001b[31m", FileText.decode(bytes("\u001b[31m")).text());
    }

    @Test void rejectsRedirectedRootEvenForMissingDescendants() throws Exception {
        Path root = Files.createDirectory(directory.resolve("project")), outside = Files.createDirectory(directory.resolve("outside"));
        SafeFiles files = new SafeFiles(root);
        Files.move(root, directory.resolve("original"));
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
            Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", root.toString(), outside.toString()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), output);
        } else { Files.createSymbolicLink(root, outside); }
        try { error("UNSAFE_PATH", () -> files.resolve("new/a")); }
        finally { Files.delete(root); }
    }

    @Test void rejectsEscapesDirectoriesDevicesAndRedirectedAncestors() throws Exception {
        Path root = Files.createDirectory(directory.resolve("project")), outside = Files.createDirectory(directory.resolve("outside"));
        Files.writeString(outside.resolve("secret"), "original");
        SafeFiles files = new SafeFiles(root);
        assertEquals("new/中文.txt", files.resolve("new/中文.txt").path());
        assertNull(files.read("new/中文.txt").bytes());
        Files.createDirectory(root.resolve("directory"));
        for (String path : List.of("../outside/secret", outside.toString(), ".", "directory", "a:stream", "NUL.txt", "name.", "name ")) {
            error("UNSAFE_PATH", () -> files.resolve(path));
        }
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        Path link = root.resolve("redirect");
        if (windows) {
            Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), outside.toString()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), output);
        } else { Files.createSymbolicLink(link, outside); }
        error("UNSAFE_PATH", () -> files.resolve("redirect/secret"));
        Files.createLink(root.resolve("hardlink"), outside.resolve("secret"));
        if (root.getFileSystem().supportedFileAttributeViews().contains("unix")) { error("UNSAFE_PATH", () -> files.read("hardlink")); }
        Files.writeString(root.resolve("ordinary"), "safe");
        assertArrayEquals(bytes("safe"), files.read("ordinary").bytes());
        assertEquals("original", Files.readString(outside.resolve("secret")));
        // Windows junction 必须只移除链接本身，避免临时目录清理遍历外部目录。
        Files.delete(link);
    }

    @Test void readVersionsIsolateTasksAndAgentsAndRejectExternalChanges() throws IOException {
        ReadVersions versions = new ReadVersions(); FileState before = snapshot(bytes("a")), after = snapshot(bytes("b"));
        error("READ_REQUIRED", () -> versions.check("task", "agent", "a", before, null));
        versions.remember("task", "agent", "a", before); versions.check("task", "agent", "a", before, null);
        error("READ_REQUIRED", () -> versions.check("task", "other-agent", "a", before, null));
        error("READ_REQUIRED", () -> versions.check("other-task", "agent", "a", before, null));
        error("FILE_CHANGED", () -> versions.check("task", "agent", "a", after, null));
        error("FILE_CHANGED", () -> versions.check("task", "agent", "a", snapshot(null), null));
        error("FILE_CHANGED", () -> versions.check("task", "agent", "a", before, "bad"));
        versions.check("other-task", "agent", "a", before, before.sha256);
        versions.remember("task", "agent", "a", after); versions.check("task", "agent", "a", after, null);
        versions.check("task", "agent", "new", snapshot(null), null);
        versions.forgetTask("task"); error("READ_REQUIRED", () -> versions.check("task", "agent", "a", after, null));
    }
}
