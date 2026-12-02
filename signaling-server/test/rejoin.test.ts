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
  payload: Record<string, unknown>;
}

class TestClient {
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

test("owner can rejoin the same room while viewers remain", async (t) => {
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

  const roomCode = "654322";
  const ownerDevice = makeDevice("dev_rejoin_owner", "sender");
  const guestDevice = makeDevice("dev_rejoin_guest", "viewer");

  // 1) 房主建房，观看端加入
  const owner1 = await connect();
  owner1.send("room.create", { mode: "open", roomCode, device: ownerDevice });
  const state1 = await owner1.waitFor("room.state");
  const room1 = state1.payload.room as RoomSummary;
  assert.equal(room1.roomCode, roomCode);

  const guest = await connect();
  guest.send("room.join", { kind: "code", roomCode, device: guestDevice });
  await guest.waitFor("room.state");

  // 2) 房主断线（手机断网/进程被回收），观看端仍在房间
  owner1.close();
  await new Promise((r) => setTimeout(r, 150));

  // 3) 房主用同一个房间号重新 create：应该接管原房间，而不是 6001
  const owner2 = await connect();
  owner2.send("room.create", { mode: "open", roomCode, device: ownerDevice });
  const state2 = await owner2.waitFor("room.state");
  const room2 = state2.payload.room as RoomSummary;
  assert.equal(room2.roomCode, roomCode);
  assert.equal(room2.ownerDeviceId, ownerDevice.deviceId);
  assert.ok(room2.peers.some((p) => p.deviceId === guestDevice.deviceId), "viewer should still be in the room");

  // 4) 观看端应收到房主重新加入的通知
  const joined = await guest.waitFor("peer.joined");
  assert.equal((joined.payload.peer as Peer).deviceId, ownerDevice.deviceId);
});
