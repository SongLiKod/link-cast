import { existsSync } from "node:fs";
import path from "node:path";
import process from "node:process";
import { fileURLToPath } from "node:url";
import { ROOM_DEFAULT_TTL_MS } from "@linkcast/protocol";

export interface ServerConfig {
  host: string;
  port: number;
  /** 内置网页/接收页端口（用于 /net 与 UDP 自动发现广播） */
  webPort: string;
  /** 内置网页协议：桌面端走 http，开发服务器默认 https */
  webScheme: "http" | "https";
  /** 同一端口托管的 Web 静态产物目录（web/dist）；不存在时仅提供信令 API */
  webRoot: string;
  /** 房间默认有效期 */
  roomTtlMs: number;
  /** TURN 服务地址（空 = 不分配中继，relay.assign 返回 5001） */
  turnUrl: string;
  /** coturn static-auth-secret（REST 凭证签发） */
  turnSecret: string;
  /** TURN 凭证有效期（秒） */
  turnTtlSec: number;
  /** 免费账户跨网中继配额（字节）。PRD：跨网按流量计费的入口 */
  relayFreeQuotaBytes: number;
  /** 是否强制校验中继权益（联调期默认 false） */
  relayRequiresEntitlement: boolean;
  logLevel: "debug" | "info" | "warn" | "error";
}

function int(v: string | undefined, fallback: number): number {
  if (v === undefined || v === "") return fallback;
  const n = Number.parseInt(v, 10);
  return Number.isFinite(n) ? n : fallback;
}

/** 查找 web/dist：支持显式 WEB_ROOT、从仓库根目录/workspace 目录运行、以及桌面端打包后的路径 */
function resolveWebRoot(env: NodeJS.ProcessEnv): string {
  if (env.WEB_ROOT?.trim()) return path.resolve(env.WEB_ROOT);
  const candidates: string[] = [
    path.resolve(process.cwd(), "web/dist"),
    path.resolve(process.cwd(), "../web/dist"),
  ];
  try {
    candidates.push(fileURLToPath(new URL("../../web/dist", import.meta.url)));
  } catch {
    /* 某些打包环境没有 import.meta.url */
  }
  return candidates.find((dir) => existsSync(path.join(dir, "index.html"))) ?? candidates[0] ?? "web/dist";
}

export function loadConfig(env: NodeJS.ProcessEnv = process.env): ServerConfig {
  const webPort = env.WEB_PORT ?? "5173";
  const port = int(env.PORT, 8787);
  const explicitHttp = env.WEB_SCHEME === "http" || env.WEB_SCHEME === "https";
  return {
    host: env.HOST ?? "::",
    port,
    webPort,
    webScheme: explicitHttp ? (env.WEB_SCHEME as "http" | "https") : webPort === String(port) ? "http" : "https",
    webRoot: resolveWebRoot(env),
    roomTtlMs: int(env.ROOM_TTL_MS, ROOM_DEFAULT_TTL_MS),
    turnUrl: env.TURN_URL ?? "",
    turnSecret: env.TURN_SECRET ?? "",
    turnTtlSec: int(env.TURN_TTL_SEC, 600),
    relayFreeQuotaBytes: int(env.RELAY_FREE_QUOTA_BYTES, 0),
    relayRequiresEntitlement: env.RELAY_REQUIRES_ENTITLEMENT === "1",
    logLevel: (env.LOG_LEVEL as ServerConfig["logLevel"]) ?? "info",
  };
}
