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
}

function pickStat<T extends Record<string, unknown>>(report: RTCStatsReport, type: string): T | undefined {
  let found: T | undefined;
  report.forEach((s) => {
    if (!found && s.type === type) found = s as unknown as T;
  });
  return found;
}

/** 接收端：入站流统计 */
export async function sampleInbound(pc: RTCPeerConnection, last: { bytes: number; ts: number } | null): Promise<StatsSample | null> {
  const report = await pc.getStats();
  let inbound: Record<string, unknown> | undefined;
  let pair: Record<string, unknown> | undefined;
  let codec: Record<string, unknown> | undefined;
  report.forEach((s) => {
    if (s.type === "inbound-rtp" && s.kind === "video") inbound = s as unknown as Record<string, unknown>;
    if (s.type === "candidate-pair" && s.state === "succeeded") pair = s as unknown as Record<string, unknown>;
    if (s.type === "codec" && inbound && s.id === inbound.codecId) codec = s as unknown as Record<string, unknown>;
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

  return {
    rttMs,
    lossPct,
    bitrateKbps,
    fps: Math.round(Number(inbound.framesPerSecond ?? 0)),
    codec: String(codec?.mimeType ?? "").split("/")[1] ?? "unknown",
    candidatePairType: String((pair as Record<string, unknown> | undefined)?.candidatePairType ?? (pair as Record<string, unknown> | undefined)?.type ?? ""),
    bytesReceived: bytes,
    timestamp: now,
  };
}

/** 发送端：出站码率（用于自适应档位显示） */
export async function sampleOutbound(
  pc: RTCPeerConnection,
  last: { bytes: number; ts: number } | null,
): Promise<{ bitrateKbps: number; fps: number; bytesSent: number; timestamp: number } | null> {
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
  return { bitrateKbps, fps: Math.round(Number(outbound.framesPerSecond ?? 0)), bytesSent: bytes, timestamp: now };
}

/** 定时采样器 */
export class StatsSampler {
  private timer: ReturnType<typeof setInterval> | null = null;
  private lastIn: { bytes: number; ts: number } | null = null;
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
        if (inbound) this.lastIn = { bytes: inbound.bytesReceived, ts: inbound.timestamp };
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
