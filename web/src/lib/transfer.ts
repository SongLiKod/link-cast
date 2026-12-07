/**
 * 文件投屏互传（§6.6 / §9.4 FR-CTRL-03）
 * 文本帧 meta/ack/done/abort + 二进制分片（64KB），带 sha256 校验与背压节流。
 */
import { FILE_CHUNK_SIZE, decodeFileChunk, encodeFileChunk, type FileFrames } from "@linkcast/protocol";

export interface FileSendProgress {
  fileId: string;
  name: string;
  chunksSent: number;
  totalChunks: number;
  bytesSent: number;
  totalBytes: number;
}

export interface IncomingFileInfo {
  fileId: string;
  name: string;
  size: number;
  mime: string;
}

export type FileTransport = (label: string, data: string | ArrayBuffer) => boolean;

export interface FileTransferOptions {
  send: FileTransport;
  /** 背压：通道缓冲字节数（超阈值时等待） */
  bufferedAmount?: () => number;
  /** 背压阈值（默认 1MB；投屏零卡模式可降到 256KB） */
  maxBufferedBytes?: number;
  /** 每个分片后的让出时间（毫秒），避免文件把视频排队顶爆 */
  chunkDelayMs?: number;
  onSendProgress?: (p: FileSendProgress) => void;
  onFile?: (blob: Blob, info: IncomingFileInfo) => void;
  onReceiveProgress?: (p: FileSendProgress) => void;
  onAbort?: (fileId: string, reason: string) => void;
  onMeta?: (info: IncomingFileInfo, ack: (ok: boolean, reason?: string) => void) => void;
  /** 对端已接受文件头（开始正式传输） */
  onAccepted?: (fileId: string) => void;
  /** 对端已完整收到并校验通过 */
  onPeerReceived?: (fileId: string) => void;
  /** 对端已保存/下载 */
  onPeerDownloaded?: (fileId: string) => void;
  /** 对端提醒下载 */
  onRemind?: (fileId: string, name?: string) => void;
}

interface IncomingState {
  meta: FileFrames & { t: "meta" };
  chunks: Uint8Array[];
  received: number;
}

const ACK_TIMEOUT_MS = 60_000;
type AckResult = "ok" | "rejected" | "timeout" | "cancelled";

async function sha256Hex(buf: ArrayBuffer): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", buf);
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export class FileTransfer {
  private readonly incoming = new Map<string, IncomingState>();
  private readonly ackWaiters = new Map<string, { resolve: (result: AckResult) => void; timer: ReturnType<typeof setTimeout> }>();
  private readonly pending: Promise<void>[] = [];
  private readonly cancelReasons = new Map<string, string>();
  private activeFileId = "";
  private sending = false;

  constructor(private readonly opts: FileTransferOptions) {}

  get busy(): boolean {
    return this.sending;
  }

  /** 等待所有异步收尾（组装/校验/onFile）完成，测试与挂载卸载时使用 */
  async whenSettled(): Promise<void> {
    while (this.pending.length > 0) {
      const batch = this.pending.splice(0);
      await Promise.all(batch);
    }
  }

  /** 接收端：文件已完整收到并校验通过，通知发送端 */
  notifyReceived(fileId: string): boolean {
    return this.opts.send("file", JSON.stringify({ ch: "file", t: "received", fileId } satisfies FileFrames));
  }

  /** 接收端：已保存/下载，通知发送端 */
  notifyDownloaded(fileId: string): boolean {
    return this.opts.send("file", JSON.stringify({ ch: "file", t: "downloaded", fileId } satisfies FileFrames));
  }

  /** 发送端：提醒接收端下载 */
  remind(fileId: string, name?: string): boolean {
    return this.opts.send("file", JSON.stringify({ ch: "file", t: "remind", fileId, name } satisfies FileFrames));
  }

  /** 发送端：取消尚未完成/尚未被接受的发送 */
  cancel(fileId: string, reason = "发送方取消"): boolean {
    if (this.activeFileId !== fileId && !this.ackWaiters.has(fileId)) return false;
    this.cancelReasons.set(fileId, reason);
    const waiter = this.ackWaiters.get(fileId);
    if (waiter) {
      clearTimeout(waiter.timer);
      this.ackWaiters.delete(fileId);
      waiter.resolve("cancelled");
    }
    return true;
  }

  async send(file: File, fileIdInput?: string): Promise<string> {
    if (this.sending) throw new Error("已有文件正在传输");
    this.sending = true;
    const fileId = fileIdInput?.trim() || `f_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 8)}`;
    this.activeFileId = fileId;
    const totalChunks = Math.max(1, Math.ceil(file.size / FILE_CHUNK_SIZE));
    let dataStarted = false;
    try {
      let sha256: string | undefined;
      // 小文件计算校验和（大文件避免一次性读入内存）
      if (file.size <= 32 * 1024 * 1024 && crypto.subtle) {
        sha256 = await sha256Hex(await file.arrayBuffer());
      }
      const meta = {
        ch: "file",
        t: "meta",
        fileId,
        name: file.name,
        size: file.size,
        mime: file.type || "application/octet-stream",
        sha256,
        totalChunks,
      } satisfies FileFrames;

      const acked = new Promise<AckResult>((resolve) => {
        const timer = setTimeout(() => resolve("timeout"), ACK_TIMEOUT_MS);
        this.ackWaiters.set(fileId, { resolve, timer });
      });
      if (!this.opts.send("file", JSON.stringify(meta))) throw new Error("通道未就绪");
      const ack = await acked;
      if (ack === "cancelled") throw new Error(this.cancelReasons.get(fileId) ?? "发送方已取消");
      if (ack === "rejected") throw new Error("接收方拒绝接收");
      if (ack !== "ok") throw new Error("接收方未确认（可能未接受或不在线）");
      dataStarted = true;

      let sentBytes = 0;
      for (let i = 0; i < totalChunks; i++) {
        const cancelReason = this.cancelReasons.get(fileId);
        if (cancelReason) throw new Error(cancelReason);
        const start = i * FILE_CHUNK_SIZE;
        const slice = file.slice(start, Math.min(start + FILE_CHUNK_SIZE, file.size));
        const buf = await slice.arrayBuffer();
        // 背压：缓冲超过阈值等待排空（投屏时可调低，避免文件抢视频带宽）
        while ((this.opts.bufferedAmount?.() ?? 0) > (this.opts.maxBufferedBytes ?? 1024 * 1024)) {
          await new Promise((r) => setTimeout(r, 40));
        }
        if (!this.opts.send("file", encodeFileChunk(fileId, i, new Uint8Array(buf)))) {
          throw new Error("通道中断");
        }
        const chunkDelayMs = this.opts.chunkDelayMs ?? 0;
        if (chunkDelayMs > 0) await new Promise((r) => setTimeout(r, chunkDelayMs));
        sentBytes += buf.byteLength;
        this.opts.onSendProgress?.({
          fileId,
          name: file.name,
          chunksSent: i + 1,
          totalChunks,
          bytesSent: sentBytes,
          totalBytes: file.size,
        });
      }
      this.opts.send("file", JSON.stringify({ ch: "file", t: "done", fileId } satisfies FileFrames));
      return fileId;
    } catch (err) {
      const cancelReason = this.cancelReasons.get(fileId);
      const reason = cancelReason ?? (err as Error).message;
      // 对方还没接受时普通 reject/timeout 不发 abort；取消时发 abort，让观看端关掉接收弹窗
      if (dataStarted || cancelReason) {
        this.opts.send("file", JSON.stringify({ ch: "file", t: "abort", fileId, reason } satisfies FileFrames));
      }
      this.opts.onAbort?.(fileId, reason);
      throw new Error(reason);
    } finally {
      const waiter = this.ackWaiters.get(fileId);
      if (waiter) clearTimeout(waiter.timer);
      this.ackWaiters.delete(fileId);
      this.cancelReasons.delete(fileId);
      this.activeFileId = "";
      this.sending = false;
    }
  }

  /** 文本帧入口（ch === "file"） */
  handleText(raw: string): void {
    let frame: FileFrames | null = null;
    try {
      const parsed = JSON.parse(raw) as FileFrames;
      if (parsed.ch === "file") frame = parsed;
    } catch {
      return;
    }
    if (!frame) return;

    switch (frame.t) {
      case "meta": {
        const info: IncomingFileInfo = { fileId: frame.fileId, name: frame.name, size: frame.size, mime: frame.mime };
        this.opts.onMeta?.(info, (ok, reason) => {
          this.opts.send("file", JSON.stringify({ ch: "file", t: "meta_ack", fileId: frame.fileId, ok, reason } satisfies FileFrames));
          if (ok) this.incoming.set(frame.fileId, { meta: frame, chunks: [], received: 0 });
        });
        // 未注册 onMeta 时默认接受
        if (!this.opts.onMeta) {
          this.opts.send("file", JSON.stringify({ ch: "file", t: "meta_ack", fileId: frame.fileId, ok: true } satisfies FileFrames));
          this.incoming.set(frame.fileId, { meta: frame, chunks: [], received: 0 });
        }
        break;
      }
      case "meta_ack": {
        const waiter = this.ackWaiters.get(frame.fileId);
        if (waiter) {
          clearTimeout(waiter.timer);
          this.ackWaiters.delete(frame.fileId);
          if (frame.ok) this.opts.onAccepted?.(frame.fileId);
          waiter.resolve(frame.ok ? "ok" : "rejected");
        }
        break;
      }
      case "received": {
        this.opts.onPeerReceived?.(frame.fileId);
        break;
      }
      case "downloaded": {
        this.opts.onPeerDownloaded?.(frame.fileId);
        break;
      }
      case "remind": {
        this.opts.onRemind?.(frame.fileId, frame.name);
        break;
      }
      case "done": {
        const state = this.incoming.get(frame.fileId);
        if (!state) break;
        if (state.received < state.meta.totalChunks) {
          this.fail(frame.fileId, `分片缺失 ${state.received}/${state.meta.totalChunks}`);
          break;
        }
        this.pending.push(this.finish(state));
        break;
      }
      case "abort": {
        this.incoming.delete(frame.fileId);
        this.opts.onAbort?.(frame.fileId, frame.reason ?? "对端中止");
        break;
      }
    }
  }

  /** 二进制分片入口 */
  handleBinary(buf: ArrayBuffer): void {
    const decoded = decodeFileChunk(buf);
    if (!decoded) return;
    const state = this.incoming.get(decoded.fileId);
    if (!state) return;
    if (decoded.index !== state.received) {
      this.fail(decoded.fileId, `分片序号错乱（期望 ${state.received}，收到 ${decoded.index}）`);
      return;
    }
    state.chunks.push(decoded.data);
    state.received += 1;
    this.opts.onReceiveProgress?.({
      fileId: decoded.fileId,
      name: state.meta.name,
      chunksSent: state.received,
      totalChunks: state.meta.totalChunks,
      bytesSent: state.chunks.reduce((n, c) => n + c.byteLength, 0),
      totalBytes: state.meta.size,
    });
  }

  private async finish(state: IncomingState): Promise<void> {
    const { meta } = state;
    this.incoming.delete(meta.fileId);
    const blob = new Blob(state.chunks as BlobPart[], { type: meta.mime });
    if (meta.sha256) {
      try {
        const actual = await sha256Hex(await blob.arrayBuffer());
        if (actual !== meta.sha256) {
          const reason = "校验和不一致，文件可能损坏";
          this.opts.send("file", JSON.stringify({ ch: "file", t: "abort", fileId: meta.fileId, reason } satisfies FileFrames));
          this.opts.onAbort?.(meta.fileId, reason);
          return;
        }
      } catch {
        /* 校验失败不阻断 */
      }
    }
    this.opts.onFile?.(blob, { fileId: meta.fileId, name: meta.name, size: meta.size, mime: meta.mime });
  }

  private fail(fileId: string, reason: string): void {
    this.incoming.delete(fileId);
    this.opts.onAbort?.(fileId, reason);
    this.opts.send("file", JSON.stringify({ ch: "file", t: "abort", fileId, reason } satisfies FileFrames));
  }
}
