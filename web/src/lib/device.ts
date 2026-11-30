/** 设备标识与名称：本地生成并持久化（§6.2 Peer 身份） */
import { getActiveRoom } from "./activeRoom";

declare global {
  interface Window {
    /** Windows 桌面端 preload 注入的接收页局域网基址 */
    __LINKCAST_RECEIVER_BASE__?: string;
    /** Windows 桌面端信令端口（可能因 8787 被占用而自动切换） */
    __LINKCAST_SIGNAL_PORT__?: string;
    /** Windows 桌面端本地页面使用的信令地址 */
    __LINKCAST_SIGNALING_URL__?: string;
  }
}

const ID_KEY = "linkcast.deviceId";
const NAME_KEY = "linkcast.deviceName";
/** 可选：手动指定的信令服务器（host:port 或完整 ws/wss URL） */
const SIGNAL_KEY = "linkcast.signalUrl";
/** 可选：手动指定的接收页基址（二维码/链接里用） */
const RECEIVER_KEY = "linkcast.receiverBase";

export function getSignalOverride(): string {
  try {
    return localStorage.getItem(SIGNAL_KEY) ?? "";
  } catch {
    return "";
  }
}

export function setSignalOverride(value: string): void {
  try {
    if (value.trim()) localStorage.setItem(SIGNAL_KEY, value.trim());
    else localStorage.removeItem(SIGNAL_KEY);
  } catch {
    /* 隐私模式忽略 */
  }
}

export function getReceiverOverride(): string {
  try {
    return localStorage.getItem(RECEIVER_KEY) ?? "";
  } catch {
    return "";
  }
}

export function setReceiverOverride(value: string): void {
  try {
    if (value.trim()) localStorage.setItem(RECEIVER_KEY, value.trim().replace(/\/+$/, ""));
    else localStorage.removeItem(RECEIVER_KEY);
  } catch {
    /* 隐私模式忽略 */
  }
}

/** 把 host:port / 完整 URL 归一化成 ws(s):// 地址 */
export function normalizeSignalUrl(value: string): string | null {
  const v = value.trim();
  if (!v) return null;
  if (/^wss?:\/\//i.test(v)) return v;
  const proto = typeof location !== "undefined" && location.protocol === "https:" ? "wss" : "ws";
  if (/^\d+$/.test(v)) return `${proto}://${wrapHost(location.hostname)}:${v}`;
  if (/^(\[[0-9a-fA-F:]+\]|[A-Za-z0-9.-]+):\d+$/.test(v)) return `${proto}://${v}`;
  return null;
}

/** IPv6 字面量补方括号（本地实现，避免与 signaling.ts 循环依赖） */
function wrapHost(hostname: string): string {
  if (!hostname) return hostname;
  if (hostname.startsWith("[") || !hostname.includes(":")) return hostname;
  return `[${hostname}]`;
}

function randomId(): string {
  const rnd = globalThis.crypto?.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return `dv_${rnd.replace(/-/g, "").slice(0, 16)}`;
}

export function getDeviceId(): string {
  let id = localStorage.getItem(ID_KEY);
  if (!id) {
    id = randomId();
    localStorage.setItem(ID_KEY, id);
  }
  return id;
}

export function getDeviceName(): string {
  let name = localStorage.getItem(NAME_KEY);
  if (!name) {
    name = defaultDeviceName();
    localStorage.setItem(NAME_KEY, name);
  }
  return name;
}

export function setDeviceName(name: string): void {
  localStorage.setItem(NAME_KEY, name.trim() || defaultDeviceName());
}

/**
 * 观看端设备 id：本标签页正在投屏时加后缀，避免同一浏览器里
 * 「发送端常驻 + 打开观看页」用同一个 deviceId 互相顶掉连接。
 */
export function getViewerDeviceId(): string {
  const base = getDeviceId();
  return getActiveRoom() ? `${base}-v` : base;
}

function defaultDeviceName(): string {
  const ua = navigator.userAgent;
  const os = /Windows/.test(ua) ? "Windows" : /Mac OS/.test(ua) ? "Mac" : /Android/.test(ua) ? "Android" : /iPhone|iPad/.test(ua) ? "iOS" : /Linux/.test(ua) ? "Linux" : "设备";
  return `${os} 浏览器`;
}

/**
 * 路由快照必须缓存：useSyncExternalStore 每次渲染都会调用 getSnapshot，
 * 若每次都返回新对象（新引用）会触发无限重渲染。
 * 这里以原始 hash 为键复用同一个对象，hash 变化时才创建新快照。
 */
let cachedHash: string | null = null;
let cachedRoute: { path: string; params: URLSearchParams } = { path: "/", params: new URLSearchParams() };

export function readRoute(): { path: string; params: URLSearchParams } {
  const hash = location.hash.replace(/^#/, "") || "/";
  if (hash === cachedHash) return cachedRoute;
  const [path, query = ""] = hash.split("?");
  cachedRoute = { path: path || "/", params: new URLSearchParams(query) };
  cachedHash = hash;
  return cachedRoute;
}

export function navigate(hashPath: string): void {
  location.hash = hashPath;
}

/**
 * 接收页基址：
 * - Web：当前页面 origin + pathname
 * - Windows 桌面端：preload 注入局域网地址（http://<LAN-IP>:<port>），
 *   这样发送端展示的二维码/链接手机可直接打开，而桌面窗口本身仍跑在 localhost 安全上下文里。
 */
function receiverBaseUrl(): string {
  const override = getReceiverOverride();
  if (override) return override.replace(/\/+$/, "");
  const injected = typeof window !== "undefined" ? window.__LINKCAST_RECEIVER_BASE__ : undefined;
  if (injected) return injected.replace(/\/+$/, "");
  return `${location.origin}${location.pathname}`.replace(/\/+$/, "");
}

/** 接收页链接（二维码载荷，§6.8） */
export function joinUrlFor(qrToken: string): string {
  return `${receiverBaseUrl()}/#/j/${qrToken}${signalQuery("?")}`;
}

export function joinUrlForCode(code: string): string {
  return `${receiverBaseUrl()}/#/join?code=${code}${signalQuery("&")}`;
}

/** 桌面端信令端口不是默认 8787 时，把端口带进接收页 hash，供手机端连接 */
function signalQuery(prefix: "?" | "&"): string {
  const custom = getSignalOverride().trim();
  // 手动指定了服务器：链接里带上完整 host:port，手机端就连同一台
  if (custom) {
    const normalized = normalizeSignalUrl(custom);
    const value = normalized ? normalized.replace(/^wss?:\/\//i, "") : custom;
    return `${prefix}signal=${encodeURIComponent(value)}`;
  }
  const port = typeof window !== "undefined" ? window.__LINKCAST_SIGNAL_PORT__ : undefined;
  return port ? `${prefix}signal=${encodeURIComponent(port)}` : "";
}
