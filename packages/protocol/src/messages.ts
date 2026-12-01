/**
 * 信令消息定义（§6.4）——各端 codegen 的输入源。
 * 信封：{ v, id, ts, type, payload }
 */
import { PROTOCOL_VERSION, type ConnType, type Entitlement, type IceState, type Platform, type PeerRole, type ProtocolError, type RoomMode, type RoomState, type TrustState } from "./common.ts";
import { isCapability, type Capability } from "./capability.ts";

export interface Envelope<T extends string = string, P = unknown> {
  v: typeof PROTOCOL_VERSION;
  id: string;
  ts: number;
  type: T;
  payload: P;
}

export interface Peer {
  deviceId: string;
  deviceName: string;
  platform: Platform;
  role: PeerRole;
  caps: Capability;
  conn: ConnType;
  trust: TrustState;
  joinedAt: number;
}

export interface RoomSummary {
  roomId: string;
  roomCode: string;
  qrToken: string;
  /** 房间创建时间（毫秒时间戳），用于展示「已创建多久」 */
  createdAt: number;
  expiresAt: number;
  mode: RoomMode;
  state: RoomState;
  ownerDeviceId: string;
  maxPeers: number;
  hasPassword: boolean;
  /** 房主是否开启弹幕（默认开启） */
  danmaku: boolean;
  peers: Peer[];
}

// ---------- C→S ----------

export type CreateRoomReq = {
  mode: RoomMode;
  password?: string;
  ttlMs?: number;
  maxPeers?: number;
  /** 可选：手动指定 6 位房间号，留空自动生成 */
  roomCode?: string;
  device: Peer;
};

export type JoinRoomReq =
  | { kind: "code"; roomCode: string; password?: string; device: Peer }
  | { kind: "qr"; qrToken: string; device: Peer };

export type RoomLeaveReq = { reason?: string };
export type RoomKickReq = { deviceId: string };
export type RoomApproveReq = { deviceId: string };
export type RoomRejectReq = { deviceId: string };

export type RtcSignal = {
  to: string;
  sdp?: string;
  caps?: Capability;
  candidate?: string;
  sdpMid?: string | null;
  sdpMLineIndex?: number | null;
};

export type RelayAssignReq = { to?: string };

export type CtrlReq = { to: string; scope: "input" | "clipboard" | "file" };
export type CtrlResp = { to: string; scope: "input" | "clipboard" | "file" };

/** 房主开关弹幕 */
export type DanmakuSetReq = { enabled: boolean };
/** 房间内发送一条弹幕（所有人可见） */
export type DanmakuSendReq = { text: string; color?: string };

export const DANMAKU_MAX_LEN = 200;

export type StatsReport = {
  stage: "capture" | "encode" | "net" | "decode";
  rttMs: number;
  lossPct: number;
  bitrateKbps: number;
  fps: number;
  e2eLatencyMs: number;
};

// ---------- S→C ----------

export type RoomStateMsg = { room: RoomSummary };
export type RoomPeersMsg = { peers: Peer[] };
export type PeerJoinedMsg = { peer: Peer };
export type PeerLeftMsg = { deviceId: string; reason: string };
export type RoomApprovalRequestMsg = { peer: Peer };
export type RoomApprovedMsg = { roomId: string };
export type RoomRejectedMsg = { reason: string };
export type RoomPendingMsg = { reason: "pending"; roomId: string };
export type RoomKickedMsg = { reason: string };
export type RelayAssignedMsg = {
  turnUrl: string;
  username: string;
  credential: string;
  ttl: number;
  /** 计量与配额：中继是否需要权益（PRD 跨网计费入口） */
  requiresEntitlement: boolean;
};
export type EntitlementMsg = { entitlement: Entitlement };
export type ErrorMsg = ProtocolError;
export type PongMsg = { t: number };
export type StatsAckMsg = { ok: true };
export type RtcRestartMsg = { from: string; reason: string };

export type RoomDanmakuMsg = { enabled: boolean };
export type DanmakuNewMsg = {
  id: string;
  from: string;
  deviceName: string;
  text: string;
  /** 发送者选的颜色（#RRGGBB），缺省为白色 */
  color?: string;
  ts: number;
};

/**
 * 全量消息表：key = type
 */
export interface ClientMessageMap {
  "room.create": CreateRoomReq;
  "room.join": JoinRoomReq;
  "room.leave": RoomLeaveReq;
  "room.kick": RoomKickReq;
  "room.approve": RoomApproveReq;
  "room.reject": RoomRejectReq;
  "rtc.offer": RtcSignal;
  "rtc.answer": RtcSignal;
  "rtc.candidate": RtcSignal;
  "rtc.restart": { to: string };
  "relay.assign": RelayAssignReq;
  "ctrl.request": CtrlReq;
  "ctrl.grant": CtrlResp;
  "ctrl.revoke": CtrlResp;
  "room.danmaku": DanmakuSetReq;
  "danmaku.send": DanmakuSendReq;
  "stats.report": StatsReport;
  ping: { t: number };
}

export interface ServerMessageMap {
  "room.state": RoomStateMsg;
  "room.peers": RoomPeersMsg;
  "peer.joined": PeerJoinedMsg;
  "peer.left": PeerLeftMsg;
  "room.approval_request": RoomApprovalRequestMsg;
  "room.approved": RoomApprovedMsg;
  "room.rejected": RoomRejectedMsg;
  "room.pending": RoomPendingMsg;
  "room.kicked": RoomKickedMsg;
  "room.ended": { reason: string };
  /** 转发的 RTC 信令（附加 from 字段） */
  "rtc.offer": RtcSignal & { from: string };
  "rtc.answer": RtcSignal & { from: string };
  "rtc.candidate": RtcSignal & { from: string };
  "rtc.restart": RtcRestartMsg;
  "relay.assign": RelayAssignedMsg;
  "entitlement.update": EntitlementMsg;
  "ctrl.request": CtrlReq & { from: string };
  "ctrl.grant": CtrlResp & { from: string };
  "ctrl.revoke": CtrlResp & { from: string };
  "room.danmaku": RoomDanmakuMsg;
  "danmaku.new": DanmakuNewMsg;
  error: ErrorMsg;
  pong: PongMsg;
  "stats.ack": StatsAckMsg;
}

export type ClientPayload<T extends ClientMessageType> = ClientMessageMap[T];
export type ServerPayload<T extends ServerMessageType> = ServerMessageMap[T];

export type ClientMessageType = "room.create" | "room.join" | "room.leave" | "room.kick" | "room.approve" | "room.reject" | "rtc.offer" | "rtc.answer" | "rtc.candidate" | "rtc.restart" | "relay.assign" | "ctrl.request" | "ctrl.grant" | "ctrl.revoke" | "room.danmaku" | "danmaku.send" | "stats.report" | "ping";

export type ServerMessageType = "room.state" | "room.peers" | "peer.joined" | "peer.left" | "room.approval_request" | "room.approved" | "room.rejected" | "room.pending" | "room.kicked" | "room.ended" | "rtc.offer" | "rtc.answer" | "rtc.candidate" | "rtc.restart" | "relay.assign" | "entitlement.update" | "ctrl.request" | "ctrl.grant" | "ctrl.revoke" | "room.danmaku" | "danmaku.new" | "error" | "pong" | "stats.ack";

export const CLIENT_MESSAGE_TYPES: ReadonlySet<string> = new Set<ClientMessageType>([
  "room.create", "room.join", "room.leave", "room.kick", "room.approve", "room.reject",
  "rtc.offer", "rtc.answer", "rtc.candidate", "rtc.restart", "relay.assign",
  "ctrl.request", "ctrl.grant", "ctrl.revoke", "room.danmaku", "danmaku.send", "stats.report", "ping",
]);

export const SERVER_MESSAGE_TYPES: ReadonlySet<string> = new Set<ServerMessageType>([
  "room.state", "room.peers", "peer.joined", "peer.left", "room.approval_request",
  "room.approved", "room.rejected", "room.pending", "room.kicked", "room.ended",
  "rtc.offer", "rtc.answer", "rtc.candidate", "rtc.restart", "relay.assign",
  "entitlement.update", "ctrl.request", "ctrl.grant", "ctrl.revoke",
  "room.danmaku", "danmaku.new",
  "error", "pong", "stats.ack",
]);

export function envelope<T extends string>(type: T, payload: unknown, id?: string): Envelope<T> {
  return {
    v: PROTOCOL_VERSION,
    id: id ?? `m_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 10)}`,
    ts: Date.now(),
    type,
    payload,
  };
}

function isObject(x: unknown): x is Record<string, unknown> {
  return typeof x === "object" && x !== null && !Array.isArray(x);
}

export type ParseResult<T = unknown> =
  | { ok: true; env: Envelope<string, T> }
  | { ok: false; reason: string };

/** 运行时校验入站信封（服务端与客户端共用） */
export function parseEnvelope(raw: string): ParseResult {
  let data: unknown;
  try {
    data = JSON.parse(raw);
  } catch {
    return { ok: false, reason: "not_json" };
  }
  if (!isObject(data)) return { ok: false, reason: "not_object" };
  if (data.v !== PROTOCOL_VERSION) return { ok: false, reason: "bad_version" };
  if (typeof data.id !== "string" || data.id.length === 0) return { ok: false, reason: "bad_id" };
  if (typeof data.ts !== "number") return { ok: false, reason: "bad_ts" };
  if (typeof data.type !== "string" || data.type.length === 0) return { ok: false, reason: "bad_type" };
  if (!isObject(data.payload)) return { ok: false, reason: "bad_payload" };
  return { ok: true, env: data as unknown as Envelope<string, unknown> };
}

/** 校验 Peer 结构（room.create/join 的 device 字段） */
export function isPeer(x: unknown): x is Peer {
  if (!isObject(x)) return false;
  const p = x as Partial<Peer>;
  return (
    typeof p.deviceId === "string" &&
    p.deviceId.length > 0 &&
    typeof p.deviceName === "string" &&
    typeof p.platform === "string" &&
    typeof p.role === "string" &&
    isCapability(p.caps) &&
    typeof p.joinedAt === "number"
  );
}

/** 校验 RTC 信令 payload */
export function isRtcSignal(x: unknown): boolean {
  if (!isObject(x)) return false;
  const p = x as Record<string, unknown>;
  if (typeof p.to !== "string" || p.to.length === 0) return false;
  if (p.sdp !== undefined && typeof p.sdp !== "string") return false;
  if (p.candidate !== undefined && typeof p.candidate !== "string") return false;
  return true;
}
