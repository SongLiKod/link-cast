import { test } from "node:test";
import assert from "node:assert/strict";
import { FileTransfer, type IncomingFileInfo } from "../src/lib/transfer";

/** 内存回环：把 A 的发送直接投递给 B 的接收，反之亦然 */
function makePair() {
  let a!: FileTransfer;
  let b!: FileTransfer;
  const received: Array<{ blob: Blob; info: IncomingFileInfo }> = [];
  const aborted: Array<{ id: string; reason: string }> = [];

  b = new FileTransfer({
    send: (label, data) => {
      // B → A（确认帧）
      if (typeof data === "string") a.handleText(data);
      return true;
    },
    onFile: (blob, info) => received.push({ blob, info }),
    onAbort: (id, reason) => aborted.push({ id, reason }),
    onMeta: (_info, ack) => ack(true),
  });

  a = new FileTransfer({
    send: (label, data) => {
      // A → B
      if (typeof data === "string") b.handleText(data);
      else b.handleBinary(data);
      return true;
    },
    onAbort: (id, reason) => aborted.push({ id, reason }),
  });

  return { a, b, received, aborted };
}

test("文件传输：往返一致且校验通过", async () => {
  const { a, b, received, aborted } = makePair();
  const bytes = new Uint8Array(300 * 1024);
  for (let i = 0; i < bytes.length; i++) bytes[i] = (i * 31) % 256;
  const file = new File([bytes], "demo.bin", { type: "application/octet-stream" });

  await a.send(file);
  await b.whenSettled();

  assert.equal(aborted.length, 0, JSON.stringify(aborted));
  assert.equal(received.length, 1);
  assert.equal(received[0]!.info.name, "demo.bin");
  assert.equal(received[0]!.blob.size, bytes.length);
  const back = new Uint8Array(await received[0]!.blob.arrayBuffer());
  assert.deepEqual([...back.subarray(0, 64)], [...bytes.subarray(0, 64)]);
});

test("文件传输：分片进度回调递增", async () => {
  let a!: FileTransfer;
  const progresses: number[] = [];
  const bytes = new Uint8Array(200 * 1024);
  const b = new FileTransfer({
    send: (_l, data) => {
      if (typeof data === "string") a.handleText(data);
      return true;
    },
    onFile: () => undefined,
    onMeta: (_i, ack) => ack(true),
  });
  a = new FileTransfer({
    send: (_l, data) => {
      if (typeof data === "string") b.handleText(data);
      else b.handleBinary(data);
      return true;
    },
    onSendProgress: (p) => progresses.push(p.chunksSent),
  });

  await a.send(new File([bytes], "p.bin"));
  assert.ok(progresses.length >= 3, `进度回调过少: ${progresses.length}`);
  assert.equal(progresses[progresses.length - 1], Math.ceil(bytes.length / (64 * 1024)));
  assert.deepEqual([...progresses], [...progresses].sort((x, y) => x - y));
});

test("文件传输：拒绝未确认的文件头（ack 超时走 reject 路径由 send 抛错）", async () => {
  let a!: FileTransfer;
  const b = new FileTransfer({
    send: (_l, data) => {
      if (typeof data === "string") a.handleText(data);
      return true;
    },
    onFile: () => assert.fail("不应收到文件"),
    onMeta: (_i, ack) => ack(false, "空间不足"),
  });
  a = new FileTransfer({
    send: (_l, data) => {
      if (typeof data === "string") b.handleText(data);
      else b.handleBinary(data);
      return true;
    },
  });

  await assert.rejects(() => a.send(new File([new Uint8Array(8)], "x.bin")), /拒绝|未确认/);
});

test("文件传输：接收/下载回执与提醒", async () => {
  let a!: FileTransfer;
  let b!: FileTransfer;
  const receipts: string[] = [];
  const reminds: Array<{ fileId: string; name?: string }> = [];

  b = new FileTransfer({
    send: (_l, data) => {
      if (typeof data === "string") a.handleText(data);
      return true;
    },
    onFile: (blob, info) => {
      assert.equal(info.name, "receipt.txt");
      assert.equal(blob.size, 3);
      b.notifyReceived(info.fileId);
      b.notifyDownloaded(info.fileId);
    },
    onMeta: (_i, ack) => ack(true),
    onRemind: (fileId, name) => reminds.push({ fileId, name }),
  });
  a = new FileTransfer({
    send: (_l, data) => {
      if (typeof data === "string") b.handleText(data);
      else b.handleBinary(data);
      return true;
    },
    onPeerReceived: (fileId) => receipts.push(`received:${fileId}`),
    onPeerDownloaded: (fileId) => receipts.push(`downloaded:${fileId}`),
  });

  const fileId = await a.send(new File(["abc"], "receipt.txt"), "fj_demo_peer1");
  await b.whenSettled();
  assert.equal(fileId, "fj_demo_peer1");
  assert.deepEqual(receipts, ["received:fj_demo_peer1", "downloaded:fj_demo_peer1"]);

  assert.equal(a.remind(fileId, "receipt.txt"), true);
  assert.deepEqual(reminds, [{ fileId: "fj_demo_peer1", name: "receipt.txt" }]);
});
