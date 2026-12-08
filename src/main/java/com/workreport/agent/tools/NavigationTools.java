package com.workreport.agent.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.PsiReference;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.util.Processor;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.concurrency.CancellablePromise;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

// code_navigation: answer symbol questions from the IDE's own index.
//
// The IDE owns the index, so this is a *report*, never a guess: an unsupported
// language, a still-building index or a blown time budget all come back as an
// explicit status that tells the model to fall back to read_file/search_code.
// Positions on the wire are one-based lines and zero-based UTF-16 columns; Java
// string offsets are already UTF-16, so the adapter does no re-encoding.
// code_navigation：用 IDE 自己的索引回答符号问题。
// 索引在 IDE 侧，因此这里只做「报告」而绝不猜测：语言不支持、索引未就绪、
// 超出时间预算都返回明确状态，让模型改用 read_file/search_code。
// 线上坐标是 1 起始行与 0 起始 UTF-16 列；Java 字符串下标本身就是 UTF-16，无需换编码。
// The plugin depends on the platform and language modules only, never the Java plugin, so
// outline kinds come from PSI element types rather than Java-specific interfaces.
// 插件只依赖 platform 与 lang 模块，不依赖 Java 插件，因此大纲种类取自 PSI 元素类型，
// 而不使用 Java 专属接口。
public final class NavigationTools {

    private static final Logger LOG = Logger.getInstance(NavigationTools.class);

    private static final int MAX_RESULTS = 200;
    private static final int DEFAULT_RESULTS = 50;
    private static final int DEFAULT_TIMEOUT_SEC = 2;
    private static final int MAX_TIMEOUT_SEC = 10;
    // Guards the tree walk: a generated file can hold thousands of declarations.
    // 限制树遍历规模：生成代码里可能有上万个声明。
    private static final int MAX_VISITED = 20000;

    private final Project project;
    private final FileTools fileTools;

    public NavigationTools(Project project, FileTools fileTools) {
        this.project = project;
        this.fileTools = fileTools;
    }

    public ToolResult navigate(@NotNull JsonObject args) {
        String operation = text(args, "operation").trim();
        String rawPath = text(args, "path").trim();
        if (operation.isEmpty()) {
            return ToolResult.fail("缺少参数 operation");
        }
        if (rawPath.isEmpty()) {
            return ToolResult.fail("缺少参数 path");
        }
        if (DumbService.getInstance(project).isDumb()) {
            // Symbol answers computed during indexing are incomplete, not wrong.
            // 索引构建期间算出的符号结果是残缺的，不是错的。
            return ok(payload("indexing", List.of(), false, "索引正在构建，请改用 read_file/search_code。"));
        }
        VirtualFile file = resolve(rawPath);
        if (file == null || !file.isValid()) {
            return ok(payload("error", List.of(), false, "找不到文件：" + rawPath));
        }
        int maxResults = clamp(intOf(args, "max_results", DEFAULT_RESULTS), 1, MAX_RESULTS);
        long timeoutMs = clamp(intOf(args, "timeout_sec", DEFAULT_TIMEOUT_SEC), 1, MAX_TIMEOUT_SEC) * 1000L;
        try {
            return switch (operation) {
                case "document_symbols" -> symbols(file, maxResults, timeoutMs);
                case "definitions" -> definitions(file, args, maxResults, timeoutMs);
                case "references" -> references(file, args, maxResults, timeoutMs);
                default -> ToolResult.fail("不支持的 operation：" + operation);
            };
        } catch (ProcessCanceledException cancelled) {
            return ok(payload("timeout", List.of(), true, "符号查询超出时间预算，请改用 read_file/search_code。"));
        } catch (RuntimeException error) {
            LOG.warn("code_navigation failed: " + operation, error);
            return ok(payload("error", List.of(), false, "符号查询失败：" + error.getMessage()));
        }
    }

    // ------------------------------------------------------------- operations

    private ToolResult symbols(VirtualFile file, int maxResults, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        List<Item> items = new ArrayList<>();
        boolean[] truncated = {false};
        int[] visited = {0};
        underReadAction(() -> {
            PsiFile psiFile = PsiManager.getInstance(project).findFile(file);
            if (psiFile == null) {
                return null;
            }
            collect(psiFile, psiFile, items, maxResults, deadline, truncated, visited);
            return null;
        }, timeoutMs);
        return ok(payload("ok", items, truncated[0], ""));
    }

    private ToolResult definitions(VirtualFile file, JsonObject args, int maxResults, long timeoutMs) {
        List<Item> items = new ArrayList<>();
        boolean[] truncated = {false};
        String[] problem = {""};
        underReadAction(() -> {
            PsiFile psiFile = PsiManager.getInstance(project).findFile(file);
            PsiElement leaf = leafAt(psiFile, args);
            if (leaf == null) {
                problem[0] = "无法定位到该位置。";
                return null;
            }
            PsiElement target = resolveTarget(leaf);
            if (target == null) {
                problem[0] = "该位置没有可解析的符号。";
                return null;
            }
            items.add(itemFor(target, psiFile));
            return null;
        }, timeoutMs);
        if (!problem[0].isEmpty()) {
            // A resolvable-looking position without a target is a fact, not an error:
            // report ok with an empty list and let the model decide.
            // 位置存在但解析不出符号是事实而非错误：返回 ok 与空列表，让模型自行判断。
            return ok(payload("ok", List.of(), false, problem[0]));
        }
        return ok(payload("ok", items, truncated[0], ""));
    }

    private ToolResult references(VirtualFile file, JsonObject args, int maxResults, long timeoutMs) {
        List<Item> items = new ArrayList<>();
        boolean[] truncated = {false};
        String[] problem = {""};
        underReadAction(() -> {
            PsiFile psiFile = PsiManager.getInstance(project).findFile(file);
            PsiElement leaf = leafAt(psiFile, args);
            PsiElement searchable = leaf == null ? null : searchableOf(leaf);
            if (searchable == null) {
                problem[0] = "该位置没有可搜索的符号。";
                return null;
            }
            PsiFile owner = psiFile;
            Processor<PsiReference> collector = reference -> {
                PsiElement hit = reference.getElement();
                if (hit == null || !hit.isValid()) {
                    return true;
                }
                items.add(itemFor(hit, owner));
                if (items.size() >= maxResults) {
                    truncated[0] = true;
                    return false;
                }
                return true;
            };
            try {
                ReferencesSearch.search(searchable, GlobalSearchScope.projectScope(project), false)
                        .forEach(collector);
            } catch (ProcessCanceledException cancelled) {
                throw cancelled;
            } catch (RuntimeException error) {
                LOG.debug("references search failed", error);
            }
            return null;
        }, timeoutMs);
        if (!problem[0].isEmpty()) {
            return ok(payload("ok", List.of(), false, problem[0]));
        }
        return ok(payload("ok", items, truncated[0], ""));
    }

    // ----------------------------------------------------------------- psi

    // A position inside a token usually belongs to the identifier, so the
    // reference lives one or two parents up rather than on the leaf itself.
    // 位置通常落在标识符 token 上，引用在其上两层的父节点而不是叶子本身。
    @Nullable
    private static PsiReference referenceOf(@Nullable PsiElement leaf) {
        PsiElement current = leaf;
        for (int depth = 0; current != null && depth < 3; depth++) {
            PsiReference reference = current.getReference();
            if (reference != null) {
                return reference;
            }
            current = current.getParent();
        }
        return null;
    }

    @Nullable
    private static PsiElement resolveTarget(@Nullable PsiElement leaf) {
        PsiReference reference = referenceOf(leaf);
        if (reference != null) {
            PsiElement resolved = reference.resolve();
            if (resolved != null) {
                return resolved;
            }
        }
        // No reference: the position may already be the declaration itself.
        // 没有引用时，该位置可能本身就是声明。
        PsiElement named = namedParent(leaf);
        return named;
    }

    @Nullable
    private static PsiElement searchableOf(@Nullable PsiElement leaf) {
        PsiElement named = namedParent(leaf);
        if (named != null) {
            return named;
        }
        PsiReference reference = referenceOf(leaf);
        return reference == null ? null : reference.resolve();
    }

    @Nullable
    private static PsiElement namedParent(@Nullable PsiElement leaf) {
        PsiElement current = leaf;
        for (int depth = 0; current != null && depth < 4; depth++) {
            if (current instanceof PsiNamedElement) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    @Nullable
    private PsiElement leafAt(@Nullable PsiFile psiFile, JsonObject args) {
        if (psiFile == null) {
            return null;
        }
        int line = clamp(intOf(args, "line", 1), 1, Integer.MAX_VALUE);
        int column = clamp(intOf(args, "column", 0), 0, Integer.MAX_VALUE);
        var document = PsiDocumentManager.getInstance(project).getDocument(psiFile);
        if (document == null) {
            return null;
        }
        int lineCount = document.getLineCount();
        if (line > lineCount) {
            return null;
        }
        int start = document.getLineStartOffset(line - 1);
        int offset = Math.min(start + column, document.getLineEndOffset(line - 1));
        return psiFile.findElementAt(offset);
    }

    private void collect(PsiElement element, PsiFile owner, List<Item> items, int maxResults,
                         long deadline, boolean[] truncated, int[] visited) {
        if (items.size() >= maxResults) {
            truncated[0] = true;
            return;
        }
        if (++visited[0] > MAX_VISITED) {
            truncated[0] = true;
            return;
        }
        if (System.nanoTime() > deadline) {
            throw new ProcessCanceledException();
        }
        if (isDeclaration(element)) {
            items.add(itemFor(element, owner));
        }
        for (PsiElement child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            collect(child, owner, items, maxResults, deadline, truncated, visited);
            if (items.size() >= maxResults || visited[0] > MAX_VISITED) {
                truncated[0] = true;
                return;
            }
        }
    }

    // A named element whose reference resolves elsewhere is a usage, not a definition.
    // 具名元素如果引用指向别处，它就是使用而非定义。
    private static boolean isDeclaration(PsiElement element) {
        if (!(element instanceof PsiNamedElement named)) {
            return false;
        }
        String name = named.getName();
        if (name == null || name.isBlank()) {
            return false;
        }
        PsiReference reference = element.getReference();
        if (reference == null) {
            return true;
        }
        PsiElement resolved = reference.resolve();
        return resolved == null || resolved.equals(element);
    }

    private Item itemFor(PsiElement element, PsiFile owner) {
        TextRange range = element.getTextRange();
        PsiFile file = element.getContainingFile() == null ? owner : element.getContainingFile();
        int start = range == null ? 0 : range.getStartOffset();
        int end = range == null ? 0 : range.getEndOffset();
        int[] from = position(file, start);
        int[] to = position(file, end);
        return new Item(pathOf(file), from[0], from[1], to[0], to[1], kindOf(element),
                signature(file, start));
    }

    // The first line of the declaration is its signature: no language-specific API can
    // be used, and the text is what the reader would see anyway.
    // 声明的首行就是它的签名：不能用语言专属 API，而且文本本身就是读者看到的内容。
    private String signature(@Nullable PsiFile file, int start) {
        if (file == null || start < 0) {
            return "";
        }
        var document = PsiDocumentManager.getInstance(project).getDocument(file);
        if (document == null || start >= document.getTextLength()) {
            return "";
        }
        int end = Math.min(document.getTextLength(), start + 240);
        String raw = document.getText(new TextRange(start, end));
        String flat = raw.replaceAll("\\s+", " ").trim();
        int brace = flat.indexOf('{');
        if (brace > 0) {
            flat = flat.substring(0, brace).trim();
        }
        return flat.length() > 160 ? flat.substring(0, 160) + "..." : flat;
    }

    private int[] position(@Nullable PsiFile file, int offset) {
        if (file == null) {
            return new int[]{1, 0};
        }
        var document = PsiDocumentManager.getInstance(project).getDocument(file);
        if (document == null || offset < 0 || offset > document.getTextLength()) {
            return new int[]{1, 0};
        }
        int line = document.getLineNumber(offset);
        return new int[]{line + 1, offset - document.getLineStartOffset(line)};
    }

    private String pathOf(@Nullable PsiFile file) {
        if (file == null) {
            return "";
        }
        VirtualFile virtual = file.getVirtualFile();
        if (virtual == null) {
            return "";
        }
        String base = project.getBasePath();
        String path = virtual.getPath();
        if (base != null && path.startsWith(base)) {
            return path.substring(base.length()).replace('\\', '/').replaceFirst("^/", "");
        }
        return path.replace('\\', '/');
    }

    // Element types are language-defined token names; matching the common words keeps the
    // outline useful without linking against any language plugin.
    // 元素类型是各语言定义的 token 名；匹配常见词就能让大纲有用，而无需链接语言插件。
    private static String kindOf(PsiElement element) {
        var node = element.getNode();
        String type = node == null ? "" : node.getElementType().toString().toLowerCase(Locale.ROOT);
        if (type.contains("interface")) {
            return "interface";
        }
        if (type.contains("class") || type.contains("record") || type.contains("enum")
                || type.contains("object") || type.contains("struct")) {
            return "class";
        }
        if (type.contains("method") || type.contains("function") || type.contains("constructor")) {
            return "method";
        }
        if (type.contains("field") || type.contains("property")) {
            return "field";
        }
        if (type.contains("parameter")) {
            return "parameter";
        }
        if (type.contains("variable") || type.contains("local")) {
            return "variable";
        }
        return "symbol";
    }

    // ------------------------------------------------------------- plumbing

    // One bounded read action: the time budget is enforced by the caller's wait, so a
    // pathological file cannot park the tool thread. The platform only exposes a
    // no-timeout synchronous run, so the future is awaited with a deadline instead.
    // 单次有界读操作：超时由调用方的等待控制，异常文件无法长期占住工具线程；
    // 平台只提供无超时的同步执行，因此改用带截止时间的 future 等待。
    private <T> T underReadAction(Callable<T> body, long timeoutMs) {
        CancellablePromise<T> promise = ReadAction.nonBlocking(body)
                .expireWith(project)
                .submit(AppExecutorUtil.getAppExecutorService());
        try {
            return promise.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            promise.cancel();
            throw new ProcessCanceledException();
        } catch (InterruptedException interrupted) {
            promise.cancel();
            Thread.currentThread().interrupt();
            throw new ProcessCanceledException();
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof ProcessCanceledException cancelled) {
                throw cancelled;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error fatal) {
                throw fatal;
            }
            throw new RuntimeException(cause);
        }
    }

    @Nullable
    private VirtualFile resolve(String path) {
        Path resolved = fileTools.resolve(path);
        if (resolved == null) {
            return null;
        }
        if (!Files.isRegularFile(resolved)) {
            return null;
        }
        return LocalFileSystem.getInstance().findFileByPath(resolved.toString().replace('\\', '/'));
    }

    private static ToolResult ok(String json) {
        return ToolResult.ok(json);
    }

    private static String payload(String status, List<Item> items, boolean truncated, String reason) {
        JsonObject root = new JsonObject();
        root.addProperty("status", status);
        JsonArray array = new JsonArray();
        for (Item item : items) {
            JsonObject row = new JsonObject();
            row.addProperty("path", item.path);
            row.addProperty("line", item.line);
            row.addProperty("column", item.column);
            row.addProperty("endLine", item.endLine);
            row.addProperty("endColumn", item.endColumn);
            row.addProperty("kind", item.kind);
            row.addProperty("signature", item.signature);
            array.add(row);
        }
        root.add("items", array);
        root.addProperty("truncated", truncated);
        if (reason != null && !reason.isEmpty()) {
            root.addProperty("reason", reason);
        }
        return root.toString();
    }

    private static String text(@Nullable JsonObject object, String name) {
        if (object == null || !object.has(name) || object.get(name).isJsonNull()) {
            return "";
        }
        try {
            return object.get(name).getAsString();
        } catch (RuntimeException error) {
            return "";
        }
    }

    private static int intOf(@Nullable JsonObject object, String name, int fallback) {
        if (object == null || !object.has(name) || object.get(name).isJsonNull()) {
            return fallback;
        }
        try {
            return object.get(name).getAsInt();
        } catch (RuntimeException error) {
            return fallback;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private record Item(String path, int line, int column, int endLine, int endColumn,
                        String kind, String signature) {
    }
}
