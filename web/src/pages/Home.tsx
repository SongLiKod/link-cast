import { useState } from "react";
import { navigate } from "../lib/device";

/** 首页：三步连接引导 + 创建/加入入口 */
export function HomePage() {
  const [code, setCode] = useState("");

  const join = () => {
    const trimmed = code.trim().toUpperCase();
    if (!/^\d{6}$/.test(trimmed)) return;
    navigate(`/join?code=${trimmed}`);
  };

  return (
    <div className="page-center home-page">
      <div className="home-layout">
        <div className="card" style={{ textAlign: "center" }}>
          <div className="app-logo" style={{ justifyContent: "center", fontSize: 28 }}>
            ⦿ LinkCast 联投
          </div>
          <p className="muted">
            浏览器打开即用的跨端投屏：局域网免费、全方向、低延迟、无广告无水印。
          </p>
          <div className="stack" style={{ marginTop: 16 }}>
            <button className="btn btn-primary btn-lg" onClick={() => navigate("/send")}>
              创建投屏（发送端）
            </button>
            <hr className="sep" />
            <div className="row">
              <input
                type="text"
                className="join-code-input"
                inputMode="numeric"
                maxLength={6}
                placeholder="6 位房间码"
                value={code}
                onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))}
                onKeyDown={(e) => e.key === "Enter" && join()}
                aria-label="房间码"
              />
              <button className="btn btn-primary" disabled={!/^\d{6}$/.test(code)} onClick={join}>
                加入投屏
              </button>
            </div>
          </div>
        </div>

        <div className="card">
          <div className="card-title">三步完成首次连接</div>
          <ol className="stack" style={{ paddingLeft: 20, margin: 0 }}>
            <li>发送端点击「创建投屏」，选择要共享的屏幕/窗口</li>
            <li>把二维码或 6 位房间码分享给观看端</li>
            <li>观看端扫码或输码加入，画面即上屏</li>
          </ol>
          <p className="caption" style={{ marginTop: 12 }}>
            能力边界：手机浏览器受系统限制无法采集整屏，请在手机上安装 App 发送；电视浏览器若不支持 WebRTC，
            将提示改用客户端或系统协议接入。
          </p>
        </div>
      </div>
    </div>
  );
}
