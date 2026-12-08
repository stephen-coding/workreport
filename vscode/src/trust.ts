// Host authority over "may this project run code?", for VS Code.
//
// VS Code owns workspace trust, so the extension never invents a second answer:
// it reports `workspace.isTrusted` and bumps a monotonic epoch whenever that
// answer changes. A restricted workspace keeps chat history and safe reading,
// but nothing that launches a process or reads project assets.
// VS Code 自己掌握工作区信任，扩展不另造一套答案：上报 workspace.isTrusted，
// 并在结论变化时递增 epoch。受限工作区保留历史与安全阅读，但任何启动进程或
// 读取项目资产的动作都不会执行。
import * as vscode from "vscode";

export const TRUST_CAPABILITY = "workspace-trust-v1";

export const TRUSTED = "trusted";
export const RESTRICTED = "restricted";

// Sent verbatim as RPC parameters, hence the index signature.
// 该结构原样作为 RPC 参数发送，因此带索引签名。
export interface TrustPayload {
  [key: string]: unknown;
  state: string;
  epoch: number;
  root: string;
  source: string;
}

const EPOCH_KEY = "agentCoder.trustEpoch";
const LAST_KEY = "agentCoder.trustLast";

export class WorkspaceTrustState {
  private epoch: number;
  private last: string;

  constructor(private readonly context: vscode.ExtensionContext) {
    this.epoch = context.globalState.get<number>(EPOCH_KEY, 0);
    this.last = context.globalState.get<string>(LAST_KEY, "");
  }

  // The first workspace folder identifies the project; a multi-root switch is a
  // new authority scope, not a continuation of the old one.
  // 第一个工作区目录代表项目；多根工作区切换是新的授权范围，不是旧的延续。
  root(): string {
    const folder = vscode.workspace.workspaceFolders?.[0];
    return (folder?.uri.fsPath ?? "").replace(/\\/g, "/");
  }

  get isTrusted(): boolean {
    return vscode.workspace.isTrusted;
  }

  // Effective trust plus its epoch; the Core stores the epoch with every task.
  // 生效状态与 epoch；Core 会把 epoch 记到每个任务上。
  payload(): TrustPayload {
    const state = vscode.workspace.isTrusted ? TRUSTED : RESTRICTED;
    const root = this.root();
    const key = `${state}@${root}`;
    if (key !== this.last) {
      this.epoch += 1;
      this.last = key;
      void this.context.globalState.update(EPOCH_KEY, this.epoch);
      void this.context.globalState.update(LAST_KEY, key);
    }
    return { state, epoch: this.epoch, root, source: "platform" };
  }
}

// The Core refuses to start a task in a restricted workspace, so the offer has to
// appear where the failure happened rather than in a settings page that cannot
// grant trust.
// 受限工作区里 Core 拒绝启动任务，因此授权入口出现在失败发生的位置，
// 而不是一个无法授予信任的设置页。
export async function offerTrust(): Promise<void> {
  const choice = await vscode.window.showWarningMessage(
    "当前工作区处于受限模式：Agent 不会运行命令，也不会读取项目资产。",
    "管理信任",
  );
  if (choice) {
    await vscode.commands.executeCommand("workbench.trust.manage").then(undefined, () => undefined);
  }
}
