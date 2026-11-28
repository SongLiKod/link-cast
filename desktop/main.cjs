const { app, BrowserWindow, Menu, desktopCapturer, dialog, session } = require("electron");
const http = require("node:http");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { createAppServer, loadConfig } = require("./signal.cjs");

const SIGNAL_PORT = 8787;
const isDev = !app.isPackaged;
const WEB_ROOT = isDev
  ? path.join(__dirname, "..", "web", "dist")
  : path.join(process.resourcesPath, "web-dist");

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
let webServer = null;

function lanAddress() {
  for (const nets of Object.values(os.networkInterfaces())) {
    for (const net of nets || []) {
      if (net.family === "IPv4" && !net.internal) return net.address;
    }
  }
  return "127.0.0.1";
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

function startWebServer() {
  return new Promise((resolve, reject) => {
    if (!fs.existsSync(path.join(WEB_ROOT, "index.html"))) {
      reject(new Error(`未找到 Web 构建产物：${WEB_ROOT}`));
      return;
    }
    webServer = http.createServer(serveStatic);
    webServer.once("error", reject);
    webServer.listen(0, "0.0.0.0", () => {
      resolve(webServer.address().port);
    });
  });
}

async function startSignalServer() {
  const config = loadConfig({ ...process.env, PORT: String(SIGNAL_PORT), HOST: "0.0.0.0", LOG_LEVEL: "info" });
  signalApp = createAppServer(config);
  await signalApp.listen(SIGNAL_PORT, "0.0.0.0");
}

async function createWindow() {
  const webPort = await startWebServer();
  const receiverBase = `http://${lanAddress()}:${webPort}`;
  console.log(`[linkcast] web: http://localhost:${webPort}`);
  console.log(`[linkcast] receiver base: ${receiverBase}`);
  console.log(`[linkcast] signaling: ws://0.0.0.0:${SIGNAL_PORT}`);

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
    title: "LinkCast 联投",
    backgroundColor: "#f7f8fa",
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, "preload.cjs"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
      additionalArguments: [`--linkcast-receiver-base=${receiverBase}`],
    },
  });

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
    try {
      await startSignalServer();
    } catch (err) {
      dialog.showErrorBox(
        "LinkCast 启动失败",
        `信令端口 ${SIGNAL_PORT} 无法使用，请关闭占用该端口的程序后重试。\n\n${err}`,
      );
      app.quit();
      return;
    }
    await createWindow();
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
