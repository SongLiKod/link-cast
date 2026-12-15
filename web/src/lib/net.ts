/**
 * 服务端可访问地址清单：IPv4（可能有多个）/ IPv6 / 主机名。
 * 数据来自信令服务的 GET /net（开发环境由 Vite 代理到 8787）。
 */
import { signalHttpBase } from "./signaling";

export interface NetAddress {
  iface: string;
  family: "IPv4" | "IPv6";
  address: string;
  /** URL 里可直接用的主机部分（IPv6 已带方括号） */
  host: string;
  linkLocal: boolean;
  webUrl: string;
  signalUrl: string;
}

export interface NetInfo {
  ok: boolean;
  hostname: string;
  webPort: string;
  signalPort: number;
  webScheme?: "http" | "https";
  addresses: NetAddress[];
}

export async function fetchNetInfo(): Promise<NetInfo | null> {
  const base = signalHttpBase();
  if (!base) return null;
  const port = location.port || (location.protocol === "https:" ? "443" : "80");
  const scheme = location.protocol === "http:" ? "http" : "https";
  try {
    const res = await fetch(`${base}/net?webPort=${encodeURIComponent(port)}&webScheme=${scheme}`, { cache: "no-store" });
    if (!res.ok) return null;
    const data = (await res.json()) as NetInfo;
    if (!data || !Array.isArray(data.addresses)) return null;
    return data;
  } catch {
    return null;
  }
}
