import { downloadBlob } from "./recorder";

export interface DownloadInfo {
  fileName: string;
  path: string;
}

interface DesktopApi {
  lastDownload: () => Promise<DownloadInfo | null>;
  showItemInFolder: (path: string) => Promise<void>;
  openPath: (path: string) => Promise<string>;
  onDownloadDone: (cb: (info: DownloadInfo) => void) => () => void;
}

declare global {
  interface Window {
    /** Windows 桌面端 preload 注入：打开/定位已下载文件 */
    LinkCastDesktop?: DesktopApi;
  }
}

export function desktopDownloads(): DesktopApi | undefined {
  return typeof window !== "undefined" ? window.LinkCastDesktop : undefined;
}

export function isDesktopDownloads(): boolean {
  return !!desktopDownloads();
}

export function subscribeDownloadDone(cb: (info: DownloadInfo) => void): () => void {
  const api = desktopDownloads();
  return api ? api.onDownloadDone(cb) : () => undefined;
}

/** 浏览器里用 blob URL 打开；桌面端优先用真实保存路径打开 */
export function openDownloadedFile(blob: Blob, savedPath?: string): void {
  const api = desktopDownloads();
  if (api && savedPath) {
    void api.openPath(savedPath);
    return;
  }
  const url = URL.createObjectURL(blob);
  window.open(url, "_blank", "noopener,noreferrer");
  setTimeout(() => URL.revokeObjectURL(url), 60_000);
}

export function revealDownloadedFile(savedPath: string): void {
  void desktopDownloads()?.showItemInFolder(savedPath);
}

/** 浏览器下载（会触发桌面端 will-download，随后回传真实保存路径） */
export function saveDownload(blob: Blob, fileName: string): void {
  downloadBlob(blob, fileName);
}
