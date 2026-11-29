import { useEffect, useState } from "react";
import { navigate } from "../lib/device";
import { fetchNetInfo, type NetInfo } from "../lib/net";
import { useActiveRoom } from "../lib/activeRoom";

/** 首页：三步连接引导 + 创建/加入入口 + 可访问地址（IPv4/IPv6/域名） */
export function HomePage() {
  const [code, setCode] = useState("");
  const [net, setNet] = useState<NetInfo | null>(null);
  const [copied, setCopied] = useState<string | null>(null);
  const active = useActiveRoom();

  useEffect(() => {
    let alive = true;
    const load = () => {
      void fetchNetInfo().then((n) => {
        if (alive) setNet(n);
      });
    };
    load();
    // 网络切换（插网线/连 Wi-Fi）后地址会变，定期刷新
    const timer = setInterval(load, 15_000);
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, []);

  const join = () => {
    const trimmed = code.trim().toUpperCase();
    if (!/^\d{6}$/.test(trimmed)) return;
    navigate(`/join?code=${trimmed}`);
  };

  const copy = (text: string) => {
    const done = () => {
      setCopied(text);
      setTimeout(() => setCopied((c) => (c === text ? null : c)), 1500);
    };
    if (navigator.clipboard?.writeText) {
      void navigator.clipboard.writeText(text).then(done).catch(done);
    } else {
      done();
    }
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

          {active && (
            <div className="card" style={{ marginTop: 12, textAlign: "left", background: "var(--bg-soft, #f2f8f5)" }}>
              <div className="card-title" style={{ marginBottom: 6 }}>
                ● 正在投屏 · 房间 {active.roomCode}
              </div>
              <div className="caption">
                观看端 {active.viewers} 台 · 切到首页不会中断共享
              </div>
              <div className="row" style={{ marginTop: 8, gap: 8, flexWrap: "wrap" }}>
                <button className="btn btn-primary btn-sm" onClick={() => navigate("/send")}>
                  返回投屏页
                </button>
                <button className="btn btn-sm" onClick={() => copy(active.link)}>
                  {copied === active.link ? "已复制" : "复制观看链接"}
                </button>
              </div>
            </div>
          )}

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

        <div className="card home-net-card">
          <div className="card-title">本机可访问地址</div>
          <p className="caption" style={{ margin: "0 0 8px" }}>
            观看端用下面的任一地址都能打开本页；手机 App 的「电脑地址」填 IP 或 IPv6 均可。
          </p>
          {!net && <div className="caption">正在读取网卡地址…（需要信令服务在运行）</div>}
          {net && net.addresses.length === 0 && <div className="caption">未检测到可用的局域网地址</div>}
          {net && net.addresses.length > 0 && (
            <div className="stack" style={{ gap: 6 }}>
              {net.addresses.map((a) => (
                <div key={`${a.iface}-${a.address}`} className="row" style={{ gap: 8, flexWrap: "wrap" }}>
                  <span className={`tag ${a.family === "IPv6" ? "info" : ""}`}>{a.family}</span>
                  <span className="num" style={{ minWidth: 150 }}>
                    {a.host}
                  </span>
                  <span className="caption" style={{ flex: 1, minWidth: 80 }}>
                    {a.iface}
                    {a.linkLocal ? "（链路本地，可能不可用）" : ""}
                  </span>
                  <button className="btn btn-sm" onClick={() => copy(a.webUrl)}>
                    {copied === a.webUrl ? "已复制" : "复制网址"}
                  </button>
                </div>
              ))}
              {net.hostname && (
                <div className="row" style={{ gap: 8, flexWrap: "wrap" }}>
                  <span className="tag">域名</span>
                  <span className="num" style={{ minWidth: 150 }}>
                    {net.hostname}.local
                  </span>
                  <span className="caption" style={{ flex: 1 }}>局域网 mDNS（部分路由器/系统可能不解析）</span>
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
