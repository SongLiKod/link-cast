const { app, BrowserWindow, Menu, desktopCapturer, dialog, ipcMain, nativeImage, session, shell } = require("electron");
const http = require("node:http");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { createAppServer, loadConfig } = require("./signal.cjs");

const LOG_FILE = path.join(os.tmpdir(), "linkcast-desktop.log");
function fileLog(message) {
  try {
    fs.appendFileSync(LOG_FILE, `[${new Date().toISOString()}] ${message}\n`);
  } catch {
    /* noop */
  }
}

process.on("uncaughtException", (err) => {
  fileLog(`uncaughtException: ${err?.stack || err}`);
});
process.on("unhandledRejection", (err) => {
  fileLog(`unhandledRejection: ${err?.stack || err}`);
});

// 让 Electron 发送端通告真实局域网 IP，避免 Android/原生 WebRTC 无法解析 mDNS 候选
app.commandLine.appendSwitch("disable-features", "WebRtcHideLocalIpsWithMdns");

const SIGNAL_PORT = 8787;
/** 固定网页端口：让 localStorage（服务器设置等）在重启后仍然保留；被占用时退回随机端口 */
const WEB_PORT = Number(process.env.LINKCAST_WEB_PORT || 8790);
const isDev = !app.isPackaged;
const WEB_ROOT = isDev
  ? path.join(__dirname, "..", "web", "dist")
  : path.join(process.resourcesPath, "web-dist");

const ICON_PATH = app.isPackaged
  ? path.join(process.resourcesPath, "icon.png")
  : path.join(__dirname, "build", "icon.png");

const MIME = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".mjs": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".map": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".ico": "image/x-icon",
  ".woff": "font/woff",
  ".woff2": "font/woff2",
};

let win = null;
let signalApp = null;
let signalPort = SIGNAL_PORT;
let webServer = null;
let webPort = 0;
let lastDownload = null;

function uniqueDownloadPath(name) {
  const dir = app.getPath("downloads");
  const safe = path.basename(name || "linkcast-download");
  const ext = path.extname(safe);
  const base = path.basename(safe, ext);
  let target = path.join(dir, safe);
  let n = 1;
  while (fs.existsSync(target)) target = path.join(dir, `${base} (${n++})${ext}`);
  return target;
}

/** 记录 Chromium 实际保存路径，供接收页显示「已保存到…」和打开所在文件夹 */
function setupDownloads() {
  session.defaultSession.on("will-download", (_event, item) => {
    try {
      const target = uniqueDownloadPath(item.getFilename());
      item.setSavePath(target);
      const originalName = item.getFilename() || path.basename(target);
      item.once("done", (_e, state) => {
        if (state !== "completed") return;
        lastDownload = { fileName: originalName, path: target };
        for (const w of BrowserWindow.getAllWindows()) {
          w.webContents.send("linkcast:download-done", lastDownload);
        }
        fileLog(`download saved ${target}`);
      });
    } catch (err) {
      fileLog(`will-download failed: ${err?.message || err}`);
    }
  });
}

function lanAddress() {
  const excluded = /^(rmnet|ccmni|pdp|ppp|tun|tap|dummy|sit|ip6tnl|v4-|clat|ifb|r_rmnet)/i;
  const rank = (name) => {
    const n = name.toLowerCase();
    if (/^(wlan|wi-?fi|swlan|softap|ap\d|eth|en\d)/.test(n)) return 0;
    if (n.startsWith("p2p")) return 2;
    return 1;
  };
  const found = [];
  for (const [iface, nets] of Object.entries(os.networkInterfaces())) {
    if (excluded.test(iface)) continue;
    for (const net of nets || []) {
      if (net.family === "IPv4" && !net.internal) found.push({ iface, address: net.address });
    }
  }
  found.sort((a, b) => rank(a.iface) - rank(b.iface) || a.iface.localeCompare(b.iface));
  return found[0]?.address || "127.0.0.1";
}

function serveStatic(req, res) {
  try {
    const pathname = decodeURIComponent(new URL(req.url, "http://localhost").pathname);
    const requested = path.normalize(path.join(WEB_ROOT, pathname));
    if (!requested.startsWith(WEB_ROOT)) {
      res.writeHead(403);
      res.end("forbidden");
      return;
    }
    let file = requested;
    if (!fs.existsSync(file) || !fs.statSync(file).isFile()) {
      file = path.join(WEB_ROOT, "index.html");
    }
    res.writeHead(200, {
      "content-type": MIME[path.extname(file).toLowerCase()] || "application/octet-stream",
      "cache-control": file.endsWith("index.html") ? "no-cache" : "public, max-age=3600",
    });
    fs.createReadStream(file).pipe(res);
  } catch (err) {
    res.writeHead(500);
    res.end(String(err));
  }
}

function listenWeb(port) {
  return new Promise((resolve, reject) => {
    const server = http.createServer(serveStatic);
    const onError = (err) => {
      try {
        server.close();
      } catch {
        /* noop */
      }
      reject(err);
    };
    server.once("error", onError);
    server.listen(port, "0.0.0.0", () => {
      server.off("error", onError);
      webServer = server;
      resolve(server.address().port);
    });
  });
}

async function startWebServer() {
  if (!fs.existsSync(path.join(WEB_ROOT, "index.html"))) {
    throw new Error(`未找到 Web 构建产物：${WEB_ROOT}`);
  }
  try {
    return await listenWeb(WEB_PORT);
  } catch (err) {
    if (err?.code !== "EADDRINUSE") throw err;
    fileLog(`web port ${WEB_PORT} busy, fallback random`);
    console.warn(`[linkcast] 网页端口 ${WEB_PORT} 被占用，改用随机端口（服务器设置可能不会跨重启保留）`);
    return await listenWeb(0);
  }
}

function probeExistingSignal() {
  return new Promise((resolve) => {
    const req = http.get(
      { host: "127.0.0.1", port: SIGNAL_PORT, path: "/healthz", timeout: 1500 },
      (res) => {
        let data = "";
        res.on("data", (chunk) => (data += chunk));
        res.on("end", () => {
          try {
            resolve(res.statusCode === 200 && JSON.parse(data).ok === true);
          } catch {
            resolve(false);
          }
        });
      },
    );
    req.on("timeout", () => {
      req.destroy();
      resolve(false);
    });
    req.on("error", () => resolve(false));
  });
}

async function listenSignal(port) {
  const config = loadConfig({
    ...process.env,
    PORT: String(port),
    HOST: "0.0.0.0",
    LOG_LEVEL: "info",
    // 让 UDP 自动发现广播真实的桌面端网页端口与协议（桌面端走 http）
    WEB_PORT: String(webPort || WEB_PORT),
    WEB_SCHEME: "http",
    WEB_ROOT,
  });
  const app = createAppServer(config);
  await app.listen(port, "0.0.0.0");
  return app;
}

/**
 * 8787 优先；被占用时：
 * - 如果占用者就是 LinkCast 信令服务（例如开发时已 npm run dev:server），直接复用；
 * - 否则改用随机端口，并通过 preload/加入链接告诉 Web 端。
 */
async function startSignalServer() {
  fileLog(`probe 8787`);
  if (await probeExistingSignal()) {
    signalPort = SIGNAL_PORT;
    fileLog("reuse existing 8787");
    console.log("[linkcast] 复用已在运行的 LinkCast 信令服务（8787）");
    return;
  }
  try {
    signalApp = await listenSignal(SIGNAL_PORT);
    signalPort = SIGNAL_PORT;
    fileLog("started own 8787");
  } catch (err) {
    fileLog(`8787 busy: ${err}`);
    console.warn(`[linkcast] 8787 端口被占用：${err.message}`);
    signalApp = await listenSignal(0);
    signalPort = signalApp.port();
    fileLog(`fallback port ${signalPort}`);
    console.log(`[linkcast] 8787 不可用，信令服务改用端口 ${signalPort}`);
  }
}

async function createWindow() {
  setupDownloads();
  const receiverBase = `http://${lanAddress()}:${webPort}`;
  const signalingUrl = `ws://127.0.0.1:${signalPort}`;
  fileLog(`createWindow web=${webPort} signal=${signalPort}`);
  console.log(`[linkcast] web: http://localhost:${webPort}`);
  console.log(`[linkcast] receiver base: ${receiverBase}`);
  console.log(`[linkcast] signaling: ${signalingUrl}`);

  // Windows/Edge 的屏幕共享：自动选择主屏，并带回环系统声音
  session.defaultSession.setDisplayMediaRequestHandler(
    async (_request, callback) => {
      try {
        const sources = await desktopCapturer.getSources({ types: ["screen"] });
        const screen = sources[0];
        if (!screen) {
          callback({});
          return;
        }
        callback({ video: screen, audio: "loopback" });
      } catch (err) {
        console.error("[linkcast] getDisplayMedia failed", err);
        callback({});
      }
    },
    { useSystemPicker: false },
  );

  win = new BrowserWindow({
    width: 1280,
    height: 900,
    minWidth: 980,
    minHeight: 640,
    title: `LinkCast 联投 v${app.getVersion()}`,
    icon: ICON_PATH,
    backgroundColor: "#f7f8fa",
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, "preload.cjs"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
      additionalArguments: [
        `--linkcast-receiver-base=${receiverBase}`,
        `--linkcast-signal-port=${signalPort}`,
        `--linkcast-signaling-url=${signalingUrl}`,
      ],
    },
  });

  try {
    const icon = nativeImage.createFromPath(ICON_PATH);
    if (!icon.isEmpty()) win.setIcon(icon);
  } catch {
    /* 图标加载失败不影响启动 */
  }
  win.loadURL(`http://localhost:${webPort}/`);
  win.on("closed", () => {
    win = null;
  });
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on("second-instance", () => {
    if (win) {
      if (win.isMinimized()) win.restore();
      win.focus();
    }
  });

  app.whenReady().then(async () => {
    Menu.setApplicationMenu(null);
    app.setAppUserModelId("app.linkcast.desktop");
    ipcMain.handle("linkcast:last-download", () => lastDownload);
    ipcMain.handle("linkcast:show-item", (_event, filePath) => {
      if (typeof filePath === "string" && filePath && fs.existsSync(filePath)) {
        shell.showItemInFolder(filePath);
      }
    });
    ipcMain.handle("linkcast:open-path", async (_event, filePath) => {
      if (typeof filePath === "string" && filePath && fs.existsSync(filePath)) {
        return shell.openPath(filePath);
      }
      return "未找到文件";
    });
    try {
      webPort = await startWebServer();
    } catch (err) {
      fileLog(`startWebServer failed: ${err?.stack || err}`);
      dialog.showErrorBox("LinkCast 启动失败", `无法启动内置网页服务：\n${err}`);
      app.quit();
      return;
    }
    try {
      await startSignalServer();
    } catch (err) {
      fileLog(`startSignalServer failed: ${err?.stack || err}`);
      dialog.showErrorBox(
        "LinkCast 启动失败",
        `信令端口 ${SIGNAL_PORT} 无法使用，请关闭占用该端口的程序后重试。\n\n${err}`,
      );
      app.quit();
      return;
    }
    try {
      await createWindow();
    } catch (err) {
      fileLog(`createWindow failed: ${err?.stack || err}`);
      dialog.showErrorBox("LinkCast 启动失败", `无法打开窗口：\n${err}`);
      app.quit();
    }
  });

  app.on("window-all-closed", () => app.quit());
  app.on("before-quit", () => {
    try {
      signalApp?.close();
    } catch {
      /* noop */
    }
    try {
      webServer?.close();
    } catch {
      /* noop */
    }
  });
}
