/**
 * 单对端 WebRTC 会话封装（§7 传输层 / §6.5 ICE restart）
 * - 发起方（发送端）创建媒体 track 与三条数据通道：ctrl(可靠) / file(可靠) / meta(不可靠)
 * - 接收方应答，ontrack 得到远端流
 * - 支持 ICE restart、动态码率
 */
import type { Capability } from "@linkcast/protocol";

export interface PeerSessionOptions {
  peerId: string;
  isInitiator: boolean;
  localStream?: MediaStream | null;
  iceServers: RTCIceServer[];
  /** 传输策略：all=自动直连优先，relay=仅中继 */
  iceTransportPolicy?: RTCIceTransportPolicy;
  /** 编码偏好：auto / h264 / vp8 / vp9 / av1（在 offer 前限制编解码列表） */
  codecPreference?: VideoCodecPreference;
  onLocalDescription: (desc: RTCSessionDescriptionInit) => void;
  onIceCandidate: (candidate: RTCIceCandidateInit | null) => void;
  onRemoteStream: (stream: MediaStream) => void;
  onConnectionState: (state: RTCPeerConnectionState, iceState: RTCIceConnectionState) => void;
  onDataChannel?: (label: string, channel: RTCDataChannel) => void;
}

export type VideoCodecPreference = "auto" | "h264" | "vp8" | "vp9" | "av1";
export type DegradationMode = "auto" | "maintain-framerate" | "maintain-resolution" | "balanced";

/** 当前浏览器/系统能否编码指定视频编码（用于界面提示，避免「选了却不生效」） */
export function isCodecSupported(pref: VideoCodecPreference): boolean {
  if (pref === "auto") return true;
  if (typeof RTCRtpSender === "undefined") return false;
  const caps = RTCRtpSender.getCapabilities("video");
  if (!caps) return false;
  return caps.codecs.some((c) => c.mimeType.toLowerCase().includes(pref.toLowerCase()));
}

/** 解析 SDP 里 offer 实际发出的视频编码（payload type → 编码名），便于排查编码选择是否生效 */
export function videoCodecsInSdp(sdp: string): string[] {
  const rtpmap = new Map<string, string>();
  const payloads: string[] = [];
  let inVideo = false;
  for (const raw of sdp.split(/\r?\n/)) {
    const line = raw.trim();
    if (line.startsWith("m=")) {
      inVideo = line.startsWith("m=video");
      if (inVideo) {
        payloads.length = 0;
        const rest = line.replace(/^m=video\s+\d+\s+\S+\s+/, "");
        payloads.push(...rest.split(/\s+/).filter(Boolean));
      }
      continue;
    }
    if (!inVideo) continue;
    if (line.startsWith("a=rtpmap:")) {
      const body = line.slice("a=rtpmap:".length);
      const [pt, enc] = body.split(" ");
      if (pt && enc) rtpmap.set(pt, enc.split("/")[0] ?? enc);
    }
  }
  return payloads.map((pt) => (rtpmap.has(pt) ? `${pt}=${rtpmap.get(pt)}` : pt));
}

/** 数据通道标签（§6.6） */
export const CH_CTRL = "ctrl";
export const CH_FILE = "file";
export const CH_META = "meta";

export class PeerSession {
  readonly pc: RTCPeerConnection;
  readonly channels = new Map<string, RTCDataChannel>();
  private readonly pendingCandidates: RTCIceCandidateInit[] = [];
  private closed = false;
  remoteCaps: Capability | null = null;

  constructor(private readonly opts: PeerSessionOptions) {
    this.pc = new RTCPeerConnection({
      iceServers: opts.iceServers,
      bundlePolicy: "max-bundle",
      iceTransportPolicy: opts.iceTransportPolicy ?? "all",
    });

    this.pc.onicecandidate = (ev) => {
      opts.onIceCandidate(ev.candidate ? ev.candidate.toJSON() : null);
    };
    this.pc.onconnectionstatechange = () => {
      opts.onConnectionState(this.pc.connectionState, this.pc.iceConnectionState);
    };
    this.pc.ontrack = (ev) => {
      const stream = ev.streams[0] ?? new MediaStream([ev.track]);
      opts.onRemoteStream(stream);
    };
    this.pc.ondatachannel = (ev) => {
      this.registerChannel(ev.channel);
    };

    if (opts.isInitiator) {
      this.createChannel(CH_CTRL, { ordered: true });
      this.createChannel(CH_FILE, { ordered: true });
      this.createChannel(CH_META, { ordered: false, maxRetransmits: 0 });
      for (const track of opts.localStream?.getTracks() ?? []) {
        this.pc.addTrack(track, opts.localStream!);
      }
      this.applyCodecPreference(opts.codecPreference);
    }
  }

  /**
   * 把所选视频编码排到 offer 最前面（不是删掉其它编码）。
   *
   * 为什么重排而不是只保留：
   * - 只保留 H.264 会连 RTX（丢包重传）一起删掉，弱网更卡；
   * - 保留完整列表可对端不支持时自动回退；
   * - 排第一时对端优先选它（实测 Chrome：H.264 排第一 → 协商 H.264）。
   *
   * auto 也优先 H.264（硬件编码、同码率比 VP8 清晰），没有 H.264 时自然回落 VP8。
   */
  applyCodecPreference(pref?: VideoCodecPreference): void {
    const want = !pref || pref === "auto" ? "h264" : pref;
    if (typeof RTCRtpSender === "undefined") return;
    const caps = RTCRtpSender.getCapabilities("video");
    if (!caps) return;
    const matches = (c: RTCRtpCodec) => c.mimeType.toLowerCase().includes(want.toLowerCase());
    const selected = caps.codecs.filter(matches);
    if (selected.length === 0) {
      // 浏览器/系统没有这个编码器（例如没有 H.264 的 Chromium 构建）：明确提示，不要静默回退
      console.warn(`[codec] 当前浏览器不支持 ${want.toUpperCase()} 编码，将使用默认编码（通常是 VP8）`);
      return;
    }
    // 所选编码在前，其余（含 RTX/重传、VP8 兜底等）保持原顺序，避免丢包时无法重传
    const ordered = [...selected, ...caps.codecs.filter((c) => !matches(c))];
    let applied = 0;
    for (const t of this.pc.getTransceivers()) {
      if (t.sender.track?.kind !== "video") continue;
      try {
        t.setCodecPreferences(ordered);
        applied++;
      } catch (e) {
        console.warn("[codec] setCodecPreferences 失败", e);
      }
    }
    console.info(`[codec] 已优先 ${want.toUpperCase()}（应用到 ${applied} 条视频通道）`);
  }

  /** 读取当前实际协商到的视频编码（用于界面显示/排查） */
  async negotiatedVideoCodec(): Promise<string> {
    try {
      const report = await this.pc.getStats();
      const mime = new Map<string, string>();
      let codecId = "";
      report.forEach((s) => {
        if (s.type === "codec") mime.set(s.id, String((s as unknown as { mimeType?: string }).mimeType ?? ""));
        if (s.type === "outbound-rtp" && (s as unknown as { kind?: string }).kind === "video") {
          codecId = String((s as unknown as { codecId?: string }).codecId ?? "");
        }
      });
      const m = mime.get(codecId) ?? "";
      return m.includes("/") ? (m.split("/")[1] ?? "") : "";
    } catch {
      return "";
    }
  }

  /** 带宽/CPU 不足时的取舍策略（保帧率 or 保分辨率） */
  applyDegradation(mode: DegradationMode): void {
    for (const sender of this.pc.getSenders()) {
      if (sender.track?.kind !== "video") continue;
      const params = sender.getParameters();
      // degradationPreference 在 TS 类型里可能缺失，运行时标准字段
      (params as unknown as { degradationPreference?: string }).degradationPreference =
        mode === "auto" ? "balanced" : mode;
      try {
        void sender.setParameters(params).catch(() => undefined);
      } catch {
        /* noop */
      }
    }
  }

  private createChannel(label: string, init: RTCDataChannelInit): void {
    const ch = this.pc.createDataChannel(label, init);
    this.registerChannel(ch);
  }

  private registerChannel(ch: RTCDataChannel): void {
    this.channels.set(ch.label, ch);
    this.opts.onDataChannel?.(ch.label, ch);
  }

  get channelReady(): boolean {
    return [...this.channels.values()].every((c) => c.readyState === "open");
  }

  /** 发起方：创建 offer（unified plan，发送端有媒体与通道） */
  async createOffer(): Promise<void> {
    if (this.closed) return;
    const offer = await this.pc.createOffer();
    await this.pc.setLocalDescription(offer);
    try {
      console.info(`[codec] offer 视频编码：${videoCodecsInSdp(this.pc.localDescription?.sdp ?? "").join(" ")}`);
    } catch {
      /* 忽略日志失败 */
    }
    this.opts.onLocalDescription(this.pc.localDescription!.toJSON());
  }

  /** 接收方：处理远端 offer 并回 answer */
  async handleOffer(sdp: string): Promise<void> {
    if (this.closed) return;
    await this.pc.setRemoteDescription({ type: "offer", sdp });
    await this.flushCandidates();
    const answer = await this.pc.createAnswer();
    await this.pc.setLocalDescription(answer);
    this.opts.onLocalDescription(this.pc.localDescription!.toJSON());
  }

  async handleAnswer(sdp: string): Promise<void> {
    if (this.closed) return;
    await this.pc.setRemoteDescription({ type: "answer", sdp });
    await this.flushCandidates();
  }

  async addRemoteCandidate(c: RTCIceCandidateInit): Promise<void> {
    if (this.closed) return;
    if (!this.pc.remoteDescription) {
      this.pendingCandidates.push(c);
      return;
    }
    try {
      await this.pc.addIceCandidate(c);
    } catch (err) {
      console.warn(`[PeerSession ${this.opts.peerId}] addIceCandidate failed`, err);
    }
  }

  private async flushCandidates(): Promise<void> {
    const queued = this.pendingCandidates.splice(0);
    for (const c of queued) {
      try {
        await this.pc.addIceCandidate(c);
      } catch (err) {
        console.warn(`[PeerSession] queued candidate failed`, err);
      }
    }
  }

  /** ICE restart（断线重连，§6.5） */
  async restartIce(): Promise<void> {
    if (this.closed || !this.opts.isInitiator) return;
    const offer = await this.pc.createOffer({ iceRestart: true });
    await this.pc.setLocalDescription(offer);
    this.opts.onLocalDescription(this.pc.localDescription!.toJSON());
  }

  sendOn(label: string, data: string | ArrayBuffer | Uint8Array): boolean {
    const ch = this.channels.get(label);
    if (!ch || ch.readyState !== "open") return false;
    if (typeof data === "string") ch.send(data);
    else if (data instanceof Uint8Array) ch.send(data.buffer as ArrayBuffer);
    else ch.send(data);
    return true;
  }

  /**
   * 发送端：应用码率/帧率/优先级。
   * - maxBitrate 控制上限；
   * - minBitrate 防止弱网把画面压成马赛克；
   * - maxFramerate 防止采集端偶尔冲到 120fps 顶爆编码器；
   * - priority/networkPriority 让视频在拥塞时优先于文件/控制流量。
   */
  applyBitrate(kbps: number, fps?: number, minKbps = 0): void {
    for (const sender of this.pc.getSenders()) {
      if (!sender.track) continue;
      const params = sender.getParameters();
      if (!params.encodings || params.encodings.length === 0) params.encodings = [{}];
      for (const enc of params.encodings) {
        enc.maxBitrate = kbps * 1000;
        if (minKbps > 0) {
          (enc as RTCRtpEncodingParameters & { minBitrate?: number }).minBitrate = minKbps * 1000;
        }
        if (fps && fps > 0) enc.maxFramerate = fps;
        enc.priority = "high";
        // networkPriority 是较新的标准字段，旧浏览器会忽略
        (enc as RTCRtpEncodingParameters & { networkPriority?: string }).networkPriority = "high";
      }
      try {
        sender.setParameters(params).catch((err) => console.warn("[PeerSession] setParameters", err));
      } catch (err) {
        console.warn("[PeerSession] setParameters failed", err);
      }
    }
  }

  /** 单独调整帧率上限（不改码率） */
  applyFramerate(fps: number): void {
    if (!fps || fps <= 0) return;
    for (const sender of this.pc.getSenders()) {
      if (sender.track?.kind !== "video") continue;
      const params = sender.getParameters();
      if (!params.encodings || params.encodings.length === 0) params.encodings = [{}];
      for (const enc of params.encodings) enc.maxFramerate = fps;
      try {
        sender.setParameters(params).catch(() => undefined);
      } catch {
        /* noop */
      }
    }
  }

  /** 主动请求关键帧（Chrome 支持 generateKeyFrame；不支持时由 WebRTC 的 PLI 兜底） */
  requestKeyFrame(): boolean {
    let requested = false;
    for (const sender of this.pc.getSenders()) {
      if (sender.track?.kind !== "video") continue;
      const s = sender as RTCRtpSender & { generateKeyFrame?: () => Promise<void> | void };
      if (typeof s.generateKeyFrame !== "function") continue;
      try {
        void s.generateKeyFrame();
        requested = true;
      } catch {
        /* 个别浏览器会抛错，忽略 */
      }
    }
    return requested;
  }

  /** 发送端：暂停/恢复视频轨（窗口最小化等场景） */
  setVideoEnabled(enabled: boolean): void {
    for (const sender of this.pc.getSenders()) {
      if (sender.track?.kind === "video") sender.track.enabled = enabled;
    }
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    for (const ch of this.channels.values()) {
      try {
        ch.close();
      } catch {
        /* noop */
      }
    }
    this.channels.clear();
    try {
      this.pc.close();
    } catch {
      /* noop */
    }
  }
}

/** 默认 ICE 配置：先 STUN，P2P 失败由信令分配 TURN（§6.9） */
export function defaultIceServers(): RTCIceServer[] {
  return [{ urls: ["stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302"] }];
}

export function turnIceServers(turnUrl: string, username: string, credential: string): RTCIceServer[] {
  return [...defaultIceServers(), { urls: turnUrl, username, credential }];
}
