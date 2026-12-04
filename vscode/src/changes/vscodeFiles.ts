import * as vscode from "vscode";
import { promises as fs } from "fs";
import { dirname } from "path";
import { Captured, FileAdapter, versionState } from "./executor";
import { SafeFiles, SafePath } from "./files";
import { FileVersion } from "./journal";
import { ChangeError, sameContent } from "./model";
import { decodeText } from "./text";

export interface DocumentTicket { document?: vscode.TextDocument; version?: number }
const pathKey = (path: string): string => process.platform === "win32" ? path.toLowerCase() : path;

export class VscodeFiles implements FileAdapter<DocumentTicket> {
  constructor(private readonly files: SafeFiles) {}
  private document(path: SafePath): vscode.TextDocument | undefined {
    return vscode.workspace.textDocuments.find(doc => doc.uri.scheme === "file" && pathKey(doc.uri.fsPath) === pathKey(path.absolute));
  }
  async capture(path: SafePath): Promise<DocumentTicket> {
    const document = this.document(path);
    if (document?.isDirty) { throw new ChangeError("DIRTY_DOCUMENT", "目标文件有未保存修改，请保存后重新读取。"); }
    return { document, version: document?.version };
  }
  async check(path: SafePath, ticket: DocumentTicket): Promise<void> {
    const document = this.document(path);
    if (document?.isDirty) { throw new ChangeError("DIRTY_DOCUMENT", "目标文件有未保存修改，请保存后重新读取。"); }
    if (document !== ticket.document || document?.version !== ticket.version) {
      throw new ChangeError("FILE_CHANGED", "编辑器文档版本已变化，请重新读取。");
    }
  }
  async commit(file: Captured<DocumentTicket>, after: FileVersion, checkCancelled: () => void): Promise<void> {
    checkCancelled();
    await this.files.resolve(file.path.path);
    if (after.bytes !== null) { await vscode.workspace.fs.createDirectory(vscode.Uri.file(dirname(file.path.absolute))); }
    // 建目录、持久化快照都可能让出事件循环，最后再核对一次磁盘和文档。
    const current = await this.files.read(file.path.path);
    if (!sameContent(versionState(current), versionState(file.version))) {
      throw new ChangeError("FILE_CHANGED", "提交前文件已变化。");
    }
    await this.check(file.path, file.document);
    checkCancelled();
    const uri = vscode.Uri.file(file.path.absolute);
    if (after.bytes === null) {
      if (file.version.bytes !== null) { await vscode.workspace.fs.delete(uri, { recursive: false, useTrash: false }); }
    } else {
      await vscode.workspace.fs.writeFile(uri, after.bytes);
      if (process.platform !== "win32" && after.attributes?.mode !== undefined) {
        await fs.chmod(file.path.absolute, Number(after.attributes.mode));
      } else if (process.platform === "win32" && after.attributes?.readonly === "true") {
        await fs.chmod(file.path.absolute, 0o444);
      }
    }
  }
  async checkAfter(file: Captured<DocumentTicket>, after: FileVersion): Promise<void> {
    const text = after.bytes === null ? undefined : decodeText(after.bytes).text;
    // workspace.fs 的文档刷新是异步的；只观察，不保存或覆盖编辑器缓冲区。
    for (let attempt = 0; attempt < 25; attempt++) {
      const document = this.document(file.path);
      if (document?.isDirty) { throw new ChangeError("DOCUMENT_CHANGED", "提交期间发生未保存编辑，磁盘记录保留供核对。"); }
      if (!document || text === undefined || document.getText() === text) { return; }
      if (document !== file.document.document || document.version !== file.document.version) {
        throw new ChangeError("DOCUMENT_CHANGED", "提交后文档与目标内容不一致。");
      }
      await new Promise(resolve => setTimeout(resolve, 20));
    }
    throw new ChangeError("DOCUMENT_CHANGED", "编辑器尚未同步磁盘内容，请核对变更。");
  }
}
