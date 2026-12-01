/**
 * 信令客户端：WebSocket 封装
 * - 消息事件订阅 + 一次性 waitFor
 * - 心跳（10s ping / 25s 超时，§6.5）
 * - 断线指数退避重连（0.5s → 15s）+ 重连后重放恢复回调
 */
import { envelope, HEARTBEAT_INTERVAL_MS, HEARTBEAT_TIMEOUT_MS } from "@linkcast/protocol";

export type SignalStatus = "connecting" | "open" | "reconnecting" | "closed";

type Handler = (payload: Record<string, unknown>, type: string) => void;

export interface SignalingOptions {
  url?: string;
  onStatus?: (status: SignalStatus, detail?: { attempt: number; delayMs: number }) => void;
  /** 非首次建立连接（断线重连成功）时回调，用于重新入房（§6.5 恢复） */
  onReopen?: () => void;
}

export function defaultSignalUrl(): string {
  const env = import.meta.env?.VITE_SIGNALING_URL as string | undefined;
  // Windows 桌面端由 preload 注入（8787 被占用时可能自动切换端口）
  const injected = typeof window !== "undefined" ? window.__LINKCAST_SIGNALING_URL__ : undefined;
  const proto = location.protocol === "https:" ? "wss" : "ws";
  // 接收页链接可携带 ?signal=<port|host:port|ws(s)://...>（桌面端/自定义服务器）
  const hash = location.hash.replace(/^#/, "");
  const q = hash.indexOf("?");
  const hashParams = new URLSearchParams(q >= 0 ? hash.slice(q + 1) : "");
  const signalParam = new URLSearchParams(location.search).get("signal") ?? hashParams.get("signal");
  // 链接里显式指定的优先级最高
  if (signalParam) {
    const v = signalParam.trim();
    if (/^wss?:\/\//i.test(v)) return v;
    if (/^\d+$/.test(v)) return `${proto}://${hostForUrl(location.hostname)}:${v}`;
    if (/^(\[[0-9a-fA-F:]+\]|[A-Za-z0-9.-]+):\d+$/.test(v)) return `${proto}://${v}`;
  }
  // 用户手动设置的服务器（设置里填的 host:port）
  try {
    const custom = localStorage.getItem("linkcast.signalUrl");
    if (custom) {
      const c = custom.trim();
      if (/^wss?:\/\//i.test(c)) return c;
      if (/^\d+$/.test(c)) return `${proto}://${hostForUrl(location.hostname)}:${c}`;
      if (/^(\[[0-9a-fA-F:]+\]|[A-Za-z0-9.-]+):\d+$/.test(c)) return `${proto}://${c}`;
    }
  } catch {
    /* 隐私模式忽略 */
  }
  if (env) return env;
  if (injected) return injected;
  // IPv6 字面量必须带方括号，否则 URL 解析失败
  const host = hostForUrl(location.hostname);
  // 开发环境走 Vite 同源代理（见 vite.config.ts 的 /signal），
  // 否则 HTTPS 页面直连 ws://host:8787 会被浏览器按混合内容拦截。
  if (import.meta.env?.DEV) return `${proto}://${location.host}/signal`;
  return `${proto}://${host || "127.0.0.1"}:8787`;
}

/** 把 IPv6 字面量转成 URL 可用的主机部分（补方括号） */
export function hostForUrl(hostname: string): string {
  if (!hostname) return "";
  if (hostname.startsWith("[") || !hostname.includes(":")) return hostname;
  return `[${hostname}]`;
}

/** 信令服务的 HTTP 基地址（用于 /net、/healthz 等 REST 接口） */
export function signalHttpBase(): string {
  try {
    const u = new URL(defaultSignalUrl());
    u.protocol = u.protocol === "wss:" ? "https:" : "http:";
    u.pathname = "";
    u.search = "";
    u.hash = "";
    return u.origin;
  } catch {
    return "";
  }
}

interface Queued {
  type: string;
  payload: unknown;
}

export class SignalingClient {
  private ws: WebSocket | null = null;
  private readonly handlers = new Map<string, Set<Handler>>();
  private readonly waiters: Array<{ match: (m: { type: string; payload: Record<string, unknown> }) => boolean; resolve: (m: { type: string; payload: Record<string, unknown> }) => void; reject: (e: Error) => void; timer: ReturnType<typeof setTimeout> }> = [];
  private heartbeat: ReturnType<typeof setInterval> | null = null;
  private lastPongAt = 0;
  private attempt = 0;
  private closedByUser = false;
  private backoff: ReturnType<typeof setTimeout> | null = null;
  private outbox: Queued[] = [];
  private openPromise: { resolve: () => void; reject: (e: Error) => void } | null = null;
  private openPromiseRaw: Promise<void> | null = null;
  private hasOpenedOnce = false;

  status: SignalStatus = "connecting";

  constructor(private readonly opts: SignalingOptions = {}) {}

  get url(): string {
    return this.opts.url ?? defaultSignalUrl();
  }

  connect(): Promise<void> {
    if (!this.openPromiseRaw) {
      this.openPromiseRaw = new Promise((resolve, reject) => {
        this.openPromise = { resolve, reject };
      });
      this.open();
    }
    return this.openPromiseRaw;
  }

  private setStatus(status: SignalStatus, detail?: { attempt: number; delayMs: number }): void {
    this.status = status;
    this.opts.onStatus?.(status, detail);
  }

  private open(): void {
    if (this.closedByUser) return;
    this.setStatus(this.attempt === 0 ? "connecting" : "reconnecting", { attempt: this.attempt, delayMs: 0 });
    let ws: WebSocket;
    try {
      ws = new WebSocket(this.url);
    } catch (err) {
      this.scheduleReconnect();
      return;
    }
    this.ws = ws;

    ws.onopen = () => {
      // 旧 socket 在 reconnectNow 后可能迟到触发，忽略，避免覆盖新连接状态
      if (this.ws !== ws) return;
      this.attempt = 0;
      this.setStatus("open");
      this.lastPongAt = Date.now();
      this.startHeartbeat();
      // 冲刷出站队列
      const queued = this.outbox.splice(0);
      for (const q of queued) this.rawSend(q.type, q.payload);
      this.openPromise?.resolve();
      this.openPromise = null;
      if (this.hasOpenedOnce) this.opts.onReopen?.();
      this.hasOpenedOnce = true;
    };

    ws.onmessage = (ev) => {
      if (this.ws !== ws) return;
      let msg: { v: number; id: string; ts: number; type: string; payload: Record<string, unknown> };
      try {
        msg = JSON.parse(String(ev.data));
      } catch {
        return;
      }
      if (msg.type === "pong") this.lastPongAt = Date.now();
      this.dispatch(msg.type, msg.payload);
    };

    ws.onclose = (ev) => {
      // 关键：旧 socket 的关闭事件如果晚于新 socket 打开，不能把 this.ws 置空、
      // 否则会出现“状态一直重连中 / 反复重连”。
      if (this.ws !== ws) return;
      this.stopHeartbeat();
      this.ws = null;
      if (this.closedByUser) {
        this.setStatus("closed");
        return;
      }
      if (this.openPromise) {
        this.openPromise.reject(new Error(`信令连接失败: ${ev.code}`));
        this.openPromise = null;
        this.openPromiseRaw = null;
      }
      this.scheduleReconnect();
    };

    ws.onerror = () => {
      // onclose 会随后触发，这里仅兜底首次连接失败
    };
  }

  /** 手动重连：立即断开当前 socket 并走正常重连流程（用于"刷新连接"按钮） */
  reconnectNow(): void {
    if (this.closedByUser) return;
    this.stopHeartbeat();
    if (this.backoff) {
      clearTimeout(this.backoff);
      this.backoff = null;
    }
    const socket = this.ws;
    this.ws = null;
    this.attempt = 0;
    try {
      socket?.close(4000, "manual reconnect");
    } catch {
      /* noop */
    }
    this.setStatus("reconnecting", { attempt: 0, delayMs: 0 });
    this.scheduleReconnect();
  }

  private scheduleReconnect(): void {
    if (this.closedByUser || this.backoff) return;
    this.attempt += 1;
    const delay = Math.min(500 * 2 ** (this.attempt - 1), 15_000); // 指数退避 0.5→15s（§6.5）
    this.setStatus("reconnecting", { attempt: this.attempt, delayMs: delay });
    this.backoff = setTimeout(() => {
      this.backoff = null;
      this.open();
    }, delay);
  }

  private startHeartbeat(): void {
    this.stopHeartbeat();
    this.heartbeat = setInterval(() => {
      if (!this.ws || this.ws.readyState !== WebSocket.OPEN) return;
      if (Date.now() - this.lastPongAt > HEARTBEAT_TIMEOUT_MS) {
        // 服务端长时间无响应：强制重建连接
        this.ws.close(4000, "heartbeat timeout");
        return;
      }
      this.rawSend("ping", { t: Date.now() });
    }, HEARTBEAT_INTERVAL_MS);
    // 后台标签页的定时器会被浏览器节流到约 1 次/分钟，
    // 回到前台时立刻补一次心跳，避免被判超时。
    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", this.pingIfVisible);
    }
  }

  private pingIfVisible = (): void => {
    if (typeof document === "undefined" || document.visibilityState !== "visible") return;
    if (this.ws && this.ws.readyState === WebSocket.OPEN) this.rawSend("ping", { t: Date.now() });
  };

  private stopHeartbeat(): void {
    if (this.heartbeat) clearInterval(this.heartbeat);
    this.heartbeat = null;
    if (typeof document !== "undefined") {
      document.removeEventListener("visibilitychange", this.pingIfVisible);
    }
  }

  private rawSend(type: string, payload: unknown): void {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) return;
    this.ws.send(JSON.stringify(envelope(type, payload)));
  }

  /** 发送；未连接时进入出站队列（重连后自动冲刷） */
  send(type: string, payload: unknown): void {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      this.outbox.push({ type, payload });
      return;
    }
    this.rawSend(type, payload);
  }

  private dispatch(type: string, payload: Record<string, unknown>): void {
    for (let i = this.waiters.length - 1; i >= 0; i--) {
      const w = this.waiters[i]!;
      if (w.match({ type, payload })) {
        this.waiters.splice(i, 1);
        clearTimeout(w.timer);
        w.resolve({ type, payload });
      }
    }
    const set = this.handlers.get(type);
    if (set) for (const h of [...set]) h(payload, type);
    const all = this.handlers.get("*");
    if (all) for (const h of [...all]) h(payload, type);
  }

  /** 订阅消息，返回取消函数 */
  on(type: string, handler: Handler): () => void {
    let set = this.handlers.get(type);
    if (!set) {
      set = new Set();
      this.handlers.set(type, set);
    }
    set.add(handler);
    return () => set.delete(handler);
  }

  /** 一次性等待（缓冲优先，避免消息先到的竞态） */
  waitFor(type: string, timeoutMs = 8000): Promise<{ type: string; payload: Record<string, unknown> }> {
    return this.waitForAny([type], timeoutMs);
  }

  /** 等待任意一种消息（例如 room.state 或 error） */
  waitForAny(types: string[], timeoutMs = 8000): Promise<{ type: string; payload: Record<string, unknown> }> {
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const i = this.waiters.findIndex((w) => w.resolve === wrappedResolve);
        if (i >= 0) this.waiters.splice(i, 1);
        reject(new Error(`等待 ${types.join("/")} 超时`));
      }, timeoutMs);
      const wrappedResolve = (m: { type: string; payload: Record<string, unknown> }) => {
        resolve(m);
      };
      this.waiters.push({
        match: (m) => types.includes(m.type),
        resolve: wrappedResolve,
        reject,
        timer,
      });
    });
  }

  close(): void {
    this.closedByUser = true;
    if (this.backoff) clearTimeout(this.backoff);
    this.backoff = null;
    this.stopHeartbeat();
    for (const w of this.waiters) {
      clearTimeout(w.timer);
      w.reject(new Error("连接已关闭"));
    }
    this.waiters.length = 0;
    this.ws?.close(1000, "client close");
    this.ws = null;
    this.setStatus("closed");
  }
}
