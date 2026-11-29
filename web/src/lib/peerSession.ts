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

  /** 限制 offer 里的视频编解码（必须在 createOffer 之前调用） */
  applyCodecPreference(pref?: VideoCodecPreference): void {
    if (!pref || pref === "auto") return;
    const caps = typeof RTCRtpSender !== "undefined" ? RTCRtpSender.getCapabilities("video") : null;
    if (!caps) return;
    const wanted = caps.codecs.filter((c) => c.mimeType.toLowerCase().includes(pref.toLowerCase()));
    if (wanted.length === 0) return;
    for (const t of this.pc.getTransceivers()) {
      if (t.sender.track?.kind !== "video") continue;
      try {
        t.setCodecPreferences(wanted);
      } catch {
        /* 老浏览器不支持则忽略 */
      }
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

  /** 发送端：对已建立的编码器应用码率上限（kbit/s） */
  applyBitrate(kbps: number): void {
    for (const sender of this.pc.getSenders()) {
      if (!sender.track) continue;
      const params = sender.getParameters();
      if (!params.encodings || params.encodings.length === 0) params.encodings = [{}];
      for (const enc of params.encodings) {
        enc.maxBitrate = kbps * 1000;
      }
      try {
        sender.setParameters(params).catch((err) => console.warn("[PeerSession] setParameters", err));
      } catch (err) {
        console.warn("[PeerSession] setParameters failed", err);
      }
    }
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
