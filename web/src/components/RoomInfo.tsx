import { useEffect, useState } from "react";
import QRCode from "qrcode";
import { toast } from "../lib/toast";

interface Props {
  roomCode: string;
  joinUrl: string;
  mode: string;
}

/** 房间信息：二维码 + 6 位房间码 + 链接复制（FR-DC-03/04） */
export function RoomInfo({ roomCode, joinUrl, mode }: Props) {
  const [qr, setQr] = useState<string>("");

  useEffect(() => {
    let cancelled = false;
    void QRCode.toDataURL(joinUrl, { width: 320, margin: 1, color: { dark: "#1D2129", light: "#FFFFFF" } }).then((url) => {
      if (!cancelled) setQr(url);
    });
    return () => {
      cancelled = true;
    };
  }, [joinUrl]);

  const modeLabel = mode === "approval" ? "需审批加入" : mode === "password" ? "需密码加入" : "凭码即可加入";

  return (
    <div className="room-panel">
      <div className="qr-box">{qr && <img src={qr} alt="房间二维码" />}</div>
      <div className="stack room-info-body">
        <div>
          <div className="caption">6 位房间码（{modeLabel}）</div>
          <div className="room-code" data-testid="room-code">
            {roomCode}
          </div>
        </div>
        <div className="row">
          <button
            className="btn btn-primary btn-sm"
            onClick={() => {
              void navigator.clipboard?.writeText(joinUrl).then(
                () => toast("投屏链接已复制", "success"),
                () => toast("复制失败，请手动复制", "warning"),
              );
            }}
          >
            复制链接
          </button>
          <button
            className="btn btn-sm"
            onClick={() => {
              void navigator.clipboard?.writeText(roomCode).then(
                () => toast("房间码已复制", "success"),
                () => toast("复制失败", "warning"),
              );
            }}
          >
            复制房间码
          </button>
        </div>
        <div className="caption">投屏期间自动续期；所有人离开后房间自动回收（约 2 小时）</div>
        <div className="addr-row">
          <span className="tag primary">链接</span>
          <span className="addr-host" style={{ flex: 1 }}>
            {joinUrl}
          </span>
        </div>
      </div>
    </div>
  );
}
