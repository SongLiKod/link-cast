import type { Peer } from "@linkcast/protocol";

interface Props {
  peers: Peer[];
  selfId: string;
  pending?: Peer[];
  onKick?: (deviceId: string) => void;
  onApprove?: (deviceId: string) => void;
  onReject?: (deviceId: string) => void;
  extra?: (peer: Peer) => React.ReactNode;
}

/** 设备列表：在线设备 + 审批队列（§9.6 FR-MULTI-04 / §9.1 FR-DC-06） */
export function PeerList({ peers, selfId, pending = [], onKick, onApprove, onReject, extra }: Props) {
  return (
    <div className="scroll-y">
      {pending.length > 0 && (
        <div className="card" style={{ marginBottom: 8 }}>
          <div className="card-title">等待审批</div>
          {pending.map((p) => (
            <div className="peer-item" key={p.deviceId}>
              <span className="dot warning" />
              <span className="name">{p.deviceName}</span>
              <span className="caption">{p.platform}</span>
              <span className="actions">
                <button className="btn btn-sm btn-primary" onClick={() => onApprove?.(p.deviceId)}>
                  允许
                </button>
                <button className="btn btn-sm" onClick={() => onReject?.(p.deviceId)}>
                  拒绝
                </button>
              </span>
            </div>
          ))}
        </div>
      )}
      <ul className="peer-list">
        {peers.length === 0 && (
          <li className="empty-state">
            还没有设备加入 —— 把 6 位房间码或二维码给观看端即可
          </li>
        )}
        {peers.map((p) => (
          <li className="peer-item" key={p.deviceId}>
            <span className={`dot ${p.conn === "none" ? "primary" : "success"}`} />
            <span className="name">{p.deviceName}</span>
            <span className="caption">{p.platform}</span>
            {p.deviceId === selfId && <span className="tag primary">本机</span>}
            {p.role !== "receiver" && <span className="tag">可发送</span>}
            {p.caps.control.canSendInput && <span className="tag">可回传控制</span>}
            {!p.caps.control.canReceiveInput && <span className="tag warning">不可被控</span>}
            {extra?.(p)}
            {p.deviceId !== selfId && onKick && (
              <span className="actions">
                <button className="btn btn-sm btn-danger" onClick={() => onKick(p.deviceId)}>
                  踢除
                </button>
              </span>
            )}
          </li>
        ))}
      </ul>
    </div>
  );
}
