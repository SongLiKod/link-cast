import { useEffect, useState } from "react";
import { navigate } from "../lib/device";
import { fetchNetInfo, type NetInfo } from "../lib/net";
import { useActiveRoom } from "../lib/activeRoom";
import { getSignalOverride } from "../lib/device";

/** 首页：三步连接引导 + 创建/加入入口 + 可访问地址（IPv4/IPv6/域名） */
export function HomePage() {
  const [code, setCode] = useState("");
  const [net, setNet] = useState<NetInfo | null>(null);
  const [copied, setCopied] = useState<string | null>(null);
  const [showLinkLocal, setShowLinkLocal] = useState(false);
  const [netLoaded, setNetLoaded] = useState(false);
  const active = useActiveRoom();
  const customSignal = getSignalOverride();

  useEffect(() => {
    let alive = true;
    const load = () => {
      void fetchNetInfo().then((n) => {
        if (alive) {
          setNet(n);
          setNetLoaded(true);
        }
      });
    };
    load();
    // 网络切换（插网线/换 Wi-Fi）后地址会变，定期刷新
    const timer = setInterval(load, 15_000);
    // 在「服务器设置」里切换服务器后，立即重新读取该服务器的地址
    const onServerChanged = () => load();
    window.addEventListener("linkcast:server-changed", onServerChanged);
    return () => {
      alive = false;
      clearInterval(timer);
      window.removeEventListener("linkcast:server-changed", onServerChanged);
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
        <div className="card card-hero" style={{ textAlign: "left" }}>
          <h1 className="hero-title">把这块屏幕，投给身边的人</h1>
          <p className="hero-sub">
            浏览器打开即用：局域网直连、低延迟、无广告无水印。手机 App、Windows 桌面端与网页端可互相投屏。
          </p>

          {active && (
            <div className="card card-soft" style={{ marginBottom: 16 }}>
              <div className="row" style={{ gap: 8, marginBottom: 6 }}>
                <span className="live-dot" />
                <strong>正在投屏 · 房间 {active.roomCode}</strong>
                <span className="tag primary">观看端 {active.viewers}</span>
              </div>
              <div className="caption" style={{ marginBottom: 10 }}>
                切到首页不会中断共享，采集与连接都保持。
              </div>
              <div className="row" style={{ gap: 8 }}>
                <button className="btn btn-primary btn-sm" onClick={() => navigate("/send")}>
                  返回投屏页
                </button>
                <button className="btn btn-sm" onClick={() => copy(active.link)}>
                  {copied === active.link ? "✓ 已复制" : "复制观看链接"}
                </button>
              </div>
            </div>
          )}

          <div className="hero-actions">
            <button className="btn btn-primary btn-lg" onClick={() => navigate("/send")}>
              创建投屏（发送端）
            </button>
          </div>

          <div className="row" style={{ marginTop: 18 }}>
            <input
              type="text"
              className="join-code-input"
              inputMode="numeric"
              maxLength={6}
              placeholder="输入 6 位房间码"
              value={code}
              onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))}
              onKeyDown={(e) => e.key === "Enter" && join()}
              aria-label="房间码"
            />
            <button
              className={`btn btn-lg ${/^\d{6}$/.test(code) ? "btn-primary" : ""}`}
              disabled={!/^\d{6}$/.test(code)}
              onClick={join}
            >
              加入投屏
            </button>
          </div>

          <div className="caption" style={{ marginTop: 10 }}>
            当前服务器：{customSignal ? <code>{customSignal}</code> : "自动（本机）"}
            {customSignal ? "（在右上角「服务器」里修改）" : "（要连接另一台电脑，点右上角「服务器」）"}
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
          <div className="card-title">{customSignal ? "当前服务器的可访问地址" : "本机可访问地址"}</div>
          <p className="caption" style={{ margin: "0 0 8px" }}>
            {customSignal
              ? `信令服务器：${customSignal}。观看端用下面的任一地址都能打开；手机 App 的「电脑地址」填对应 IP 或 IPv6。`
              : "观看端用下面的任一地址都能打开本页；手机 App 的「电脑地址」填 IP 或 IPv6 均可。"}
          </p>
          {!net && !netLoaded && <div className="caption">正在读取网卡地址…（需要信令服务在运行）</div>}
          {!net && netLoaded && (
            <div className="caption" style={{ color: "var(--color-danger)" }}>
              无法连接当前信令服务器，请检查右上角「服务器」设置，或确认那台电脑已启动 LinkCast 服务。
            </div>
          )}
          {net && net.addresses.length === 0 && <div className="caption">未检测到可用的局域网地址</div>}
          {net && net.addresses.length > 0 && (
            <div className="stack" style={{ gap: 8 }}>
              {net.addresses
                .filter((a) => showLinkLocal || !a.linkLocal)
                .map((a) => (
                  <div key={`${a.iface}-${a.address}`} className="addr-row">
                    <span className={`tag ${a.family === "IPv6" ? "primary" : "success"}`}>{a.family}</span>
                    <div style={{ flex: 1, minWidth: 0 }}>
                      <div className="addr-host">{a.host}</div>
                      <div className="addr-meta">
                        {a.iface}
                        {a.linkLocal ? " · 链路本地，可能不可用" : ""}
                      </div>
                    </div>
                    <button className="btn btn-sm" onClick={() => copy(a.webUrl)}>
                      {copied === a.webUrl ? "✓ 已复制" : "复制网址"}
                    </button>
                  </div>
                ))}
              {net.addresses.some((a) => a.linkLocal) && (
                <button className="btn btn-sm btn-ghost" onClick={() => setShowLinkLocal((v) => !v)}>
                  {showLinkLocal ? "隐藏链路本地地址" : `显示 ${net.addresses.filter((a) => a.linkLocal).length} 个链路本地地址`}
                </button>
              )}
              {net.hostname && (
                <div className="addr-row">
                  <span className="tag">域名</span>
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <div className="addr-host">{net.hostname}.local</div>
                    <div className="addr-meta">局域网 mDNS（部分路由器/系统可能不解析）</div>
                  </div>
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
