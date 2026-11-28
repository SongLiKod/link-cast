import { test } from "node:test";
import assert from "node:assert/strict";
import WebSocket from "ws";
import { envelope, webCapability, type Capability, type Peer, type RoomSummary } from "@linkcast/protocol";
import { loadConfig } from "../src/config.ts";
import { createAppServer, type AppServer } from "../src/server.ts";

interface Msg {
  v: number;
  id: string;
  ts: number;
  type: string;
  payload: Record<string, unknown>;
}

class TestClient {
  readonly msgs: Msg[] = [];
  private readonly waiters: Array<{ match: (m: Msg) => boolean; resolve: (m: Msg) => void }> = [];
  closed = false;
  closeCode = 0;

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
    ws.on("close", (code) => {
      this.closed = true;
      this.closeCode = code;
    });
  }

  static connect(port: number): Promise<TestClient> {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(`ws://127.0.0.1:${port}`);
      const client = new TestClient(ws);
      ws.once("open", () => resolve(client));
      ws.once("error", reject);
    });
  }

  send(type: string, payload: unknown): void {
    this.ws.send(JSON.stringify(envelope(type, payload)));
  }

  /** 已缓冲命中优先，否则等待新消息 */
  waitFor(type: string, timeoutMs = 3000): Promise<Msg> {
    const buffered = this.msgs.find((m) => m.type === type);
    if (buffered) {
      // 从缓冲中消费，避免重复命中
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
          if (i >= 0) this.msgs.splice(i, 1); // 已消费，避免后续 waitFor 重复命中
          resolve(m);
        },
      });
    });
  }

  take(type: string): Msg | undefined {
    const i = this.msgs.findIndex((m) => m.type === type);
    return i >= 0 ? this.msgs.splice(i, 1)[0] : undefined;
  }

  async expectError(timeoutMs = 2000): Promise<{ code: number; message: string }> {
    const m = await this.waitFor("error", timeoutMs);
    return { code: m.payload.code as number, message: m.payload.message as string };
  }

  close(): void {
    this.ws.close();
  }
}

function makeDevice(deviceId: string, name = deviceId): Peer {
  return {
    deviceId,
    deviceName: name,
    platform: "web",
    role: "both",
    caps: webCapability({ deviceName: name, role: "both", canCaptureScreen: true }),
    conn: "none",
    trust: "pending",
    joinedAt: Date.now(),
  };
}

const config = loadConfig({ LOG_LEVEL: "error", PORT: "0" });

test("signaling server", async (t) => {
  const app: AppServer = createAppServer({ ...config, host: "127.0.0.1" });
  const port = await app.listen(0, "127.0.0.1");

  const clients: TestClient[] = [];
  const connect = async () => {
    const c = await TestClient.connect(port);
    clients.push(c);
    return c;
  };

  t.after(async () => {
    for (const c of clients) c.close();
    await app.close();
  });

  await t.test("创建房间返回 6 位房间码与 qrToken", async () => {
    const a = await connect();
    a.send("room.create", { mode: "open", device: makeDevice("dev_a") });
    const state = await a.waitFor("room.state");
    const room = state.payload.room as RoomSummary;
    assert.match(room.roomCode, /^\d{6}$/);
    assert.ok(room.qrToken.length >= 8);
    assert.equal(room.ownerDeviceId, "dev_a");
    assert.equal(room.peers.length, 1);
    const ent = await a.waitFor("entitlement.update");
    assert.equal((ent.payload.entitlement as { plan: string }).plan, "free");
  });

  let roomCode = "";
  let owner!: TestClient;

  await t.test("第二端按房间码加入并互相感知", async () => {
    owner = await connect();
    owner.send("room.create", { mode: "open", maxPeers: 8, device: makeDevice("dev_owner", "房主") });
    const state = await owner.waitFor("room.state");
    roomCode = (state.payload.room as RoomSummary).roomCode;

    const guest = await connect();
    guest.send("room.join", { kind: "code", roomCode, device: makeDevice("dev_guest", "观众") });
    const joined = await guest.waitFor("room.state");
    const room = joined.payload.room as RoomSummary;
    assert.equal(room.peers.length, 2);
    assert.ok(room.peers.some((p) => p.deviceId === "dev_owner"));

    const peerJoined = await owner.waitFor("peer.joined");
    assert.equal((peerJoined.payload.peer as Peer).deviceId, "dev_guest");
  });

  await t.test("RTC offer/answer/candidate 透传并附带 from", async () => {
    const b = await connect();
    b.send("room.join", { kind: "code", roomCode, device: makeDevice("dev_rtc_b") });
    await b.waitFor("room.state");
    // owner 已在房间中，b 向 owner 发 offer
    b.send("rtc.offer", { to: "dev_owner", sdp: "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\n" });
    const offer = await owner.waitFor("rtc.offer");
    assert.equal(offer.payload.from, "dev_rtc_b");
    assert.ok(String(offer.payload.sdp).startsWith("v=0"));

    b.send("rtc.candidate", { to: "dev_owner", candidate: "candidate:1 1 UDP 123 1.2.3.4 5000 typ host", sdpMid: "0", sdpMLineIndex: 0 });
    const cand = await owner.waitFor("rtc.candidate");
    assert.equal(cand.payload.from, "dev_rtc_b");
  });

  await t.test("目标不在线返回 NOT_IN_ROOM(4007)", async () => {
    const c = await connect();
    c.send("room.join", { kind: "code", roomCode, device: makeDevice("dev_rtc_c") });
    await c.waitFor("room.state");
    c.send("rtc.answer", { to: "dev_not_exist", sdp: "v=0" });
    const err = await c.expectError();
    assert.equal(err.code, 4007);
  });

  await t.test("手动房间号创建 + 占用校验", async () => {
    const o = await connect();
    o.send("room.create", { mode: "open", roomCode: "654321", device: makeDevice("dev_custom") });
    const st = await o.waitFor("room.state");
    assert.equal((st.payload.room as RoomSummary).roomCode, "654321");
    assert.equal((st.payload.room as RoomSummary).danmaku, true);

    const o2 = await connect();
    o2.send("room.create", { mode: "open", roomCode: "654321", device: makeDevice("dev_custom2") });
    const err = await o2.expectError();
    assert.equal(err.code, 6001);
  });

  await t.test("弹幕：房主开关 + 房间广播", async () => {
    const d = await connect();
    d.send("room.join", { kind: "code", roomCode, device: makeDevice("dev_dm", "弹幕观众") });
    await d.waitFor("room.state");

    owner.send("danmaku.send", { text: "你好 😀 弹幕" });
    const got = await d.waitFor("danmaku.new");
    assert.equal(got.payload.text, "你好 😀 弹幕");
    assert.equal(got.payload.from, "dev_owner");
    assert.equal(got.payload.deviceName, "房主");

    owner.send("room.danmaku", { enabled: false });
    const off = await d.waitFor("room.danmaku");
    assert.equal(off.payload.enabled, false);
    d.send("danmaku.send", { text: "关闭后还能发吗" });
    const denied = await d.expectError();
    assert.match(denied.message, /关闭弹幕/);

    owner.send("room.danmaku", { enabled: true });
    const on = await d.waitFor("room.danmaku");
    assert.equal(on.payload.enabled, true);

    d.send("room.danmaku", { enabled: false });
    const notOwner = await d.expectError();
    assert.equal(notOwner.code, 4007);
  });

  await t.test("房间不存在 / 房间码格式错误", async () => {
    const c = await connect();
    c.send("room.join", { kind: "code", roomCode: "999999", device: makeDevice("dev_missing") });
    const err = await c.expectError();
    assert.equal(err.code, 4001);

    c.send("room.join", { kind: "code", roomCode: "abc", device: makeDevice("dev_bad_code") });
    const err2 = await c.expectError();
    assert.equal(err2.code, 6001);
  });

  await t.test("统计上报返回 ack", async () => {
    const c = await connect();
    c.send("room.join", { kind: "code", roomCode, device: makeDevice("dev_stats") });
    await c.waitFor("room.state");
    c.send("stats.report", { stage: "net", rttMs: 12, lossPct: 0.1, bitrateKbps: 6000, fps: 60, e2eLatencyMs: 95 });
    const ack = await c.waitFor("stats.ack");
    assert.equal(ack.payload.ok, true);
  });

  await t.test("ping → pong", async () => {
    const c = await connect();
    c.send("ping", { t: Date.now() });
    const pong = await c.waitFor("pong");
    assert.ok(typeof pong.payload.t === "number");
  });

  await t.test("跨网中继未配置返回 5001", async () => {
    const c = await connect();
    c.send("relay.assign", {});
    const err = await c.expectError();
    assert.equal(err.code, 5001);
  });

  // ---------- 审批模式 ----------
  await t.test("审批模式：待审 → 房主通过/拒绝", async () => {
    const owner2 = await connect();
    owner2.send("room.create", { mode: "approval", device: makeDevice("dev_appr_owner") });
    const state = await owner2.waitFor("room.state");
    const code = (state.payload.room as RoomSummary).roomCode;

    const p1 = await connect();
    p1.send("room.join", { kind: "code", roomCode: code, device: makeDevice("dev_appr_p1") });
    await p1.waitFor("room.pending");
    const req = await owner2.waitFor("room.approval_request");
    assert.equal((req.payload.peer as Peer).deviceId, "dev_appr_p1");
    assert.ok(owner2.msgs.every((m) => m.type !== "peer.joined"), "审批前不应广播 peer.joined");

    // 拒绝
    owner2.send("room.reject", { deviceId: "dev_appr_p1" });
    const rejected = await p1.waitFor("room.rejected");
    assert.equal(rejected.payload.reason, "rejected_by_owner");

    // 通过
    const p2 = await connect();
    p2.send("room.join", { kind: "code", roomCode: code, device: makeDevice("dev_appr_p2") });
    await p2.waitFor("room.pending");
    await p2.waitFor("room.state"); // 消费待审快照，避免与审批后的 room.state 混淆
    await owner2.waitFor("room.approval_request");
    owner2.send("room.approve", { deviceId: "dev_appr_p2" });
    const approved = await p2.waitFor("room.approved");
    assert.equal(approved.payload.roomId, (state.payload.room as RoomSummary).roomId);
    const st = await p2.waitFor("room.state");
    assert.equal((st.payload.room as RoomSummary).peers.length, 2);
  });

  // ---------- 密码模式 ----------
  await t.test("密码模式：错误密码 4003，正确密码可加入", async () => {
    const owner3 = await connect();
    owner3.send("room.create", { mode: "password", password: "123456", device: makeDevice("dev_pwd_owner") });
    const state = await owner3.waitFor("room.state");
    const code = (state.payload.room as RoomSummary).roomCode;
    assert.equal((state.payload.room as RoomSummary).hasPassword, true);

    const bad = await connect();
    bad.send("room.join", { kind: "code", roomCode: code, password: "000000", device: makeDevice("dev_pwd_bad") });
    const err = await bad.expectError();
    assert.equal(err.code, 4003);

    const good = await connect();
    good.send("room.join", { kind: "code", roomCode: code, password: "123456", device: makeDevice("dev_pwd_ok") });
    const st = await good.waitFor("room.state");
    assert.equal((st.payload.room as RoomSummary).peers.length, 2);
  });

  // ---------- 踢除与离房 ----------
  await t.test("房主可踢除设备，被踢端收到 room.kicked", async () => {
    const owner4 = await connect();
    owner4.send("room.create", { mode: "open", device: makeDevice("dev_kick_owner") });
    const state = await owner4.waitFor("room.state");
    const code = (state.payload.room as RoomSummary).roomCode;

    const victim = await connect();
    victim.send("room.join", { kind: "code", roomCode: code, device: makeDevice("dev_kick_victim") });
    await victim.waitFor("room.state");
    await owner4.waitFor("peer.joined");

    owner4.send("room.kick", { deviceId: "dev_kick_victim" });
    const kicked = await victim.waitFor("room.kicked");
    assert.equal(kicked.payload.reason, "kicked_by_owner");
  });

  await t.test("非房主无权踢除", async () => {
    const owner5 = await connect();
    owner5.send("room.create", { mode: "open", device: makeDevice("dev_perm_owner") });
    const state = await owner5.waitFor("room.state");
    const code = (state.payload.room as RoomSummary).roomCode;

    const guest = await connect();
    guest.send("room.join", { kind: "code", roomCode: code, device: makeDevice("dev_perm_guest") });
    await guest.waitFor("room.state");

    guest.send("room.kick", { deviceId: "dev_perm_owner" });
    const err = await guest.expectError();
    assert.equal(err.code, 4007);
  });

  // ---------- QR 加入 ----------
  await t.test("二维码 token 可加入", async () => {
    const owner6 = await connect();
    owner6.send("room.create", { mode: "open", device: makeDevice("dev_qr_owner") });
    const state = await owner6.waitFor("room.state");
    const room = state.payload.room as RoomSummary;

    const scanner = await connect();
    scanner.send("room.join", { kind: "qr", qrToken: room.qrToken, device: makeDevice("dev_qr_scanner") });
    const st = await scanner.waitFor("room.state");
    assert.equal((st.payload.room as RoomSummary).roomId, room.roomId);
  });

  // ---------- 限流（须最后执行，避免影响其他用例）----------
  await t.test("房间码尝试超过 10 次/分钟触发限流", async () => {
    const c = await connect();
    let limited = false;
    for (let i = 0; i < 13; i++) {
      c.send("room.join", { kind: "code", roomCode: "000000", device: makeDevice("dev_rl", `rl_${i}`) });
    }
    // 收集错误，出现 4029 即通过
    for (let i = 0; i < 13 && !limited; i++) {
      try {
        const err = await c.expectError(1500);
        if (err.code === 4029) limited = true;
      } catch {
        break;
      }
    }
    assert.equal(limited, true, "应触发 4029 限流");
  });

  await t.test("健康检查端点", async () => {
    const res = await fetch(`http://127.0.0.1:${port}/healthz`);
    assert.equal(res.status, 200);
    const body = (await res.json()) as { ok: boolean };
    assert.equal(body.ok, true);
  });
});
