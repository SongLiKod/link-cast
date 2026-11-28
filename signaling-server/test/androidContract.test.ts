/**
 * Android 发送端 ↔ 信令服务 契约测试（§4.3 各端镜像类型以契约测试保证一致）
 *
 * 这里逐字复刻 android/app/src/main/java/app/linkcast/cast/Msg.kt 产出的载荷，
 * 锁住 Android 端实际发出的 JSON 形状，防止协议演进时原生端静默失配。
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import WebSocket from "ws";
import { envelope, webCapability, type Peer, type RoomSummary } from "@linkcast/protocol";
import { loadConfig } from "../src/config.ts";
import { createAppServer, type AppServer } from "../src/server.ts";

interface Msg {
  v: number;
  id: string;
  ts: number;
  type: string;
  payload: Record<string, any>;
}

class Client {
  readonly msgs: Msg[] = [];
  private readonly waiters: Array<{ match: (m: Msg) => boolean; resolve: (m: Msg) => void }> = [];

  private constructor(readonly ws: WebSocket) {
    ws.on("message", (data) => {
      const m = JSON.parse(data.toString()) as Msg;
      this.msgs.push(m);
      for (let i = this.waiters.length - 1; i >= 0; i--) {
        const w = this.waiters[i]!;
        if (w.match(m)) {
          this.waiters.splice(i, 1);
          w.resolve(m);
        }
      }
    });
  }

  static connect(port: number): Promise<Client> {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(`ws://127.0.0.1:${port}`);
      const c = new Client(ws);
      ws.once("open", () => resolve(c));
      ws.once("error", reject);
    });
  }

  send(type: string, payload: unknown): void {
    this.ws.send(JSON.stringify(envelope(type, payload)));
  }

  waitFor(type: string, timeoutMs = 3000): Promise<Msg> {
    const buffered = this.msgs.find((m) => m.type === type);
    if (buffered) {
      this.msgs.splice(this.msgs.indexOf(buffered), 1);
      return Promise.resolve(buffered);
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error(`timeout waiting for ${type}`)), timeoutMs);
      this.waiters.push({
        match: (m) => m.type === type,
        resolve: (m) => {
          clearTimeout(timer);
          const i = this.msgs.indexOf(m);
          if (i >= 0) this.msgs.splice(i, 1);
          resolve(m);
        },
      });
    });
  }

  close(): void {
    this.ws.close();
  }
}

/** 与 Msg.device() 逐字段一致（Android 发送端） */
function androidDevice(name = "Google Pixel 手机"): Peer & Record<string, unknown> {
  const codec = { codec: "H264", profile: "high", hw: true };
  return {
    deviceId: "dv_0123456789abcdef",
    deviceName: name,
    platform: "android",
    role: "sender",
    caps: {
      platform: "android",
      role: "sender",
      deviceName: name,
      version: "0.2.0",
      build: 3,
      capture: {
        screen: true,
        // Android MediaProjection 只有整屏粒度，窗口/标签页是平台限制而非未实现
        window: false,
        tab: false,
        // 实际取值 = 勾选系统声音 && Android 10+ && 已授予麦克风权限
        audioSystem: true,
        audioMic: false,
        maxFps: [30, 60],
        maxRes: { w: 1080, h: 2400 },
      },
      codecs: [codec],
      decoders: [codec],
      control: { canReceiveInput: true, canSendInput: false, clipboard: false, fileDrag: false, gamepad: false },
      display: { ratio: "fit", rotate: true },
      recorder: { formats: ["mp4"], screenshot: false },
      privacy: { appBlacklist: false, notificationFilter: false },
    },
    conn: "none",
    trust: "pending",
    joinedAt: Date.now(),
  } as never;
}

/** 与 Receiver.tsx doJoin() 一致（Web 接收端） */
function webReceiver(): Peer {
  return {
    deviceId: "dv_webreceiver0001",
    deviceName: "Chrome 观看端",
    platform: "web",
    role: "receiver",
    caps: webCapability({ deviceName: "Chrome 观看端", role: "receiver", canCaptureScreen: false }),
    conn: "none",
    trust: "pending",
    joinedAt: Date.now(),
  };
}

const config = loadConfig({ LOG_LEVEL: "error", PORT: "0" });

test("Android 发送端：room.create → 房间码 → 观看端加入 → RTC/控制/统计全链路", async (t) => {
  const server: AppServer = createAppServer({ ...config, host: "127.0.0.1" });
  const port = await server.listen(0, "127.0.0.1");
  t.after(async () => {
    await server.close();
  });

  // 1) Android 首连即建房（修复点：此前 Android 从未发送 room.create）
  const sender = await Client.connect(port);
  sender.send("room.create", { mode: "open", device: androidDevice() });

  const state = await sender.waitFor("room.state");
  const room = state.payload.room as RoomSummary;
  assert.match(room.roomCode, /^\d{6}$/, "应下发 6 位数字房间码");
  assert.ok(room.qrToken.length >= 8, "应下发 qrToken 供断线重入");
  assert.equal(room.ownerDeviceId, "dv_0123456789abcdef");
  assert.equal(room.peers.length, 1, "房主应在成员列表中");

  // 2) Web 接收端凭房间码加入
  const receiver = await Client.connect(port);
  receiver.send("room.join", { kind: "code", roomCode: room.roomCode, device: webReceiver() });
  await receiver.waitFor("room.state");

  const joined = await sender.waitFor("peer.joined");
  assert.equal(joined.payload.peer.deviceId, "dv_webreceiver0001");

  // 3) RTC 信令双向转发（Android 侧读 from/sdp/candidate/sdpMid/sdpMLineIndex）
  sender.send("rtc.offer", { to: "dv_webreceiver0001", sdp: "v=0\r\noffer" });
  const offer = await receiver.waitFor("rtc.offer");
  assert.equal(offer.payload.from, "dv_0123456789abcdef");
  assert.equal(offer.payload.sdp, "v=0\r\noffer");

  receiver.send("rtc.answer", { to: "dv_0123456789abcdef", sdp: "v=0\r\nanswer" });
  const answer = await sender.waitFor("rtc.answer");
  assert.equal(answer.payload.from, "dv_webreceiver0001");
  assert.equal(answer.payload.sdp, "v=0\r\nanswer");

  receiver.send("rtc.candidate", {
    to: "dv_0123456789abcdef",
    candidate: "candidate:1 1 udp 2122252543 192.168.1.7 54321 typ host",
    sdpMid: "0",
    sdpMLineIndex: 0,
  });
  const ice = await sender.waitFor("rtc.candidate");
  assert.equal(ice.payload.from, "dv_webreceiver0001");
  assert.equal(ice.payload.sdpMid, "0");
  assert.equal(ice.payload.sdpMLineIndex, 0);

  // 4) 控制权：观看端请求 → Android 授权/拒绝（MainActivity 弹窗回发）
  receiver.send("ctrl.request", { to: "dv_0123456789abcdef", scope: "input" });
  const req = await sender.waitFor("ctrl.request");
  assert.equal(req.payload.from, "dv_webreceiver0001");

  sender.send("ctrl.grant", { to: "dv_webreceiver0001", scope: "input" });
  const grant = await receiver.waitFor("ctrl.grant");
  assert.equal(grant.payload.from, "dv_0123456789abcdef");

  // 5) 统计上报
  sender.send("stats.report", { stage: "encode", rttMs: 12, lossPct: 0, bitrateKbps: 4200, fps: 30, e2eLatencyMs: 0 });
  const ack = await sender.waitFor("stats.ack");
  assert.equal(ack.payload.ok, true);

  sender.close();
  receiver.close();
});

test("Android 断线重入：房间被回收时 qrToken 入房返回 4001（触发端侧重建房）", async (t) => {
  const server: AppServer = createAppServer({ ...config, host: "127.0.0.1" });
  const port = await server.listen(0, "127.0.0.1");
  t.after(async () => {
    await server.close();
  });

  const sender = await Client.connect(port);
  sender.send("room.create", { mode: "open", device: androidDevice() });
  const state = await sender.waitFor("room.state");
  const room = state.payload.room as RoomSummary;

  // 信令断开且房间内无其他成员 → 房间被回收
  sender.close();
  await new Promise((r) => setTimeout(r, 150));

  const rejoined = await Client.connect(port);
  rejoined.send("room.join", { kind: "qr", qrToken: room.qrToken, device: androidDevice() });
  const err = await rejoined.waitFor("error");
  assert.equal(err.payload.code, 4001, "空房间被回收后 qrToken 入房应报 4001，端侧据此重建房间");

  // 端侧收到 4001 后回退到 room.create，应能拿到新房间码
  rejoined.send("room.create", { mode: "open", device: androidDevice() });
  const next = await rejoined.waitFor("room.state");
  assert.notEqual((next.payload.room as RoomSummary).roomCode, room.roomCode);
  rejoined.close();
});
