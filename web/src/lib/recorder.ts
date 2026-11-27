/**
 * 本地录制与截图（§9.5 FR-REC）
 * 录制落本地设备、不经云端；MediaRecorder 输出 webm（浏览器限制）。
 */

export interface RecorderState {
  recording: boolean;
  startedAt: number;
  bytes: number;
}

export function pickMimeType(): string {
  const candidates = ["video/webm;codecs=vp9,opus", "video/webm;codecs=vp8,opus", "video/webm", "video/mp4"];
  for (const c of candidates) {
    if (typeof MediaRecorder !== "undefined" && MediaRecorder.isTypeSupported(c)) return c;
  }
  return "video/webm";
}

export class StreamRecorder {
  private recorder: MediaRecorder | null = null;
  private chunks: BlobPart[] = [];
  private startedAt = 0;
  private resultResolve: ((blob: Blob) => void) | null = null;
  bytes = 0;

  get recording(): boolean {
    return this.recorder?.state === "recording";
  }

  get elapsedMs(): number {
    return this.recording ? Date.now() - this.startedAt : 0;
  }

  start(stream: MediaStream, opts: { audio?: boolean; videoBitsPerSecond?: number } = {}): void {
    if (this.recording) return;
    const tracks: MediaStreamTrack[] = [];
    if (opts.audio !== false) tracks.push(...stream.getAudioTracks());
    tracks.push(...stream.getVideoTracks());
    if (tracks.length === 0) throw new Error("没有可录制的轨道");

    const capture = new MediaStream(tracks);
    this.chunks = [];
    this.bytes = 0;
    this.startedAt = Date.now();
    this.recorder = new MediaRecorder(capture, {
      mimeType: pickMimeType(),
      videoBitsPerSecond: opts.videoBitsPerSecond ?? 4_000_000,
    });
    this.recorder.ondataavailable = (ev) => {
      if (ev.data.size > 0) {
        this.chunks.push(ev.data);
        this.bytes += ev.data.size;
      }
    };
    this.recorder.onstop = () => {
      const blob = new Blob(this.chunks, { type: pickMimeType().split(";")[0] });
      this.resultResolve?.(blob);
      this.resultResolve = null;
    };
    this.recorder.start(1000);
  }

  /** 停止并返回录制文件 */
  stop(): Promise<Blob> {
    if (!this.recorder || this.recorder.state === "inactive") {
      return Promise.resolve(new Blob(this.chunks, { type: "video/webm" }));
    }
    return new Promise((resolve) => {
      this.resultResolve = resolve;
      this.recorder!.stop();
    });
  }
}

/** 从 <video> 截图（FR-REC-02）：返回 PNG Blob */
export async function screenshot(video: HTMLVideoElement): Promise<Blob | null> {
  const dataUrl = screenshotDataUrl(video);
  if (!dataUrl) return null;
  const res = await fetch(dataUrl);
  return res.blob();
}

export function screenshotDataUrl(video: HTMLVideoElement): string | null {
  if (!video.videoWidth) return null;
  const canvas = document.createElement("canvas");
  canvas.width = video.videoWidth;
  canvas.height = video.videoHeight;
  const ctx = canvas.getContext("2d");
  if (!ctx) return null;
  ctx.drawImage(video, 0, 0, canvas.width, canvas.height);
  return canvas.toDataURL("image/png");
}

export function downloadBlob(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

export function downloadDataUrl(dataUrl: string, filename: string): void {
  const a = document.createElement("a");
  a.href = dataUrl;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
}

export function formatDuration(ms: number): string {
  const s = Math.floor(ms / 1000);
  const mm = String(Math.floor(s / 60)).padStart(2, "0");
  const ss = String(s % 60).padStart(2, "0");
  return `${mm}:${ss}`;
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`;
}
