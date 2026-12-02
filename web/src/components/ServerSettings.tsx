import { useState } from "react";
import { defaultSignalUrl } from "../lib/signaling";
import { getReceiverOverride, getSignalOverride, normalizeSignalUrl, setReceiverOverride, setSignalOverride } from "../lib/device";
import { getActiveRoom } from "../lib/activeRoom";
import { toast } from "../lib/toast";

/**
 * 全局「服务器设置」：默认连接本机信令服务；
 * 要连接另一台电脑/服务器时，在这里填它的信令地址（host:port 或 ws://…）。
 */
export function ServerSettings() {
  const [open, setOpen] = useState(false);
  const [signal, setSignal] = useState(getSignalOverride);
  const [receiver, setReceiver] = useState(getReceiverOverride);

  const custom = getSignalOverride();

  const openDialog = () => {
    setSignal(getSignalOverride());
    setReceiver(getReceiverOverride());
    setOpen(true);
  };

  const save = () => {
    const s = signal.trim();
    if (s && normalizeSignalUrl(s) === null) {
      toast("信令地址格式应为 IP:端口 或 ws(s)://…", "warning");
      return;
    }
    setSignalOverride(s);
    setReceiverOverride(receiver.trim());
    window.dispatchEvent(new Event("linkcast:server-changed"));
    setOpen(false);
    const active = getActiveRoom();
    if (active) {
      toast("已保存：当前投屏结束后，刷新页面即生效", "success");
    } else {
      toast(s ? "已保存：连接指定服务器" : "已恢复自动：连接本机", "success");
      // 重新加载，确保已经创建的信令客户端不再连旧服务器
      setTimeout(() => window.location.reload(), 250);
    }
  };

  const reset = () => {
    setSignal("");
    setReceiver("");
    setSignalOverride("");
    setReceiverOverride("");
    window.dispatchEvent(new Event("linkcast:server-changed"));
    setOpen(false);
    const active = getActiveRoom();
    if (active) {
      toast("已恢复自动：当前投屏结束后，刷新页面即生效", "info");
    } else {
      toast("已恢复自动：连接本机", "info");
      setTimeout(() => window.location.reload(), 250);
    }
  };

  return (
    <>
      <button
        type="button"
        className="icon-btn"
        style={{ width: "auto", padding: "0 10px", gap: 4, display: "inline-flex", alignItems: "center" }}
        title={custom ? `当前信令服务器：${custom}` : `当前信令服务器：自动（${defaultSignalUrl()}）`}
        onClick={openDialog}
      >
        服务器
        <span className={`tag ${custom ? "primary" : ""}`} style={{ marginLeft: 4 }}>
          {custom ? "自定义" : "本机"}
        </span>
      </button>

      {open && (
        <div className="modal-scrim" role="presentation" onClick={() => setOpen(false)}>
          <div
            className="modal"
            role="dialog"
            aria-modal="true"
            aria-label="服务器设置"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="modal-title">服务器设置</div>
            <div className="modal-body stack" style={{ gap: 12 }}>
              <p style={{ margin: 0 }}>
                默认连接本机（当前页面所在电脑）。要连接<strong>另一台电脑上的 LinkCast 服务</strong>，
                填那台电脑的局域网 IP 和信令端口，例如 <code>192.168.1.50:8787</code> 或{" "}
                <code>ws://192.168.1.50:8787</code>。
              </p>
              <label className="field">
                信令服务器
                <input
                  type="text"
                  value={signal}
                  onChange={(e) => setSignal(e.target.value)}
                  placeholder={`自动（${defaultSignalUrl()}）`}
                  autoFocus
                />
              </label>
              <label className="field">
                接收页地址（二维码/链接用，可选）
                <input
                  type="text"
                  value={receiver}
                  onChange={(e) => setReceiver(e.target.value)}
                  placeholder="例如 http://192.168.1.50:8790"
                />
              </label>
              <div className="caption" style={{ margin: 0 }}>
                留空 = 自动。保存后，加入房间和开始投屏都会连到该服务器；正在进行的投屏不会中断，下次连接生效。
              </div>
            </div>
            <div className="modal-actions">
              <button type="button" className="btn btn-ghost" onClick={reset}>
                恢复自动
              </button>
              <button type="button" className="btn btn-primary" onClick={save}>
                保存
              </button>
            </div>
          </div>
        </div>
      )}
    </>
  );
}
