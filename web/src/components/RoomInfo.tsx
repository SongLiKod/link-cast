import { useEffect, useState } from "react";
import QRCode from "qrcode";
import { toast } from "../lib/toast";

interface Props {
  roomCode: string;
  joinUrl: string;
  expiresAt: number;
  mode: string;
}

/** 房间信息：二维码 + 6 位房间码 + 链接复制（FR-DC-03/04） */
export function RoomInfo({ roomCode, joinUrl, expiresAt, mode }: Props) {
  const [qr, setQr] = useState<string>("");
  const [remain, setRemain] = useState("");

  useEffect(() => {
    let cancelled = false;
    void QRCode.toDataURL(joinUrl, { width: 320, margin: 1, color: { dark: "#1D2129", light: "#FFFFFF" } }).then((url) => {
      if (!cancelled) setQr(url);
    });
    return () => {
      cancelled = true;
    };
  }, [joinUrl]);

  useEffect(() => {
    const tick = () => {
      const left = Math.max(0, expiresAt - Date.now());
      const h = Math.floor(left / 3_600_000);
      const m = Math.floor((left % 3_600_000) / 60_000);
      setRemain(h > 0 ? `${h} 小时 ${m} 分` : `${m} 分钟`);
    };
    tick();
    const timer = setInterval(tick, 30_000);
    return () => clearInterval(timer);
  }, [expiresAt]);

  const modeLabel = mode === "approval" ? "需审批加入" : mode === "password" ? "需密码加入" : "凭码即可加入";

  return (
    <div className="row" style={{ alignItems: "flex-start", gap: 20 }}>
      <div className="qr-box">{qr && <img src={qr} alt="房间二维码" />}</div>
      <div className="stack" style={{ flex: 1, minWidth: 220 }}>
        <div>
          <div className="caption">6 位房间码（{modeLabel}）</div>
          <div className="room-code" data-testid="room-code">
            {roomCode}
          </div>
        </div>
        <div className="row">
          <button
            className="btn btn-sm"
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
        <div className="caption">有效期剩余 {remain} · 打开接收页扫码或输入码即可加入</div>
        <div className="caption" style={{ wordBreak: "break-all" }}>
          {joinUrl}
        </div>
      </div>
    </div>
  );
}
