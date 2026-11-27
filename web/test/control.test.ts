import { test } from "node:test";
import assert from "node:assert/strict";
import { ControlInbox } from "../src/lib/control.ts";

test("ControlInbox 按序接收并记录最后 seq", () => {
  const got: number[] = [];
  const inbox = new ControlInbox((f) => got.push(f.seq));
  assert.ok(inbox.receive(JSON.stringify({ ch: "ctrl", t: "pointer", x: 0.1, y: 0.2, seq: 1 })));
  assert.ok(inbox.receive(JSON.stringify({ ch: "ctrl", t: "pointer", x: 0.3, y: 0.4, seq: 2 })));
  assert.deepEqual(got, [1, 2]);
  assert.equal(inbox.stats.lastSeq, 2);
});

test("ControlInbox 丢弃乱序/重放与异常跳变", () => {
  const got: number[] = [];
  const inbox = new ControlInbox((f) => got.push(f.seq));
  inbox.receive(JSON.stringify({ ch: "ctrl", t: "key", act: "down", code: "KeyA", seq: 10 }));
  // 回放旧序号 → 丢弃
  assert.equal(inbox.receive(JSON.stringify({ ch: "ctrl", t: "key", act: "up", code: "KeyA", seq: 10 })), null);
  assert.equal(inbox.receive(JSON.stringify({ ch: "ctrl", t: "key", act: "down", code: "KeyB", seq: 4 })), null);
  // 异常大跳变 → 丢弃
  assert.equal(inbox.receive(JSON.stringify({ ch: "ctrl", t: "pointer", x: 0.5, y: 0.5, seq: 99999 })), null);
  assert.deepEqual(got, [10]);
  assert.equal(inbox.stats.dropped, 3);
  // 正常后续仍可接收
  assert.ok(inbox.receive(JSON.stringify({ ch: "ctrl", t: "pointer", x: 0.5, y: 0.5, seq: 11 })));
  assert.deepEqual(got, [10, 11]);
});

test("ControlInbox 拒绝非控制通道与非法 JSON", () => {
  const inbox = new ControlInbox(() => assert.fail("不应触达"));
  assert.equal(inbox.receive("not json"), null);
  assert.equal(inbox.receive(JSON.stringify({ ch: "file", t: "done", fileId: "f1" })), null);
  assert.equal(inbox.receive(JSON.stringify({ ch: "ctrl", t: "unknown", seq: 1 })), null);
  assert.equal(inbox.receive(JSON.stringify({ ch: "ctrl", t: "pointer", x: 0, y: 0 })), null); // 缺 seq
});
