import { useEffect, useState, useSyncExternalStore } from "react";
import { readRoute, navigate, getDeviceName, setDeviceName } from "./lib/device";
import { useToasts } from "./lib/toast";
import { HomePage } from "./pages/Home";
import { SenderPage } from "./pages/Sender";
import { ReceiverPage } from "./pages/Receiver";
import { ConfirmHost } from "./components/ConfirmHost";
import { ServerSettings } from "./components/ServerSettings";
import "./styles/tokens.css";
import "./styles/app.css";

function subscribeHash(cb: () => void): () => void {
  window.addEventListener("hashchange", cb);
  return () => window.removeEventListener("hashchange", cb);
}

const getRouteSnapshot = (): { path: string; params: URLSearchParams } => readRoute();

function useHashRoute(): { path: string; params: URLSearchParams } {
  return useSyncExternalStore(subscribeHash, getRouteSnapshot, getRouteSnapshot);
}

type Theme = "light" | "dark";

function loadTheme(): Theme {
  return (localStorage.getItem("linkcast.theme") as Theme) ?? "light";
}
function loadElder(): boolean {
  return localStorage.getItem("linkcast.elder") === "1";
}

export function App() {
  const route = useHashRoute();
  const toasts = useToasts();
  const [theme, setTheme] = useState<Theme>(loadTheme);
  const [elder, setElder] = useState<boolean>(loadElder);
  const [deviceName, setName] = useState<string>(getDeviceName());

  // 主题与长辈模式（§13.4）
  useEffect(() => {
    document.documentElement.dataset.theme = theme;
    localStorage.setItem("linkcast.theme", theme);
  }, [theme]);
  useEffect(() => {
    document.documentElement.style.setProperty("--scale", elder ? "1.25" : "1");
    localStorage.setItem("linkcast.elder", elder ? "1" : "0");
  }, [elder]);

  const isSend = route.path === "/send";
  const isRecv = route.path.startsWith("/join") || route.path.startsWith("/j/");

  // 发送页常驻：切到首页/观看页时只隐藏不卸载，投屏会话（采集流 + 房间）不会中断
  const [senderMounted, setSenderMounted] = useState(isSend);
  useEffect(() => {
    if (isSend) setSenderMounted(true);
  }, [isSend]);

  let page: JSX.Element | null = null;
  if (isRecv) page = <ReceiverPage route={route} />;
  else if (!isSend) page = <HomePage />;

  return (
    <div className="app-shell">
      <header className="app-header">
        <div className="brand">
          <span className="brand-mark">⦿</span>
          <span className="brand-text">
            <span className="brand-name">LinkCast 联投</span>
            <span className="brand-sub">局域网投屏 · 免登录 · 无广告 · v{__APP_VERSION__}</span>
          </span>
        </div>
        <nav className="nav-pills" aria-label="主导航">
          <button
            type="button"
            className={`nav-pill ${!isSend && !isRecv ? "active" : ""}`}
            onClick={() => navigate("/")}
          >
            首页
          </button>
          <button type="button" className={`nav-pill ${isSend ? "active" : ""}`} onClick={() => navigate("/send")}>
            发送端
          </button>
        </nav>
        <div className="app-sub">
          <ServerSettings />
          <button
            type="button"
            className="icon-btn"
            title="长辈简易模式（放大字号）"
            aria-pressed={elder}
            onClick={() => setElder(!elder)}
          >
            Aa
          </button>
          <button
            type="button"
            className="icon-btn"
            title={theme === "light" ? "切换到深色" : "切换到浅色"}
            onClick={() => setTheme(theme === "light" ? "dark" : "light")}
          >
            {theme === "light" ? "☾" : "☀"}
          </button>
          <input
            type="text"
            className="device-name"
            value={deviceName}
            onChange={(e) => setName(e.target.value)}
            onBlur={(e) => setDeviceName(e.target.value)}
            aria-label="设备名称"
            placeholder="设备名称"
          />
        </div>
      </header>

      {senderMounted && (
        <div style={{ display: isSend ? "block" : "none" }} aria-hidden={!isSend}>
          <SenderPage />
        </div>
      )}
      {page}

      <div className="toast-wrap" aria-live="polite">
        {toasts.map((t) => (
          <div key={t.id} className={`toast ${t.kind === "info" ? "" : t.kind}`}>
            {t.text}
          </div>
        ))}
      </div>

      <ConfirmHost />
    </div>
  );
}
