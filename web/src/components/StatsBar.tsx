interface Props {
  latencyMs: number;
  bitrateKbps: number;
  fps: number;
  codec: string;
  conn: "p2p" | "turn" | "none";
  state: string;
  /** 延迟为估算值（发送端与观看端时钟不同步时） */
  estimated?: boolean;
}

/** 实时状态浮层（§9.3 FR-AV-07：延迟/码率/帧率显示） */
export function StatsBar({ latencyMs, bitrateKbps, fps, codec, conn, state, estimated }: Props) {
  const latencyTag = latencyMs <= 120 ? "success" : latencyMs <= 300 ? "warning" : "danger";
  return (
    <>
      <span className={`tag ${latencyTag}`} data-testid="stat-latency" title={estimated ? "按网络 RTT + 抖动缓冲估算（双方时钟不同步）" : "发送端到观看端的端到端延迟"}>
        延迟 {latencyMs > 0 ? `${estimated ? "~" : ""}${latencyMs}ms` : "--"}
      </span>
      <span data-testid="stat-bitrate">{bitrateKbps > 0 ? `${bitrateKbps} kbps` : "-- kbps"}</span>
      <span data-testid="stat-fps" title={fps <= 0 ? "画面静止时几乎不出新帧" : `${fps} 帧/秒`}>
        {fps > 0 ? `${fps} fps` : "静止"}
      </span>
      {codec && <span>{codec.toUpperCase()}</span>}
      <span className={`tag ${conn === "turn" ? "warning" : "success"}`}>{conn === "turn" ? "中继" : "直连"}</span>
      <span className="tag primary">{state}</span>
    </>
  );
}
