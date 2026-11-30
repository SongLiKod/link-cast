/**
 * LinkCast 协议常量与基础类型（对应开发文档 §6）
 */

export const PROTOCOL_VERSION = 1 as const;

/** 房间码：6 位数字（PRD：6 位房间码） */
export const ROOM_CODE_LENGTH = 6;
/** 房间默认有效期：2 小时（§6.8） */
export const ROOM_DEFAULT_TTL_MS = 2 * 60 * 60 * 1000;
/** 房间默认最大参与端数 */
export const ROOM_DEFAULT_MAX_PEERS = 4;
/** 心跳间隔（§6.5） */
export const HEARTBEAT_INTERVAL_MS = 10_000;
/**
 * 心跳超时：浏览器后台标签页会把定时器节流到约 1 次/分钟，
 * 25s 会导致"切到后台/最小化就被判定掉线、房间被回收"。
 * 放宽到 90s，既能容忍后台节流，也能在真正断线后 1 分半内清理。
 */
export const HEARTBEAT_TIMEOUT_MS = 90_000;
/** 点击类输入消息的最大容忍序号回退（防重放） */
export const CONTROL_MAX_SEQ_GAP = 512;

export type Platform = "web" | "win" | "mac" | "linux" | "android" | "ios" | "tv";
export type PeerRole = "sender" | "receiver" | "both";
export type RoomMode = "open" | "approval" | "password";
export type RoomState = "open" | "locked" | "closed";
export type ConnType = "p2p" | "turn" | "none";
export type TrustState = "trusted" | "pending";
export type IceState = "new" | "checking" | "connected" | "failed" | "closed";

/**
 * 会话状态机（§3.4）
 */
export type SessionState =
  | "idle"
  | "discovering"
  | "pairing"
  | "negotiating"
  | "connecting"
  | "connected"
  | "reconnecting"
  | "failed"
  | "closed";

/** 结构化错误码（§6.4） */
export const ErrorCode = {
  ROOM_NOT_FOUND: 4001,
  ROOM_EXPIRED: 4002,
  ROOM_PASSWORD_WRONG: 4003,
  ROOM_PENDING_APPROVAL: 4004,
  ROOM_FULL: 4005,
  ROOM_CLOSED: 4006,
  NOT_IN_ROOM: 4007,
  NEED_ENTITLEMENT: 4010,
  RATE_LIMITED: 4029,
  TURN_ASSIGN_FAILED: 5001,
  CODEC_MISMATCH: 5002,
  INVALID_MESSAGE: 6001,
  INTERNAL: 6000,
} as const;

export type ErrorCodeValue = (typeof ErrorCode)[keyof typeof ErrorCode];

export interface ProtocolError {
  code: ErrorCodeValue;
  message: string;
  retryable: boolean;
}

export function makeError(code: ErrorCodeValue, message: string, retryable = false): ProtocolError {
  return { code, message, retryable };
}

/** 档位定义（§7.2） */
export interface QualityPreset {
  id: "auto" | "smooth" | "hd" | "uhd" | "turbo";
  label: string;
  maxHeight: number;
  fps: number;
  maxBitrateKbps: number;
  /** 是否需要进阶权益（PRD：1080p 及以下免费） */
  requiresEntitlement: boolean;
}

export const QUALITY_PRESETS: QualityPreset[] = [
  { id: "auto", label: "自动", maxHeight: 1080, fps: 60, maxBitrateKbps: 10000, requiresEntitlement: false },
  { id: "smooth", label: "流畅", maxHeight: 720, fps: 30, maxBitrateKbps: 3000, requiresEntitlement: false },
  { id: "hd", label: "高清 1080p", maxHeight: 1080, fps: 60, maxBitrateKbps: 12000, requiresEntitlement: false },
  { id: "uhd", label: "超清 4K", maxHeight: 2160, fps: 60, maxBitrateKbps: 25000, requiresEntitlement: true },
  { id: "turbo", label: "极速 120fps", maxHeight: 1080, fps: 120, maxBitrateKbps: 20000, requiresEntitlement: true },
];

/** 权益模型（§14.3） */
export interface Entitlement {
  plan: "free" | "pro" | "team";
  features: {
    relay: boolean;
    ultrahd: boolean;
    multiCast: boolean;
    extendedDisplay: boolean;
    cloudRecord: boolean;
    sso: boolean;
  };
  relayQuotaBytes: number;
  relayUsedBytes: number;
  expiresAt: number | null;
}

export const FREE_ENTITLEMENT: Entitlement = {
  plan: "free",
  features: { relay: false, ultrahd: false, multiCast: false, extendedDisplay: false, cloudRecord: false, sso: false },
  relayQuotaBytes: 0,
  relayUsedBytes: 0,
  expiresAt: null,
};
