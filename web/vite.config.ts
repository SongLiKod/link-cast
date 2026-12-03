import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import basicSsl from "@vitejs/plugin-basic-ssl";
import fs from "node:fs";
import process from "node:process";
import { fileURLToPath } from "node:url";

/** 版本号唯一来源：仓库根目录 version.properties */
const versionFile = fileURLToPath(new URL("../version.properties", import.meta.url));
const appVersion =
  fs.readFileSync(versionFile, "utf8").match(/^\s*version\s*=\s*(.+?)\s*$/m)?.[1] ?? "0.0.0";

/**
 * 屏幕采集（getDisplayMedia）只在安全上下文可用：
 * 局域网 IP 走 http 时 navigator.mediaDevices 为 undefined，必须用 HTTPS。
 * 默认开启自签名证书；如仅在 localhost 调试或放自有反向代理后可设 LINKCAST_HTTPS=0。
 */
const httpsEnabled = process.env.LINKCAST_HTTPS !== "0";

export default defineConfig({
  plugins: [react(), ...(httpsEnabled ? [basicSsl()] : [])],
  define: {
    __APP_VERSION__: JSON.stringify(appVersion),
  },
  resolve: {
    alias: {
      "@linkcast/protocol": fileURLToPath(new URL("../packages/protocol/src/index.ts", import.meta.url)),
    },
  },
  server: {
    port: 5173,
    host: true,
    proxy: {
      // 同源转发信令：HTTPS 页面下 ws://host:8787 会被混合内容策略拦截
      "/signal": {
        target: "http://127.0.0.1:8787",
        ws: true,
        changeOrigin: true,
      },
      // 本机地址清单（首页展示可访问的 IPv4/IPv6/域名）
      "/net": {
        target: "http://127.0.0.1:8787",
        changeOrigin: true,
      },
    },
  },
  build: {
    sourcemap: true,
  },
});
