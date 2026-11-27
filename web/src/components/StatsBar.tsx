interface Props {
  latencyMs: number;
  bitrateKbps: number;
  fps: number;
  codec: string;
  conn: "p2p" | "turn" | "none";
  state: string;
}

/** 实时状态浮层（§9.3 FR-AV-07：延迟/码率/帧率显示） */
export function StatsBar({ latencyMs, bitrateKbps, fps, codec, conn, state }: Props) {
  const latencyTag = latencyMs <= 120 ? "success" : latencyMs <= 300 ? "warning" : "danger";
  return (
    <>
      <span className={`tag ${latencyTag}`} data-testid="stat-latency">
        延迟 {latencyMs > 0 ? `${latencyMs}ms` : "--"}
      </span>
      <span data-testid="stat-bitrate">{bitrateKbps > 0 ? `${bitrateKbps} kbps` : "-- kbps"}</span>
      <span data-testid="stat-fps">{fps > 0 ? `${fps} fps` : "-- fps"}</span>
      {codec && <span>{codec.toUpperCase()}</span>}
      <span className={`tag ${conn === "turn" ? "warning" : "success"}`}>{conn === "turn" ? "中继" : "直连"}</span>
      <span className="tag primary">{state}</span>
    </>
  );
}
