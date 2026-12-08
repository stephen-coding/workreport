// Reports *which* workspace files changed to the Core, never their content.
//
// The Core keeps its own index current from these hints: an ignore file means the
// policy changed, any other path means earlier verification evidence is stale.
// Events are debounced, deduplicated and dropped when nothing can receive them —
// the next index refresh reconciles whatever was missed, so a hint is never a fact.
// 只向 Core 报告「哪些文件变了」，绝不传内容。
// Core 用这些提示保持索引最新：忽略文件变更意味着策略变化，其他路径意味着先前的
// 验证证据已过期。事件去抖、去重，且在没有接收方时直接丢弃——下次索引刷新会自行
// 对账，提示本身从不被当成事实。
import * as vscode from "vscode";
import { relative, sep } from "path";

const DEBOUNCE_MS = 400;

// Directories whose churn says nothing about project sources.
// 这些目录的变化与项目源码无关。
const IGNORED = new Set([
  ".git", ".idea", ".vscode", ".gradle", ".venv", ".tox", "node_modules",
  "target", "build", "out", "dist", "__pycache__", ".mypy_cache", ".pytest_cache", ".ruff_cache",
]);

type Send = (method: string, params: Record<string, unknown>) => void;

export class WorkspaceMonitor implements vscode.Disposable {
  private readonly watcher: vscode.FileSystemWatcher;
  private readonly pending = new Set<string>();
  private timer?: ReturnType<typeof setTimeout>;
  private revision = 0;
  private disposed = false;

  constructor(
    private readonly root: string,
    private readonly send: Send,
    private readonly enabled: () => boolean,
  ) {
    this.watcher = vscode.workspace.createFileSystemWatcher("**/*");
    const record = (uri: vscode.Uri): void => this.record(uri);
    this.watcher.onDidCreate(record);
    this.watcher.onDidChange(record);
    this.watcher.onDidDelete(record);
  }

  private record(uri: vscode.Uri): void {
    if (this.disposed) { return; }
    // A restricted workspace has no index to keep fresh, and reporting paths from
    // it would hand the Core project metadata it is not allowed to read.
    // 受限工作区没有需要保持最新的索引，上报路径等于把不该读的元数据交给 Core。
    if (!this.enabled()) { return; }
    if (!this.root || uri.scheme !== "file") { return; }
    const path = relative(this.root, uri.fsPath);
    if (!path || path.startsWith("..") || path.split(sep).some(part => IGNORED.has(part))) {
      return;
    }
    this.pending.add(path.split(sep).join("/"));
    this.schedule();
  }

  private schedule(): void {
    // A build or a branch switch produces thousands of events; one batch per
    // pause keeps the notification channel calm.
    // 构建或切分支会瞬间产生上千个事件，按停顿合并成一批即可。
    if (this.timer) { return; }
    this.timer = setTimeout(() => {
      this.timer = undefined;
      this.flush();
    }, DEBOUNCE_MS);
  }

  private flush(): void {
    if (this.disposed || this.pending.size === 0) { return; }
    const batch = [...this.pending];
    this.pending.clear();
    const revision = ++this.revision;
    try {
      this.send("workspace/events", {
        revision,
        events: batch.map(path => ({ path, kind: "changed" })),
      });
    } catch {
      // Dropping is safe: the Core rescans on its next index refresh, and a stale
      // hint must never be replayed as if it were current.
      // 丢弃是安全的：Core 下次刷新索引会重新扫描，旧提示绝不能被当成现状重放。
    }
  }

  dispose(): void {
    this.disposed = true;
    if (this.timer) {
      clearTimeout(this.timer);
      this.timer = undefined;
    }
    this.pending.clear();
    this.watcher.dispose();
  }
}
