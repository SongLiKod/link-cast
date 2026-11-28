import { test } from "node:test";
import assert from "node:assert/strict";
import {
  envelope,
  parseEnvelope,
  isPeer,
  isRtcSignal,
  webCapability,
  negotiateCodec,
  parseFrame,
  acceptControlSeq,
  encodeFileChunk,
  decodeFileChunk,
  FILE_CHUNK_SIZE,
  QUALITY_PRESETS,
  PROTOCOL_VERSION,
} from "../src/index.ts";

test("envelope 生成合法信封且 parse 通过", () => {
  const env = envelope("room.leave", { reason: "user" });
  const res = parseEnvelope(JSON.stringify(env));
  assert.equal(res.ok, true);
  if (res.ok) {
    assert.equal(res.env.type, "room.leave");
    assert.equal(res.env.v, PROTOCOL_VERSION);
  }
});

test("parseEnvelope 拒绝非法输入", () => {
  assert.equal(parseEnvelope("not json").ok, false);
  assert.equal(parseEnvelope('{"v":99,"id":"a","ts":1,"type":"x","payload":{}}').ok, false);
  assert.equal(parseEnvelope('{"v":1,"id":"a","ts":1,"type":"x"}').ok, false);
  assert.equal(parseEnvelope("[1,2,3]").ok, false);
});

test("webCapability 满足 isPeer 校验", () => {
  const peer = {
    deviceId: "dv_1",
    deviceName: "测试浏览器",
    platform: "web" as const,
    role: "both" as const,
    caps: webCapability({ deviceName: "测试浏览器", role: "both", canCaptureScreen: true }),
    conn: "none" as const,
    trust: "pending" as const,
    joinedAt: Date.now(),
  };
  assert.equal(isPeer(peer), true);
  assert.equal(isPeer({ ...peer, caps: undefined }), false);
});

test("negotiateCodec 取交集且 AV1 优先、H264 兜底", () => {
  const sender = [
    { codec: "H264" as const, hw: true },
    { codec: "AV1" as const, hw: true },
  ];
  const receiver = [
    { codec: "AV1" as const, hw: false },
    { codec: "H264" as const, hw: true },
  ];
  assert.equal(negotiateCodec(sender, receiver)?.codec, "AV1");
  assert.equal(negotiateCodec(sender, [{ codec: "H264", hw: true }])?.codec, "H264");
  assert.equal(negotiateCodec(sender, [{ codec: "VP8", hw: true }]), null);
});

test("isRtcSignal 校验", () => {
  assert.equal(isRtcSignal({ to: "dv_2", sdp: "v=0" }), true);
  assert.equal(isRtcSignal({ sdp: "v=0" }), false);
  assert.equal(isRtcSignal("x"), false);
});

test("数据通道帧解析", () => {
  assert.equal(parseFrame('{"ch":"ctrl","t":"pointer","x":0.1,"y":0.2,"seq":1}')?.ch, "ctrl");
  assert.equal(parseFrame('{"ch":"file","t":"done","fileId":"f1"}')?.ch, "file");
  assert.equal(parseFrame('{"ch":"rec","t":"start"}')?.ch, "rec");
  assert.equal(parseFrame('{"ch":"meta","t":"latency.sample","captureTs":1}')?.ch, "meta");
  assert.equal(parseFrame('{"ch":"unknown","t":"x"}'), null);
  assert.equal(parseFrame("garbage"), null);
});

test("控制序号拒绝回退与异常跳变", () => {
  assert.equal(acceptControlSeq(10, 11), true);
  assert.equal(acceptControlSeq(10, 10), false);
  assert.equal(acceptControlSeq(10, 5), false);
  assert.equal(acceptControlSeq(10, 10_000), false);
});

test("免费档不含进阶画质", () => {
  const paid = QUALITY_PRESETS.filter((p) => p.requiresEntitlement);
  assert.ok(paid.every((p) => p.maxHeight > 1080 || p.fps > 60));
  assert.ok(QUALITY_PRESETS.some((p) => p.id === "hd" && !p.requiresEntitlement));
});

test("文件分片二进制编解码往返一致", () => {
  const payload = new Uint8Array([1, 2, 3, 250, 251]);
  const buf = encodeFileChunk("f_abc", 42, payload);
  const decoded = decodeFileChunk(buf);
  assert.ok(decoded);
  assert.equal(decoded.fileId, "f_abc");
  assert.equal(decoded.index, 42);
  assert.deepEqual([...decoded.data], [...payload]);

  const empty = decodeFileChunk(new ArrayBuffer(2));
  assert.equal(empty, null);
  const wrongType = new ArrayBuffer(8);
  new DataView(wrongType).setUint8(0, 9);
  assert.equal(decodeFileChunk(wrongType), null);
});

test("文件分片：空 payload 与边界尺寸", () => {
  const buf = encodeFileChunk("x", 0, new Uint8Array(0));
  const decoded = decodeFileChunk(buf);
  assert.ok(decoded);
  assert.equal(decoded.data.byteLength, 0);
});

test("文件分片整帧不超过 SCTP a=max-message-size(65536)", () => {
  // WebRTC DataChannel 单条消息上限 65536B；帧头超限会让 >64KB 的文件
  // 在真实通道上报 "Message too large"，而 mock 传输的用例测不出来。
  const longId = "f_" + "0".repeat(40);
  const idLen = new TextEncoder().encode(longId).length;
  const header = 1 + 2 + idLen + 4;
  assert.ok(FILE_CHUNK_SIZE + header <= 65536, `整帧 ${FILE_CHUNK_SIZE + header}B > 65536B`);
  const buf = encodeFileChunk(longId, 0xffffffff, new Uint8Array(FILE_CHUNK_SIZE));
  assert.equal(buf.byteLength, FILE_CHUNK_SIZE + header);
  assert.ok(buf.byteLength <= 65536);
});

test("文件分片字节布局与 Android FileReceiver.onBinary 逐字段一致", () => {
  // 布局：[u8 type][u16 idLen][id][u32 index][payload]，多字节字段均为大端（DataView 默认）
  const id = "f_abc";
  const data = new Uint8Array([9, 8, 7]);
  const buf = encodeFileChunk(id, 0x01020304, data);
  const view = new DataView(buf);
  const bytes = new Uint8Array(buf);
  const idBytes = new TextEncoder().encode(id);
  assert.equal(view.getUint8(0), 1);
  assert.equal(view.getUint16(1), idBytes.length);
  assert.deepEqual([...bytes.subarray(3, 3 + idBytes.length)], [...idBytes]);
  const idxOff = 3 + idBytes.length;
  assert.equal(view.getUint32(idxOff), 0x01020304);
  assert.deepEqual([...bytes.subarray(idxOff + 4)], [...data]);
});
