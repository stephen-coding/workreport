import { TextDecoder } from "util";
import * as iconv from "iconv-lite";
import { ChangeError, MAX_SNAPSHOT_BYTES } from "./model";

export interface DecodedText {
  text: string;
  charset: "UTF-8" | "UTF-16LE" | "UTF-16BE" | "GBK";
  bom: string;
}

export function decodeText(bytes: Buffer): DecodedText {
  if (bytes.length > MAX_SNAPSHOT_BYTES) { throw new ChangeError("SNAPSHOT_TOO_LARGE", "文件超过 4 MiB。"); }
  let charset: DecodedText["charset"] = "UTF-8", bom = "", text: string;
  const head = bytes.subarray(0, 3).toString("hex");
  if (head === "efbbbf") { bom = "efbbbf"; }
  else if (head.startsWith("fffe")) { charset = "UTF-16LE"; bom = "fffe"; }
  else if (head.startsWith("feff")) { charset = "UTF-16BE"; bom = "feff"; }
  const body = bytes.subarray(bom.length / 2);
  try { text = new TextDecoder(charset, { fatal: true, ignoreBOM: true }).decode(body); }
  catch {
    if (bom) { throw new ChangeError("UNSUPPORTED_ENCODING", "带 BOM 文件不能无损解码。"); }
    charset = "GBK"; text = iconv.decode(body, "gbk");
  }
  if (/[\u0000-\u0008\u000b\u000e-\u001f]/u.test(text)) {
    throw new ChangeError("BINARY_FILE", "不支持对二进制内容使用文本编辑工具。");
  }
  const decoded = { text, charset, bom };
  if (!encodeText(text, decoded).equals(bytes)) {
    throw new ChangeError("UNSUPPORTED_ENCODING", "文件不能无损解码，拒绝修改。");
  }
  return decoded;
}

export function encodeText(text: string, original?: Pick<DecodedText, "charset" | "bom">): Buffer {
  if (/[\u0000-\u0008\u000b\u000e-\u001f]/u.test(text)) {
    throw new ChangeError("BINARY_FILE", "不支持对二进制内容使用文本编辑工具。");
  }
  const charset = original?.charset ?? "UTF-8", bom = original?.bom ?? "";
  let body: Buffer;
  if (charset === "GBK") { body = iconv.encode(text, "gbk"); }
  else if (charset === "UTF-16BE") { body = Buffer.from(text, "utf16le").swap16(); }
  else { body = Buffer.from(text, charset === "UTF-16LE" ? "utf16le" : "utf8"); }
  let roundtrip: string;
  try { roundtrip = charset === "GBK" ? iconv.decode(body, "gbk") : new TextDecoder(charset, { fatal: true, ignoreBOM: true }).decode(body); }
  catch { throw new ChangeError("UNENCODABLE_TEXT", "目标文本不能用原编码无损保存。"); }
  if (roundtrip !== text) { throw new ChangeError("UNENCODABLE_TEXT", "目标文本不能用原编码无损保存。"); }
  const result = Buffer.concat([Buffer.from(bom, "hex"), body]);
  if (result.length > MAX_SNAPSHOT_BYTES) { throw new ChangeError("SNAPSHOT_TOO_LARGE", "编码后的文件超过 4 MiB。"); }
  return result;
}
