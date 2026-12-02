/**
 * 数据通道帧（§6.6）：控制事件、文件分片、录制控制、延迟采样。
 * 走 WebRTC DataChannel；文本帧为 JSON，二进制帧为文件分片。
 */

export const CONTROL_DEFAULT_SCOPE = "input" as const;
/**
 * 文件分片大小（§6.6）。名义上是 64KB，但必须给二进制帧头
 * `[u8 type][u16 idLen][id][u32 index]`（≈24B）留出余量，保证整帧 ≤ SCTP
 * `a=max-message-size`（65536）。否则 >64KB 的文件在真实 DataChannel 上会抛
 * "Message too large"，只在 mock 传输的单测里测不出来。
 */
export const FILE_CHUNK_SIZE = 64 * 1024 - 512;

export type CtrlPointerFrame = {
  ch: "ctrl";
  t: "pointer";
  x: number; // 归一化 [0,1]
  y: number;
  seq: number;
};

export type CtrlMouseFrame = {
  ch: "ctrl";
  t: "mouse";
  btn: "left" | "right" | "middle";
  act: "down" | "up" | "wheel";
  delta?: number;
  x?: number;
  y?: number;
  seq: number;
};

export type CtrlKeyFrame = {
  ch: "ctrl";
  t: "key";
  act: "down" | "up";
  code: string;
  meta?: boolean;
  seq: number;
};

export type CtrlPasteFrame = {
  ch: "ctrl";
  t: "paste";
  text: string;
  isSensitive?: boolean;
  seq: number;
};

export type CtrlFrame = CtrlPointerFrame | CtrlMouseFrame | CtrlKeyFrame | CtrlPasteFrame;

export type FileMetaFrame = {
  ch: "file";
  t: "meta";
  fileId: string;
  name: string;
  size: number;
  mime: string;
  sha256?: string;
  totalChunks: number;
};

export type FileDoneFrame = { ch: "file"; t: "done"; fileId: string };
export type FileAbortFrame = { ch: "file"; t: "abort"; fileId: string; reason?: string };
export type FileMetaAckFrame = { ch: "file"; t: "meta_ack"; fileId: string; ok: boolean; reason?: string };
/** 接收端已完整收到并校验通过（但可能还没保存/下载） */
export type FileReceivedFrame = { ch: "file"; t: "received"; fileId: string };
/** 接收端已把文件保存/下载到本地 */
export type FileDownloadedFrame = { ch: "file"; t: "downloaded"; fileId: string };
/** 发送端提醒接收端尽快下载 */
export type FileRemindFrame = { ch: "file"; t: "remind"; fileId: string; name?: string };
export type FileFrames =
  | FileMetaFrame
  | FileDoneFrame
  | FileAbortFrame
  | FileMetaAckFrame
  | FileReceivedFrame
  | FileDownloadedFrame
  | FileRemindFrame;

export type RecordFrame = {
  ch: "rec";
  t: "start" | "stop" | "snapshot";
  opts?: { video?: "mp4" | "webm"; audio?: boolean };
};

export type LatencySampleFrame = { ch: "meta"; t: "latency.sample"; captureTs: number };
export type ChatFrame = { ch: "chat"; t: "text"; text: string };

export type DataChannelFrame = CtrlFrame | FileFrames | RecordFrame | LatencySampleFrame | ChatFrame;

export function parseFrame(raw: string): DataChannelFrame | null {
  let data: unknown;
  try {
    data = JSON.parse(raw);
  } catch {
    return null;
  }
  if (typeof data !== "object" || data === null || Array.isArray(data)) return null;
  const f = data as Record<string, unknown>;
  if (typeof f.ch !== "string" || typeof f.t !== "string") return null;
  switch (f.ch) {
    case "ctrl": {
      if (typeof f.seq !== "number") return null;
      if (f.t === "pointer" || f.t === "mouse" || f.t === "key" || f.t === "paste") return data as CtrlFrame;
      return null;
    }
    case "file": {
      if (
        f.t === "meta" ||
        f.t === "done" ||
        f.t === "abort" ||
        f.t === "meta_ack" ||
        f.t === "received" ||
        f.t === "downloaded" ||
        f.t === "remind"
      ) {
        return data as FileFrames;
      }
      return null;
    }
    case "rec": {
      if (f.t === "start" || f.t === "stop" || f.t === "snapshot") return data as RecordFrame;
      return null;
    }
    case "meta":
      return f.t === "latency.sample" ? (data as LatencySampleFrame) : null;
    case "chat":
      return f.t === "text" ? (data as ChatFrame) : null;
    default:
      return null;
  }
}

/**
 * 控制消息序号校验（防乱序/重放）。
 * 返回 false 表示应丢弃（回退超过容忍窗口）。
 */
export function acceptControlSeq(lastSeq: number, incoming: number): boolean {
  if (incoming <= lastSeq) return false;
  if (incoming - lastSeq > 512) return false; // 跳变过大视为异常
  return true;
}

/**
 * 文件分片二进制帧（DataChannel 二进制消息）：
 * [u8 type=1][u16 idLen][id utf8][u32 index][payload...]
 * 文本帧（meta/done/abort）与二进制帧共用同一通道，靠首字节区分。
 */
export const FILE_CHUNK_FRAME_TYPE = 1;

export function encodeFileChunk(fileId: string, index: number, data: Uint8Array): ArrayBuffer {
  const idBytes = new TextEncoder().encode(fileId);
  if (idBytes.length > 255) throw new Error("fileId too long");
  const buf = new ArrayBuffer(1 + 2 + idBytes.length + 4 + data.byteLength);
  const view = new DataView(buf);
  let offset = 0;
  view.setUint8(offset, FILE_CHUNK_FRAME_TYPE);
  offset += 1;
  view.setUint16(offset, idBytes.length);
  offset += 2;
  new Uint8Array(buf, offset, idBytes.length).set(idBytes);
  offset += idBytes.length;
  view.setUint32(offset, index);
  offset += 4;
  new Uint8Array(buf, offset, data.byteLength).set(data);
  return buf;
}

export function decodeFileChunk(buf: ArrayBuffer): { fileId: string; index: number; data: Uint8Array } | null {
  if (buf.byteLength < 7) return null;
  const view = new DataView(buf);
  if (view.getUint8(0) !== FILE_CHUNK_FRAME_TYPE) return null;
  const idLen = view.getUint16(1);
  if (buf.byteLength < 1 + 2 + idLen + 4) return null;
  const idBytes = new Uint8Array(buf, 3, idLen);
  const fileId = new TextDecoder().decode(idBytes);
  const index = view.getUint32(3 + idLen);
  const data = new Uint8Array(buf, 3 + idLen + 4);
  return { fileId, index, data };
}
