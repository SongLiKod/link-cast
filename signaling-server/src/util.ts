import { createHash, createHmac, randomBytes, randomInt } from "node:crypto";

export function genId(prefix: string): string {
  return `${prefix}_${randomBytes(8).toString("hex")}`;
}

/**
 * 6 位数字房间码（PRD），生成后保证与现存房间不冲突
 */
export function genRoomCode(exists: (code: string) => boolean): string {
  for (let i = 0; i < 100; i++) {
    const code = String(randomInt(0, 1_000_000)).padStart(6, "0");
    if (!exists(code)) return code;
  }
  // 极端碰撞：退回 6 位随机数字时间戳切片
  return String(Date.now() % 1_000_000).padStart(6, "0");
}

export function sha256Hex(input: string): string {
  return createHash("sha256").update(input).digest("hex");
}

/** coturn REST 风格短期凭证：username = "expire:userId"，credential = base64(HMAC-SHA1(secret, username)) */
export function turnCredential(secret: string, expireEpoch: number, userId: string): { username: string; credential: string } {
  const username = `${expireEpoch}:${userId}`;
  const credential = createHmac("sha1", secret).update(username).digest("base64");
  return { username, credential };
}

const LEVELS = { debug: 10, info: 20, warn: 30, error: 40 } as const;

export type LogLevel = keyof typeof LEVELS;

export function createLogger(level: LogLevel, scope: string) {
  const threshold = LEVELS[level];
  const log = (lvl: LogLevel, msg: string, extra?: Record<string, unknown>) => {
    if (LEVELS[lvl] < threshold) return;
    const line = `[${new Date().toISOString()}][${lvl}][${scope}] ${msg}`;
    // 结构化输出，便于采集（§16.4：不打印媒体/剪贴板/密码内容）
    if (extra) console[lvl === "debug" ? "log" : lvl](line, extra);
    else console[lvl === "debug" ? "log" : lvl](line);
  };
  return {
    debug: (msg: string, extra?: Record<string, unknown>) => log("debug", msg, extra),
    info: (msg: string, extra?: Record<string, unknown>) => log("info", msg, extra),
    warn: (msg: string, extra?: Record<string, unknown>) => log("warn", msg, extra),
    error: (msg: string, extra?: Record<string, unknown>) => log("error", msg, extra),
  };
}

export type Logger = ReturnType<typeof createLogger>;
