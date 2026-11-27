/** 设备标识与名称：本地生成并持久化（§6.2 Peer 身份） */

const ID_KEY = "linkcast.deviceId";
const NAME_KEY = "linkcast.deviceName";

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

function defaultDeviceName(): string {
  const ua = navigator.userAgent;
  const os = /Windows/.test(ua) ? "Windows" : /Mac OS/.test(ua) ? "Mac" : /Android/.test(ua) ? "Android" : /iPhone|iPad/.test(ua) ? "iOS" : /Linux/.test(ua) ? "Linux" : "设备";
  return `${os} 浏览器`;
}

export function readRoute(): { path: string; params: URLSearchParams } {
  const hash = location.hash.replace(/^#/, "") || "/";
  const [path, query = ""] = hash.split("?");
  return { path: path || "/", params: new URLSearchParams(query) };
}

export function navigate(hashPath: string): void {
  location.hash = hashPath;
}

/** 接收页链接（二维码载荷，§6.8） */
export function joinUrlFor(qrToken: string): string {
  return `${location.origin}${location.pathname}#/j/${qrToken}`;
}

export function joinUrlForCode(code: string): string {
  return `${location.origin}${location.pathname}#/join?code=${code}`;
}
