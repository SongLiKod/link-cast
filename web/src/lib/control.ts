/**
 * 反向控制通道（§9.4 FR-CTRL）
 * - 发送侧：在画布上捕获指针/滚轮/键盘/粘贴 → 归一化控制帧（带 seq 防乱序）
 * - 接收侧：seq 校验后交由应用处理；Web 端仅能注入本页（能力边界，系统级注入由原生端实现）
 */
import { acceptControlSeq, parseFrame, type CtrlFrame } from "@linkcast/protocol";

const POINTER_INTERVAL_MS = 30;

export interface ControlCaptureOptions {
  enabled: () => boolean;
  send: (frame: CtrlFrame) => void;
}

/** 在画布元素上捕获控制输入，返回解绑函数 */
export function attachControlCapture(el: HTMLElement, opts: ControlCaptureOptions): () => void {
  let seq = 0;
  let lastPointerSent = 0;

  const nextSeq = (): number => ++seq;
  const norm = (ev: PointerEvent | MouseEvent | WheelEvent | KeyboardEvent): { x: number; y: number } => {
    const rect = el.getBoundingClientRect();
    const cx = "clientX" in ev ? ev.clientX : rect.left + rect.width / 2;
    const cy = "clientY" in ev ? ev.clientY : rect.top + rect.height / 2;
    return {
      x: rect.width > 0 ? Math.min(1, Math.max(0, (cx - rect.left) / rect.width)) : 0,
      y: rect.height > 0 ? Math.min(1, Math.max(0, (cy - rect.top) / rect.height)) : 0,
    };
  };

  const onPointerMove = (ev: PointerEvent): void => {
    if (!opts.enabled()) return;
    const now = Date.now();
    if (now - lastPointerSent < POINTER_INTERVAL_MS) return;
    lastPointerSent = now;
    const { x, y } = norm(ev);
    opts.send({ ch: "ctrl", t: "pointer", x: round(x), y: round(y), seq: nextSeq() });
  };

  const onPointerDown = (ev: PointerEvent): void => {
    if (!opts.enabled()) return;
    const { x, y } = norm(ev);
    opts.send({ ch: "ctrl", t: "mouse", btn: buttonOf(ev.button), act: "down", x: round(x), y: round(y), seq: nextSeq() });
    el.setPointerCapture?.(ev.pointerId);
  };

  const onPointerUp = (ev: PointerEvent): void => {
    if (!opts.enabled()) return;
    const { x, y } = norm(ev);
    opts.send({ ch: "ctrl", t: "mouse", btn: buttonOf(ev.button), act: "up", x: round(x), y: round(y), seq: nextSeq() });
  };

  const onWheel = (ev: WheelEvent): void => {
    if (!opts.enabled()) return;
    ev.preventDefault();
    const { x, y } = norm(ev);
    opts.send({ ch: "ctrl", t: "mouse", btn: "middle", act: "wheel", delta: Math.round(ev.deltaY), x: round(x), y: round(y), seq: nextSeq() });
  };

  const onKey = (ev: KeyboardEvent): void => {
    if (!opts.enabled()) return;
    if (ev.metaKey || ev.ctrlKey) return; // 组合快捷键不跨端注入（安全边界）
    ev.preventDefault();
    opts.send({ ch: "ctrl", t: "key", act: ev.type === "keydown" ? "down" : "up", code: ev.code, meta: ev.altKey, seq: nextSeq() });
  };

  const onPaste = (ev: ClipboardEvent): void => {
    if (!opts.enabled()) return;
    const text = ev.clipboardData?.getData("text/plain") ?? "";
    if (!text) return;
    ev.preventDefault();
    opts.send({ ch: "ctrl", t: "paste", text, isSensitive: false, seq: nextSeq() });
  };

  el.tabIndex = 0;
  el.addEventListener("pointermove", onPointerMove as EventListener);
  el.addEventListener("pointerdown", onPointerDown as EventListener);
  el.addEventListener("pointerup", onPointerUp as EventListener);
  el.addEventListener("wheel", onWheel as EventListener as EventListener, { passive: false });
  el.addEventListener("keydown", onKey as EventListener);
  el.addEventListener("keyup", onKey as EventListener);
  el.addEventListener("paste", onPaste as EventListener);

  return () => {
    el.removeEventListener("pointermove", onPointerMove as EventListener);
    el.removeEventListener("pointerdown", onPointerDown as EventListener);
    el.removeEventListener("pointerup", onPointerUp as EventListener);
    el.removeEventListener("wheel", onWheel as EventListener as EventListener);
    el.removeEventListener("keydown", onKey as EventListener);
    el.removeEventListener("keyup", onKey as EventListener);
    el.removeEventListener("paste", onPaste as EventListener);
  };
}

function round(v: number): number {
  return Math.round(v * 1e4) / 1e4;
}

function buttonOf(button: number): "left" | "right" | "middle" {
  return button === 2 ? "right" : button === 1 ? "middle" : "left";
}

/** 控制帧收件箱：解析 + seq 防重放 */
export class ControlInbox {
  private lastSeq = 0;
  private dropped = 0;

  constructor(private readonly onFrame: (frame: CtrlFrame) => void) {}

  get stats(): { lastSeq: number; dropped: number } {
    return { lastSeq: this.lastSeq, dropped: this.dropped };
  }

  receive(raw: string): CtrlFrame | null {
    const parsed = parseFrame(raw);
    if (!parsed || parsed.ch !== "ctrl") return null;
    if (!acceptControlSeq(this.lastSeq, parsed.seq)) {
      this.dropped += 1;
      return null;
    }
    this.lastSeq = parsed.seq;
    this.onFrame(parsed);
    return parsed;
  }
}

/**
 * Web 端控制应用：把远端控制帧注入**当前页面**（能力边界演示）。
 * 系统级输入注入由 Android/桌面原生端实现（FR-CTRL-01/04）。
 */
export function applyControlFrame(frame: CtrlFrame, target: HTMLElement): void {
  const rect = target.getBoundingClientRect();
  const nx = "x" in frame && typeof frame.x === "number" ? frame.x : 0.5;
  const ny = "y" in frame && typeof frame.y === "number" ? frame.y : 0.5;
  const clientX = rect.left + nx * rect.width;
  const clientY = rect.top + ny * rect.height;

  switch (frame.t) {
    case "pointer": {
      target.dispatchEvent(
        new PointerEvent("pointermove", { bubbles: true, clientX, clientY, pointerId: 1, pointerType: "mouse" }),
      );
      break;
    }
    case "mouse": {
      if (frame.act === "wheel") {
        target.dispatchEvent(new WheelEvent("wheel", { bubbles: true, clientX, clientY, deltaY: frame.delta ?? 0, cancelable: true }));
      } else {
        const type = frame.act === "down" ? "mousedown" : "mouseup";
        target.dispatchEvent(
          new MouseEvent(type, { bubbles: true, clientX, clientY, button: frame.btn === "right" ? 2 : frame.btn === "middle" ? 1 : 0 }),
        );
      }
      break;
    }
    case "key": {
      const target0: EventTarget = document.activeElement ?? document.body;
      target0.dispatchEvent(new KeyboardEvent(frame.act === "down" ? "keydown" : "keyup", { bubbles: true, code: frame.code, key: frame.code }));
      break;
    }
    case "paste": {
      target.dispatchEvent(new ClipboardEvent("paste", { bubbles: true, clipboardData: new DataTransfer() }));
      // 文本由上层通过剪贴板同步处理（需要用户手势/权限）
      break;
    }
  }
}
