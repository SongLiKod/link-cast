/**
 * LinkCast 信令与房间服务
 * 职责：房间管理、设备匹配、SDP/ICE 转发、控制权转发、中继凭证签发、心跳与限流。
 * 约束：不承载媒体、不落媒体内容（§3.1 服务层规则）。
 */

/** 最后一个成员意外断线后保留房间的时间，便于客户端立即重连并重新入房 */
const RECONNECT_GRACE_MS = 30_000;
import { createReadStream, existsSync, statSync } from "node:fs";
import { createServer as createHttpServer, type IncomingMessage, type Server as HttpServer, type ServerResponse } from "node:http";
import path from "node:path";
import { promises as dnsPromise } from "node:dns";
import { createSocket, type Socket as UdpSocket } from "node:dgram";
import { networkInterfaces, hostname as osHostname } from "node:os";
import type { AddressInfo } from "node:net";
import { WebSocketServer, type WebSocket } from "ws";
import {
  ErrorCode,
  DANMAKU_MAX_LEN,
  HEARTBEAT_TIMEOUT_MS,
  envelope,
  isPeer,
  isRtcSignal,
  parseEnvelope,
  type ClientMessageType,
  type CreateRoomReq,
  type CtrlReq,
  type DanmakuSendReq,
  type DanmakuSetReq,
  type Entitlement,
  type JoinRoomReq,
  type Peer,
  type RoomKickReq,
  type RtcSignal,
  type RoomApproveReq,
  type RoomRejectReq,
  type RoomLeaveReq,
  type StatsReport,
  FREE_ENTITLEMENT,
} from "@linkcast/protocol";
import type { ServerConfig } from "./config.ts";
import { RoomRegistry, type ClientConn, type Room } from "./room.ts";
import { SlidingWindowLimiter } from "./rateLimit.ts";
import { createLogger, genId, turnCredential, type Logger } from "./util.ts";

export interface AppServer {
  http: HttpServer;
  wss: WebSocketServer;
  rooms: RoomRegistry;
  listen(port?: number, host?: string): Promise<number>;
  port(): number;
  close(): Promise<void>;
}

const RTC_TYPES = new Set(["rtc.offer", "rtc.answer", "rtc.candidate", "rtc.restart"]);
const CTRL_TYPES = new Set(["ctrl.request", "ctrl.grant", "ctrl.revoke"]);

const mdnsCache = new Map<string, string>();

/**
 * Chrome 默认用 `.local` mDNS 主机名隐藏内网 IP，Android/iOS 原生 WebRTC
 * 不一定能解析。服务端在转发给移动端前用系统 mDNS 解析成真实 IPv4。
 */
async function resolveMdnsCandidate(candidate: string): Promise<string> {
  const parts = candidate.split(" ");
  const host = parts[4];
  if (!host || !host.toLowerCase().endsWith(".local")) return candidate;
  let ip = mdnsCache.get(host);
  if (!ip) {
    try {
      const answer = await Promise.race([
        dnsPromise.lookup(host, { family: 4 }),
        new Promise<never>((_, reject) => setTimeout(() => reject(new Error("mdns timeout")), 2000)),
      ]);
      ip = answer.address;
      mdnsCache.set(host, ip);
    } catch {
      return candidate;
    }
  }
  parts[4] = ip;
  return parts.join(" ");
}

/** 本机可访问地址清单（首页展示 / 复制给观看端） */
export function netInfo(webPort: string, signalPort: number, webScheme: "http" | "https" = "https"): {
  ok: true;
  hostname: string;
  webPort: string;
  signalPort: number;
  webScheme: "http" | "https";
  addresses: Array<{
    iface: string;
    family: "IPv4" | "IPv6";
    address: string;
    host: string;
    linkLocal: boolean;
    webUrl: string;
    signalUrl: string;
  }>;
} {
  const addresses: Array<{
    iface: string;
    family: "IPv4" | "IPv6";
    address: string;
    host: string;
    linkLocal: boolean;
    webUrl: string;
    signalUrl: string;
  }> = [];
  /** 蜂窝(rmnet/ccmni/pdp)、VPN(tun)、隧道等接口的地址无法被局域网其他设备访问，直接排除 */
  const excludedIface = /^(rmnet|ccmni|pdp|ppp|tun|tap|dummy|sit|ip6tnl|v4-|clat|ifb|r_rmnet)/i;
  const ifaceRank = (name: string): number => {
    const n = name.toLowerCase();
    if (/^(wlan|wi-?fi|swlan|softap|ap\d|eth|en\d)/.test(n)) return 0;
    if (n.startsWith("p2p")) return 2;
    return 1;
  };
  for (const [iface, list] of Object.entries(networkInterfaces())) {
    if (excludedIface.test(iface)) continue;
    for (const a of list ?? []) {
      if (a.internal) continue;
      const isV6 = a.family === "IPv6" || (a.family as unknown as number) === 6;
      const address = a.address;
      const linkLocal = isV6 && /^fe80:/i.test(address);
      if (linkLocal) continue;
      // IPv6 字面量在 URL 里必须加方括号
      const host = isV6 ? `[${address}]` : address;
      addresses.push({
        iface,
        family: isV6 ? "IPv6" : "IPv4",
        address,
        host,
        linkLocal,
        webUrl: `${webScheme}://${host}:${webPort}/`,
        signalUrl: `ws://${host}:${signalPort}`,
      });
    }
  }
  // 排序：Wi-Fi/以太网优先，其次 IPv4 优先；Linux/Android 上 rmnet 蜂窝地址已被过滤
  addresses.sort(
    (x, y) =>
      ifaceRank(x.iface) - ifaceRank(y.iface) ||
      (x.family === "IPv4" ? 0 : 1) - (y.family === "IPv4" ? 0 : 1) ||
      x.iface.localeCompare(y.iface) ||
      x.address.localeCompare(y.address),
  );
  return { ok: true, hostname: osHostname(), webPort, signalPort, webScheme, addresses };
}

export function createAppServer(config: ServerConfig): AppServer {
  const log = createLogger(config.logLevel, "signaling");
  const rooms = new RoomRegistry();
  const connBySocket = new Map<WebSocket, ClientConn>();
  const connByDevice = new Map<string, ClientConn>();
  const entitlements = new Map<string, Entitlement>();
  let listeningPort = 0;

  // ---------- 局域网自动发现（UDP 广播，手机 App 免输 IP） ----------
  const DISCOVERY_PORT = Number(process.env.DISCOVERY_PORT ?? 8789);
  const WEB_PORT = config.webPort;
  const WEB_SCHEME = config.webScheme;
  let beacon: UdpSocket | null = null;
  let beaconTimer: ReturnType<typeof setInterval> | null = null;

  const beaconPayload = (): string =>
    JSON.stringify({
      service: "linkcast",
      version: 1,
      name: osHostname(),
      platform: process.platform,
      signalPort: listeningPort || config.port,
      webPort: WEB_PORT,
      webScheme: WEB_SCHEME,
    });

  /** 255.255.255.255 之外，再按各网卡掩码算定向广播地址（更可靠） */
  function broadcastTargets(): string[] {
    const out = new Set<string>(["255.255.255.255"]);
    for (const list of Object.values(networkInterfaces())) {
      for (const a of list ?? []) {
        const isV4 = a.family === "IPv4" || (a.family as unknown as number) === 4;
        if (!isV4 || !a.netmask) continue;
        try {
          const ip = a.address.split(".").map((n) => Number(n) & 255);
          const mask = a.netmask.split(".").map((n) => Number(n) & 255);
          const bcast = ip.map((v, i) => (v & (mask[i] ?? 255)) | (~(mask[i] ?? 255) & 255));
          out.add(bcast.join("."));
        } catch {
          /* 跳过异常网卡 */
        }
      }
    }
    return [...out];
  }

  function startBeacon(): void {
    if (beacon) return;
    try {
      const sock = createSocket({ type: "udp4", reuseAddr: true });
      sock.on("error", (err) => log.debug(`discovery beacon: ${err.message}`));
      // 手机端主动探测 → 立即回包，发现更快
      sock.on("message", (msg, rinfo) => {
        if (msg.toString().trim() !== "LINKCAST_DISCOVER") return;
        try {
          sock.send(beaconPayload(), rinfo.port, rinfo.address);
        } catch {
          /* noop */
        }
      });
      sock.bind(DISCOVERY_PORT, () => {
        try {
          sock.setBroadcast(true);
        } catch {
          /* noop */
        }
        const sendAll = () => {
          const payload = beaconPayload();
          for (const addr of broadcastTargets()) {
            try {
              sock.send(payload, DISCOVERY_PORT, addr);
            } catch {
              /* 某些网卡不可广播，忽略 */
            }
          }
        };
        sendAll();
        beaconTimer = setInterval(sendAll, 2000);
        beaconTimer.unref?.();
        log.info(`discovery beacon on udp/${DISCOVERY_PORT}`);
      });
      beacon = sock;
    } catch (err) {
      log.debug(`discovery disabled: ${(err as Error).message}`);
    }
  }

  function stopBeacon(): void {
    if (beaconTimer) clearInterval(beaconTimer);
    beaconTimer = null;
    try {
      beacon?.close();
    } catch {
      /* noop */
    }
    beacon = null;
  }

  // 限流：加入总频率 60/分钟/来源；**无效房间码/密码** 10 次/分钟/来源（防爆破，§6.8）；
  // 连接级消息速率
  const joinLimiter = new SlidingWindowLimiter(60, 60_000);
  const invalidJoinLimiter = new SlidingWindowLimiter(10, 60_000);
  const msgLimiter = new SlidingWindowLimiter(120, 10_000);
  const danmakuLimiter = new SlidingWindowLimiter(20, 10_000);

  const STATIC_MIME: Record<string, string> = {
    ".html": "text/html; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".mjs": "text/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".map": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".ico": "image/x-icon",
    ".woff": "font/woff",
    ".woff2": "font/woff2",
  };
  const webRoot = path.resolve(config.webRoot || "web/dist");

  /** 单端口同时托管 Web 接收页/发送页：一个服务即可访问完整 UI + 信令 */
  function serveWeb(req: IncomingMessage, res: ServerResponse, pathname: string): boolean {
    if (req.method !== "GET" && req.method !== "HEAD") return false;
    if (!existsSync(path.join(webRoot, "index.html"))) return false;
    try {
      const requested = path.normalize(path.join(webRoot, pathname));
      if (requested !== webRoot && !requested.startsWith(webRoot + path.sep)) {
        res.statusCode = 403;
        res.end("forbidden");
        return true;
      }
      let file = requested;
      if (!existsSync(file) || !statSync(file).isFile()) {
        file = path.join(webRoot, "index.html");
      }
      const stat = statSync(file);
      res.statusCode = 200;
      res.setHeader("content-type", STATIC_MIME[path.extname(file).toLowerCase()] || "application/octet-stream");
      res.setHeader("content-length", String(stat.size));
      res.setHeader("cache-control", file.endsWith("index.html") ? "no-cache" : "public, max-age=3600");
      if (req.method === "HEAD") {
        res.end();
        return true;
      }
      createReadStream(file).pipe(res);
      return true;
    } catch (err) {
      res.statusCode = 500;
      res.end(String(err));
      return true;
    }
  }

  const http: HttpServer = createHttpServer((req, res) => {
    const url = req.url ?? "/";
    res.setHeader("content-type", "application/json; charset=utf-8");
    if (url === "/healthz") {
      res.end(JSON.stringify({ ok: true, rooms: rooms.size, peers: connByDevice.size, uptime: process.uptime() }));
      return;
    }
    if (url === "/net" || url.startsWith("/net?")) {
      // 本机所有可访问地址（IPv4 多个 / IPv6 / 主机名），供首页展示与复制
      res.setHeader("access-control-allow-origin", "*");
      res.setHeader("cache-control", "no-store");
      const q = new URL(url, "http://localhost").searchParams;
      const webPort = (q.get("webPort") ?? WEB_PORT).replace(/\D/g, "") || WEB_PORT;
      const webScheme = q.get("webScheme") === "http" ? "http" : q.get("webScheme") === "https" ? "https" : WEB_SCHEME;
      res.end(JSON.stringify(netInfo(webPort, listeningPort || config.port, webScheme)));
      return;
    }
    if (url === "/stats") {
      res.end(
        JSON.stringify({
          rooms: rooms.all().map((r) => ({ roomCode: r.roomCode, peers: r.size, mode: r.mode, expiresAt: r.expiresAt })),
          devices: [...connByDevice.values()].map((c) => ({
            deviceId: c.deviceId,
            platform: c.peer.platform,
            room: c.roomId ?? null,
            stats: c.lastStats ?? null,
          })),
        }),
      );
      return;
    }
    try {
      const pathname = decodeURIComponent(new URL(url, "http://localhost").pathname);
      if (serveWeb(req, res, pathname)) return;
    } catch {
      /* fallthrough */
    }
    res.statusCode = 404;
    res.end(JSON.stringify({ error: "not_found" }));
  });

  const wss = new WebSocketServer({ server: http, maxPayload: 256 * 1024 });
  wss.on("error", (err) => log.warn("wss error", { error: err.message }));

  // ---------- 发送工具 ----------

  function send(conn: ClientConn, type: string, payload: unknown): void {
    if (conn.ws.readyState !== conn.ws.OPEN) return;
    conn.ws.send(JSON.stringify(envelope(type, payload)));
  }

  function sendError(conn: ClientConn, code: number, message: string, retryable = false): void {
    // 未识别的连接（扫描器/探测）只记 debug，避免刷屏
    if (conn.deviceId.startsWith("anon_")) log.debug(`error ${code} -> ${conn.remoteAddr ?? "?"}: ${message}`);
    else log.warn(`error ${code} -> ${conn.deviceId}: ${message}`);
    send(conn, "error", { code, message, retryable });
  }

  function roomOf(conn: ClientConn): Room | undefined {
    return conn.roomId ? rooms.byId(conn.roomId) : undefined;
  }

  function broadcastRoom(room: Room, type: string, payload: unknown, exceptDeviceId?: string): void {
    for (const member of room.peersList) {
      if (member.deviceId === exceptDeviceId) continue;
      send(member, type, payload);
    }
  }

  function pushPeerLeft(room: Room, deviceId: string, reason: string): void {
    broadcastRoom(room, "peer.left", { deviceId, reason });
  }

  function entitlementOf(deviceId: string): Entitlement {
    const cached = entitlements.get(deviceId);
    if (cached) return cached;
    // MVP：内存默认权益（生产替换为数据库/权益服务）
    const ent: Entitlement = {
      ...FREE_ENTITLEMENT,
      relayQuotaBytes: config.relayFreeQuotaBytes,
    };
    entitlements.set(deviceId, ent);
    return ent;
  }

  function leaveRoom(conn: ClientConn, reason: string): void {
    const room = roomOf(conn);
    // 先记下这条连接是否仍是房间的当前成员：快速重连时旧连接的 close 回调
    // 可能晚于新连接入房，此时不能把新连接从房间里删掉。
    const wasMember = room ? room.leave(conn) : undefined;
    conn.roomId = undefined;
    conn.isOwner = false;
    conn.pending = false;
    if (!room) return;
    if (!wasMember) {
      log.info(`stale connection close ignored (${conn.deviceId})`);
      return;
    }
    pushPeerLeft(room, conn.deviceId, reason);
    if (room.empty) {
      // 断线/心跳超时不要立刻删房间：客户端可能马上用 qrToken 重连回来
      // （「刷新连接」、Wi-Fi 切换、页面短暂切后台都会触发），立刻删除会让重连报「二维码已失效」。
      if (reason === "disconnect" || reason === "heartbeat_timeout") {
        room.expiresAt = Math.min(room.expiresAt, Date.now() + RECONNECT_GRACE_MS);
        log.info(`room ${room.roomCode} empty, keep ${RECONNECT_GRACE_MS}ms for reconnect`);
      } else {
        rooms.delete(room.roomId);
        log.info(`room ${room.roomCode} closed (empty)`);
      }
    }
  }

  // ---------- 消息处理 ----------

  function handleCreate(conn: ClientConn, payload: CreateRoomReq): void {
    const device = payload?.device;
    if (!isPeer(device)) {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "invalid device payload");
      return;
    }
    if (roomOf(conn)) leaveRoom(conn, "recreate");
    checkDuplicateDevice(conn, device);
    attachPeer(conn, device);
    if (payload.mode !== "open" && payload.mode !== "approval" && payload.mode !== "password") {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "invalid room mode");
      return;
    }
    let room: Room;
    try {
      // 自定义房间号：若同名房间已经没有存活连接（进程重启/客户端异常退出留下的僵尸房），
      // 或者就是这个设备自己上次没退干净的房间，直接回收，避免一直报「房间号已被占用」。
      const desiredCode = typeof payload.roomCode === "string" ? payload.roomCode.trim() : "";
      if (/^\d{6}$/.test(desiredCode)) {
        const existing = rooms.byCode(desiredCode);
        if (existing) {
          const sameOwner = existing.ownerDeviceId === conn.deviceId;
          const hasOtherLivePeer = existing.peersList.some((p) => {
            if (p.deviceId === conn.deviceId) return false;
            const live = connByDevice.get(p.deviceId);
            return live === p && live.ws.readyState === 1; // 1 = WebSocket.OPEN
          });
          // 房主本人带着同一个房间号回来（手机断网/进程被系统回收，观看端还在房间里）：
          // 直接把新连接接进原房间，而不是报 6001「房间号已被占用」。
          if (sameOwner && existing.state !== "closed") {
            room = existing;
            room.join(conn);
            room.touch();
            conn.isOwner = true;
            send(conn, "room.state", { room: room.summary() });
            send(conn, "entitlement.update", { entitlement: entitlementOf(conn.deviceId) });
            broadcastRoom(room, "peer.joined", { peer: conn.peer }, conn.deviceId);
            log.info(`room ${room.roomCode} reclaimed by owner ${conn.deviceId}`);
            return;
          }
          if (!hasOtherLivePeer) {
            rooms.delete(existing.roomId);
            log.info(`room ${existing.roomCode} reclaimed by ${conn.deviceId} (no other live peers)`);
          }
        }
      }
      room = rooms.create(conn, {
        mode: payload.mode,
        password: typeof payload.password === "string" ? payload.password : undefined,
        ttlMs: typeof payload.ttlMs === "number" ? payload.ttlMs : undefined,
        maxPeers: typeof payload.maxPeers === "number" ? Math.min(Math.max(payload.maxPeers, 1), 16) : undefined,
        roomCode: typeof payload.roomCode === "string" ? payload.roomCode : undefined,
      });
    } catch (err) {
      sendError(conn, ErrorCode.INVALID_MESSAGE, (err as Error).message);
      return;
    }
    conn.isOwner = true;
    log.info(`room created ${room.roomCode} mode=${room.mode} by=${conn.deviceId}`);
    send(conn, "room.state", { room: room.summary() });
    send(conn, "entitlement.update", { entitlement: entitlementOf(conn.deviceId) });
  }

  function handleJoin(conn: ClientConn, payload: JoinRoomReq): void {
    const device = payload?.device;
    if (!isPeer(device)) {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "invalid device payload");
      return;
    }

    const source = conn.remoteAddr ?? "unknown";
    if (!joinLimiter.try(source)) {
      sendError(conn, ErrorCode.RATE_LIMITED, "加入请求过于频繁，请稍后再试", true);
      return;
    }

    /** 无效尝试（不存在的房间码/错误密码）计入防爆破限流 */
    const rejectJoin = (code: number, message: string, retryable = false): void => {
      if (!invalidJoinLimiter.try(source)) {
        sendError(conn, ErrorCode.RATE_LIMITED, "尝试过于频繁，请稍后再试", true);
        return;
      }
      sendError(conn, code, message, retryable);
    };

    let room: Room | undefined;
    if (payload.kind === "code") {
      const code = String(payload.roomCode ?? "");
      if (!/^\d{6}$/.test(code)) {
        rejectJoin(ErrorCode.INVALID_MESSAGE, "房间码应为 6 位数字");
        return;
      }
      room = rooms.byCode(code);
      if (!room) {
        rejectJoin(ErrorCode.ROOM_NOT_FOUND, "房间不存在");
        return;
      }
    } else if (payload.kind === "qr") {
      const token = String(payload.qrToken ?? "");
      if (token.length < 8 || token.length > 96) {
        sendError(conn, ErrorCode.INVALID_MESSAGE, "无效二维码载荷");
        return;
      }
      room = rooms.byQr(token);
      if (!room) {
        rejectJoin(ErrorCode.ROOM_NOT_FOUND, "二维码已失效", true);
        return;
      }
    } else {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "invalid join kind");
      return;
    }

    if (room.expired) {
      rooms.delete(room.roomId);
      sendError(conn, ErrorCode.ROOM_EXPIRED, "房间已过期");
      return;
    }
    if (room.state === "closed") {
      sendError(conn, ErrorCode.ROOM_CLOSED, "房间已结束");
      return;
    }
    if (roomOf(conn)) leaveRoom(conn, "switch");

    // 同设备重复连接：关闭旧 socket（断线残留/多开冲突）
    checkDuplicateDevice(conn, device);
    attachPeer(conn, device);

    const joinPassword = "password" in payload && typeof payload.password === "string" ? payload.password : undefined;
    if (!room.verifyPassword(joinPassword)) {
      rejectJoin(ErrorCode.ROOM_PASSWORD_WRONG, "房间密码错误");
      return;
    }

    if (room.mode === "approval" && device.deviceId !== room.ownerDeviceId) {
      const accepted = room.addPending(conn);
      if (!accepted) {
        sendError(conn, ErrorCode.ROOM_FULL, "房间已满员");
        return;
      }
      const owner = room.peersList.find((c) => c.deviceId === room.ownerDeviceId);
      if (owner) send(owner, "room.approval_request", { peer: conn.peer });
      send(conn, "room.pending", { reason: "pending", roomId: room.roomId });
      send(conn, "room.state", { room: { ...room.summary(), peers: [] } });
      log.info(`peer ${device.deviceId} pending approval in ${room.roomCode}`);
      return;
    }

    if (room.size >= room.maxPeers) {
      sendError(conn, ErrorCode.ROOM_FULL, "房间已满员");
      return;
    }

    room.join(conn);
    room.touch();
    send(conn, "room.state", { room: room.summary() });
    send(conn, "entitlement.update", { entitlement: entitlementOf(conn.deviceId) });
    broadcastRoom(room, "peer.joined", { peer: conn.peer }, conn.deviceId);
    log.info(`peer ${device.deviceId}(${device.platform}) joined ${room.roomCode}`);
  }

  /** 同 deviceId 二次连接：关闭旧连接（断线残留/多开冲突） */
  function checkDuplicateDevice(conn: ClientConn, device: Peer): void {
    const existing = connByDevice.get(device.deviceId);
    if (existing && existing !== conn) {
      send(existing, "room.kicked", { reason: "duplicate_device" });
      existing.ws.close(4011, "duplicate device");
    }
  }

  function attachPeer(conn: ClientConn, device: Peer): void {
    if (conn.deviceId !== device.deviceId) {
      connByDevice.delete(conn.deviceId);
      conn.deviceId = device.deviceId;
    }
    conn.peer = device;
    connByDevice.set(device.deviceId, conn);
  }

  function requireRoom(conn: ClientConn): Room | undefined {
    const room = roomOf(conn);
    if (!room) {
      sendError(conn, ErrorCode.NOT_IN_ROOM, "尚未加入房间");
      return undefined;
    }
    return room;
  }

  function handleApprove(conn: ClientConn, payload: RoomApproveReq): void {
    const room = requireRoom(conn);
    if (!room) return;
    if (conn.deviceId !== room.ownerDeviceId) {
      sendError(conn, ErrorCode.NOT_IN_ROOM, "仅房主可审批");
      return;
    }
    const approved = room.approve(String(payload?.deviceId ?? ""));
    if (!approved) {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "该设备不在待审列表");
      return;
    }
    send(approved, "room.approved", { roomId: room.roomId });
    room.touch();
    send(approved, "room.state", { room: room.summary() });
    send(approved, "entitlement.update", { entitlement: entitlementOf(approved.deviceId) });
    broadcastRoom(room, "peer.joined", { peer: approved.peer }, approved.deviceId);
    log.info(`approved ${approved.deviceId} into ${room.roomCode}`);
  }

  function handleReject(conn: ClientConn, payload: RoomRejectReq): void {
    const room = requireRoom(conn);
    if (!room) return;
    if (conn.deviceId !== room.ownerDeviceId) {
      sendError(conn, ErrorCode.NOT_IN_ROOM, "仅房主可审批");
      return;
    }
    const rejected = room.reject(String(payload?.deviceId ?? ""));
    if (rejected) send(rejected, "room.rejected", { reason: "rejected_by_owner" });
  }

  function handleKick(conn: ClientConn, payload: RoomKickReq): void {
    const room = requireRoom(conn);
    if (!room) return;
    if (conn.deviceId !== room.ownerDeviceId) {
      sendError(conn, ErrorCode.NOT_IN_ROOM, "仅房主可踢除设备");
      return;
    }
    const target = String(payload?.deviceId ?? "");
    if (target === conn.deviceId) return;
    const victim = room.peersList.find((c) => c.deviceId === target) ?? room.pendingList.find((c) => c.deviceId === target);
    if (!victim) {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "设备不在此房间");
      return;
    }
    send(victim, "room.kicked", { reason: "kicked_by_owner" });
    leaveRoom(victim, "kicked");
    victim.ws.close(4003, "kicked");
    log.info(`kicked ${target} from ${room.roomCode}`);
  }

  function handleLeave(conn: ClientConn, payload: RoomLeaveReq): void {
    leaveRoom(conn, payload?.reason ?? "leave");
  }

  function handleRtc(conn: ClientConn, type: ClientMessageType, payload: RtcSignal): void {
    const room = requireRoom(conn);
    if (!room) return;
    if (!isRtcSignal(payload)) {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "invalid rtc payload");
      return;
    }
    const target = room.peersList.find((c) => c.deviceId === payload.to);
    if (!target) {
      sendError(conn, ErrorCode.NOT_IN_ROOM, "目标设备不在线", true);
      return;
    }
    // 透传 SDP/ICE；附 from 供对端识别，服务端不解析媒体内容
    if (
      type === "rtc.candidate" &&
      typeof payload.candidate === "string" &&
      payload.candidate.includes(".local") &&
      ["android", "ios", "tv"].includes(target.peer.platform)
    ) {
      void resolveMdnsCandidate(payload.candidate).then((candidate) => {
        if (candidate !== payload.candidate) {
          log.info(`resolved mDNS candidate for ${target.deviceId}: ${candidate.split(" ")[4]}`);
        } else {
          log.debug(`mDNS candidate unresolved for ${target.deviceId}: ${payload.candidate.split(" ")[4]}`);
        }
        send(target, type, { ...payload, candidate, from: conn.deviceId });
      });
      return;
    }
    send(target, type, { ...payload, from: conn.deviceId });
  }

  function handleCtrl(conn: ClientConn, type: ClientMessageType, payload: CtrlReq): void {
    const room = requireRoom(conn);
    if (!room) return;
    const target = room.peersList.find((c) => c.deviceId === payload?.to);
    if (!target) {
      sendError(conn, ErrorCode.NOT_IN_ROOM, "目标设备不在线", true);
      return;
    }
    if ((type === "ctrl.grant" || type === "ctrl.revoke") && payload?.scope === "file" && conn.deviceId !== room.ownerDeviceId) {
      sendError(conn, ErrorCode.NOT_IN_ROOM, "仅房主可授予或收回文件上传权限");
      return;
    }
    if (type === "ctrl.grant" && target.deviceId === room.ownerDeviceId) {
      // 允许：被控端自己授予
    }
    send(target, type, { ...payload, from: conn.deviceId });
  }

  /** 房主开关弹幕：广播给房间内所有人（包括观看端） */
  function handleDanmakuSet(conn: ClientConn, payload: DanmakuSetReq): void {
    const room = requireRoom(conn);
    if (!room) return;
    if (conn.deviceId !== room.ownerDeviceId) {
      sendError(conn, ErrorCode.NOT_IN_ROOM, "仅房主可设置弹幕开关");
      return;
    }
    if (typeof payload?.enabled !== "boolean") {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "enabled 必须为布尔值");
      return;
    }
    room.setDanmaku(payload.enabled);
    broadcastRoom(room, "room.danmaku", { enabled: payload.enabled });
    log.info(`danmaku ${payload.enabled ? "enabled" : "disabled"} in ${room.roomCode}`);
  }

  /** 房间内任意成员发弹幕：房主关闭时拒绝，开启时广播给所有人 */
  function handleDanmakuSend(conn: ClientConn, payload: DanmakuSendReq): void {
    const room = requireRoom(conn);
    if (!room) return;
    if (!room.danmaku) {
      sendError(conn, ErrorCode.INVALID_MESSAGE, "房主已关闭弹幕");
      return;
    }
    if (!danmakuLimiter.try(conn.deviceId)) {
      sendError(conn, ErrorCode.RATE_LIMITED, "弹幕发送过于频繁", true);
      return;
    }
    const text = String(payload?.text ?? "")
      .replace(/[\r\n\t]+/g, " ")
      .trim()
      .slice(0, DANMAKU_MAX_LEN);
    if (!text) return;
    // 可选颜色：#RRGGBB，非法值忽略
    const rawColor = typeof payload?.color === "string" ? payload.color.trim() : "";
    const color = /^#[0-9a-fA-F]{6}$/.test(rawColor) ? rawColor.toUpperCase() : undefined;
    broadcastRoom(room, "danmaku.new", {
      id: genId("dm"),
      from: conn.deviceId,
      deviceName: conn.peer.deviceName,
      text,
      ...(color ? { color } : {}),
      ts: Date.now(),
    });
  }

  function handleRelayAssign(conn: ClientConn): void {
    const ent = entitlementOf(conn.deviceId);
    if (config.relayRequiresEntitlement && !ent.features.relay && ent.relayUsedBytes >= ent.relayQuotaBytes) {
      sendError(conn, ErrorCode.NEED_ENTITLEMENT, "跨网中继额度已用尽（局域网直连不受影响）");
      return;
    }
    if (!config.turnUrl || !config.turnSecret) {
      sendError(conn, ErrorCode.TURN_ASSIGN_FAILED, "中继服务未配置", true);
      return;
    }
    const expireEpoch = Math.floor(Date.now() / 1000) + config.turnTtlSec;
    const { username, credential } = turnCredential(config.turnSecret, expireEpoch, conn.deviceId);
    send(conn, "relay.assign", {
      turnUrl: config.turnUrl,
      username,
      credential,
      ttl: config.turnTtlSec,
      requiresEntitlement: config.relayRequiresEntitlement,
    });
    log.debug(`relay assigned to ${conn.deviceId}`);
  }

  // ---------- 连接生命周期 ----------

  wss.on("connection", (ws, req) => {
    const deviceId = `anon_${genId("c").slice(2)}`; // 首条消息前的占位
    const conn: ClientConn = {
      deviceId,
      ws,
      peer: undefined as unknown as Peer,
      pending: false,
      lastBeatAt: Date.now(),
      connectedAt: Date.now(),
      sawMessage: false,
      isOwner: false,
      remoteAddr: req.socket.remoteAddress ?? undefined,
    };
    connBySocket.set(ws, conn);
    log.debug(`ws connected from ${req.socket.remoteAddress}`);

    ws.on("message", (data, isBinary) => {
      conn.sawMessage = true;
      if (isBinary) {
        sendError(conn, ErrorCode.INVALID_MESSAGE, "仅接受文本信令");
        return;
      }
      if (!msgLimiter.try(conn.deviceId)) {
        sendError(conn, ErrorCode.RATE_LIMITED, "消息过于频繁", true);
        ws.close(4029, "rate limited");
        return;
      }
      const parsed = parseEnvelope(data.toString());
      if (!parsed.ok) {
        sendError(conn, ErrorCode.INVALID_MESSAGE, `信封无效: ${parsed.reason}`);
        return;
      }
      const { type, payload } = parsed.env;
      conn.lastBeatAt = Date.now();

      try {
        dispatch(conn, type, payload);
      } catch (err) {
        log.error(`dispatch ${type} failed`, { error: (err as Error).message });
        sendError(conn, ErrorCode.INTERNAL, "服务内部错误", true);
      }
    });

    ws.on("close", () => {
      connBySocket.delete(ws);
      const room = roomOf(conn);
      const device = conn.deviceId;
      leaveRoom(conn, "disconnect");
      if (connByDevice.get(device) === conn) connByDevice.delete(device);
      if (room) log.info(`peer ${device} left ${room.roomCode} (closed)`);
    });

    ws.on("error", (err) => {
      log.warn("ws error", { error: err.message });
    });
  });

  function dispatch(conn: ClientConn, type: string, payload: unknown): void {
    switch (type) {
      case "room.create":
        handleCreate(conn, payload as CreateRoomReq);
        return;
      case "room.join":
        handleJoin(conn, payload as JoinRoomReq);
        return;
      case "room.leave":
        handleLeave(conn, payload as RoomLeaveReq);
        return;
      case "room.approve":
        handleApprove(conn, payload as RoomApproveReq);
        return;
      case "room.reject":
        handleReject(conn, payload as RoomRejectReq);
        return;
      case "room.kick":
        handleKick(conn, payload as RoomKickReq);
        return;
      case "rtc.offer":
      case "rtc.answer":
      case "rtc.candidate":
      case "rtc.restart":
        handleRtc(conn, type as ClientMessageType, payload as RtcSignal);
        return;
      case "ctrl.request":
      case "ctrl.grant":
      case "ctrl.revoke":
        handleCtrl(conn, type as ClientMessageType, payload as CtrlReq);
        return;
      case "room.danmaku":
        handleDanmakuSet(conn, payload as DanmakuSetReq);
        return;
      case "danmaku.send":
        handleDanmakuSend(conn, payload as DanmakuSendReq);
        return;
      case "relay.assign":
        handleRelayAssign(conn);
        return;
      case "stats.report": {
        conn.lastStats = payload as StatsReport;
        roomOf(conn)?.touch();
        send(conn, "stats.ack", { ok: true });
        return;
      }
      case "ping":
        roomOf(conn)?.touch();
        send(conn, "pong", { t: Date.now() });
        return;
      default:
        sendError(conn, ErrorCode.INVALID_MESSAGE, `未知消息类型: ${type}`);
    }
  }

  // ---------- 定时任务：心跳超时 + 房间过期 ----------

  const timer = setInterval(() => {
    const now = Date.now();
    for (const conn of connBySocket.values()) {
      const anonymous = conn.deviceId.startsWith("anon_");
      // 连上但从未发过消息（端口扫描/探测）：20 秒后静默断开，不记 warn
      if (!conn.sawMessage && conn.connectedAt && now - conn.connectedAt > 20_000) {
        connBySocket.delete(conn.ws);
        if (connByDevice.get(conn.deviceId) === conn) connByDevice.delete(conn.deviceId);
        log.debug(`drop idle connection from ${conn.remoteAddr ?? "?"}`);
        conn.ws.close(4007, "idle connection");
        continue;
      }
      if (now - conn.lastBeatAt > HEARTBEAT_TIMEOUT_MS) {
        if (anonymous) log.debug(`heartbeat timeout (unidentified) from ${conn.remoteAddr ?? "?"}`);
        else log.warn(`heartbeat timeout: ${conn.deviceId}`);
        leaveRoom(conn, "heartbeat_timeout");
        connBySocket.delete(conn.ws);
        if (connByDevice.get(conn.deviceId) === conn) connByDevice.delete(conn.deviceId);
        conn.ws.close(4008, "heartbeat timeout");
      }
    }
    for (const room of rooms.sweepExpired()) {
      log.info(`room ${room.roomCode} expired`);
      for (const member of room.peersList) {
        send(member, "room.ended", { reason: "expired" });
        member.roomId = undefined;
      }
    }
  }, 5_000);
  timer.unref();

  return {
    http,
    wss,
    rooms,
    listen(port = config.port, host = config.host) {
      return new Promise((resolve, reject) => {
        const bind = (p: number, h: string): void => {
          const cleanup = () => {
            http.off("error", onError);
            wss.off("error", onError);
          };
          const onError = (err: Error) => {
            cleanup();
            // 默认监听 "::" 以同时支持 IPv6 与 IPv4；系统禁用 IPv6 时回落到 0.0.0.0
            const code = (err as NodeJS.ErrnoException).code;
            if (h === "::" && (code === "EADDRNOTAVAIL" || code === "EAFNOSUPPORT" || code === "EINVAL")) {
              log.warn("IPv6 不可用，改用 0.0.0.0 监听", { error: err.message });
              bind(p, "0.0.0.0");
              return;
            }
            reject(err);
          };
          http.once("error", onError);
          // WebSocketServer 会把底层 http server 的 listen EADDRINUSE 转发成自己的 error
          wss.once("error", onError);
          http.listen(p, h, () => {
            cleanup();
            const addr = http.address() as AddressInfo;
            listeningPort = addr.port;
            log.info(`listening on ${h}:${addr.port}`);
            startBeacon();
            resolve(addr.port);
          });
        };
        bind(port, host);
      });
    },
    port() {
      const addr = http.address();
      return typeof addr === "object" && addr ? addr.port : 0;
    },
    async close() {
      clearInterval(timer);
      stopBeacon();
      for (const ws of wss.clients) ws.close(1001, "server shutting down");
      await new Promise<void>((resolve) => wss.close(() => resolve()));
      await new Promise<void>((resolve, reject) => http.close((err) => (err ? reject(err) : resolve())));
    },
  };
}
