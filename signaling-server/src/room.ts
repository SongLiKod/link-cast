/**
 * 房间与连接的领域模型（§6.2 / §10.1 运行态，MVP 为内存实现，Redis 化在多节点阶段引入）
 */
import type { Peer, RoomMode, RoomState, RoomSummary, StatsReport } from "@linkcast/protocol";
import { ROOM_DEFAULT_MAX_PEERS, ROOM_DEFAULT_TTL_MS } from "@linkcast/protocol";
import type { WebSocket } from "ws";
import { genId, genRoomCode, sha256Hex } from "./util.ts";

export interface ClientConn {
  /** 客户端声明的设备 ID（同 ID 重连时踢旧连接） */
  deviceId: string;
  ws: WebSocket;
  peer: Peer;
  roomId?: string;
  /** approval 模式下待审批 */
  pending: boolean;
  lastBeatAt: number;
  /** 建立连接时间（用于清理"连上却一言不发"的扫描/探测连接） */
  connectedAt?: number;
  /** 是否收到过任何信令消息 */
  sawMessage?: boolean;
  lastStats?: StatsReport;
  /** 房主身份（创建者） */
  isOwner: boolean;
  /** 连接来源地址（限流键，§6.8） */
  remoteAddr?: string;
}

export interface CreateRoomOpts {
  mode: RoomMode;
  password?: string;
  ttlMs?: number;
  maxPeers?: number;
  /** 可选：手动指定 6 位房间号 */
  roomCode?: string;
}

export class Room {
  readonly roomId: string;
  readonly roomCode: string;
  readonly qrToken: string;
  readonly createdAt = Date.now();
  /** 房间过期时间：有客户端心跳/统计时自动续期（见 touch） */
  expiresAt: number;
  readonly mode: RoomMode;
  readonly maxPeers: number;
  readonly ownerDeviceId: string;
  private passwordHash?: string;
  private stateValue: RoomState = "open";
  private danmakuEnabled = true;
  private readonly members = new Map<string, ClientConn>();
  private readonly pending = new Map<string, ClientConn>();

  constructor(owner: ClientConn, opts: CreateRoomOpts) {
    this.roomId = genId("rm");
    const desiredCode = opts.roomCode?.trim();
    let resolvedCode: string;
    if (desiredCode) {
      if (!/^\d{6}$/.test(desiredCode)) throw new Error("房间号必须为 6 位数字");
      if (RoomRegistry.codeExists(desiredCode)) throw new Error("房间号已被占用");
      resolvedCode = desiredCode;
    } else {
      resolvedCode = genRoomCode((code) => RoomRegistry.codeExists(code));
    }
    this.roomCode = resolvedCode;
    this.qrToken = `${this.roomId}.${genId("qt").slice(3)}`;
    this.mode = opts.mode;
    this.expiresAt = Date.now() + (opts.ttlMs ?? ROOM_DEFAULT_TTL_MS);
    this.maxPeers = opts.maxPeers ?? ROOM_DEFAULT_MAX_PEERS;
    this.ownerDeviceId = owner.deviceId;
    if (opts.mode === "password") {
      if (!opts.password || opts.password.length < 4) {
        throw new Error("password mode requires password (>=4 chars)");
      }
      this.passwordHash = sha256Hex(`${this.roomId}:${opts.password}`);
    }
    this.join(owner);
  }

  get state(): RoomState {
    return this.stateValue;
  }

  get expired(): boolean {
    return Date.now() >= this.expiresAt;
  }

  /** 有活动（心跳/统计）时续期，避免长会话被 2 小时 TTL 中断 */
  touch(ttlMs = ROOM_DEFAULT_TTL_MS): void {
    this.expiresAt = Date.now() + ttlMs;
  }

  get size(): number {
    return this.members.size;
  }

  get peersList(): ClientConn[] {
    return [...this.members.values()];
  }

  get pendingList(): ClientConn[] {
    return [...this.pending.values()];
  }

  get(client: ClientConn): ClientConn | undefined {
    return this.members.get(client.deviceId);
  }

  hasPassword(): boolean {
    return this.passwordHash !== undefined;
  }

  get danmaku(): boolean {
    return this.danmakuEnabled;
  }

  setDanmaku(enabled: boolean): void {
    this.danmakuEnabled = enabled;
  }

  verifyPassword(password: string | undefined): boolean {
    if (!this.passwordHash) return true;
    if (!password) return false;
    return sha256Hex(`${this.roomId}:${password}`) === this.passwordHash;
  }

  join(client: ClientConn): void {
    client.roomId = this.roomId;
    client.isOwner = client.deviceId === this.ownerDeviceId;
    this.members.set(client.deviceId, client);
    this.pending.delete(client.deviceId);
  }

  /** approval 模式：进入待审区；返回 false = 房间已满 */
  addPending(client: ClientConn): boolean {
    if (this.members.size + this.pending.size >= this.maxPeers) return false;
    client.roomId = this.roomId;
    client.pending = true;
    this.pending.set(client.deviceId, client);
    return true;
  }

  approve(deviceId: string): ClientConn | undefined {
    const conn = this.pending.get(deviceId);
    if (!conn) return undefined;
    this.pending.delete(deviceId);
    this.join(conn);
    return conn;
  }

  reject(deviceId: string): ClientConn | undefined {
    const conn = this.pending.get(deviceId);
    this.pending.delete(deviceId);
    return conn;
  }

  /** 移除成员；只有「当前这条连接」仍是房间成员时才移除（避免旧连接的 close 回调误删新连接） */
  leave(client: ClientConn): ClientConn | undefined {
    const current = this.members.get(client.deviceId);
    if (current !== client) return undefined;
    this.members.delete(client.deviceId);
    this.pending.delete(client.deviceId);
    return client;
  }

  get empty(): boolean {
    return this.members.size === 0;
  }

  lock(): void {
    this.stateValue = "locked";
  }

  close(): void {
    this.stateValue = "closed";
  }

  summary(): RoomSummary {
    return {
      roomId: this.roomId,
      roomCode: this.roomCode,
      qrToken: this.qrToken,
      createdAt: this.createdAt,
      expiresAt: this.expiresAt,
      mode: this.mode,
      state: this.stateValue,
      ownerDeviceId: this.ownerDeviceId,
      maxPeers: this.maxPeers,
      hasPassword: this.hasPassword(),
      danmaku: this.danmakuEnabled,
      peers: this.peersList.map((c) => c.peer),
    };
  }
}

export class RoomRegistry {
  private static codeIndex = new Set<string>();
  private readonly rooms = new Map<string, Room>();
  private readonly byCodeIndex = new Map<string, Room>();

  static codeExists(code: string): boolean {
    return RoomRegistry.codeIndex.has(code);
  }

  create(owner: ClientConn, opts: CreateRoomOpts): Room {
    const room = new Room(owner, opts);
    this.rooms.set(room.roomId, room);
    this.byCodeIndex.set(room.roomCode, room);
    RoomRegistry.codeIndex.add(room.roomCode);
    return room;
  }

  byId(roomId: string): Room | undefined {
    return this.rooms.get(roomId);
  }

  byCode(roomCode: string): Room | undefined {
    return this.byCodeIndex.get(roomCode);
  }

  byQr(qrToken: string): Room | undefined {
    const roomId = qrToken.split(".")[0];
    if (!roomId) return undefined;
    return this.rooms.get(roomId);
  }

  delete(roomId: string): void {
    const room = this.rooms.get(roomId);
    if (!room) return;
    this.rooms.delete(roomId);
    this.byCodeIndex.delete(room.roomCode);
    RoomRegistry.codeIndex.delete(room.roomCode);
  }

  all(): Room[] {
    return [...this.rooms.values()];
  }

  sweepExpired(): Room[] {
    const expired = this.all().filter((r) => r.expired);
    for (const r of expired) this.delete(r.roomId);
    return expired;
  }

  get size(): number {
    return this.rooms.size;
  }
}
