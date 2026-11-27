/**
 * 能力声明 Capability（§6.3）
 * 连接建立时双方交换，offerer 计算交集并驱动 UI 能力边界（如 iOS 不可控）。
 */
import type { Platform, PeerRole } from "./common.ts";

export interface CodecCap {
  codec: "H264" | "H265" | "AV1" | "VP8" | "VP9";
  profile?: string;
  hw: boolean;
}

export interface CaptureCap {
  screen: boolean;
  window: boolean;
  tab: boolean;
  audioSystem: boolean;
  audioMic: boolean;
  maxFps: number[];
  maxRes: { w: number; h: number };
}

export interface ControlCap {
  /** 能否被控 */
  canReceiveInput: boolean;
  /** 能否回传控制 */
  canSendInput: boolean;
  clipboard: boolean;
  fileDrag: boolean;
  gamepad: boolean;
}

export interface Capability {
  platform: Platform;
  role: PeerRole;
  deviceName: string;
  version: string;
  build: number;
  capture: CaptureCap;
  codecs: CodecCap[];
  decoders: CodecCap[];
  control: ControlCap;
  display: { ratio: "fill" | "fit" | "raw"; rotate: boolean };
  recorder: { formats: Array<"mp4" | "mkv" | "webm">; screenshot: boolean };
  privacy: { appBlacklist: boolean; notificationFilter: boolean };
}

/** 浏览器端能力声明（Web 发送/接收页使用） */
export function webCapability(opts: {
  deviceName: string;
  role: PeerRole;
  canCaptureScreen: boolean;
  /** Web 端可接收**页面级**控制注入（系统级注入由原生端实现，UI 需标注边界） */
  canReceiveInput?: boolean;
  version?: string;
  build?: number;
}): Capability {
  const canCapture = opts.canCaptureScreen;
  return {
    platform: "web",
    role: opts.role,
    deviceName: opts.deviceName,
    version: opts.version ?? "0.1.0",
    build: opts.build ?? 1,
    capture: {
      screen: canCapture,
      window: canCapture,
      tab: canCapture,
      audioSystem: canCapture,
      audioMic: canCapture,
      maxFps: [30, 60],
      maxRes: { w: 3840, h: 2160 },
    },
    codecs: [
      { codec: "VP9", hw: true },
      { codec: "H264", profile: "high", hw: true },
    ],
    decoders: [
      { codec: "VP9", hw: true },
      { codec: "H264", profile: "high", hw: true },
    ],
    control: {
      canReceiveInput: opts.canReceiveInput ?? false,
      canSendInput: true,
      clipboard: true,
      fileDrag: true,
      gamepad: false,
    },
    display: { ratio: "fit", rotate: true },
    recorder: { formats: ["webm"], screenshot: true },
    privacy: { appBlacklist: false, notificationFilter: false },
  };
}

/**
 * 计算编解码交集：按 发送端优先级 × 接收端支持 选取（§4.3）
 * 优先级：AV1 > H265 > VP9 > H264 > VP8（效率优先；H.264 为保底）
 */
const CODEC_PRIORITY: CodecCap["codec"][] = ["AV1", "H265", "VP9", "H264", "VP8"];

export function negotiateCodec(sender: CodecCap[], receiver: CodecCap[]): CodecCap | null {
  for (const name of CODEC_PRIORITY) {
    const s = sender.find((c) => c.codec === name);
    const r = receiver.find((c) => c.codec === name);
    if (s && r) return { codec: name, profile: s.profile ?? r.profile, hw: s.hw && r.hw };
  }
  return null;
}

export function isCapability(x: unknown): x is Capability {
  if (typeof x !== "object" || x === null) return false;
  const c = x as Partial<Capability>;
  return (
    typeof c.platform === "string" &&
    typeof c.role === "string" &&
    typeof c.deviceName === "string" &&
    typeof c.capture === "object" &&
    c.capture !== null &&
    Array.isArray(c.codecs) &&
    Array.isArray(c.decoders) &&
    typeof c.control === "object" &&
    c.control !== null
  );
}
