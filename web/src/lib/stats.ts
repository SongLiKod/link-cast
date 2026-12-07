/**
 * WebRTC 统计采样（§6.4 stats.report / §11.1 指标显示）
 * 从 getStats() 提取 RTT、丢包、码率、帧率、编解码信息。
 */

export interface StatsSample {
  rttMs: number;
  lossPct: number;
  bitrateKbps: number;
  fps: number;
  codec: string;
  candidatePairType: string;
  bytesReceived: number;
  timestamp: number;
  /** 已解码帧数（用于在浏览器不报 framesPerSecond 时自己算帧率） */
  framesDecoded: number;
  /** 抖动缓冲平均停留时间（毫秒），用于无时钟同步时估算延迟 */
  jitterBufferDelayMs: number;
  /** 网络抖动（RFC3550，毫秒） */
  jitterMs: number;
  /** 音频抖动缓冲平均停留时间（毫秒），用于判断音画缓冲是否一致 */
  audioJitterBufferDelayMs: number;
  /** 累计冻结次数 / 总冻结时长（毫秒） */
  freezeCount: number;
  totalFreezesDurationMs: number;
  /** 累计丢帧 / NACK / PLI / 已解码关键帧 */
  framesDropped: number;
  nackCount: number;
  pliCount: number;
  keyFramesDecoded: number;
  framesReceived: number;
  /** 平均解码耗时（毫秒/帧） */
  decodeTimeMs: number;
}

function pickStat<T extends Record<string, unknown>>(report: RTCStatsReport, type: string): T | undefined {
  let found: T | undefined;
  report.forEach((s) => {
    if (!found && s.type === type) found = s as unknown as T;
  });
  return found;
}

/** 接收端：入站流统计 */
export async function sampleInbound(pc: RTCPeerConnection, last: { bytes: number; ts: number; frames?: number } | null): Promise<StatsSample | null> {
  const report = await pc.getStats();
  let inbound: Record<string, unknown> | undefined;
  let audioInbound: Record<string, unknown> | undefined;
  let pair: Record<string, unknown> | undefined;
  const codecMime = new Map<string, string>();
  report.forEach((s) => {
    if (s.type === "inbound-rtp" && s.kind === "video") inbound = s as unknown as Record<string, unknown>;
    if (s.type === "inbound-rtp" && s.kind === "audio") audioInbound = s as unknown as Record<string, unknown>;
    if (s.type === "candidate-pair" && s.state === "succeeded") pair = s as unknown as Record<string, unknown>;
    if (s.type === "codec") codecMime.set(s.id, String((s as unknown as Record<string, unknown>).mimeType ?? ""));
  });
  if (!inbound) return null;

  const now = Date.now();
  const bytes = Number(inbound.bytesReceived ?? 0);
  let bitrateKbps = 0;
  if (last && now - last.ts > 0) {
    bitrateKbps = Math.round(((bytes - last.bytes) * 8) / (now - last.ts));
  }

  const lost = Number(inbound.packetsLost ?? 0);
  const received = Number(inbound.packetsReceived ?? 0);
  const lossPct = lost + received > 0 ? Math.round((lost / (lost + received)) * 1000) / 10 : 0;
  const rttMs = pair && typeof pair.currentRoundTripTime === "number" ? Math.round(pair.currentRoundTripTime * 1000) : 0;
  // codecId 指向 codec 统计项；不同浏览器的 codec 条目可能出现在 inbound 之前，先建索引再查
  const mime = codecMime.get(String(inbound.codecId ?? "")) ?? "";
  const codec = mime.includes("/") ? (mime.split("/")[1] ?? "") : "";

  // 帧率：优先用浏览器给的 framesPerSecond；为 0 时用 framesDecoded 增量自己算
  const framesDecoded = Number(inbound.framesDecoded ?? 0);
  let fps = Math.round(Number(inbound.framesPerSecond ?? 0));
  if (fps <= 0 && last?.frames !== undefined && now > last.ts && framesDecoded > last.frames) {
    fps = Math.round(((framesDecoded - last.frames) * 1000) / (now - last.ts));
  }

  // 抖动缓冲平均延迟：跨设备时钟不同步时用它 + RTT/2 估算端到端延迟
  const jbDelay = Number(inbound.jitterBufferDelay ?? 0);
  const jbCount = Number(inbound.jitterBufferEmittedCount ?? 0);
  const jitterBufferDelayMs = jbCount > 0 ? Math.round((jbDelay / jbCount) * 1000) : 0;
  const jitterMs = Math.round(Number(inbound.jitter ?? 0) * 1000);
  const audioJbDelay = Number(audioInbound?.jitterBufferDelay ?? 0);
  const audioJbCount = Number(audioInbound?.jitterBufferEmittedCount ?? 0);
  const audioJitterBufferDelayMs = audioJbCount > 0 ? Math.round((audioJbDelay / audioJbCount) * 1000) : 0;
  const freezeCount = Number(inbound.freezeCount ?? 0);
  // totalFreezesDuration 单位是秒
  const totalFreezesDurationMs = Math.round(Number(inbound.totalFreezesDuration ?? 0) * 1000);
  const framesDropped = Number(inbound.framesDropped ?? 0);
  const nackCount = Number(inbound.nackCount ?? 0);
  const pliCount = Number(inbound.pliCount ?? 0);
  const keyFramesDecoded = Number(inbound.keyFramesDecoded ?? 0);
  const framesReceived = Number(inbound.framesReceived ?? 0);
  const decodeTimeMs =
    framesDecoded > 0 ? Math.round((Number(inbound.totalDecodeTime ?? 0) / framesDecoded) * 1000) : 0;

  return {
    rttMs,
    lossPct,
    bitrateKbps,
    fps,
    codec,
    candidatePairType: String((pair as Record<string, unknown> | undefined)?.candidatePairType ?? (pair as Record<string, unknown> | undefined)?.type ?? ""),
    bytesReceived: bytes,
    timestamp: now,
    framesDecoded,
    jitterBufferDelayMs,
    jitterMs,
    audioJitterBufferDelayMs,
    freezeCount,
    totalFreezesDurationMs,
    framesDropped,
    nackCount,
    pliCount,
    keyFramesDecoded,
    framesReceived,
    decodeTimeMs,
  };
}

/** 发送端：出站码率（用于自适应档位显示） */
export async function sampleOutbound(
  pc: RTCPeerConnection,
  last: { bytes: number; ts: number } | null,
): Promise<{ bitrateKbps: number; fps: number; bytesSent: number; timestamp: number; limitation: string } | null> {
  const report = await pc.getStats();
  let outbound: Record<string, unknown> | undefined;
  report.forEach((s) => {
    if (s.type === "outbound-rtp" && s.kind === "video") outbound = s as unknown as Record<string, unknown>;
  });
  if (!outbound) return null;
  const now = Date.now();
  const bytes = Number(outbound.bytesSent ?? 0);
  let bitrateKbps = 0;
  if (last && now - last.ts > 0) bitrateKbps = Math.round(((bytes - last.bytes) * 8) / (now - last.ts));
  return {
    bitrateKbps,
    fps: Math.round(Number(outbound.framesPerSecond ?? 0)),
    bytesSent: bytes,
    timestamp: now,
    limitation: String(outbound.qualityLimitationReason ?? ""),
  };
}

/** 定时采样器 */
export class StatsSampler {
  private timer: ReturnType<typeof setInterval> | null = null;
  private lastIn: { bytes: number; ts: number; frames?: number } | null = null;
  private lastOut: { bytes: number; ts: number } | null = null;

  constructor(
    private readonly pc: RTCPeerConnection,
    private readonly onSample: (s: { inbound: StatsSample | null; outbound: { bitrateKbps: number; fps: number } | null }) => void,
    private readonly intervalMs = 1000,
  ) {}

  start(): void {
    this.stop();
    this.timer = setInterval(async () => {
      if (this.pc.connectionState !== "connected") return;
      try {
        const inbound = await sampleInbound(this.pc, this.lastIn);
        if (inbound) this.lastIn = { bytes: inbound.bytesReceived, ts: inbound.timestamp, frames: inbound.framesDecoded };
        const outbound = await sampleOutbound(this.pc, this.lastOut);
        if (outbound) this.lastOut = { bytes: outbound.bytesSent, ts: outbound.timestamp };
        this.onSample({ inbound, outbound });
      } catch {
        /* 采样失败忽略 */
      }
    }, this.intervalMs);
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
  }
}
