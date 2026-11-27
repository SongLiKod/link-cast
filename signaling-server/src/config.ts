import process from "node:process";
import { ROOM_DEFAULT_TTL_MS } from "@linkcast/protocol";

export interface ServerConfig {
  host: string;
  port: number;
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

export function loadConfig(env: NodeJS.ProcessEnv = process.env): ServerConfig {
  return {
    host: env.HOST ?? "0.0.0.0",
    port: int(env.PORT, 8787),
    roomTtlMs: int(env.ROOM_TTL_MS, ROOM_DEFAULT_TTL_MS),
    turnUrl: env.TURN_URL ?? "",
    turnSecret: env.TURN_SECRET ?? "",
    turnTtlSec: int(env.TURN_TTL_SEC, 600),
    relayFreeQuotaBytes: int(env.RELAY_FREE_QUOTA_BYTES, 0),
    relayRequiresEntitlement: env.RELAY_REQUIRES_ENTITLEMENT === "1",
    logLevel: (env.LOG_LEVEL as ServerConfig["logLevel"]) ?? "info",
  };
}
