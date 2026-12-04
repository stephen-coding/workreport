// Diff confirmation for edit tools: show a native diff editor, then ask to apply.
// 编辑工具的 diff 确认：用原生 diff 编辑器展示，再询问是否应用。

import { randomUUID } from "crypto";
import * as vscode from "vscode";
import { t } from "./strings";
const snapshots = new Map<string, string>();
let registered = false;

function snapshot(side: string, label: string, content: string): vscode.Uri {
  if (!registered) {
    registered = true;
    vscode.workspace.registerTextDocumentContentProvider("agent-preview", {
      provideTextDocumentContent: (uri) => snapshots.get(uri.toString()) ?? "",
    });
    vscode.workspace.onDidCloseTextDocument((document) => snapshots.delete(document.uri.toString()));
  }
  const uri = vscode.Uri.from({ scheme: "agent-preview", path: `/${randomUUID()}/${label}`, query: side });
  snapshots.set(uri.toString(), content);
  return uri;
}

export async function confirmEdit(label: string, before: string, after: string, signal?: AbortSignal): Promise<boolean> {
  if (signal?.aborted) { return false; }
  await showDiff(t("diff.previewTitle", label), t("diff.before"), before, t("diff.after"), after);
  return confirmAction(t("confirm.edit", label), signal);
}

// Read-only side-by-side view used by the change panel; no snapshots are left behind.
// 变更面板的只读对比：关闭标签即丢弃临时内容。
export async function showDiff(title: string, leftLabel: string, left: string,
  rightLabel: string, right: string): Promise<void> {
  const leftUri = snapshot("before", leftLabel, left);
  const rightUri = snapshot("after", rightLabel, right);
  await vscode.commands.executeCommand("vscode.diff", leftUri, rightUri, title);
}

export function confirmAction(message: string, signal?: AbortSignal): Promise<boolean> {
  if (signal?.aborted) { return Promise.resolve(false); }
  return new Promise((resolve) => {
    const picker = vscode.window.createQuickPick();
    // Compare items by position: the labels are localized, so they cannot be used as keys.
    // 按下标判断选项：标签会随界面语言变，不能当键用。
    const denyLabel = t("confirm.deny");
    const allowLabel = t("confirm.allow");
    picker.title = t("confirm.title");
    picker.placeholder = message;
    picker.items = [{ label: denyLabel, detail: message }, { label: allowLabel, detail: message }];
    picker.ignoreFocusOut = true;
    let settled = false;
    const finish = (approved: boolean): void => {
      if (settled) { return; }
      settled = true;
      signal?.removeEventListener("abort", cancel);
      picker.dispose();
      resolve(approved && !signal?.aborted);
    };
    const cancel = (): void => finish(false);
    picker.onDidAccept(() => finish(picker.selectedItems[0]?.label === allowLabel));
    picker.onDidHide(cancel);
    signal?.addEventListener("abort", cancel, { once: true });
    picker.show();
    if (signal?.aborted) { cancel(); }
  });
}
