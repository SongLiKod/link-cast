import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const versionFile = path.join(root, "version.properties");
const text = fs.readFileSync(versionFile, "utf8");
const match = text.match(/^\s*version\s*=\s*(.+?)\s*$/m);
if (!match) {
  console.error("version.properties 缺少 version=");
  process.exit(1);
}
const version = match[1];

function readJson(file) {
  return JSON.parse(fs.readFileSync(file, "utf8"));
}
function writeJson(file, value) {
  fs.writeFileSync(file, JSON.stringify(value, null, 2) + "\n", "utf8");
}

// Electron / electron-builder 读取 desktop/package.json 作为安装包版本
const desktopPkgFile = path.join(root, "desktop", "package.json");
const desktopPkg = readJson(desktopPkgFile);
if (desktopPkg.version !== version) {
  desktopPkg.version = version;
  writeJson(desktopPkgFile, desktopPkg);
  console.log(`desktop/package.json -> ${version}`);
}

// 保持 npm ci 的 lock 文件与 workspace 版本一致
const lockFile = path.join(root, "package-lock.json");
if (fs.existsSync(lockFile)) {
  const lock = readJson(lockFile);
  const desktopLock = lock.packages?.["desktop"];
  if (desktopLock && desktopLock.version !== version) {
    desktopLock.version = version;
    writeJson(lockFile, lock);
    console.log(`package-lock.json desktop -> ${version}`);
  }
}

console.log(`LinkCast version = ${version}`);
