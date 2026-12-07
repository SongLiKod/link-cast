/**
 * 发送端页面（§8.1 Web 发送端 / §9 任务 FR-DC、FR-MODE、FR-AV、FR-REC、FR-CTRL）
 * 创建房间 → 展示二维码/房间码 → 采集共享 → 管理观看端、录制、控制授权、文件发送
 */
import { useEffect, useRef, useState } from "react";
import {
  FREE_ENTITLEMENT,
  QUALITY_PRESETS,
  webCapability,
  type Capability,
  type CtrlFrame,
  type Entitlement,
  type Peer,
  type RoomMode,
  type RoomSummary,
} from "@linkcast/protocol";
import { SignalingClient, type SignalStatus } from "../lib/signaling";
import { PeerSession, defaultIceServers, turnIceServers, isCodecSupported } from "../lib/peerSession";
import type { DegradationMode, VideoCodecPreference } from "../lib/peerSession";
import { ControlInbox, applyControlFrame } from "../lib/control";
import { FileTransfer } from "../lib/transfer";
import { StreamRecorder, downloadBlob, formatBytes, formatDuration } from "../lib/recorder";
import {
  isDesktopDownloads,
  openDownloadedFile,
  revealDownloadedFile,
  subscribeDownloadDone,
} from "../lib/desktopDownloads";
import { sampleOutbound, StatsSampler } from "../lib/stats";
import {
  getDeviceId,
  getDeviceName,
  joinUrlFor,
  joinUrlForCode,
  navigate,
} from "../lib/device";
import { setActiveRoom } from "../lib/activeRoom";
import { confirmDialog } from "../lib/confirm";
import { usePersistedState } from "../lib/persist";
import { toast } from "../lib/toast";
import { RoomInfo } from "../components/RoomInfo";
import { PeerList } from "../components/PeerList";
import { DiagPanel, type DiagItem } from "../components/DiagPanel";
import { DanmakuFeed, type DanmakuItem } from "../components/Danmaku";

interface ViewerLink {
  session: PeerSession;
  inbox: ControlInbox;
  transfer: FileTransfer;
  sampler: StatsSampler | null;
}

function localPeer(role: "sender" | "receiver" | "both", canReceiveInput: boolean): Peer {
  return {
    deviceId: getDeviceId(),
    deviceName: getDeviceName(),
    platform: "web",
    role,
    caps: localCapability(role, canReceiveInput),
    conn: "none",
    trust: "trusted",
    joinedAt: Date.now(),
  };
}

function localCapability(role: "sender" | "receiver" | "both", canReceiveInput: boolean): Capability {
  return webCapability({
    deviceName: getDeviceName(),
    role,
    canCaptureScreen: role !== "receiver",
    canReceiveInput,
    version: "0.1.0",
    build: 1,
  });
}

/** 屏幕采集仅在安全上下文（HTTPS / localhost）可用；HTTP + 局域网 IP 下 mediaDevices 为 undefined */
function canCaptureScreen(): boolean {
  return typeof navigator !== "undefined" && !!navigator.mediaDevices?.getDisplayMedia;
}

function captureBlockedReason(): string {
  if (!window.isSecureContext) {
    return "当前页面不是安全上下文（HTTP + 局域网 IP），浏览器已禁用屏幕采集。请改用 https:// 地址打开本页（localhost 访问不受限制）。";
  }
  return "当前浏览器不支持屏幕共享 getDisplayMedia，请升级 Chrome / Edge 或改用桌面客户端。";
}

type FileTargetState =
  | "queued"
  | "waiting"
  | "sending"
  | "sent"
  | "received"
  | "downloaded"
  | "rejected"
  | "timeout"
  | "cancelled"
  | "failed";

interface FileTarget {
  deviceId: string;
  name: string;
  state: FileTargetState;
  progress: number;
  fileId?: string;
  error?: string;
  remindedAt?: number;
}

interface FileJob {
  id: string;
  name: string;
  size: number;
  createdAt: number;
  targets: FileTarget[];
}

interface ReceivedUpload {
  key: string;
  name: string;
  size: number;
  blob: Blob;
  fromId: string;
  fromName: string;
  savedPath?: string;
  receivedAt: number;
}

const FILE_STATE_LABEL: Record<FileTargetState, string> = {
  queued: "排队中",
  waiting: "等待对方接受",
  sending: "发送中",
  sent: "已发送 · 待下载",
  received: "已接收 · 待下载",
  downloaded: "已下载",
  rejected: "已拒绝",
  timeout: "未接受",
  cancelled: "已取消",
  failed: "失败",
};

interface ExperiencePreset {
  id: string;
  label: string;
  qualityId: string;
  fps: string;
  bitrate: string;
  degradation: DegradationMode;
}

/** 6 套一键体验模式；下方手动细节仍然保留，改任意一项会切回「自定义」 */
const EXPERIENCE_PRESETS: ExperiencePreset[] = [
  {
    id: "smart",
    label: "智能（推荐）：自动 1080p · 60fps · 20Mbps · 自动降档",
    qualityId: "auto",
    fps: "60",
    bitrate: "20000",
    degradation: "auto",
  },
  {
    id: "clarity",
    label: "清晰优先：1080p · 30fps · 20Mbps · 保分辨率",
    qualityId: "hd",
    fps: "30",
    bitrate: "20000",
    degradation: "maintain-resolution",
  },
  {
    id: "smooth",
    label: "流畅优先：1080p · 60fps · 10Mbps · 保帧率",
    qualityId: "hd",
    fps: "60",
    bitrate: "10000",
    degradation: "maintain-framerate",
  },
  {
    id: "lowLatency",
    label: "低延迟：720p · 60fps · 8Mbps · 保帧率",
    qualityId: "smooth",
    fps: "60",
    bitrate: "8000",
    degradation: "maintain-framerate",
  },
  {
    id: "dataSaver",
    label: "省流量/弱网：720p · 30fps · 3Mbps · 兼容优先",
    qualityId: "smooth",
    fps: "30",
    bitrate: "3000",
    degradation: "maintain-framerate",
  },
  {
    id: "ultra",
    label: "极致高清：4K · 30fps · 30Mbps（仅局域网/高性能设备）",
    qualityId: "uhd",
    fps: "30",
    bitrate: "30000",
    degradation: "maintain-resolution",
  },
];
const EXPERIENCE_OPTIONS = [
  ...EXPERIENCE_PRESETS.map((p) => ({ id: p.id, label: p.label })),
  { id: "custom", label: "自定义（使用下方手动设置，保留原有配置）" },
];

export function SenderPage() {
  // ---- UI 状态 ----
  const [signalStatus, setSignalStatus] = useState<SignalStatus>("connecting");
  const [room, setRoom] = useState<RoomSummary | null>(null);
  const [pendingPeers, setPendingPeers] = useState<Peer[]>([]);
  const [sharing, setSharing] = useState(false);
  /** 暂停共享（画面冻结，观看端显示"已暂停"；连接与房间保留） */
  const [paused, setPaused] = useState(false);
  /** 本次采集是否带系统声音（决定提示与诊断展示） */
  const [audioOn, setAudioOn] = useState(false);
  const [mode, setMode] = useState<RoomMode>("open");
  const [password, setPassword] = useState("");
  const [qualityId, setQualityIdRaw] = usePersistedState("linkcast.quality", "hd");
  /** 6 套体验模式；manual 表示使用下方细粒度设置 */
  const [experienceId, setExperienceId] = usePersistedState("linkcast.experience", "custom");
  /** 以下为「参数与传输」里的细粒度覆盖项，auto 表示跟随画质档位（选择会被记住） */
  const [fpsOverride, setFpsOverride] = usePersistedState("linkcast.fps", "auto");
  const [bitrateOverride, setBitrateOverride] = usePersistedState("linkcast.bitrate", "auto");
  const [codecPrefRaw, setCodecPrefRaw] = usePersistedState("linkcast.codec", "auto");
  const [contentHintPref, setContentHintPref] = usePersistedState("linkcast.contentHint", "detail");
  const [degradationRaw, setDegradationRaw] = usePersistedState("linkcast.degradation", "auto");
  const [icePolicyRaw, setIcePolicyRaw] = usePersistedState("linkcast.transport", "all");
  /** 网络场景：lan = A+B 零卡优先；wan = C 方案（服务端/SFU 通道，后续接入） */
  const [networkModeRaw, setNetworkModeRaw] = usePersistedState("linkcast.network", "lan");
  const networkMode: "lan" | "wan" = networkModeRaw === "wan" ? "wan" : "lan";
  const setNetworkMode = (v: string) => setNetworkModeRaw(v === "wan" ? "wan" : "lan");
  /** 使用模式：watch = 观看优先（大缓冲/不卡）；control = 控制优先（低延迟/可丢帧） */
  const [usageModeRaw, setUsageModeRaw] = usePersistedState("linkcast.usage", "watch");
  const usageMode: "watch" | "control" = usageModeRaw === "control" ? "control" : "watch";
  const setUsageMode = (v: string) => setUsageModeRaw(v === "control" ? "control" : "watch");
  const setQualityId = (v: string) => setQualityIdRaw(v);
  const codecPref = codecPrefRaw as VideoCodecPreference;
  const setCodecPref = (v: VideoCodecPreference) => setCodecPrefRaw(v);
  const degradation = degradationRaw as DegradationMode;
  const setDegradation = (v: DegradationMode) => setDegradationRaw(v);
  const icePolicy = icePolicyRaw as "all" | "relay";
  const setIcePolicy = (v: "all" | "relay") => setIcePolicyRaw(v);
  const [entitlement, setEntitlement] = useState<Entitlement>(FREE_ENTITLEMENT);
  const [connStates, setConnStates] = useState<Record<string, { state: string; conn: "p2p" | "turn" | "none" }>>({});
  const [outStats, setOutStats] = useState({ bitrateKbps: 0, fps: 0, codec: "" });
  const [rec, setRec] = useState({ recording: false, elapsed: 0, bytes: 0 });
  const [ctrlPending, setCtrlPending] = useState<string[]>([]);
  const [ctrlGranted, setCtrlGranted] = useState<string[]>([]);
  const [allowPageCtrl, setAllowPageCtrl] = useState(false);
  const [ctrlLog, setCtrlLog] = useState<string[]>([]);
  const [fileJobs, setFileJobs] = useState<FileJob[]>([]);
  const [pendingFile, setPendingFile] = useState<File | null>(null);
  const [selectedTargets, setSelectedTargets] = useState<string[]>([]);
  const [fileDragOver, setFileDragOver] = useState(false);
  const [fileUploadPending, setFileUploadPending] = useState<string[]>([]);
  const [fileUploadGranted, setFileUploadGranted] = useState<string[]>([]);
  const [receivedUploads, setReceivedUploads] = useState<ReceivedUpload[]>([]);
  const fileUploadGrantedRef = useRef<Set<string>>(new Set());
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  /** fileId → 该次发送对应的文件任务/接收人（用于关联进度与回执） */
  const fileIndexRef = useRef<Map<string, { jobId: string; deviceId: string }>>(new Map());
  const fileProgressRef = useRef<Map<string, number>>(new Map());
  const cancelledTargetsRef = useRef<Set<string>>(new Set());
  const fileSendQueueRef = useRef<Promise<void>>(Promise.resolve());
  const [creating, setCreating] = useState(false);
  const [customCode, setCustomCode] = useState("");
  const [danmakuOn, setDanmakuOn] = useState(true);
  const [danmakuText, setDanmakuText] = useState("");
  const [danmakuFeed, setDanmakuFeed] = useState<DanmakuItem[]>([]);

  // ---- 引用（回调闭包内取最新值）----
  const signalRef = useRef<SignalingClient | null>(null);
  const linksRef = useRef(new Map<string, ViewerLink>());
  const streamRef = useRef<MediaStream | null>(null);
  const roomRef = useRef<RoomSummary | null>(null);
  const iceServersRef = useRef<RTCIceServer[]>(defaultIceServers());
  const grantedRef = useRef<Set<string>>(new Set());
  const allowCtrlRef = useRef(false);
  const qualityIdRef = useRef(qualityId);
  const experienceIdRef = useRef(experienceId);
  const networkModeRef = useRef<"lan" | "wan">(networkMode);
  const usageModeRef = useRef<"watch" | "control">(usageMode);
  const recRef = useRef(new StreamRecorder());
  const recTimerRef = useRef<ReturnType<typeof setInterval> | null>(null);
  /** 信令重连后是否需要重新入房（room.state 到达时重建会话） */
  const rejoinPendingRef = useRef(false);
  /** 出站统计上一次采样（码率需要两次采样的差值） */
  const outSampleRef = useRef<{ bytes: number; ts: number } | null>(null);

  const selfId = getDeviceId();
  const viewers = (room?.peers ?? []).filter((p) => p.deviceId !== selfId);
  const preset = QUALITY_PRESETS.find((p) => p.id === qualityId) ?? QUALITY_PRESETS[2]!;
  /** 实际生效的帧率/码率：细粒度覆盖优先，auto 时跟随档位 */
  const effFps = fpsOverride === "auto" ? preset.fps : Number(fpsOverride);
  const effBitrateKbps = bitrateOverride === "auto" ? preset.maxBitrateKbps : Number(bitrateOverride);
  const effBitrateRef = useRef(effBitrateKbps);
  const effFpsRef = useRef(effFps);
  useEffect(() => {
    effBitrateRef.current = effBitrateKbps;
  }, [effBitrateKbps]);
  useEffect(() => {
    effFpsRef.current = effFps;
  }, [effFps]);

  useEffect(() => {
    roomRef.current = room;
  }, [room]);

  useEffect(() => {
    fileUploadGrantedRef.current = new Set(fileUploadGranted);
  }, [fileUploadGranted]);

  useEffect(() => {
    return subscribeDownloadDone((info) => {
      setReceivedUploads((prev) =>
        prev.map((u) => (u.name === info.fileName && !u.savedPath ? { ...u, savedPath: info.path } : u)),
      );
      toast(`已保存到 ${info.path}`, "success", 7000);
    });
  }, []);

  // 把「当前房间」同步到全局：切到首页再回来不会丢会话，首页也能提示"正在投屏"
  useEffect(() => {
    if (!room) {
      setActiveRoom(null);
      return;
    }
    setActiveRoom({
      roomCode: room.roomCode,
      link: joinUrlForCode(room.roomCode),
      viewers: room.peers.filter((p) => p.deviceId !== getDeviceId()).length,
    });
  }, [room]);
  useEffect(() => {
    qualityIdRef.current = qualityId;
  }, [qualityId]);
  useEffect(() => {
    experienceIdRef.current = experienceId;
  }, [experienceId]);
  useEffect(() => {
    networkModeRef.current = networkMode;
  }, [networkMode]);
  useEffect(() => {
    usageModeRef.current = usageMode;
  }, [usageMode]);
  useEffect(() => {
    allowCtrlRef.current = allowPageCtrl;
  }, [allowPageCtrl]);
  useEffect(() => {
    grantedRef.current = new Set(ctrlGranted);
  }, [ctrlGranted]);

  // ---- 信令连接与消息分发 ----
  useEffect(() => {
    const sig = new SignalingClient({
      onStatus: (s) => setSignalStatus(s),
      onReopen: () => {
        // 断线后重连：以 qrToken 重新加入同一房间（§6.5 恢复），room.state 到达后重建会话
        const r = roomRef.current;
        if (!r) return;
        rejoinPendingRef.current = true;
        sig.send("room.join", { kind: "qr", qrToken: r.qrToken, device: localPeer("both", true) });
      },
    });
    signalRef.current = sig;
    void sig.connect().catch((err) => toast((err as Error).message, "danger"));

    const offs = [
      sig.on("room.state", (payload) => {
        const r = payload.room as RoomSummary;
        roomRef.current = r;
        setRoom(r);
        setDanmakuOn(r.danmaku !== false);
        // 信令断线重连后重新入房：房主先收到服务端对旧连接的 peer.left 广播，
        // 观看端也已关闭其一侧，这里重建全部会话重新 offer（§6.5 恢复）
        if (rejoinPendingRef.current) {
          rejoinPendingRef.current = false;
          rebuildAllSessions();
          toast("信令已恢复，会话已重建", "info");
        }
      }),
      sig.on("peer.joined", (payload) => {
        const peer = payload.peer as Peer;
        setRoom((prev) => (prev ? { ...prev, peers: [...prev.peers.filter((p) => p.deviceId !== peer.deviceId), peer] } : prev));
        ensureSession(peer.deviceId);
      }),
      sig.on("peer.left", (payload) => {
        const id = String(payload.deviceId);
        teardownViewer(id);
        setRoom((prev) => (prev ? { ...prev, peers: prev.peers.filter((p) => p.deviceId !== id) } : prev));
        setFileUploadPending((prev) => prev.filter((x) => x !== id));
        setFileUploadGranted((prev) => prev.filter((x) => x !== id));
        fileUploadGrantedRef.current.delete(id);
        setConnStates((prev) => {
          const next = { ...prev };
          delete next[id];
          return next;
        });
        setCtrlPending((prev) => prev.filter((x) => x !== id));
        setCtrlGranted((prev) => prev.filter((x) => x !== id));
      }),
      sig.on("room.danmaku", (payload) => setDanmakuOn(Boolean(payload.enabled))),
      sig.on("danmaku.new", (payload) => {
        const item = payload as unknown as DanmakuItem;
        setDanmakuFeed((prev) => [...prev.slice(-49), item]);
      }),
      sig.on("room.approval_request", (payload) => {
        const peer = payload.peer as Peer;
        setPendingPeers((prev) => (prev.some((p) => p.deviceId === peer.deviceId) ? prev : [...prev, peer]));
        toast(`设备「${peer.deviceName}」请求加入，待审批`, "info");
      }),
      sig.on("rtc.answer", async (payload) => {
        const link = linksRef.current.get(String(payload.from));
        if (payload.sdp && typeof payload.sdp === "string") await link?.session.handleAnswer(payload.sdp);
      }),
      sig.on("rtc.candidate", async (payload) => {
        const link = linksRef.current.get(String(payload.from));
        if (!link || typeof payload.candidate !== "string") return;
        await link.session.addRemoteCandidate({
          candidate: payload.candidate,
          sdpMid: (payload.sdpMid as string | null) ?? null,
          sdpMLineIndex: (payload.sdpMLineIndex as number | null) ?? null,
        });
      }),
      sig.on("rtc.restart", (payload) => {
        // 对端发起 ICE restart：立即以当前配置重建并重新 offer，
        // 不再依赖中继响应（无 TURN 配置时服务端会报 5001，不能让协商卡死）
        const from = String(payload.from);
        teardownViewer(from);
        ensureSession(from);
      }),
      sig.on("relay.assign", (payload) => {
        if (typeof payload.turnUrl !== "string" || !payload.turnUrl) return;
        iceServersRef.current = turnIceServers(
          payload.turnUrl,
          String(payload.username ?? ""),
          String(payload.credential ?? ""),
        );
        toast("已分配加密中继，正在重建连接…", "info");
        rebuildAllSessions();
      }),
      sig.on("ctrl.request", (payload) => {
        const from = String(payload.from);
        if (String(payload.scope ?? "input") === "file") {
          setFileUploadPending((prev) => (prev.includes(from) ? prev : [...prev, from]));
          toast("观看端请求上传文件权限", "info");
          return;
        }
        setCtrlPending((prev) => (prev.includes(from) ? prev : [...prev, from]));
        toast("观看端请求控制权限", "info");
      }),
      sig.on("error", (payload) => {
        const code = Number(payload.code);
        const msg = String(payload.message ?? "发生错误");
        if (code === 4010) toast(`${msg}（局域网投屏不受影响）`, "warning", 6000);
        else if (code === 4029) toast(msg, "warning");
        else toast(msg, code >= 5000 ? "danger" : "warning");
      }),
      sig.on("entitlement.update", (payload) => {
        setEntitlement(payload.entitlement as Entitlement);
      }),
    ];

    return () => {
      for (const off of offs) off();
      for (const [, link] of linksRef.current) link.session.close();
      linksRef.current.clear();
      streamRef.current?.getTracks().forEach((t) => t.stop());
      streamRef.current = null;
      if (recTimerRef.current) clearInterval(recTimerRef.current);
      sig.close();
      signalRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // ---- 延迟采样 + 周期性配置推送：每秒 captureTs；每 2 秒重发缓冲/网络模式（meta 不可靠，单发可能丢） ----
  useEffect(() => {
    let tick = 0;
    const timer = setInterval(() => {
      const frame = JSON.stringify({ ch: "meta", t: "latency.sample", captureTs: Date.now() });
      for (const [, link] of linksRef.current) link.session.sendOn("meta", frame);
      tick++;
      if (tick % 2 === 0) {
        for (const [peerId] of linksRef.current) sendPlayoutHint(peerId);
      }
    }, 1000);
    return () => clearInterval(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // ---- 会话管理 ----

  function ensureSession(peerId: string): void {
    const sig = signalRef.current;
    if (!sig || linksRef.current.has(peerId)) return;

    const session = new PeerSession({
      peerId,
      isInitiator: true,
      localStream: streamRef.current,
      iceServers: iceServersRef.current,
      iceTransportPolicy: icePolicy,
      codecPreference: codecPref,
      onLocalDescription: (desc) => {
        sig.send(desc.type === "answer" ? "rtc.answer" : "rtc.offer", { to: peerId, sdp: desc.sdp });
      },
      onIceCandidate: (c) => {
        if (c) sig.send("rtc.candidate", { to: peerId, candidate: c.candidate, sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex });
      },
      onRemoteStream: () => undefined,
      onConnectionState: (state, ice) => {
        const conn: "p2p" | "turn" | "none" = ice === "connected" || state === "connected" ? (iceServersRef.current.length > 1 ? "turn" : "p2p") : "none";
        setConnStates((prev) => ({ ...prev, [peerId]: { state, conn } }));
        if (state === "connected") sendPlayoutHint(peerId);
        if (state === "failed") void onIceFailed(peerId);
      },
      onDataChannel: (label, ch) => wireChannel(peerId, label, ch),
    });

    const inbox = new ControlInbox((frame) => handleCtrlFrame(peerId, frame));
    const transfer = new FileTransfer({
      send: (label, data) => session.sendOn(label, data),
      bufferedAmount: () => session.channels.get("file")?.bufferedAmount ?? 0,
      // 投屏时把文件背压降到 256KB，避免大文件把视频排队顶爆
      maxBufferedBytes: networkModeRef.current === "lan" ? 256 * 1024 : 1024 * 1024,
      chunkDelayMs: networkModeRef.current === "lan" ? 1 : 0,
      onSendProgress: (p) => {
        const ctx = fileIndexRef.current.get(p.fileId);
        if (!ctx) return;
        const pct = p.totalBytes > 0 ? p.bytesSent / p.totalBytes : 0;
        const last = fileProgressRef.current.get(p.fileId) ?? 0;
        if (pct < 1 && pct - last < 0.01) return;
        fileProgressRef.current.set(p.fileId, pct);
        updateFileTarget(ctx.jobId, ctx.deviceId, { state: "sending", progress: pct });
      },
      onAccepted: (fileId) => {
        const ctx = fileIndexRef.current.get(fileId);
        if (ctx) updateFileTarget(ctx.jobId, ctx.deviceId, { state: "sending", progress: 0 });
      },
      onPeerReceived: (fileId) => {
        const ctx = fileIndexRef.current.get(fileId);
        if (ctx) updateFileTarget(ctx.jobId, ctx.deviceId, { state: "received", progress: 1 });
      },
      onPeerDownloaded: (fileId) => {
        const ctx = fileIndexRef.current.get(fileId);
        if (ctx) updateFileTarget(ctx.jobId, ctx.deviceId, { state: "downloaded", progress: 1 });
      },
      onMeta: (_info, ack) => {
        // 观看端上传文件必须由房主先授权（与「请求控制」同一条 ctrl.request 通道，scope=file）
        if (!fileUploadGrantedRef.current.has(peerId)) {
          ack(false, "房主尚未允许该设备上传文件");
          return;
        }
        ack(true);
      },
      onFile: (blob, info) => {
        const fromName = roomRef.current?.peers.find((p) => p.deviceId === peerId)?.deviceName ?? "观看端";
        const key = `${peerId}:${info.fileId}`;
        setReceivedUploads((prev) => [
          { key, name: info.name, size: info.size, blob, fromId: peerId, fromName, receivedAt: Date.now() },
          ...prev.filter((u) => u.key !== key),
        ]);
        downloadBlob(blob, info.name);
        toast(`已接收文件 ${info.name}（${formatBytes(info.size)}），已保存到本地`, "success");
      },
      onAbort: (id, reason) => {
        // 自己发出的文件：更新任务状态；观看端发来的文件：只提示
        const ctx = fileIndexRef.current.get(id);
        if (ctx) {
          updateFileTarget(ctx.jobId, ctx.deviceId, (current) =>
            current.state === "sent" || current.state === "sending" || current.state === "waiting"
              ? { ...current, state: "failed", error: reason }
              : current,
          );
          return;
        }
        toast(`文件传输中断：${reason}`, "danger");
      },
    });

    linksRef.current.set(peerId, { session, inbox, transfer, sampler: null });
    // PeerSession 在构造时同步创建 ctrl/file/meta 数据通道并回调 onDataChannel，
    // 那时 linksRef 里还没有这个 link，wireChannel 会直接 return（导致收不到
    // 观看端回的 meta_ack / 文件 / 控制事件）。这里补挂一次通道监听。
    for (const [label, ch] of session.channels) wireChannel(peerId, label, ch);
    setConnStates((prev) => ({ ...prev, [peerId]: { state: "negotiating", conn: "none" } }));
    void session.createOffer();
    // 应用当前码率 / 帧率 / 降级策略（控制模式强制保帧率）
    session.applyBitrate(
      effBitrateRef.current,
      effFpsRef.current,
      usageModeRef.current === "control"
        ? 300
        : networkModeRef.current === "lan"
          ? Math.max(600, effBitrateRef.current * 0.15)
          : 300,
    );
    session.applyDegradation(usageModeRef.current === "control" ? "maintain-framerate" : degradation);
  }

  function wireChannel(peerId: string, label: string, ch: RTCDataChannel): void {
    const link = linksRef.current.get(peerId);
    if (!link) return;
    if (label === "ctrl") {
      ch.onmessage = (ev) => link.inbox.receive(String(ev.data));
    } else if (label === "file") {
      ch.onmessage = (ev) => {
        if (typeof ev.data === "string") link.transfer.handleText(ev.data);
        else if (ev.data instanceof ArrayBuffer) link.transfer.handleBinary(ev.data);
        else if (ev.data instanceof Blob) void ev.data.arrayBuffer().then((b) => link.transfer.handleBinary(b));
      };
    } else if (label === "meta") {
      // meta 通道：发送端主动采样；同时接收观看端的关键帧请求
      ch.onopen = () => sendPlayoutHint(peerId);
      ch.onmessage = (ev) => {
        if (typeof ev.data !== "string") return;
        try {
          const frame = JSON.parse(ev.data) as { ch?: string; t?: string };
          if (frame.ch === "meta" && frame.t === "keyframe") {
            linksRef.current.get(peerId)?.session.requestKeyFrame();
          }
        } catch {
          /* 忽略非 JSON */
        }
      };
    }
  }

  function handleCtrlFrame(peerId: string, frame: CtrlFrame): void {
    const desc =
      frame.t === "pointer"
        ? `pointer ${frame.x.toFixed(2)},${frame.y.toFixed(2)}`
        : frame.t === "mouse"
          ? `mouse ${frame.btn} ${frame.act}${frame.delta !== undefined ? ` ${frame.delta}` : ""}`
          : frame.t === "key"
            ? `key ${frame.act} ${frame.code}`
            : `paste ${frame.text.length} 字`;
    setCtrlLog((prev) => [`${desc}`, ...prev].slice(0, 6));
    if (allowCtrlRef.current && grantedRef.current.has(peerId)) {
      applyControlFrame(frame, document.body);
    }
  }

  function teardownViewer(peerId: string): void {
    const link = linksRef.current.get(peerId);
    link?.session.close();
    linksRef.current.delete(peerId);
  }

  async function onIceFailed(peerId: string): Promise<void> {
    const sig = signalRef.current;
    if (!sig) return;
    toast("P2P 直连失败，尝试申请加密中继…", "warning");
    sig.send("relay.assign", {});
    // 服务端未配置中继时不回 relay.assign（5001）：兜底用现有 ICE 重启一次，
    // 避免协商卡在 failed 状态
    setTimeout(() => {
      if (linksRef.current.has(peerId)) {
        teardownViewer(peerId);
        ensureSession(peerId);
      }
    }, 2000);
  }

  /** 中继凭证到位后重建全部会话（先关闭旧 PC 再以 TURN 重新建连） */
  function rebuildAllSessions(): void {
    const ids = [...linksRef.current.keys()];
    for (const id of ids) teardownViewer(id);
    const peers = roomRef.current?.peers ?? [];
    for (const p of peers) {
      if (p.deviceId !== selfId) ensureSession(p.deviceId);
    }
  }

  // ---- 房间与采集 ----

  async function createRoom(): Promise<void> {
    const sig = signalRef.current;
    if (!sig) throw new Error("信令未连接");
    const device = localPeer("both", true);
    const code = customCode.trim();
    sig.send("room.create", { mode, password: password || undefined, roomCode: code || undefined, device });
    const msg = await sig.waitForAny(["room.state", "error"], 6000);
    if (msg.type === "error") throw new Error(String(msg.payload.message ?? "创建房间失败"));
    const r = msg.payload.room as RoomSummary;
    roomRef.current = r;
    setRoom(r);
    setDanmakuOn(r.danmaku !== false);
    toast(`房间已创建（${r.roomCode}）`, "success");
  }

  function toggleDanmaku(): void {
    signalRef.current?.send("room.danmaku", { enabled: !danmakuOn });
  }

  function sendDanmaku(): void {
    const text = danmakuText.trim();
    if (!text || !danmakuOn) return;
    signalRef.current?.send("danmaku.send", { text });
    setDanmakuText("");
  }

  async function startShare(): Promise<void> {
    if (creating) return;
    const code = customCode.trim();
    if (code && !/^\d{6}$/.test(code)) {
      toast("房间号需为 6 位数字，或留空自动生成", "warning");
      return;
    }
    if (!canCaptureScreen()) {
      toast(captureBlockedReason(), "danger", 8000);
      return;
    }
    setCreating(true);
    try {
      const videoConstraints = {
        frameRate: { ideal: effFps, max: effFps },
        // 档位决定采集高度上限（浏览器会把屏幕按比例缩到该高度）
        height: { max: preset.maxHeight },
      };
      let stream: MediaStream;
      try {
        stream = await navigator.mediaDevices.getDisplayMedia({ video: videoConstraints, audio: true });
      } catch (err) {
        // 少数浏览器/平台不接受音频约束：退化为仅画面，避免整次共享失败
        if ((err as Error).name !== "NotSupportedError") throw err;
        stream = await navigator.mediaDevices.getDisplayMedia({ video: videoConstraints, audio: false });
        toast("当前浏览器不支持采集系统声音，已仅共享画面", "warning", 8000);
      }
      streamRef.current = stream;
      setPaused(false);
      const audioTracks = stream.getAudioTracks();
      setAudioOn(audioTracks.length > 0);
      if (audioTracks.length === 0) {
        toast(
          "未采集到声音：共享弹窗里请勾选「分享系统音频」（整个屏幕）或「分享标签页音频」；窗口共享通常不含声音",
          "warning",
          8000,
        );
      }
      for (const at of audioTracks) at.addEventListener("ended", () => setAudioOn(false));
      stream.getVideoTracks()[0]?.addEventListener("ended", () => {
        setSharing(false);
        setAudioOn(false);
        stopAllViewers();
        toast("已停止共享", "info");
      });
      setSharing(true);

      if (!roomRef.current) await createRoom();
      else rebuildAllSessions(); // 重新共享：为已有观看端换轨重建

      const t = stream.getVideoTracks()[0];
      void t?.applyConstraints({ frameRate: { ideal: effFps, max: effFps } }).catch(() => undefined);
      if (t && contentHintPref !== "auto") {
        try {
          t.contentHint = contentHintPref;
        } catch {
          /* 个别浏览器不支持 */
        }
      }
    } catch (err) {
      const name = (err as Error).name;
      if (name === "NotAllowedError") toast("已取消共享或权限被拒绝", "warning");
      else toast(`共享失败：${(err as Error).message}`, "danger");
      // 创建房间失败（如房间号被占用）时，把已采集的流也停掉，避免后台继续采集
      streamRef.current?.getTracks().forEach((t) => t.stop());
      streamRef.current = null;
      setSharing(false);
      setAudioOn(false);
    } finally {
      setCreating(false);
    }
  }

  /** 暂停/恢复共享：只冻结视频轨，房间与连接保持，观看端会显示"已暂停" */
  function togglePause(): void {
    const next = !paused;
    setPaused(next);
    const track = streamRef.current?.getVideoTracks()[0];
    if (track) track.enabled = !next;
    const frame = JSON.stringify({ ch: "meta", t: "pause", on: next });
    for (const [, link] of linksRef.current) link.session.sendOn("meta", frame);
    toast(next ? "已暂停共享（观看端显示已暂停，连接保留）" : "已恢复共享", "info");
  }

  function stopAllViewers(): void {
    for (const id of [...linksRef.current.keys()]) teardownViewer(id);
  }

  function stopShare(): void {
    // 通知观看端主动收流（否则对端要等 ICE 超时才发现，画面会停留在最后一帧）
    const sig = signalRef.current;
    if (sig) {
      for (const id of linksRef.current.keys()) sig.send("rtc.restart", { to: id, reason: "sender_stopped" });
    }
    streamRef.current?.getTracks().forEach((t) => t.stop());
    streamRef.current = null;
    setSharing(false);
    setPaused(false);
    setAudioOn(false);
    stopAllViewers();
    setOutStats({ bitrateKbps: 0, fps: 0, codec: "" });
  }

  function hangup(): void {
    stopShare();
    setDanmakuFeed([]);
    if (recRef.current.recording) void recRef.current.stop();
    signalRef.current?.send("room.leave", { reason: "hangup" });
    roomRef.current = null;
    setRoom(null);
    setPendingPeers([]);
    setFileJobs([]);
    setPendingFile(null);
    setSelectedTargets([]);
    setFileUploadPending([]);
    setFileUploadGranted([]);
    setReceivedUploads([]);
    fileUploadGrantedRef.current.clear();
    fileIndexRef.current.clear();
    fileProgressRef.current.clear();
    cancelledTargetsRef.current.clear();
    toast("已结束投屏", "info");
    navigate("/");
  }

  /** 结束投屏前确认，避免误触直接断开所有观看端 */
  async function requestHangup(): Promise<void> {
    const ok = await confirmDialog({
      title: "结束投屏？",
      message: "所有观看端会立即断开，房间也会被回收。",
      okText: "结束投屏",
      danger: true,
    });
    if (ok) hangup();
  }

  async function requestKick(deviceId: string, name: string): Promise<void> {
    const ok = await confirmDialog({
      title: `移出「${name}」？`,
      message: "该设备会立即断开，可再次加入。",
      okText: "移出",
      danger: true,
    });
    if (ok) signalRef.current?.send("room.kick", { deviceId });
  }

  /** 刷新连接：重建全部观看端会话（信令正常时保持连接，避免服务端把空房间回收） */
  function refreshConnection(): void {
    if (!roomRef.current) {
      toast("还没有房间，先开始投屏", "warning");
      return;
    }
    if (signalStatus === "open") {
      rebuildAllSessions();
      toast("已重建全部观看端会话（信令保持连接）", "info");
    } else {
      // 信令本身没连接：重连后 onReopen 会自动重新入房并重建会话
      signalRef.current?.reconnectNow();
      toast("信令未连接，正在重连并重建会话", "info");
    }
  }

  /** 弱网下限：局域网零卡模式保 15%（至少 600kbps），公网 300kbps */
  function minBitrateKbps(kbps: number): number {
    return networkModeRef.current === "lan" ? Math.max(600, kbps * 0.15) : 300;
  }

  /** 按使用模式/网络场景计算建议缓冲：观看 1.5–2.5s；控制 120–220ms */
  function targetBufferMs(): number {
    const usage = usageModeRef.current;
    if (usage === "control") return networkModeRef.current === "wan" ? 220 : 120;
    return networkModeRef.current === "wan" ? 2500 : 1500;
  }

  /** 把当前使用模式/网络场景建议的观看端缓冲推给某个观看端（meta 通道，失败静默） */
  function sendPlayoutHint(peerId: string): void {
    const link = linksRef.current.get(peerId);
    if (!link) return;
    link.session.sendOn(
      "meta",
      JSON.stringify({
        ch: "meta",
        t: "playout",
        bufferMs: targetBufferMs(),
        mode: networkModeRef.current,
        usage: usageModeRef.current,
      }),
    );
  }

  /** 使用模式切换：观看优先（大缓冲不卡）/ 控制优先（低延迟可丢帧） */
  function applyUsageMode(value: string): void {
    const next: "watch" | "control" = value === "control" ? "control" : "watch";
    setUsageMode(next);
    usageModeRef.current = next;
    for (const [peerId, link] of linksRef.current) {
      // 控制模式强制保帧率；观看模式恢复用户选择的降级策略
      link.session.applyDegradation(next === "control" ? "maintain-framerate" : degradation);
      link.session.applyBitrate(
        effBitrateRef.current,
        effFpsRef.current,
        next === "control" ? 300 : minBitrateKbps(effBitrateRef.current),
      );
      link.session.requestKeyFrame();
      sendPlayoutHint(peerId);
    }
    toast(
      next === "watch"
        ? "已切换到观看模式：1.5–3 秒缓冲，优先完全不卡；网络短暂波动不显示微卡顿"
        : "已切换到控制模式：120–220ms 低延迟；迟到帧会丢弃，操作优先跟手",
      "info",
      7000,
    );
  }

  /** 网络场景切换：局域网走 A+B 零卡优先；公网走 C 方案（服务端通道） */
  function applyNetworkMode(value: string): void {
    const next: "lan" | "wan" = value === "wan" ? "wan" : "lan";
    setNetworkMode(next);
    networkModeRef.current = next;
    for (const [peerId, link] of linksRef.current) {
      link.session.applyBitrate(
        effBitrateRef.current,
        effFpsRef.current,
        usageModeRef.current === "control"
          ? 300
          : next === "lan"
            ? Math.max(600, effBitrateRef.current * 0.15)
            : 300,
      );
      if (usageModeRef.current === "control") link.session.applyDegradation("maintain-framerate");
      sendPlayoutHint(peerId);
    }
    toast(
      next === "lan"
        ? "已切换到局域网：A+B 零卡优先（动态缓冲 / 丢帧不冻结 / 关键帧恢复）"
        : "已切换到公网：C 方案（需要服务端 SFU/QUIC 通道；未配置时使用稳定回退）",
      "info",
      7000,
    );
  }

  /** 手动改任意细节 → 切回自定义，并让跟随发送端的观看缓冲回到自动 */
  function markCustom(): void {
    setExperienceId("custom");
    experienceIdRef.current = "custom";
    for (const [peerId] of linksRef.current) sendPlayoutHint(peerId);
  }

  async function applyExperience(id: string): Promise<void> {
    setExperienceId(id);
    experienceIdRef.current = id;
    if (id === "custom") {
      for (const [peerId] of linksRef.current) sendPlayoutHint(peerId);
      toast("已切换到自定义：使用下方手动设置", "info");
      return;
    }
    const p = EXPERIENCE_PRESETS.find((x) => x.id === id);
    if (!p) return;
    const q = QUALITY_PRESETS.find((x) => x.id === p.qualityId) ?? QUALITY_PRESETS[2]!;
    setQualityIdRaw(p.qualityId);
    setFpsOverride(p.fps);
    setBitrateOverride(p.bitrate);
    setDegradationRaw(p.degradation);
    const fps = p.fps === "auto" ? q.fps : Number(p.fps);
    const kbps = p.bitrate === "auto" ? q.maxBitrateKbps : Number(p.bitrate);
    for (const [peerId, link] of linksRef.current) {
      link.session.applyBitrate(kbps, fps, minBitrateKbps(kbps));
      link.session.applyDegradation(
        usageModeRef.current === "control" ? "maintain-framerate" : p.degradation,
      );
      sendPlayoutHint(peerId);
    }
    const track = streamRef.current?.getVideoTracks()[0];
    if (track) {
      try {
        await track.applyConstraints({
          frameRate: { ideal: fps, max: fps },
          height: { max: q.maxHeight },
        });
      } catch {
        toast("当前采集源不支持该方案的帧率/分辨率，已保留原采集参数", "warning");
      }
    }
    toast(`已应用「${p.label}」`, "success");
  }

  async function changeQuality(id: string): Promise<void> {
    markCustom();
    const next = QUALITY_PRESETS.find((p) => p.id === id);
    if (!next) return;
    setQualityId(id);
    const kbps = bitrateOverride === "auto" ? next.maxBitrateKbps : Number(bitrateOverride);
    const fps = fpsOverride === "auto" ? next.fps : Number(fpsOverride);
    for (const [, link] of linksRef.current) link.session.applyBitrate(kbps, fps, minBitrateKbps(kbps));
    const track = streamRef.current?.getVideoTracks()[0];
    if (track) {
      try {
        await track.applyConstraints({
          frameRate: { ideal: fps, max: fps },
          height: { max: next.maxHeight },
        });
        toast(`已切换到「${next.label}」`, "success");
      } catch {
        toast("当前采集源不支持该帧率", "warning");
      }
    }
  }

  // ---- 参数与传输：细粒度参数（改动立即生效，必要时自动重新协商）----

  async function applyFps(value: string): Promise<void> {
    markCustom();
    setFpsOverride(value);
    const fps = value === "auto" ? preset.fps : Number(value);
    for (const [, link] of linksRef.current) link.session.applyFramerate(fps);
    const track = streamRef.current?.getVideoTracks()[0];
    if (!track) return;
    try {
      await track.applyConstraints({ frameRate: { ideal: fps, max: fps } });
      toast(`帧率已设为 ${fps} fps`, "success");
    } catch {
      toast("当前采集源不支持该帧率", "warning");
    }
  }

  function applyBitrate(value: string): void {
    markCustom();
    setBitrateOverride(value);
    const kbps = value === "auto" ? preset.maxBitrateKbps : Number(value);
    for (const [, link] of linksRef.current) link.session.applyBitrate(kbps, effFps, minBitrateKbps(kbps));
    toast(`码率上限已设为 ${(kbps / 1000).toFixed(0)} Mbps`, "success");
  }

  function applyCodec(value: VideoCodecPreference): void {
    markCustom();
    setCodecPref(value);
    const supported = isCodecSupported(value);
    if (!supported) {
      toast(
        `当前浏览器/系统不支持 ${value.toUpperCase()} 编码，将自动回退到默认编码（通常是 VP8）`,
        "warning",
        6000,
      );
    }
    if (linksRef.current.size > 0) {
      // 编解码只能在 offer 前确定，改动后重建会话
      rebuildAllSessions();
      toast(`编码偏好已设为 ${value.toUpperCase()}，正在重建连接`, "info");
    } else {
      toast(`编码偏好已设为 ${value.toUpperCase()}${supported ? "" : "（不支持，将回退）"}`, "success");
    }
  }

  function applyContentHint(value: "auto" | "detail" | "text" | "motion"): void {
    setContentHintPref(value);
    const track = streamRef.current?.getVideoTracks()[0];
    if (track) {
      try {
        track.contentHint = value === "auto" ? "" : value;
      } catch {
        /* noop */
      }
    }
    toast(value === "auto" ? "内容优化：自动" : `内容优化：${value}`, "success");
  }

  function applyDegradation(value: DegradationMode): void {
    markCustom();
    setDegradation(value);
    const effective: DegradationMode = usageModeRef.current === "control" ? "maintain-framerate" : value;
    for (const [, link] of linksRef.current) link.session.applyDegradation(effective);
    toast("降级策略已更新", "success");
  }

  function applyIcePolicy(value: "all" | "relay"): void {
    setIcePolicy(value);
    if (linksRef.current.size > 0) {
      rebuildAllSessions();
      toast(value === "relay" ? "传输：仅中继，正在重建连接" : "传输：自动，正在重建连接", "info");
    }
  }

  // ---- 录制（FR-REC-01/03，本地落盘）----

  async function toggleRecord(): Promise<void> {
    const recorder = recRef.current;
    if (recorder.recording) {
      const blob = await recorder.stop();
      if (recTimerRef.current) clearInterval(recTimerRef.current);
      recTimerRef.current = null;
      const name = `linkcast-${new Date().toISOString().replace(/[:.]/g, "-")}.webm`;
      downloadBlob(blob, name);
      setRec({ recording: false, elapsed: 0, bytes: blob.size });
      toast(`录制已保存 ${name}（${formatBytes(blob.size)}）`, "success");
      return;
    }
    if (!streamRef.current) {
      toast("请先开始共享", "warning");
      return;
    }
    recorder.start(streamRef.current, { audio: true });
    setRec({ recording: true, elapsed: 0, bytes: 0 });
    recTimerRef.current = setInterval(() => {
      setRec((prev) => ({ ...prev, elapsed: recorder.elapsedMs, bytes: recorder.bytes }));
    }, 1000);
  }

  function updateFileTarget(
    jobId: string,
    deviceId: string,
    patch: Partial<FileTarget> | ((target: FileTarget) => FileTarget),
  ): void {
    setFileJobs((prev) =>
      prev.map((job) =>
        job.id !== jobId
          ? job
          : {
              ...job,
              targets: job.targets.map((target) => {
                if (target.deviceId !== deviceId) return target;
                return typeof patch === "function" ? patch(target) : { ...target, ...patch };
              }),
            },
      ),
    );
  }

  /** 选中文件后先进入「选择接收人」步骤，不立即发送 */
  function chooseFile(file: File | null | undefined): void {
    if (!file) return;
    setPendingFile(file);
    setSelectedTargets(viewers.map((v) => v.deviceId));
  }

  function toggleFileTarget(deviceId: string): void {
    setSelectedTargets((prev) =>
      prev.includes(deviceId) ? prev.filter((id) => id !== deviceId) : [...prev, deviceId],
    );
  }

  function toggleAllFileTargets(): void {
    setSelectedTargets((prev) => (prev.length === viewers.length ? [] : viewers.map((v) => v.deviceId)));
  }

  function cancelPendingFile(): void {
    setPendingFile(null);
    setSelectedTargets([]);
    if (fileInputRef.current) fileInputRef.current.value = "";
  }

  /** 同一任务内并发发给多个接收人；任务之间串行，避免同一 PeerConnection 同时传两个文件 */
  function enqueueFileJob(job: FileJob, file: File): void {
    fileSendQueueRef.current = fileSendQueueRef.current
      .then(async () => {
        await Promise.all(
          job.targets.map(async (target) => {
            if (cancelledTargetsRef.current.has(`${job.id}:${target.deviceId}`)) {
              updateFileTarget(job.id, target.deviceId, { state: "cancelled", error: "发送方取消" });
              return;
            }
            const link = linksRef.current.get(target.deviceId);
            if (!link || !link.session.channelReady) {
              updateFileTarget(job.id, target.deviceId, { state: "failed", error: "观看端已断开或数据通道未就绪" });
              return;
            }
            const fileId = `${job.id}_${target.deviceId}`.slice(0, 120);
            fileIndexRef.current.set(fileId, { jobId: job.id, deviceId: target.deviceId });
            fileProgressRef.current.set(fileId, 0);
            updateFileTarget(job.id, target.deviceId, { state: "waiting", progress: 0, fileId, error: undefined });
            try {
              await link.transfer.send(file, fileId);
              // 回执可能比 send() 先到：不要用「已发送」覆盖「已接收/已下载」
              updateFileTarget(job.id, target.deviceId, (current) =>
                current.state === "received" || current.state === "downloaded"
                  ? current
                  : { ...current, state: "sent", progress: 1 },
              );
            } catch (err) {
              const message = (err as Error).message;
              const state: FileTargetState = /取消/.test(message)
                ? "cancelled"
                : /拒绝/.test(message)
                  ? "rejected"
                  : /未确认/.test(message)
                    ? "timeout"
                    : "failed";
              updateFileTarget(job.id, target.deviceId, { state, error: message });
            }
          }),
        );
      })
      .catch(() => undefined);
    toast(`已加入发送队列：${job.name}（${job.targets.length} 人）`, "info");
  }

  function confirmSendFile(): void {
    const file = pendingFile;
    if (!file) return;
    const chosen = viewers.filter((v) => selectedTargets.includes(v.deviceId));
    if (chosen.length === 0) {
      toast("请至少选择一个接收人", "warning");
      return;
    }
    const job: FileJob = {
      id: `fj_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`,
      name: file.name,
      size: file.size,
      createdAt: Date.now(),
      targets: chosen.map((v) => ({
        deviceId: v.deviceId,
        name: v.deviceName || "观看端",
        state: "queued",
        progress: 0,
      })),
    };
    setFileJobs((prev) => [job, ...prev]);
    enqueueFileJob(job, file);
    cancelPendingFile();
  }

  function remindFileTarget(job: FileJob, target: FileTarget): void {
    const link = linksRef.current.get(target.deviceId);
    if (!link || !target.fileId) {
      toast("该观看端已断开，无法提醒", "warning");
      return;
    }
    if (!link.transfer.remind(target.fileId, job.name)) {
      toast("提醒发送失败：数据通道未就绪", "danger");
      return;
    }
    updateFileTarget(job.id, target.deviceId, { remindedAt: Date.now() });
    toast(`已提醒「${target.name}」${target.state === "waiting" ? "接收文件" : "下载文件"}`, "success");
  }

  function cancelFileTarget(job: FileJob, target: FileTarget): void {
    if (target.fileId) {
      linksRef.current.get(target.deviceId)?.transfer.cancel(target.fileId, "发送方取消");
    } else {
      cancelledTargetsRef.current.add(`${job.id}:${target.deviceId}`);
    }
    updateFileTarget(job.id, target.deviceId, { state: "cancelled", error: "发送方取消" });
    toast(`已取消发送给「${target.name}」`, "info");
  }

  function forwardReceivedUpload(upload: ReceivedUpload): void {
    if (linksRef.current.size === 0) {
      toast("暂无已连接的观看端", "warning");
      return;
    }
    const file = new File([upload.blob], upload.name, {
      type: upload.blob.type || "application/octet-stream",
    });
    const others = viewers.filter((v) => v.deviceId !== upload.fromId).map((v) => v.deviceId);
    setPendingFile(file);
    setSelectedTargets(others.length > 0 ? others : viewers.map((v) => v.deviceId));
    requestAnimationFrame(() => {
      document.querySelector(".file-section")?.scrollIntoView({ behavior: "smooth", block: "center" });
    });
    toast(
      others.length > 0
        ? "已选择转发文件，勾选接收人后点发送"
        : "没有其他观看端，可直接发回给原上传者或取消",
      "info",
    );
  }

  function receivedUploadActions(upload: ReceivedUpload) {
    return (
      <div className="file-list-actions">
        <button
          type="button"
          className="btn btn-sm btn-primary"
          onClick={() => forwardReceivedUpload(upload)}
        >
          转发给观看端
        </button>
        <button type="button" className="btn btn-sm" onClick={() => openDownloadedFile(upload.blob, upload.savedPath)}>
          打开文件
        </button>
        {upload.savedPath && (
          <button
            type="button"
            className="btn btn-sm btn-ghost"
            onClick={() => revealDownloadedFile(upload.savedPath!)}
          >
            打开所在文件夹
          </button>
        )}
      </div>
    );
  }

  // ---- 控制授权（FR-CTRL）----

  function grantControl(deviceId: string): void {
    signalRef.current?.send("ctrl.grant", { to: deviceId, scope: "input" });
    setCtrlGranted((prev) => (prev.includes(deviceId) ? prev : [...prev, deviceId]));
    setCtrlPending((prev) => prev.filter((x) => x !== deviceId));
    toast("已授予控制权限", "success");
  }

  function denyControl(deviceId: string): void {
    signalRef.current?.send("ctrl.revoke", { to: deviceId, scope: "input" });
    setCtrlPending((prev) => prev.filter((x) => x !== deviceId));
  }

  /** 房主允许某个观看端给发送端上传文件（scope=file） */
  function grantFileUpload(deviceId: string): void {
    signalRef.current?.send("ctrl.grant", { to: deviceId, scope: "file" });
    fileUploadGrantedRef.current.add(deviceId);
    setFileUploadGranted((prev) => (prev.includes(deviceId) ? prev : [...prev, deviceId]));
    setFileUploadPending((prev) => prev.filter((x) => x !== deviceId));
    toast("已允许该观看端上传文件", "success");
  }

  function revokeFileUpload(deviceId: string): void {
    signalRef.current?.send("ctrl.revoke", { to: deviceId, scope: "file" });
    fileUploadGrantedRef.current.delete(deviceId);
    setFileUploadGranted((prev) => prev.filter((x) => x !== deviceId));
    setFileUploadPending((prev) => prev.filter((x) => x !== deviceId));
    toast("已收回该观看端的上传权限", "info");
  }

  function denyFileUpload(deviceId: string): void {
    signalRef.current?.send("ctrl.revoke", { to: deviceId, scope: "file" });
    setFileUploadPending((prev) => prev.filter((x) => x !== deviceId));
    toast("已拒绝该观看端的上传请求", "info");
  }

  function approveJoin(deviceId: string): void {
    signalRef.current?.send("room.approve", { deviceId });
    setPendingPeers((prev) => prev.filter((p) => p.deviceId !== deviceId));
  }

  function rejectJoin(deviceId: string): void {
    signalRef.current?.send("room.reject", { deviceId });
    setPendingPeers((prev) => prev.filter((p) => p.deviceId !== deviceId));
  }

  // ---- 出站码率/帧率显示 + 画质自动降档（§9.3 FR-AV-07）----
  const limitStreakRef = useRef(0);
  const autoDowngradedRef = useRef(false);

  useEffect(() => {
    const timer = setInterval(async () => {
      const first = [...linksRef.current.values()][0];
      if (!first) {
        outSampleRef.current = null;
        limitStreakRef.current = 0;
        setOutStats((prev) => (prev.bitrateKbps === 0 && prev.fps === 0 ? prev : { bitrateKbps: 0, fps: 0, codec: "" }));
        return;
      }
      try {
        const s = await sampleOutbound(first.session.pc, outSampleRef.current);
        if (s) {
          outSampleRef.current = { bytes: s.bytesSent, ts: s.timestamp };
          setOutStats((prev) => ({ ...prev, bitrateKbps: s.bitrateKbps, fps: s.fps }));

          // 连续 3 秒 CPU 受限 → 自动降档到「流畅」，避免画面越来越卡
          if (s.limitation === "cpu") limitStreakRef.current += 1;
          else limitStreakRef.current = 0;
          if (
            limitStreakRef.current >= 3 &&
            !autoDowngradedRef.current &&
            (qualityId === "hd" || qualityId === "uhd" || qualityId === "turbo")
          ) {
            autoDowngradedRef.current = true;
            limitStreakRef.current = 0;
            toast("检测到编码压力较大，已自动降为「流畅 720p」；可在参数与传输里改回", "info", 8000);
            void changeQuality("smooth");
          }
        }
      } catch {
        /* 采样失败忽略 */
      }
    }, 1000);
    return () => clearInterval(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [qualityId]);

  // ---- 诊断（NFR-USAB-02）----
  function diagItems(): DiagItem[] {
    const connected = Object.values(connStates).filter((c) => c.state === "connected").length;
    const turn = iceServersRef.current.length > 1;
    return [
      { label: "信令", status: signalStatus === "open" ? "ok" : "fail", detail: signalStatus === "open" ? "WebSocket 已连接" : `状态：${signalStatus}` },
      { label: "采集", status: sharing ? "ok" : canCaptureScreen() ? "warn" : "fail", detail: sharing ? "屏幕共享中" : canCaptureScreen() ? "未共享（点击开始投屏授权）" : "不可用：需 HTTPS 安全上下文" },
      { label: "声音", status: audioOn ? "ok" : sharing ? "warn" : "idle", detail: audioOn ? "系统声音已采集" : sharing ? "未采集到声音（共享时勾选分享音频）" : "未共享" },
      { label: "连接", status: connected > 0 ? "ok" : viewers.length > 0 ? "warn" : "idle", detail: `观看端 ${viewers.length} · 已连接 ${connected}` },
      { label: "网络", status: turn ? "warn" : "ok", detail: turn ? "经加密中继（跨网计费入口）" : "局域网直连（永久免费）" },
    ];
  }

  // ---------- JSX ----------

  if (!room) {
    return (
      <div className="page-center stack" style={{ maxWidth: 880 }}>
        <div className="grid-2" style={{ alignItems: "start" }}>
          <div className="card">
            <div className="card-title">创建投屏</div>
            <div className="stack">
              <label className="field">
                准入方式
                <select value={mode} onChange={(e) => setMode(e.target.value as RoomMode)}>
                  <option value="open">开放（凭码即可加入）</option>
                  <option value="password">密码保护</option>
                  <option value="approval">需我审批</option>
                </select>
              </label>
              {mode === "password" && (
                <label className="field">
                  房间密码（至少 4 位）
                  <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} placeholder="用于加入验证" />
                </label>
              )}
              <label className="field">
                自定义房间号（可选，6 位数字）
                <input
                  type="text"
                  inputMode="numeric"
                  maxLength={6}
                  value={customCode}
                  onChange={(e) => setCustomCode(e.target.value.replace(/\D/g, ""))}
                  placeholder="留空自动生成，例如 888888"
                />
              </label>
              <div className="caption">
                服务器 / 接收页地址请在右上角「服务器」中设置。
              </div>
              <button
                className="btn btn-primary btn-lg"
                disabled={creating || signalStatus === "closed"}
                onClick={() => void startShare()}
              >
                {creating ? <span className="spinner" /> : null} 开始投屏（选择屏幕/窗口）
              </button>
              {!canCaptureScreen() && (
                <div className="tag danger" style={{ whiteSpace: "normal", lineHeight: 1.6 }}>
                  {captureBlockedReason()}
                </div>
              )}
              <div className="caption">
                采集权限由浏览器弹窗确认；要转发声音，请在共享弹窗中勾选「分享系统音频」（整个屏幕）或「分享标签页音频」。
                局域网直连、1080p、录制与扫码接收全部免费，不设水印与时长墙。
                {signalStatus !== "open" && <span className="tag warning">信令：{signalStatus}</span>}
              </div>
            </div>
          </div>
          <DiagPanel items={diagItems()} />
        </div>
      </div>
    );
  }

  return (
    <div className="stack">
      <div className="card">
        <div className="card-title">
          房间信息
          <span className={`tag ${sharing ? "success" : "warning"}`}>{sharing ? "共享中" : "未共享"}</span>
          {sharing && (
            <span className={`tag ${audioOn ? "success" : "warning"}`}>{audioOn ? "🔊 含系统声音" : "🔇 无声音"}</span>
          )}
          <span className="tag primary">观看端 {viewers.length}</span>
        </div>
        <div className="row room-actions">
          <button className="btn btn-sm" onClick={() => (sharing ? stopShare() : void startShare())}>
            {sharing ? "停止共享" : "重新共享"}
          </button>
          {sharing && (
            <button className={`btn btn-sm ${paused ? "btn-primary" : ""}`} onClick={togglePause}>
              {paused ? "▶ 恢复共享" : "⏸ 暂停共享"}
            </button>
          )}
          <button className="btn btn-sm" onClick={() => void toggleRecord()}>
            {rec.recording ? "■ 停止录制" : "● 开始录制"}
          </button>
          <button className="btn btn-sm" onClick={refreshConnection} title="重建所有观看端会话；信令正常时保持连接，不会让房间失效">
            ⟳ 刷新连接
          </button>
          <span className="spacer" />
          <button className="btn btn-sm btn-danger" onClick={() => void requestHangup()}>
            结束投屏
          </button>
        </div>
        <RoomInfo roomCode={room.roomCode} joinUrl={joinUrlFor(room.qrToken)} mode={room.mode} createdAt={room.createdAt} />
        {rec.recording && (
          <div className="caption" style={{ marginTop: 8 }}>
            录制中 <span className="num">{formatDuration(rec.elapsed)}</span> ·{" "}
            <span className="num">{formatBytes(rec.bytes)}</span>（本地保存，不经云端）
          </div>
        )}
        <div className="stat-chips" style={{ marginTop: 12 }}>
          <div className="stat-chip">
            <span className="k">码率</span>
            <span className="v">
              {outStats.bitrateKbps} <span style={{ fontSize: 11, fontWeight: 500 }}>kbps</span>
            </span>
          </div>
          <div className="stat-chip">
            <span className="k">帧率</span>
            <span className="v">
              {outStats.fps} <span style={{ fontSize: 11, fontWeight: 500 }}>fps</span>
            </span>
          </div>
          <div className="stat-chip">
            <span className="k">编码</span>
            <span className="v" style={{ fontSize: 14 }}>
              {outStats.codec || "—"}
            </span>
          </div>
          <div className="stat-chip">
            <span className="k">观看端</span>
            <span className="v">
              {viewers.length} <span style={{ fontSize: 11, fontWeight: 500 }}>台</span>
            </span>
          </div>
        </div>
      </div>

      <div className="card">
        <div className="card-title">
          弹幕
          <span className={`tag ${danmakuOn ? "success" : "warning"}`}>{danmakuOn ? "已开启" : "已关闭"}</span>
          <button className={`btn btn-sm ${danmakuOn ? "" : "btn-primary"}`} onClick={toggleDanmaku}>
            {danmakuOn ? "关闭弹幕" : "开启弹幕"}
          </button>
        </div>
        <DanmakuFeed items={danmakuFeed} />
        <div className="row" style={{ marginTop: 8 }}>
          <input
            type="text"
            value={danmakuText}
            onChange={(e) => setDanmakuText(e.target.value)}
            onKeyDown={(e) => e.key === "Enter" && sendDanmaku()}
            placeholder={danmakuOn ? "发条弹幕，房间里所有人都能看到…" : "弹幕已关闭"}
            disabled={!danmakuOn}
            maxLength={200}
            style={{ flex: 1 }}
          />
          <button className="btn btn-primary" disabled={!danmakuOn || !danmakuText.trim()} onClick={sendDanmaku}>
            发送
          </button>
        </div>
      </div>

      <div className="grid-2">
        <div className="card">
          <div className="card-title">参数与传输</div>
          <div className="stack">
            <div className="param-grid">
            <label className="field">
              体验模式（6 套一键方案）
              <select value={experienceId} onChange={(e) => void applyExperience(e.target.value)}>
                {EXPERIENCE_OPTIONS.map((p) => (
                  <option key={p.id} value={p.id}>
                    {p.label}
                  </option>
                ))}
              </select>
            </label>
            <label className="field">
              网络场景（决定整套策略）
              <select value={networkMode} onChange={(e) => applyNetworkMode(e.target.value)}>
                <option value="lan">局域网（A+B 零卡优先）</option>
                <option value="wan">公网（C 方案：服务端通道）</option>
              </select>
            </label>
            <label className="field">
              使用模式（观看优先 / 控制优先）
              <select value={usageMode} onChange={(e) => applyUsageMode(e.target.value)}>
                <option value="watch">观看模式：不卡优先，1.5–3 秒缓冲</option>
                <option value="control">控制模式：低延迟，120–220ms，可丢帧</option>
              </select>
            </label>
            <label className="field">
              画质档位（全部档位已解锁）
              <select value={qualityId} onChange={(e) => void changeQuality(e.target.value)}>
                {QUALITY_PRESETS.map((p) => (
                  <option key={p.id} value={p.id}>
                    {p.label}
                    {p.requiresEntitlement ? "（高负载）" : ""}
                  </option>
                ))}
              </select>
            </label>
            <label className="field">
              帧率（默认跟随档位）
              <select value={fpsOverride} onChange={(e) => void applyFps(e.target.value)}>
                <option value="auto">跟随档位（{preset.fps} fps）</option>
                <option value="15">15 fps（省流量）</option>
                <option value="24">24 fps</option>
                <option value="30">30 fps</option>
                <option value="60">60 fps</option>
                <option value="120">120 fps（高刷屏）</option>
              </select>
            </label>
            <label className="field">
              码率上限（默认跟随档位）
              <select value={bitrateOverride} onChange={(e) => applyBitrate(e.target.value)}>
                <option value="auto">跟随档位（{(preset.maxBitrateKbps / 1000).toFixed(0)} Mbps）</option>
                <option value="1000">1 Mbps（弱网）</option>
                <option value="2000">2 Mbps</option>
                <option value="3000">3 Mbps（省流量）</option>
                <option value="4000">4 Mbps</option>
                <option value="8000">8 Mbps</option>
                <option value="10000">10 Mbps</option>
                <option value="12000">12 Mbps</option>
                <option value="20000">20 Mbps</option>
                <option value="30000">30 Mbps（局域网高清）</option>
                <option value="40000">40 Mbps（局域网超大码率）</option>
              </select>
            </label>
            <label className="field">
              视频编码（改动会重建连接）
              <select value={codecPref} onChange={(e) => applyCodec(e.target.value as VideoCodecPreference)}>
                <option value="auto">自动（优先 H.264，硬件编码）</option>
                <option value="h264">H.264（兼容最好、硬件编码）</option>
                <option value="vp8">VP8（最稳的软件编码）</option>
                <option value="vp9">VP9（高压缩比，需双方支持）</option>
                <option value="av1">AV1（最新，解码要求高）</option>
              </select>
            </label>
            <label className="field">
              内容优化（contentHint）
              <select value={contentHintPref} onChange={(e) => applyContentHint(e.target.value as "auto" | "detail" | "text" | "motion")}>
                <option value="auto">自动</option>
                <option value="text">文字优先（文档/代码更清晰）</option>
                <option value="detail">细节优先（静态画面更清晰）</option>
                <option value="motion">运动优先（视频/动画更顺）</option>
              </select>
            </label>
            <label className="field">
              降级策略（带宽不足时）
              <select value={degradation} onChange={(e) => applyDegradation(e.target.value as DegradationMode)}>
                <option value="auto">自动（平衡）</option>
                <option value="maintain-framerate">保帧率（画面顺滑，降清晰度）</option>
                <option value="maintain-resolution">保清晰度（降帧率）</option>
                <option value="balanced">平衡</option>
              </select>
            </label>
            <label className="field">
              传输方式（改动会重建连接）
              <select value={icePolicy} onChange={(e) => applyIcePolicy(e.target.value as "all" | "relay")}>
                <option value="all">自动（P2P 直连优先）</option>
                <option value="relay">仅中继（需服务端 TURN）</option>
              </select>
            </label>
            </div>
            <div className="caption">
              选择体验模式会覆盖下方画质/帧率/码率/降级；手动修改任意细节会自动切回「自定义」，原有配置不会被删除。
            </div>
            <div className="caption">
              {networkMode === "lan"
                ? "局域网：A+B 零卡优先 —— 观看端自动 150–1200ms 动态缓冲，卡顿先加缓冲/请求关键帧，文件传输自动限速。"
                : "公网：C 方案 —— 需要服务端 SFU/QUIC 通道；未配置时先使用大缓冲稳定回退，不会假装已走 C。"}
            </div>
            <div className="caption">
              {usageMode === "watch"
                ? "观看模式：1.5–3 秒缓冲，先预缓冲再播；网络波动优先保连续，适合看视频/文档/演示。"
                : "控制模式：120–220ms 缓冲，迟到帧直接丢，操作优先跟手；允许偶发跳帧，不补缓冲。"}
            </div>
            <div className="caption">
              当前生效：{effFps} fps · {(effBitrateKbps / 1000).toFixed(0)} Mbps 上限 · 编码{" "}
              {outStats.codec ? outStats.codec.toUpperCase() : codecPref === "auto" ? "自动" : codecPref.toUpperCase()}
              {outStats.codec && codecPref !== "auto" && outStats.codec.toLowerCase() !== codecPref
                ? `（所选 ${codecPref.toUpperCase()} 不受支持，已回退）`
                : ""}{" "}
              · 权益 {entitlement.plan}
            </div>
            <hr className="sep" />
            <div className="file-section">
              <div className="file-section-head">
                <div>
                  <div className="file-section-title">文件传输</div>
                  <div className="caption">选择文件后勾选接收人；对方接受后才会开始传输，并回传接收/下载状态。</div>
                </div>
                <span className="tag">{viewers.length} 个观看端</span>
              </div>

              {viewers.length > 0 && (
                <div className="file-permissions">
                  <div className="row" style={{ justifyContent: "space-between" }}>
                    <span className="caption">观看端上传权限</span>
                    <span className="caption">需房主允许，观看端才能传文件给发送端</span>
                  </div>
                  <div className="file-permission-list">
                    {viewers.map((v) => {
                      const granted = fileUploadGranted.includes(v.deviceId);
                      const pending = fileUploadPending.includes(v.deviceId);
                      return (
                        <div
                          className={`file-permission-row ${pending && !granted ? "pending" : ""}`}
                          key={v.deviceId}
                        >
                          <span className="file-permission-name" title={v.deviceName}>
                            {v.deviceName || "观看端"}
                          </span>
                          {pending && !granted ? (
                            <span className="tag warning">请求上传</span>
                          ) : granted ? (
                            <span className="tag success">已允许</span>
                          ) : (
                            <span className="caption">未授权</span>
                          )}
                          {granted ? (
                            <button type="button" className="btn btn-sm btn-ghost" onClick={() => revokeFileUpload(v.deviceId)}>
                              收回
                            </button>
                          ) : (
                            <>
                              <button type="button" className="btn btn-sm btn-primary" onClick={() => grantFileUpload(v.deviceId)}>
                                允许上传
                              </button>
                              {pending && (
                                <button type="button" className="btn btn-sm btn-ghost" onClick={() => denyFileUpload(v.deviceId)}>
                                  拒绝
                                </button>
                              )}
                            </>
                          )}
                        </div>
                      );
                    })}
                  </div>
                </div>
              )}

              <div
                className={`file-drop ${fileDragOver ? "drag" : ""}`}
                role="button"
                tabIndex={0}
                onClick={() => fileInputRef.current?.click()}
                onKeyDown={(e) => {
                  if (e.key === "Enter" || e.key === " ") fileInputRef.current?.click();
                }}
                onDragOver={(e) => {
                  e.preventDefault();
                  setFileDragOver(true);
                }}
                onDragLeave={() => setFileDragOver(false)}
                onDrop={(e) => {
                  e.preventDefault();
                  setFileDragOver(false);
                  chooseFile(e.dataTransfer.files?.[0]);
                }}
              >
                <div className="file-drop-icon">↑</div>
                <div className="file-drop-text">
                  <strong>选择文件</strong> <span>或拖到这里</span>
                  <div className="caption">支持任意类型 · 可指定接收人 · 对方确认后才传输</div>
                </div>
                <button
                  type="button"
                  className="btn btn-sm"
                  onClick={(e) => {
                    e.stopPropagation();
                    fileInputRef.current?.click();
                  }}
                >
                  浏览…
                </button>
                <input
                  ref={fileInputRef}
                  className="file-input-hidden"
                  type="file"
                  onChange={(e) => {
                    chooseFile(e.target.files?.[0]);
                    e.target.value = "";
                  }}
                />
              </div>

              {pendingFile && (
                <div className="file-pending">
                  <div className="file-pending-head">
                    <span className="file-item-icon">FILE</span>
                    <div className="file-pending-info">
                      <strong title={pendingFile.name}>{pendingFile.name}</strong>
                      <div className="caption">{formatBytes(pendingFile.size)}</div>
                    </div>
                    <button type="button" className="icon-btn file-close" title="取消" onClick={cancelPendingFile}>
                      ×
                    </button>
                  </div>
                  <div className="file-pending-recipients">
                    <div className="row" style={{ justifyContent: "space-between" }}>
                      <span className="caption">发送给</span>
                      {viewers.length > 0 && (
                        <button type="button" className="btn btn-sm btn-ghost" onClick={toggleAllFileTargets}>
                          {selectedTargets.length === viewers.length ? "取消全选" : "全选"}
                        </button>
                      )}
                    </div>
                    {viewers.length === 0 ? (
                      <div className="caption">还没有观看端加入，先让对方进入房间再来发送。</div>
                    ) : (
                      <div className="recipient-pick">
                        {viewers.map((v) => {
                          const on = selectedTargets.includes(v.deviceId);
                          return (
                            <label key={v.deviceId} className={`recipient-chip ${on ? "on" : ""}`}>
                              <input type="checkbox" checked={on} onChange={() => toggleFileTarget(v.deviceId)} />
                              <span>{v.deviceName || "观看端"}</span>
                            </label>
                          );
                        })}
                      </div>
                    )}
                  </div>
                  <div className="row" style={{ justifyContent: "flex-end" }}>
                    <button type="button" className="btn" onClick={cancelPendingFile}>
                      取消
                    </button>
                    <button
                      type="button"
                      className="btn btn-primary"
                      disabled={selectedTargets.length === 0}
                      onClick={confirmSendFile}
                    >
                      发送给 {selectedTargets.length} 人
                    </button>
                  </div>
                </div>
              )}

              {fileJobs.length > 0 && (
                <div className="file-jobs">
                  {fileJobs.map((job) => {
                    const downloaded = job.targets.filter((t) => t.state === "downloaded").length;
                    return (
                      <div className="file-job" key={job.id}>
                        <div className="file-job-head">
                          <div className="file-job-title">
                            <span className="file-item-icon small">FILE</span>
                            <div style={{ minWidth: 0 }}>
                              <div className="file-job-name" title={job.name}>
                                {job.name}
                              </div>
                              <div className="caption">
                                {formatBytes(job.size)} · {job.targets.length} 人
                              </div>
                            </div>
                          </div>
                          <span className={`tag ${downloaded === job.targets.length ? "success" : ""}`}>
                            {downloaded}/{job.targets.length} 已下载
                          </span>
                        </div>
                        <div className="file-targets">
                          {job.targets.map((t) => {
                            const canRemind = t.state === "waiting" || t.state === "sent" || t.state === "received";
                            const canCancel = t.state === "queued" || t.state === "waiting" || t.state === "sending";
                            return (
                              <div className="file-target" key={t.deviceId}>
                                <span className="file-target-name" title={t.name}>
                                  {t.name}
                                </span>
                                {t.state === "sending" && (
                                  <span className="file-progress">
                                    <i style={{ width: `${Math.round(t.progress * 100)}%` }} />
                                  </span>
                                )}
                                <span
                                  className={`file-state ${t.state}`}
                                  title={t.error ?? FILE_STATE_LABEL[t.state]}
                                >
                                  {t.state === "sending"
                                    ? `${FILE_STATE_LABEL[t.state]} ${Math.round(t.progress * 100)}%`
                                    : FILE_STATE_LABEL[t.state]}
                                </span>
                                {canRemind && (
                                  <button
                                    type="button"
                                    className="btn btn-sm btn-ghost"
                                    onClick={() => remindFileTarget(job, t)}
                                  >
                                    {t.remindedAt ? "再次提醒" : t.state === "waiting" ? "提醒接收" : "提醒下载"}
                                  </button>
                                )}
                                {canCancel && (
                                  <button
                                    type="button"
                                    className="btn btn-sm btn-ghost file-cancel"
                                    onClick={() => cancelFileTarget(job, t)}
                                  >
                                    取消
                                  </button>
                                )}
                              </div>
                            );
                          })}
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}

              {receivedUploads.length > 0 && (
                <div className="file-received-strip">
                  <div className="row" style={{ justifyContent: "space-between" }}>
                    <span className="caption">观看端发来的文件</span>
                    {!isDesktopDownloads() && <span className="caption">保存到浏览器默认下载目录</span>}
                  </div>
                  <div className="file-list">
                    {receivedUploads.map((u) => (
                      <div className="file-list-item" key={u.key}>
                        <span className="file-item-icon small">FILE</span>
                        <div className="file-list-main">
                          <div className="file-list-name" title={u.name}>
                            {u.name}
                          </div>
                          <div className="caption">
                            {formatBytes(u.size)} · 来自 {u.fromName}
                            {u.savedPath ? ` · 已保存：${u.savedPath}` : " · 已保存到默认下载目录"}
                          </div>
                        </div>
                        {receivedUploadActions(u)}
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </div>
            <label className="row caption" style={{ gap: 6 }}>
              <input type="checkbox" checked={allowPageCtrl} onChange={(e) => setAllowPageCtrl(e.target.checked)} />
              允许被控端注入本页（Web 演示，系统级注入需原生客户端）
            </label>
          </div>
          <hr className="sep" />
          <div className="caption">控制事件日志</div>
          <div className="caption num" style={{ minHeight: 40 }}>
            {ctrlLog.length === 0 ? "暂无控制事件" : ctrlLog.map((l, i) => <div key={i}>{l}</div>)}
          </div>
        </div>

        <div className="card">
          <div className="card-title">
            设备列表
            {ctrlPending.length > 0 && <span className="tag warning">{ctrlPending.length} 个控制请求</span>}
          </div>
          <PeerList
            peers={viewers}
            selfId={selfId}
            pending={pendingPeers}
            onApprove={approveJoin}
            onReject={rejectJoin}
            onKick={(id) => {
              const p = viewers.find((v) => v.deviceId === id);
              void requestKick(id, p?.deviceName ?? "该设备");
            }}
            extra={(p) =>
              ctrlPending.includes(p.deviceId) ? (
                <span className="actions">
                  <button className="btn btn-sm btn-primary" onClick={() => grantControl(p.deviceId)}>
                    允许控制
                  </button>
                  <button className="btn btn-sm" onClick={() => denyControl(p.deviceId)}>
                    拒绝
                  </button>
                </span>
              ) : ctrlGranted.includes(p.deviceId) ? (
                <span className="tag success">控制中</span>
              ) : null
            }
          />
        </div>
      </div>

      <DiagPanel items={diagItems()} />
    </div>
  );
}

