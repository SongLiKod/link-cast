/**
 * 接收端页面（§8.1 Web 接收页 / FR-DC-04、FR-WEB-01/05、FR-AV-07、FR-REC、FR-CTRL）
 * 扫码或房间码加入 → 解码上屏 → 状态浮层、录制截图、请求控制、文件回传
 */
import { useEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";
import { webCapability, type Capability, type Peer, type RoomSummary } from "@linkcast/protocol";
import { SignalingClient, type SignalStatus } from "../lib/signaling";
import { PeerSession, defaultIceServers, turnIceServers } from "../lib/peerSession";
import { attachControlCapture, ControlInbox } from "../lib/control";
import { FileTransfer } from "../lib/transfer";
import { StreamRecorder, downloadBlob, screenshot, formatBytes, formatDuration } from "../lib/recorder";
import {
  isDesktopDownloads,
  openDownloadedFile,
  revealDownloadedFile,
  subscribeDownloadDone,
} from "../lib/desktopDownloads";
import { StatsSampler, type StatsSample } from "../lib/stats";
import { getDeviceId, getDeviceName, getViewerDeviceId } from "../lib/device";
import { confirmDialog } from "../lib/confirm";
import { usePersistedState } from "../lib/persist";
import { toast } from "../lib/toast";
import { CastCanvas, type CastFit } from "../components/CastCanvas";
import { StatsBar } from "../components/StatsBar";
import { PeerList } from "../components/PeerList";
import { DiagPanel, type DiagItem } from "../components/DiagPanel";
import { DanmakuLayer, DANMAKU_COLORS, type DanmakuItem, type DanmakuSpeed } from "../components/Danmaku";

export interface ReceiverRoute {
  path: string;
  params: URLSearchParams;
}

interface Link {
  session: PeerSession;
  transfer: FileTransfer;
  sampler: StatsSampler | null;
  inbox: ControlInbox | null;
}

const selfId = getViewerDeviceId();

/** 页面构建标记：用于确认浏览器加载的是最新页面（排障用） */
const WEB_BUILD = "web-2026-12-02-10";

/** iOS/iPadOS 不支持元素全屏，只能走原生视频全屏（自带控制条） */
const IS_IOS =
  typeof navigator !== "undefined" &&
  (/iPad|iPhone|iPod/.test(navigator.userAgent) ||
    (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1));

declare global {
  interface Window {
    /** Android 网页内核（WebView）注入的方向控制桥 */
    LinkCastAndroid?: {
      lockOrientation?: (value: "portrait" | "landscape" | string) => void;
      unlockOrientation?: () => void;
    };
  }
}

interface IncomingFileOffer {
  key: string;
  fileId: string;
  name: string;
  size: number;
  mime: string;
  fromId: string;
  fromName: string;
  ack: (ok: boolean, reason?: string) => void;
}

interface ReceivedFile {
  key: string;
  fileId: string;
  name: string;
  size: number;
  mime: string;
  blob: Blob;
  fromName: string;
  receivedAt: number;
  downloaded: boolean;
  reminded?: boolean;
  /** Windows 桌面端实际保存路径（浏览器里为空） */
  savedPath?: string;
  transfer: FileTransfer;
}

export function ReceiverPage({ route }: { route: ReceiverRoute }) {
  // ---- UI 状态 ----
  const [signalStatus, setSignalStatus] = useState<SignalStatus>("connecting");
  const [room, setRoom] = useState<RoomSummary | null>(null);
  const [waitingApproval, setWaitingApproval] = useState(false);
  const [passwordReq, setPasswordReq] = useState(false);
  const [password, setPassword] = useState("");
  const [joining, setJoining] = useState(false);
  const [hasVideo, setHasVideo] = useState(false);
  const [hasAudio, setHasAudio] = useState(false);
  const [connState, setConnState] = useState<{ state: string; conn: "p2p" | "turn" | "none" }>({ state: "idle", conn: "none" });
  const [sample, setSample] = useState<StatsSample | null>(null);
  const [latencyMs, setLatencyMs] = useState(0);
  const [latencyEstimated, setLatencyEstimated] = useState(false);
  /** 最近一次收到发送端 latency.sample 的时间（超过 5s 就用估算值） */
  const lastMetaAtRef = useRef(0);
  const [fitRaw, setFitRaw] = usePersistedState("linkcast.fit", "fit");
  const fit: CastFit = fitRaw === "fill" || fitRaw === "raw" ? fitRaw : "fit";
  const setFit = (v: CastFit) => setFitRaw(v);
  const [muted, setMuted] = useState(true);
  const [rec, setRec] = useState({ recording: false, elapsed: 0, bytes: 0 });
  const [ctrlRequested, setCtrlRequested] = useState(false);
  const [ctrlGranted, setCtrlGranted] = useState(false);
  const [ctrlActive, setCtrlActive] = useState(false);
  const [fileProg, setFileProg] = useState<{ name: string; sent: number; total: number } | null>(null);
  const [outFileProg, setOutFileProg] = useState<{ name: string; sent: number; total: number } | null>(null);
  const [recvDragOver, setRecvDragOver] = useState(false);
  const recvFileInputRef = useRef<HTMLInputElement | null>(null);
  const [fileOffers, setFileOffers] = useState<IncomingFileOffer[]>([]);
  const [receivedFiles, setReceivedFiles] = useState<ReceivedFile[]>([]);
  const [filePanelOpen, setFilePanelOpen] = useState(false);
  const [fileUploadGranted, setFileUploadGranted] = useState(false);
  const [fileUploadRequested, setFileUploadRequested] = useState(false);
  const receivedFilesRef = useRef<ReceivedFile[]>([]);
  const [isFs, setIsFs] = useState(false);
  /** 安卓网页内核「⛶」用 CSS 铺满的伪全屏（不走 DOM Fullscreen API） */
  const [pseudoFs, setPseudoFs] = useState(false);
  const [controlsVisible, setControlsVisible] = useState(true);
  const [orientation, setOrientation] = useState<"portrait" | "landscape">(() =>
    typeof window === "undefined" || window.innerHeight > window.innerWidth ? "portrait" : "landscape",
  );
  const [danmakuOn, setDanmakuOn] = useState(true);
  const [danmakuShow, setDanmakuShow] = useState(true);
  const [danmakuText, setDanmakuText] = useState("");
  /** 弹幕显示设置（字号/速度/颜色，持久化） */
  const [dmSize, setDmSize] = usePersistedState("linkcast.dmSize", "18");
  const [dmSpeedRaw, setDmSpeedRaw] = usePersistedState("linkcast.dmSpeed", "normal");
  const [dmColor, setDmColor] = usePersistedState("linkcast.dmColor", "#FFFFFF");
  const [dmSettingsOpen, setDmSettingsOpen] = useState(false);
  const dmSpeed = (["slow", "normal", "fast"].includes(dmSpeedRaw) ? dmSpeedRaw : "normal") as DanmakuSpeed;
  /** 全屏快捷弹幕输入条 */
  const [dmBarOpen, setDmBarOpen] = useState(false);
  /** 发送端暂停共享（通过 meta 通道通知） */
  const [pausedBySender, setPausedBySender] = useState(false);
  /** 观看缓冲：follow = 自动（局域网 A+B 动态缓冲）；其余为观看端手选的毫秒数 */
  const [bufferMode, setBufferMode] = usePersistedState("linkcast.buffer", "follow");
  const bufferModeRef = useRef(bufferMode);
  /** 观看模式允许的延迟秒数（1–30s）；真正的网络缓冲上限取决于浏览器 */
  const [watchDelayRaw, setWatchDelayRaw] = usePersistedState("linkcast.watchDelay", "3");
  const watchDelaySec = Math.min(30, Math.max(1, Number(watchDelayRaw) || 3));
  const watchDelayRef = useRef(watchDelaySec);
  /** 发送端通过 meta.playout 推来的建议缓冲（ms，0 = 自动） */
  /** 发送端网络场景：lan = A+B；wan = C（服务端通道） */
  const [senderMode, setSenderMode] = useState<"lan" | "wan">("lan");
  const senderModeRef = useRef<"lan" | "wan">("lan");
  /** 发送端使用模式：watch = 大缓冲不卡；control = 低延迟可丢帧 */
  const [usageMode, setUsageMode] = useState<"watch" | "control">("watch");
  const usageModeRef = useRef<"watch" | "control">("watch");
  /** 观看模式起播/切模式预缓冲 */
  const prebufferTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  /** 动态缓冲目标（局域网零卡模式） */
  const dynamicBufferRef = useRef(1500);
  const effectiveBufferRef = useRef(1500);
  const [effectiveBufferMs, setEffectiveBufferMs] = useState(1500);
  /** 当前浏览器是否真的支持抖动缓冲控制 */
  const [bufferUnsupported, setBufferUnsupported] = useState(false);
  /** 目标超过浏览器原生 jitterBufferTarget 4s 上限 */
  const [bufferCapped, setBufferCapped] = useState(false);
  /** 超过 4s 后探测实际是否生效；不生效自动回退 4s，保证音画同步 */
  const delayProbeAtRef = useRef(0);
  const delayFallbackRef = useRef(false);
  const lastHintRef = useRef(-1);
  const lastAdaptRef = useRef<{
    freezeCount: number;
    freezeDurationMs: number;
    framesDropped: number;
    stableSince: number;
    lastKeyframeAt: number;
  } | null>(null);
  /** 起播预缓冲（只用于起播/切观看模式，不用于网络波动提示） */
  const [buffering, setBuffering] = useState(false);
  /** 预缓冲期间不把“没有新帧”当成网络冻结 */
  const prebufferingRef = useRef(false);
  const pausedBySenderRef = useRef(false);
  /** 非视频画面上的状态提示（真实冻结/关键帧恢复） */
  const [statusNotice, setStatusNotice] = useState<{ text: string; kind: "info" | "warning" } | null>(null);
  const statusNoticeTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const lastFreezeNoticeAtRef = useRef(0);
  const [inPip, setInPip] = useState(false);
  const [danmakuItems, setDanmakuItems] = useState<DanmakuItem[]>([]);

  // ---- 观看缩放/平移（PPT 字太小 / 看不清细节时放大） ----
  /** 仅用于按钮高亮与百分比显示；实际变换通过 ref 直接写 style，避免拖动时整页重渲染 */
  const [zoom, setZoom] = useState(1);
  const zoomRef = useRef(1);
  const panRef = useRef({ x: 0, y: 0 });
  const pointersRef = useRef(new Map<number, { x: number; y: number }>());
  const pinchRef = useRef<{ dist: number; zoom: number } | null>(null);
  const dragRef = useRef<{ x: number; y: number } | null>(null);
  const zoomLabelRafRef = useRef(0);

  // ---- 引用 ----
  const signalRef = useRef<SignalingClient | null>(null);
  const linkRef = useRef<Link | null>(null);
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const stageRef = useRef<HTMLDivElement | null>(null);
  const canvasElRef = useRef<HTMLDivElement | null>(null);
  const detachCaptureRef = useRef<(() => void) | null>(null);
  const iceServersRef = useRef<RTCIceServer[]>(defaultIceServers());
  const grantedRef = useRef(false);
  const activeRef = useRef(false);
  const recRef = useRef(new StreamRecorder());
  const recTimerRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const remoteIdRef = useRef<string | null>(null);
  const mutedRef = useRef(true);
  const hideControlsTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  /** 是否成功进入过浏览器原生全屏（用于 Esc 退出时同步清理伪全屏） */
  const nativeFsRef = useRef(false);
  const lastMoveAtRef = useRef(0);
  const dmBarOpenRef = useRef(false);
  const dmInputRef = useRef<HTMLInputElement | null>(null);
  const dmIdleTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const roomPeers = room?.peers ?? [];
  const others = roomPeers.filter((p) => p.deviceId !== selfId);
  /** 任何形式的全屏（标准/webkit/安卓 CSS 伪全屏）都按全屏 UI 处理 */
  const fsUi = isFs || pseudoFs;
  const senderPeer: Peer | undefined = useMemo(
    () => others.find((p) => p.role === "sender" || p.role === "both"),
    [others],
  );
  const senderCaps: Capability | null = senderPeer?.caps ?? null;

  // 加入参数：/j/<qrToken> 或 /join?code=xxxxxx
  const joinToken = route.path.startsWith("/j/") ? route.path.slice(3) : null;
  const joinCode = route.params.get("code");

  useEffect(() => {
    grantedRef.current = ctrlGranted;
  }, [ctrlGranted]);
  useEffect(() => {
    activeRef.current = ctrlActive;
  }, [ctrlActive]);
  useEffect(() => {
    bufferModeRef.current = bufferMode;
  }, [bufferMode]);
  useEffect(() => {
    watchDelayRef.current = watchDelaySec;
  }, [watchDelaySec]);
  useEffect(() => {
    pausedBySenderRef.current = pausedBySender;
  }, [pausedBySender]);
  useEffect(() => {
    return () => {
      if (statusNoticeTimerRef.current) clearTimeout(statusNoticeTimerRef.current);
      if (prebufferTimerRef.current) clearTimeout(prebufferTimerRef.current);
    };
  }, []);
  useEffect(() => {
    receivedFilesRef.current = receivedFiles;
  }, [receivedFiles]);

  // 桌面端下载完成后回传真实保存路径（用于显示目录/打开文件）
  useEffect(() => {
    return subscribeDownloadDone((info) => {
      setReceivedFiles((prev) =>
        prev.map((f) => (f.name === info.fileName && !f.savedPath ? { ...f, savedPath: info.path, downloaded: true } : f)),
      );
      toast(`已保存到 ${info.path}`, "success", 7000);
    });
  }, []);

  // ---- 加入流程 ----
  /** 记录最近一次加入使用的密码，信令重连后原样重入（§6.5 恢复） */
  const lastJoinPwdRef = useRef<string | undefined>(undefined);
  useEffect(() => {
    const sig = new SignalingClient({
      onStatus: (s) => setSignalStatus(s),
      onReopen: () => {
        // 本端断线期间服务端已广播 peer.left，发送端可能已重建会话；
        // 本端清理旧会话并重新入房，等待发送端新 offer
        teardownLink();
        setHasVideo(false);
        doJoin(lastJoinPwdRef.current);
      },
    });
    signalRef.current = sig;

    const offs = [
      sig.on("room.state", (payload) => {
        const r = payload.room as RoomSummary;
        setRoom(r);
        setWaitingApproval(false);
        setPasswordReq(false);
        setJoining(false);
        setDanmakuOn(r.danmaku !== false);
      }),
      sig.on("room.pending", () => {
        setWaitingApproval(true);
        setJoining(false);
      }),
      sig.on("room.rejected", (payload) => {
        if (payload.reason === "rejected_by_owner") {
          toast("房主拒绝了你的加入", "warning");
          setWaitingApproval(false);
        }
      }),
      sig.on("room.approved", () => {
        setWaitingApproval(false);
        toast("房主已批准加入", "success");
      }),
      sig.on("peer.joined", (payload) => {
        const peer = payload.peer as Peer;
        setRoom((prev) => (prev ? { ...prev, peers: [...prev.peers.filter((p) => p.deviceId !== peer.deviceId), peer] } : prev));
      }),
      sig.on("peer.left", (payload) => {
        const id = String(payload.deviceId);
        setRoom((prev) => (prev ? { ...prev, peers: prev.peers.filter((p) => p.deviceId !== id) } : prev));
        if (id === remoteIdRef.current) teardownLink();
        if (id !== selfId) toast("发送端已离开", "warning");
      }),
      sig.on("room.danmaku", (payload) => {
        const enabled = Boolean(payload.enabled);
        setDanmakuOn(enabled);
        if (!enabled) setDanmakuItems([]);
        toast(enabled ? "房主已开启弹幕" : "房主已关闭弹幕", "info");
      }),
      sig.on("danmaku.new", (payload) => {
        const item = payload as unknown as DanmakuItem;
        setDanmakuItems((prev) => [...prev.slice(-49), item]);
      }),
      sig.on("room.kicked", (payload) => {
        // 快速重连时服务端会把旧连接标记为 duplicate_device；新连接已经接管，不能当成被房主踢出
        if (String(payload.reason ?? "") === "duplicate_device") return;
        toast(`已被移出房间：${String(payload.reason ?? "")}`, "danger");
        teardownLink();
        setRoom(null);
        setTimeout(() => (location.hash = "/"), 1200);
      }),
      sig.on("room.ended", () => {
        toast("房间已结束", "warning");
        teardownLink();
        setRoom(null);
        setTimeout(() => (location.hash = "/"), 1200);
      }),
      sig.on("rtc.offer", async (payload) => {
        const from = String(payload.from);
        if (typeof payload.sdp !== "string") return;
        try {
          const link = ensureSession(from);
          await link.session.handleOffer(payload.sdp);
        } catch (err) {
          toast(`协商失败：${(err as Error).message}`, "danger");
        }
      }),
      sig.on("rtc.candidate", async (payload) => {
        if (!linkRef.current || typeof payload.candidate !== "string") return;
        await linkRef.current.session.addRemoteCandidate({
          candidate: payload.candidate,
          sdpMid: (payload.sdpMid as string | null) ?? null,
          sdpMLineIndex: (payload.sdpMLineIndex as number | null) ?? null,
        });
      }),
      sig.on("rtc.restart", () => {
        // 发起端重建（先关闭本地等待新 offer，§6.5）
        teardownLink();
        setHasVideo(false);
      }),
      sig.on("relay.assign", (payload) => {
        if (typeof payload.turnUrl !== "string" || !payload.turnUrl) return;
        iceServersRef.current = turnIceServers(payload.turnUrl, String(payload.username ?? ""), String(payload.credential ?? ""));
        toast("已分配加密中继", "info");
        teardownLink(); // 等待发送端以中继重建（rtc.restart → 新 offer）
        setHasVideo(false);
      }),
      sig.on("ctrl.grant", (payload) => {
        if (String(payload.scope ?? "input") === "file") {
          setFileUploadGranted(true);
          setFileUploadRequested(false);
          toast("发送端已允许你上传文件", "success");
          return;
        }
        setCtrlGranted(true);
        setCtrlRequested(false);
        toast("已获控制权限（在画布上操作可回传）", "success");
      }),
      sig.on("ctrl.revoke", (payload) => {
        if (String(payload.scope ?? "input") === "file") {
          setFileUploadGranted(false);
          setFileUploadRequested(false);
          toast("发送端已收回上传文件权限", "warning");
          return;
        }
        setCtrlGranted(false);
        setCtrlActive(false);
        toast("控制权限已被收回", "warning");
      }),
      sig.on("error", (payload) => {
        const code = Number(payload.code);
        const msg = String(payload.message ?? "发生错误");
        setJoining(false);
        if (code === 4003) {
          setPasswordReq(true);
          return;
        }
        if (code === 4010) toast(`${msg}（局域网直连不受影响）`, "warning", 6000);
        else toast(msg, code >= 5000 ? "danger" : "warning");
        if (code === 4001 || code === 4002 || code === 4006) setTimeout(() => (location.hash = "/"), 1500);
      }),
    ];

    void sig
      .connect()
      .then(() => doJoin(password))
      .catch((err) => toast((err as Error).message, "danger"));

    return () => {
      for (const off of offs) off();
      teardownLink();
      if (recTimerRef.current) clearInterval(recTimerRef.current);
      sig.close();
      signalRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // ---- 会话与数据通道 ----

  function doJoin(pwd?: string): void {
    const sig = signalRef.current;
    if (!sig) return;
    lastJoinPwdRef.current = pwd;
    setJoining(true);
    const device: Peer = {
      deviceId: getViewerDeviceId(),
      deviceName: getDeviceName(),
      platform: "web",
      role: "receiver",
      caps: webCapability({ deviceName: getDeviceName(), role: "receiver", canCaptureScreen: false }),
      conn: "none",
      trust: "pending",
      joinedAt: Date.now(),
    };
    if (joinToken) sig.send("room.join", { kind: "qr", qrToken: joinToken, device });
    else if (joinCode) sig.send("room.join", { kind: "code", roomCode: joinCode, password: pwd || undefined, device });
    else {
      setJoining(false);
      toast("缺少房间码或二维码参数", "danger");
      location.hash = "/";
    }
  }

  function updateEffectiveBuffer(target: number): void {
    const v = Math.max(0, Math.round(target));
    if (v !== effectiveBufferRef.current) {
      effectiveBufferRef.current = v;
      setEffectiveBufferMs(v);
    }
  }

  /** 使用模式对应基础缓冲：观看 1–30s（用户设置）；控制 120–220ms */
  function targetBaseMs(): number {
    if (usageModeRef.current === "control") return senderModeRef.current === "wan" ? 220 : 120;
    return Math.min(30_000, Math.max(1000, watchDelayRef.current * 1000));
  }

  /** 观看模式起播/切模式预缓冲：先暂停攒一段，再播，避免一开始就抖 */
  function startWatchPrebuffer(ms = 1200): void {
    const video = videoRef.current;
    if (!video) return;
    if (prebufferTimerRef.current) clearTimeout(prebufferTimerRef.current);
    prebufferingRef.current = true;
    try {
      video.pause();
    } catch {
      /* 忽略 */
    }
    setBuffering(true);
    prebufferTimerRef.current = setTimeout(() => {
      prebufferTimerRef.current = null;
      prebufferingRef.current = false;
      if (usageModeRef.current !== "watch") return;
      void video.play().catch(() => undefined);
      setBuffering(false);
    }, ms);
  }

  /** 控制模式/切回控制：取消预缓冲，立刻播最新帧 */
  function stopPrebuffer(): void {
    if (prebufferTimerRef.current) {
      clearTimeout(prebufferTimerRef.current);
      prebufferTimerRef.current = null;
    }
    prebufferingRef.current = false;
    setBuffering(false);
    const video = videoRef.current;
    if (video?.srcObject && video.paused) void video.play().catch(() => undefined);
  }

  /** 当前观看缓冲（ms）；follow 时用使用模式对应的动态目标；手选值也要服从模式边界 */
  function resolvePlayoutMs(): number {
    const base = targetBaseMs();
    const mode = bufferModeRef.current;
    const chosen = mode === "follow" ? dynamicBufferRef.current || base : Number(mode) || base;
    // 浏览器不支持超过 4s 时已自动回退，避免继续用无效的大延迟
    if (usageModeRef.current === "watch" && delayFallbackRef.current) return Math.min(4000, Math.max(chosen, 1000));
    // 观看模式不能低于基础大缓冲；控制模式不能被手选值拖到高延迟
    return usageModeRef.current === "watch" ? Math.max(chosen, base) : Math.min(chosen, base);
  }

  /**
   * 把缓冲目标同时应用到视频和音频接收器，保持音画同步。
   * Chrome 用 jitterBufferTarget，旧版回退 playoutDelayHint；不支持的浏览器静默忽略。
   */
  function applyPlayoutBuffer(): void {
    const pc = linkRef.current?.session.pc;
    if (!pc) return;
    const target = resolvePlayoutMs();
    updateEffectiveBuffer(target);
    const nativeTarget = Math.min(target, 4000);
    let supported = false;
    let checked = 0;
    for (const receiver of pc.getReceivers()) {
      const kind = receiver.track?.kind;
      if (kind !== "video" && kind !== "audio") continue;
      checked++;
      const r = receiver as unknown as {
        jitterBufferTarget?: number | null;
        playoutDelayHint?: number;
      };
      if (target > 4000 && "playoutDelayHint" in r) {
        // 超过 4s：只用 playoutDelayHint（秒），避免和 jitterBufferTarget 冲突导致音画不同步
        try {
          r.playoutDelayHint = target / 1000;
          if ("jitterBufferTarget" in r) r.jitterBufferTarget = null;
          supported = true;
        } catch {
          /* 浏览器不支持则忽略 */
        }
      } else if ("jitterBufferTarget" in r) {
        try {
          r.jitterBufferTarget = nativeTarget > 0 ? nativeTarget : null;
          if ("playoutDelayHint" in r) r.playoutDelayHint = 0;
          supported = true;
        } catch {
          /* 浏览器不支持则忽略 */
        }
      } else if ("playoutDelayHint" in r) {
        try {
          r.playoutDelayHint = target > 0 ? target / 1000 : 0;
          supported = true;
        } catch {
          /* 浏览器不支持则忽略 */
        }
      }
    }
    if (checked > 0) {
      if (!supported) setBufferUnsupported(true);
      setBufferCapped(target > 4000);
    }
  }

  /** 非画面状态提示：放在控制区上方，不遮挡视频 */
  function notifyStatus(text: string, kind: "info" | "warning" = "warning", ms = 2500): void {
    setStatusNotice({ text, kind });
    if (statusNoticeTimerRef.current) clearTimeout(statusNoticeTimerRef.current);
    statusNoticeTimerRef.current = setTimeout(() => setStatusNotice(null), ms);
  }

  /** 请求发送端生成关键帧；2 秒内最多一次，避免 PLI 风暴 */
  function requestKeyframe(): void {
    const now = Date.now();
    const last = lastAdaptRef.current?.lastKeyframeAt ?? 0;
    if (now - last < 2000) return;
    if (lastAdaptRef.current) lastAdaptRef.current.lastKeyframeAt = now;
    linkRef.current?.session.sendOn("meta", JSON.stringify({ ch: "meta", t: "keyframe" }));
  }

  /**
   * 缓冲控制器：
   * - 观看模式：目标 1.0–2.5s（公网 1.8–3s），先保证连续；冻结/丢包时加缓冲，稳定后缓慢回落。
   * - 控制模式：固定 120–220ms，迟到帧直接丢；只请求关键帧，不补缓冲。
   */
  function adaptBuffer(sample: StatsSample): void {
    if (bufferModeRef.current !== "follow") return;
    const prev = lastAdaptRef.current;
    if (!prev) {
      lastAdaptRef.current = {
        freezeCount: sample.freezeCount,
        freezeDurationMs: sample.totalFreezesDurationMs,
        framesDropped: sample.framesDropped,
        stableSince: Date.now(),
        lastKeyframeAt: 0,
      };
      return;
    }
    const now = Date.now();
    // 预缓冲/发送端暂停期间没有新帧是正常的，不能当成网络冻结
    if (prebufferingRef.current || pausedBySenderRef.current) {
      lastAdaptRef.current = {
        freezeCount: sample.freezeCount,
        freezeDurationMs: sample.totalFreezesDurationMs,
        framesDropped: sample.framesDropped,
        stableSince: now,
        lastKeyframeAt: prev.lastKeyframeAt,
      };
      return;
    }
    // 超过 4s 的延迟如果浏览器没真正吃到，自动回退到 4s，避免音画不同步
    if (usageModeRef.current === "watch" && dynamicBufferRef.current > 4000 && !delayFallbackRef.current) {
      if (!delayProbeAtRef.current) delayProbeAtRef.current = now;
      const actual = sample.jitterBufferDelayMs;
      const audio = sample.audioJitterBufferDelayMs;
      const avGap = audio > 0 ? Math.abs(actual - audio) : 0;
      const notHonored = actual < dynamicBufferRef.current * 0.5;
      if (
        now - delayProbeAtRef.current > 8000 &&
        sample.framesDecoded > 0 &&
        (notHonored || avGap > 1500)
      ) {
        delayFallbackRef.current = true;
        dynamicBufferRef.current = 4000;
        applyPlayoutBuffer();
        notifyStatus("浏览器不支持超过 4s 的缓冲，已回退到 4s 保证音画同步", "warning", 6000);
      }
    }
    if (usageModeRef.current === "watch" && delayFallbackRef.current) {
      if (dynamicBufferRef.current !== 4000) {
        dynamicBufferRef.current = 4000;
        applyPlayoutBuffer();
      }
      lastAdaptRef.current = {
        freezeCount: sample.freezeCount,
        freezeDurationMs: sample.totalFreezesDurationMs,
        framesDropped: sample.framesDropped,
        stableSince: now,
        lastKeyframeAt: prev.lastKeyframeAt,
      };
      return;
    }
    const freezeDelta = Math.max(0, sample.freezeCount - prev.freezeCount);
    const freezeDurationDelta = Math.max(0, sample.totalFreezesDurationMs - prev.freezeDurationMs);
    const loss = sample.lossPct;
    const jitter = sample.jitterMs;
    // 真正值得提示的冻结：次数增加且累计冻结时长 >=200ms；普通丢帧/抖动不弹提示
    const realFreeze = freezeDelta > 0 && (freezeDurationDelta >= 200 || sample.totalFreezesDurationMs === 0);
    // 缓冲控制只看冻结/明显丢包/高抖动；解码器正常丢帧不代表网络需要更大缓冲
    const bad = freezeDelta > 0 || loss > 5 || jitter > 80;
    const good = freezeDelta === 0 && loss < 1 && jitter < 30;

    if (usageModeRef.current === "control") {
      // 控制模式不加缓冲：保持低延迟，真实冻结才提示并请求关键帧
      const base = targetBaseMs();
      if (dynamicBufferRef.current !== base) {
        dynamicBufferRef.current = base;
        applyPlayoutBuffer();
      }
      if (realFreeze) {
        if (now - lastFreezeNoticeAtRef.current > 8000) {
          lastFreezeNoticeAtRef.current = now;
          notifyStatus("网络波动，正在请求关键帧…", "warning", 2500);
        }
        requestKeyframe();
      } else if (loss > 5) {
        requestKeyframe();
      }
      lastAdaptRef.current = {
        freezeCount: sample.freezeCount,
        freezeDurationMs: sample.totalFreezesDurationMs,
        framesDropped: sample.framesDropped,
        stableSince: now,
        lastKeyframeAt: prev.lastKeyframeAt,
      };
      return;
    }

    const min = targetBaseMs();
    const max = 30_000;
    const desired = Math.min(max, Math.max(min, Math.round(jitter * 2 + 300)));
    let target = Math.max(min, dynamicBufferRef.current);
    let stableSince = prev.stableSince;

    if (bad) {
      target = Math.min(max, Math.max(target, desired) + 250);
      stableSince = now;
      if (realFreeze) {
        if (now - lastFreezeNoticeAtRef.current > 8000) {
          lastFreezeNoticeAtRef.current = now;
          notifyStatus("画面缓冲中，正在自动恢复…", "warning", 2500);
        }
        requestKeyframe();
      } else if (loss > 5) {
        requestKeyframe();
      }
    } else if (good) {
      if (stableSince === 0) stableSince = now;
      if (now - stableSince > 10_000 && target > min) {
        target = Math.max(min, target - 100);
        stableSince = now;
      }
    } else {
      stableSince = now;
    }

    if (target !== dynamicBufferRef.current) {
      dynamicBufferRef.current = target;
      applyPlayoutBuffer();
    }
    lastAdaptRef.current = {
      freezeCount: sample.freezeCount,
      freezeDurationMs: sample.totalFreezesDurationMs,
      framesDropped: sample.framesDropped,
      stableSince,
      lastKeyframeAt: prev.lastKeyframeAt,
    };
  }

  function changeWatchDelay(value: string): void {
    const sec = Math.min(30, Math.max(1, Math.round(Number(value) || 3)));
    setWatchDelayRaw(String(sec));
    watchDelayRef.current = sec;
    delayFallbackRef.current = false;
    delayProbeAtRef.current = 0;
    if (usageModeRef.current === "watch" && bufferModeRef.current === "follow") {
      dynamicBufferRef.current = sec * 1000;
    }
    applyPlayoutBuffer();
    toast(
      sec > 4
        ? `观看延迟：${sec} 秒（超过浏览器原生 4s 上限，实际缓冲看下方“实测”）`
        : `观看延迟：${sec} 秒`,
      "info",
    );
  }

  function changeBuffer(value: string): void {
    bufferModeRef.current = value;
    setBufferMode(value);
    if (value === "follow") {
      dynamicBufferRef.current = targetBaseMs();
    }
    applyPlayoutBuffer();
    toast(
      value === "follow"
        ? `观看缓冲：自动（${usageModeRef.current === "watch" ? "观看模式，1.5–3 秒" : "控制模式，120–220ms"}）`
        : `观看缓冲：${value} ms（越大越抗卡顿，但延迟更高）`,
      "info",
    );
  }

  function ensureSession(peerId: string): Link {
    if (linkRef.current) return linkRef.current;
    const sig = signalRef.current!;
    remoteIdRef.current = peerId;

    const session = new PeerSession({
      peerId,
      isInitiator: false,
      iceServers: iceServersRef.current,
      onLocalDescription: (desc) => sig.send("rtc.answer", { to: peerId, sdp: desc.sdp }),
      onIceCandidate: (c) => {
        if (c) sig.send("rtc.candidate", { to: peerId, candidate: c.candidate, sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex });
      },
      onRemoteStream: (stream) => {
        if (videoRef.current) {
          // 先按当前静音态再挂流：autoPlay 在 srcObject 赋值时立即求值，
          // 带声自动播放会被浏览器策略拦下，导致画面停在首帧
          videoRef.current.muted = mutedRef.current;
          videoRef.current.srcObject = stream;
        }
        // 发送端停止共享/关闭会话时远端轨道会 ended，及时回到等待画面
        for (const track of stream.getTracks()) {
          track.addEventListener("ended", () => {
            setHasVideo(false);
            setHasAudio(false);
          });
        }
        setHasVideo(true);
        setHasAudio(stream.getAudioTracks().length > 0);
        setConnState((prev) => ({ ...prev, state: "connected" }));
        applyPlayoutBuffer();
        if (usageModeRef.current === "watch") {
          startWatchPrebuffer(Math.min(2000, Math.round(targetBaseMs() * 0.8)));
        } else {
          stopPrebuffer();
        }
      },
      onConnectionState: (state, ice) => {
        const conn: "p2p" | "turn" | "none" =
          state === "connected" ? (iceServersRef.current.length > 1 ? "turn" : "p2p") : "none";
        setConnState({ state, conn });
        if (state === "connected") applyPlayoutBuffer();
        if (state === "failed") void onIceFailed();
      },
      onDataChannel: (label, ch) => wireChannel(label, ch),
    });

    let transfer!: FileTransfer;
    transfer = new FileTransfer({
      send: (label, data) => session.sendOn(label, data),
      bufferedAmount: () => session.channels.get("file")?.bufferedAmount ?? 0,
      maxBufferedBytes: senderModeRef.current === "lan" ? 256 * 1024 : 1024 * 1024,
      chunkDelayMs: senderModeRef.current === "lan" ? 1 : 0,
      onReceiveProgress: (p) => setFileProg({ name: p.name, sent: p.bytesSent, total: p.totalBytes }),
      onSendProgress: (p) => setOutFileProg({ name: p.name, sent: p.bytesSent, total: p.totalBytes }),
      onFile: (blob, info) => {
        const key = `${peerId}:${info.fileId}`;
        const fromName = room?.peers.find((p) => p.deviceId === peerId)?.deviceName ?? "发送端";
        setFileProg(null);
        setFileOffers((prev) => prev.filter((o) => o.key !== key));
        setReceivedFiles((prev) => [
          {
            key,
            fileId: info.fileId,
            name: info.name,
            size: info.size,
            mime: info.mime,
            blob,
            fromName,
            receivedAt: Date.now(),
            downloaded: false,
            transfer,
          },
          ...prev.filter((f) => f.key !== key),
        ]);
        // 通知发送端「已完整接收」，但此时还没下载
        transfer.notifyReceived(info.fileId);
        setFilePanelOpen(true);
        toast(`已接收文件 ${info.name}（${formatBytes(info.size)}），请点「保存文件」下载`, "success", 6000);
      },
      onAbort: (fileId, reason) => {
        setFileProg(null);
        setFileOffers((prev) => prev.filter((o) => o.fileId !== fileId));
        toast(`文件传输中断：${reason}`, "danger");
      },
      onRemind: (fileId, name) => {
        const received = receivedFilesRef.current.some((f) => f.fileId === fileId);
        toast(
          received
            ? `发送方提醒你下载${name ? `「${name}」` : "文件"}`
            : `发送方提醒你接收${name ? `「${name}」` : "文件"}`,
          "warning",
          8000,
        );
        if (received) {
          setReceivedFiles((prev) => prev.map((f) => (f.fileId === fileId ? { ...f, reminded: true } : f)));
          setFilePanelOpen(true);
        }
      },
      onMeta: (info, ack) => {
        const key = `${peerId}:${info.fileId}`;
        const fromName = room?.peers.find((p) => p.deviceId === peerId)?.deviceName ?? "发送端";
        // 不自动接受：由观看端在弹窗里点「接收」后才开始传输
        setFilePanelOpen(false);
        setFileOffers((prev) =>
          prev.some((o) => o.key === key)
            ? prev
            : [...prev, { key, fileId: info.fileId, name: info.name, size: info.size, mime: info.mime, fromId: peerId, fromName, ack }],
        );
      },
    });

    const link: Link = { session, transfer, sampler: null, inbox: null };
    link.sampler = new StatsSampler(session.pc, ({ inbound }) => {
      if (inbound) {
        setSample(inbound);
        adaptBuffer(inbound);
        // 没有收到发送端时钟样本（跨设备时钟不同步）时，用 RTT/2 + 抖动缓冲估算端到端延迟
        if (Date.now() - lastMetaAtRef.current > 5000) {
          const est = Math.round(inbound.rttMs / 2 + inbound.jitterBufferDelayMs);
          if (est > 0) {
            setLatencyMs(est);
            setLatencyEstimated(true);
          }
        }
      }
    });
    link.sampler.start();
    linkRef.current = link;
    applyPlayoutBuffer();
    setCtrlRequested(false);
    setCtrlGranted(false);
    return link;
  }

  function wireChannel(label: string, ch: RTCDataChannel): void {
    const link = linkRef.current;
    if (!link) return;
    if (label === "file") {
      ch.onmessage = (ev) => {
        if (typeof ev.data === "string") link.transfer.handleText(ev.data);
        else if (ev.data instanceof ArrayBuffer) link.transfer.handleBinary(ev.data);
        else if (ev.data instanceof Blob) void ev.data.arrayBuffer().then((b) => link.transfer.handleBinary(b));
      };
    } else if (label === "meta") {
      ch.onmessage = (ev) => {
        if (typeof ev.data !== "string") return;
        try {
          const frame = JSON.parse(ev.data) as { ch: string; t: string; captureTs?: number; on?: boolean; bufferMs?: number; mode?: string; usage?: string };
          if (frame.ch === "meta" && frame.t === "latency.sample" && frame.captureTs) {
            const v = Date.now() - frame.captureTs;
            // 只有双方时钟基本一致时这个值才有意义；负数/离谱值说明时钟不同步，改用统计估算
            if (v > 0 && v < 5000) {
              lastMetaAtRef.current = Date.now();
              setLatencyEstimated(false);
              setLatencyMs(Math.max(0, v));
            }
          } else if (frame.ch === "meta" && frame.t === "pause") {
            setPausedBySender(frame.on === true);
          } else if (frame.ch === "meta" && frame.t === "playout") {
            // 发送端推送的缓冲建议 + 网络场景 + 使用模式
            const ms = Number(frame.bufferMs ?? 0);
            const mode: "lan" | "wan" = frame.mode === "wan" ? "wan" : "lan";
            const usage: "watch" | "control" = frame.usage === "control" ? "control" : "watch";
            const modeChanged = senderModeRef.current !== mode;
            const usageChanged = usageModeRef.current !== usage;
            senderModeRef.current = mode;
            setSenderMode(mode);
            usageModeRef.current = usage;
            setUsageMode(usage);
            const hint = Number.isFinite(ms) && ms > 0 ? ms : usage === "control" ? (mode === "wan" ? 220 : 120) : mode === "wan" ? 2500 : 1500;
            // 观看模式使用观看端设置的延迟秒数；控制模式最多 250ms
            const base =
              usage === "control"
                ? Math.min(250, Math.max(80, hint))
                : Math.max(watchDelayRef.current * 1000, hint);
            // 只有发送端建议变化/场景变化时才重置动态目标；重复提示不能把已升高的缓冲打回去
            if (lastHintRef.current !== base || modeChanged || usageChanged) {
              lastHintRef.current = base;
              delayFallbackRef.current = false;
              delayProbeAtRef.current = 0;
              if (bufferModeRef.current === "follow") {
                dynamicBufferRef.current = base;
                lastAdaptRef.current = null;
                applyPlayoutBuffer();
              }
              if (usageChanged) {
                if (usage === "watch") startWatchPrebuffer(1000);
                else stopPrebuffer();
                requestKeyframe();
              }
            }
          }
        } catch {
          /* 忽略非 JSON */
        }
      };
    } else if (label === "ctrl") {
      ch.onopen = () => setCtrlActive((prev) => prev && grantedRef.current);
    }
  }

  async function onIceFailed(): Promise<void> {
    const sig = signalRef.current;
    if (!sig) return;
    toast("连接中断，正在申请中继重建…", "warning");
    sig.send("relay.assign", {});
    if (remoteIdRef.current) sig.send("rtc.restart", { to: remoteIdRef.current, reason: "ice_failed" });
    teardownLink();
    setHasVideo(false);
    setConnState({ state: "failed", conn: "none" });
  }

  function teardownLink(): void {
    linkRef.current?.sampler?.stop();
    linkRef.current?.session.close();
    linkRef.current = null;
    lastAdaptRef.current = null;
    delayFallbackRef.current = false;
    delayProbeAtRef.current = 0;
    dynamicBufferRef.current = targetBaseMs();
    if (prebufferTimerRef.current) {
      clearTimeout(prebufferTimerRef.current);
      prebufferTimerRef.current = null;
    }
    prebufferingRef.current = false;
    setBuffering(false);
    setCtrlRequested(false);
    setCtrlGranted(false);
    setCtrlActive(false);
    setFileUploadGranted(false);
    setFileUploadRequested(false);
  }

  // ---- 控制（FR-CTRL-05 能力边界标注）----

  function requestControl(): void {
    if (!remoteIdRef.current) return;
    signalRef.current?.send("ctrl.request", { to: remoteIdRef.current, scope: "input" });
    setCtrlRequested(true);
    toast("已发送控制请求，等待发送端授权", "info");
  }

  /** 观看端上传文件需要房主先授权（scope=file） */
  function requestFileUpload(): void {
    if (!remoteIdRef.current) {
      toast("尚未连接发送端", "warning");
      return;
    }
    signalRef.current?.send("ctrl.request", { to: remoteIdRef.current, scope: "file" });
    setFileUploadRequested(true);
    toast("已发送上传文件权限请求，等待发送端允许", "info");
  }

  useEffect(() => {
    const canvas = canvasElRef.current;
    if (ctrlGranted && hasVideo && canvas) {
      if (!detachCaptureRef.current) {
        detachCaptureRef.current = attachControlCapture(canvas, {
          enabled: () => grantedRef.current && activeRef.current,
          send: (frame) => {
            linkRef.current?.session.sendOn("ctrl", JSON.stringify(frame));
          },
        });
      }
      return;
    }
    detachCaptureRef.current?.();
    detachCaptureRef.current = null;
    return undefined;
  }, [ctrlGranted, hasVideo]);

  useEffect(() => {
    mutedRef.current = muted;
    if (videoRef.current) videoRef.current.muted = muted;
  }, [muted, hasVideo]);

  useEffect(() => {
    // 画面断开时同步清掉"有系统声音"提示，避免重连后残留
    if (!hasVideo) setHasAudio(false);
  }, [hasVideo]);

  // ---- 全屏观看 ----
  useEffect(() => {
    type FsDoc = Document & {
      webkitFullscreenElement?: Element | null;
      webkitExitFullscreen?: () => Promise<void> | void;
    };
    const doc = document as FsDoc;
    const fsEl = (): Element | null => doc.fullscreenElement ?? doc.webkitFullscreenElement ?? null;
    const sync = () => {
      const el = fsEl();
      // 浏览器把 <video> 单独全屏（双击/右键/浏览器手势）时，页面控制层不在全屏图层里。
      // 不要只是退出：直接切换到页面伪全屏，让视频和控制条留在同一层。
      if (el && el === videoRef.current && !IS_IOS) {
        setPseudoFs(true);
        setIsFs(false);
        if (doc.exitFullscreen) void doc.exitFullscreen().catch(() => undefined);
        else doc.webkitExitFullscreen?.();
        toast("已切换到页面全屏（控制按钮保持可用）", "info");
        return;
      }
      setIsFs(!!el && (el === stageRef.current || (stageRef.current?.contains(el) ?? false)));
      // 浏览器原生全屏被 Esc 退出时，同步退出伪全屏，避免画面还固定在整屏
      if (!el && nativeFsRef.current) {
        nativeFsRef.current = false;
        setPseudoFs(false);
      }
    };
    document.addEventListener("fullscreenchange", sync);
    document.addEventListener("webkitfullscreenchange", sync as EventListener);
    return () => {
      document.removeEventListener("fullscreenchange", sync);
      document.removeEventListener("webkitfullscreenchange", sync as EventListener);
      // 离开观看页时不要停留在全屏
      if (fsEl() === stageRef.current) {
        if (doc.exitFullscreen) void doc.exitFullscreen().catch(() => undefined);
        else doc.webkitExitFullscreen?.();
      }
    };
  }, []);

  // 安卓网页内核的「⛶」按钮用 CSS 铺满画面（不是 DOM Fullscreen），
  // 通过自定义事件通知页面进入/退出「伪全屏」，这样控制按钮、自动隐藏逻辑保持一致。
  useEffect(() => {
    const onPseudo = (e: Event) => {
      const on = Boolean((e as CustomEvent<{ on?: boolean }>).detail?.on);
      setPseudoFs(on);
      if (!on) document.getElementById("lc-fullscreen-style")?.remove();
    };
    window.addEventListener("linkcast:pseudo-fullscreen", onPseudo as EventListener);
    return () => window.removeEventListener("linkcast:pseudo-fullscreen", onPseudo as EventListener);
  }, []);

  // 任何「把 <video> 单独全屏」的入口（JS 调用、原生/右键/双击）都重定向到页面伪全屏，
  // 避免视频进入独立图层后把控制条盖住。
  useEffect(() => {
    const video = videoRef.current as (HTMLVideoElement & {
      webkitRequestFullscreen?: () => Promise<void> | void;
      webkitEnterFullscreen?: () => void;
    }) | null;
    if (!video) return;
    const redirect = (e?: Event): Promise<void> => {
      e?.preventDefault();
      return toggleFullscreen();
    };
    const saved: Array<[string, unknown]> = [];
    for (const key of ["requestFullscreen", "webkitRequestFullscreen", "webkitEnterFullscreen"]) {
      try {
        saved.push([key, (video as unknown as Record<string, unknown>)[key]]);
        Object.defineProperty(video, key, { configurable: true, writable: true, value: redirect });
      } catch {
        /* 某些浏览器不允许覆盖 */
      }
    }
    return () => {
      for (const [key, value] of saved) {
        try {
          Object.defineProperty(video, key, { configurable: true, writable: true, value });
        } catch {
          /* ignore */
        }
      }
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 手机浏览器进入全屏/横竖屏切换后，浏览器可能暂停 video；主动恢复播放，避免“黑屏像断开”
  useEffect(() => {
    const resume = () => {
      const video = videoRef.current;
      if (video && video.srcObject && video.paused) void video.play().catch(() => undefined);
    };
    if (fsUi) resume();
    document.addEventListener("visibilitychange", resume);
    window.addEventListener("resize", resume);
    window.addEventListener("orientationchange", resume);
    return () => {
      document.removeEventListener("visibilitychange", resume);
      window.removeEventListener("resize", resume);
      window.removeEventListener("orientationchange", resume);
    };
  }, [fsUi]);

  // 记录屏幕方向（手机旋转/锁定后更新按钮高亮）
  useEffect(() => {
    const update = () => setOrientation(window.innerHeight > window.innerWidth ? "portrait" : "landscape");
    update();
    window.addEventListener("resize", update);
    const so = window.screen?.orientation;
    so?.addEventListener?.("change", update);
    return () => {
      window.removeEventListener("resize", update);
      so?.removeEventListener?.("change", update);
    };
  }, []);

  // 全屏时按钮 5 秒无操作自动隐藏
  useEffect(() => {
    if (hideControlsTimerRef.current) clearTimeout(hideControlsTimerRef.current);
    hideControlsTimerRef.current = null;
    setControlsVisible(true);
    if (fsUi) {
      hideControlsTimerRef.current = setTimeout(() => {
        if (!dmBarOpenRef.current) setControlsVisible(false);
      }, 5000);
    }
    return () => {
      if (hideControlsTimerRef.current) clearTimeout(hideControlsTimerRef.current);
      hideControlsTimerRef.current = null;
    };
  }, [fsUi]);

  // 退出全屏 / 房主关闭弹幕时收起快捷输入条
  useEffect(() => {
    dmBarOpenRef.current = dmBarOpen;
    if (dmBarOpen && (!fsUi || !danmakuOn)) {
      setDmBarOpen(false);
    }
  }, [dmBarOpen, fsUi, danmakuOn]);

  useEffect(() => {
    return () => {
      if (dmIdleTimerRef.current) clearTimeout(dmIdleTimerRef.current);
    };
  }, []);

  function showControls(): void {
    // 直接改一次 DOM：即使 React 状态更新因热更新/旧组件实例失效，
    // 移动鼠标也能立刻把按钮和状态条显示出来（CSS :hover 还有一层兜底）。
    const stage = stageRef.current;
    if (stage) {
      stage.classList.remove("controls-hidden");
      stage.querySelector<HTMLElement>(".stage-actions")?.classList.remove("is-hidden");
    }
    setControlsVisible(true);
    if (hideControlsTimerRef.current) clearTimeout(hideControlsTimerRef.current);
    hideControlsTimerRef.current = null;
    // 非全屏保持常显；只有全屏才自动隐藏
    if (!fsUi) return;
    hideControlsTimerRef.current = setTimeout(() => {
      if (!dmBarOpenRef.current) setControlsVisible(false);
    }, 5000);
  }

  function revealOnStageMove(): void {
    const now = Date.now();
    if (now - lastMoveAtRef.current < 400) return;
    lastMoveAtRef.current = now;
    showControls();
  }

  // ---- 观看缩放 / 平移 ----
  /** 把缩放平移直接写到 <video> 的 transform（不触发整页重渲染，拖动更顺滑） */
  function applyView(z: number, x: number, y: number): void {
    const stage = stageRef.current;
    const video = videoRef.current;
    const nz = Math.min(6, Math.max(1, z));
    let nx = x;
    let ny = y;
    if (nz <= 1.001) {
      nx = 0;
      ny = 0;
    } else if (stage) {
      // 按「实际画面尺寸」限制平移，避免拖出黑边（fit 模式下上下/左右有留白）
      const cw = stage.clientWidth;
      const ch = stage.clientHeight;
      let contentW = cw;
      let contentH = ch;
      const vw = video?.videoWidth ?? 0;
      const vh = video?.videoHeight ?? 0;
      if (vw > 0 && vh > 0 && cw > 0 && ch > 0) {
        const s = Math.min(cw / vw, ch / vh);
        contentW = vw * s;
        contentH = vh * s;
      }
      const maxX = Math.max(0, (contentW * nz - cw) / 2);
      const maxY = Math.max(0, (contentH * nz - ch) / 2);
      nx = Math.max(-maxX, Math.min(maxX, nx));
      ny = Math.max(-maxY, Math.min(maxY, ny));
    }
    zoomRef.current = nz;
    panRef.current = { x: nx, y: ny };
    if (video) {
      video.style.transformOrigin = "center center";
      video.style.transform =
        nz <= 1.001 && Math.abs(nx) < 0.5 && Math.abs(ny) < 0.5
          ? ""
          : `translate3d(${nx}px, ${ny}px, 0) scale(${nz})`;
      video.style.willChange = nz > 1.001 ? "transform" : "";
    }
    if (zoomLabelRafRef.current) return;
    zoomLabelRafRef.current = window.requestAnimationFrame(() => {
      zoomLabelRafRef.current = 0;
      setZoom(zoomRef.current);
    });
  }

  function resetZoom(): void {
    applyView(1, 0, 0);
  }

  /** 以某个屏幕点为中心缩放（不传坐标则以画面中心） */
  function zoomBy(factor: number, clientX?: number, clientY?: number): void {
    const oldZ = zoomRef.current;
    const newZ = Math.min(6, Math.max(1, oldZ * factor));
    if (Math.abs(newZ - oldZ) < 0.001) return;
    let px = 0;
    let py = 0;
    const stage = stageRef.current;
    if (stage && clientX !== undefined && clientY !== undefined) {
      const r = stage.getBoundingClientRect();
      px = clientX - (r.left + r.width / 2);
      py = clientY - (r.top + r.height / 2);
    }
    const ratio = newZ / oldZ;
    applyView(newZ, px - (px - panRef.current.x) * ratio, py - (py - panRef.current.y) * ratio);
  }

  function twoPointers(): [{ x: number; y: number }, { x: number; y: number }] {
    const pts = [...pointersRef.current.values()];
    return [pts[0]!, pts[1]!];
  }

  function onStagePointerDown(e: ReactPointerEvent<HTMLDivElement>): void {
    showControls();
    if ((e.target as HTMLElement).closest(".stage-actions, .dm-quick")) return;
    // 已授予远程控制时，指针交给控制通道（拖拽=操作远端），不再缩放画面
    if (ctrlGranted) return;
    if (e.pointerType === "mouse" && e.button !== 0) return;
    pointersRef.current.set(e.pointerId, { x: e.clientX, y: e.clientY });
    if (pointersRef.current.size === 2) {
      const [a, b] = twoPointers();
      pinchRef.current = { dist: Math.hypot(a.x - b.x, a.y - b.y) || 1, zoom: zoomRef.current };
      dragRef.current = null;
      for (const id of pointersRef.current.keys()) {
        try {
          e.currentTarget.setPointerCapture(id);
        } catch {
          /* 部分浏览器不支持 */
        }
      }
    } else if (pointersRef.current.size === 1 && zoomRef.current > 1.001) {
      dragRef.current = { x: e.clientX, y: e.clientY };
      try {
        e.currentTarget.setPointerCapture(e.pointerId);
      } catch {
        /* 部分浏览器不支持 */
      }
    }
  }

  function onStagePointerMove(e: ReactPointerEvent<HTMLDivElement>): void {
    revealOnStageMove();
    if (ctrlGranted) return;
    const p = pointersRef.current.get(e.pointerId);
    if (p) {
      p.x = e.clientX;
      p.y = e.clientY;
    }
    if (pointersRef.current.size === 2 && pinchRef.current) {
      const [a, b] = twoPointers();
      const dist = Math.hypot(a.x - b.x, a.y - b.y) || 1;
      const z = Math.min(6, Math.max(1, pinchRef.current.zoom * (dist / pinchRef.current.dist)));
      const stage = stageRef.current;
      let px = 0;
      let py = 0;
      if (stage) {
        const r = stage.getBoundingClientRect();
        px = (a.x + b.x) / 2 - (r.left + r.width / 2);
        py = (a.y + b.y) / 2 - (r.top + r.height / 2);
      }
      const ratio = z / zoomRef.current;
      applyView(z, px - (px - panRef.current.x) * ratio, py - (py - panRef.current.y) * ratio);
    } else if (dragRef.current && pointersRef.current.size === 1) {
      const dx = e.clientX - dragRef.current.x;
      const dy = e.clientY - dragRef.current.y;
      dragRef.current = { x: e.clientX, y: e.clientY };
      applyView(zoomRef.current, panRef.current.x + dx, panRef.current.y + dy);
    }
  }

  function onStagePointerUp(e: ReactPointerEvent<HTMLDivElement>): void {
    pointersRef.current.delete(e.pointerId);
    try {
      e.currentTarget.releasePointerCapture(e.pointerId);
    } catch {
      /* noop */
    }
    if (pointersRef.current.size < 2) pinchRef.current = null;
    if (pointersRef.current.size === 0) dragRef.current = null;
    setZoom(zoomRef.current);
  }

  // 鼠标滚轮缩放（画面任意位置；按钮/输入条上不拦截）
  useEffect(() => {
    const stage = stageRef.current;
    if (!stage) return;
    const onWheel = (e: WheelEvent) => {
      if (ctrlGranted) return;
      if (!videoRef.current?.srcObject) return;
      const target = e.target as HTMLElement | null;
      if (target?.closest(".stage-actions, .dm-quick, .cast-overlay")) return;
      e.preventDefault();
      const factor = Math.exp(-e.deltaY * 0.0015);
      zoomBy(factor, e.clientX, e.clientY);
      if (fsUi) showControls();
    };
    stage.addEventListener("wheel", onWheel, { passive: false });
    return () => stage.removeEventListener("wheel", onWheel);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [fsUi, ctrlGranted]);

  // 画面断开时复位缩放
  useEffect(() => {
    if (!hasVideo) {
      applyView(1, 0, 0);
      setZoom(1);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [hasVideo]);

  // 把「显示控制按钮」的监听挂到 document：
  // 鼠标事件落在 <video>/弹幕层上也能收到；某些浏览器把全屏元素放到顶层图层后，
  // 只挂在容器上的 pointermove 会偶发收不到，这里做一层兜底。
  // 非全屏也挂上（showControls 在非全屏不会安排隐藏），这样 F11/伪全屏等
  // 识别不到标准 fullscreenElement 的情况，移动鼠标也一定能把按钮叫出来。
  useEffect(() => {
    if (typeof document === "undefined") return;
    let last = 0;
    const reveal = () => {
      const now = Date.now();
      if (now - last < 250) return;
      last = now;
      showControls();
    };
    document.addEventListener("pointermove", reveal, { passive: true });
    document.addEventListener("mousemove", reveal, { passive: true });
    document.addEventListener("pointerdown", reveal, { passive: true });
    document.addEventListener("touchstart", reveal, { passive: true });
    return () => {
      document.removeEventListener("pointermove", reveal);
      document.removeEventListener("mousemove", reveal);
      document.removeEventListener("pointerdown", reveal);
      document.removeEventListener("touchstart", reveal);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [fsUi]);

  async function rotateTo(target: "portrait" | "landscape"): Promise<void> {
    const so = window.screen?.orientation as (ScreenOrientation & { lock?: (orientation: string) => Promise<void> }) | undefined;
    const bridge = window.LinkCastAndroid;
    try {
      if (so?.lock) {
        await so.lock(target);
        setOrientation(target);
      } else if (bridge?.lockOrientation) {
        // Android WebView 不支持 screen.orientation.lock，走原生桥
        bridge.lockOrientation(target);
        setOrientation(target);
      } else {
        toast("当前浏览器不支持锁定屏幕方向", "warning");
        return;
      }
    } catch {
      if (bridge?.lockOrientation) {
        bridge.lockOrientation(target);
        setOrientation(target);
      } else {
        toast("旋转失败：请在手机全屏下使用（桌面浏览器通常不支持方向锁定）", "warning");
      }
    }
    showControls();
  }

  async function toggleFullscreen(): Promise<void> {
    type FsDoc = Document & {
      webkitFullscreenElement?: Element | null;
      webkitExitFullscreen?: () => Promise<void> | void;
    };
    type FsStage = HTMLDivElement & { webkitRequestFullscreen?: () => Promise<void> | void };
    const stage = stageRef.current as FsStage | null;
    const doc = document as FsDoc;
    type FsRoot = HTMLElement & { webkitRequestFullscreen?: () => Promise<void> | void };
    const root = document.documentElement as FsRoot;
    const nativeOnStage = doc.fullscreenElement === stage || doc.webkitFullscreenElement === stage;

    // 退出全屏：原生全屏和 CSS 伪全屏一起退出
    if (pseudoFs || nativeOnStage) {
      document.getElementById("lc-fullscreen-style")?.remove();
      nativeFsRef.current = false;
      setPseudoFs(false);
      const so = window.screen?.orientation as (ScreenOrientation & { unlock?: () => void }) | undefined;
      try {
        so?.unlock?.();
      } catch {
        /* 部分浏览器不支持 unlock */
      }
      window.LinkCastAndroid?.unlockOrientation?.();
      try {
        if (doc.exitFullscreen && doc.fullscreenElement) await doc.exitFullscreen();
        else doc.webkitExitFullscreen?.();
      } catch {
        /* 已经退出 */
      }
      setControlsVisible(true);
      return;
    }

    // 进入全屏：先启用页面伪全屏（保证按钮和视频同层），再对 documentElement 请求原生全屏。
    // 用 documentElement 而不是 stage：整页全屏不会触发“视频/媒体全屏”优化，
    // 页面的控制条更容易叠加在视频之上。
    setPseudoFs(true);
    setControlsVisible(true);
    try {
      if (root.requestFullscreen) {
        await root.requestFullscreen({ navigationUI: "hide" });
        nativeFsRef.current = true;
        return;
      }
      if (root.webkitRequestFullscreen) {
        await root.webkitRequestFullscreen();
        nativeFsRef.current = true;
        return;
      }
    } catch {
      // 原生全屏被拒绝：CSS 伪全屏已经生效，按钮/状态仍然可见
    }
  }

  function toggleDanmakuShow(): void {
    setDanmakuShow((prev) => !prev);
  }

  /** 全屏快捷弹幕：打开输入条，10 秒无操作自动收起，不影响观看 */
  function openDanmakuBar(): void {
    if (!danmakuOn) {
      toast("房主已关闭弹幕", "warning");
      return;
    }
    setDmBarOpen(true);
    dmBarOpenRef.current = true;
    setControlsVisible(true);
    if (hideControlsTimerRef.current) clearTimeout(hideControlsTimerRef.current);
    window.setTimeout(() => dmInputRef.current?.focus(), 30);
    resetDmIdle();
  }

  function closeDanmakuBar(): void {
    setDmBarOpen(false);
    dmBarOpenRef.current = false;
    if (dmIdleTimerRef.current) {
      clearTimeout(dmIdleTimerRef.current);
      dmIdleTimerRef.current = null;
    }
  }

  function resetDmIdle(): void {
    if (dmIdleTimerRef.current) clearTimeout(dmIdleTimerRef.current);
    dmIdleTimerRef.current = setTimeout(() => {
      setDmBarOpen(false);
      dmBarOpenRef.current = false;
    }, 10_000);
  }

  function sendDanmaku(): void {
    const text = danmakuText.trim();
    if (!text || !danmakuOn) return;
    signalRef.current?.send("danmaku.send", {
      text,
      ...(dmColor && dmColor.toUpperCase() !== "#FFFFFF" ? { color: dmColor } : {}),
    });
    setDanmakuText("");
    if (dmBarOpenRef.current) {
      resetDmIdle();
      dmInputRef.current?.focus();
    }
  }

  /** 快捷条上循环切换弹幕颜色 */
  function cycleDanmakuColor(): void {
    const idx = DANMAKU_COLORS.findIndex((c) => c.value === dmColor);
    const next = DANMAKU_COLORS[(idx + 1) % DANMAKU_COLORS.length]!;
    setDmColor(next.value);
  }

  // ---- 画中画（PiP）----

  async function togglePip(): Promise<void> {
    const video = videoRef.current;
    if (!video) return;
    try {
      if (document.pictureInPictureElement) {
        await document.exitPictureInPicture();
        return;
      }
      if (!document.pictureInPictureEnabled || typeof video.requestPictureInPicture !== "function") {
        toast("当前浏览器不支持画中画", "warning");
        return;
      }
      await video.requestPictureInPicture();
    } catch (err) {
      toast(`画中画失败：${(err as Error).message}`, "warning");
    }
  }

  useEffect(() => {
    const video = videoRef.current;
    if (!video) return;
    const onEnter = () => setInPip(true);
    const onLeave = () => setInPip(false);
    video.addEventListener("enterpictureinpicture", onEnter);
    video.addEventListener("leavepictureinpicture", onLeave);
    return () => {
      video.removeEventListener("enterpictureinpicture", onEnter);
      video.removeEventListener("leavepictureinpicture", onLeave);
    };
  }, []);

  // ---- 键盘快捷键（F 全屏 / M 静音 / D 弹幕 / 空格 暂停画面 / Esc 关弹幕条）----
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const el = e.target as HTMLElement | null;
      const typing = !!el && (el.tagName === "INPUT" || el.tagName === "TEXTAREA" || el.isContentEditable);
      if (typing) return;
      if (e.ctrlKey || e.metaKey || e.altKey) return;
      switch (e.key.toLowerCase()) {
        case "f":
          e.preventDefault();
          void toggleFullscreen();
          break;
        case "m":
          e.preventDefault();
          setMuted((prev) => !prev);
          break;
        case "d":
          e.preventDefault();
          if (fsUi) {
            if (dmBarOpen) closeDanmakuBar();
            else openDanmakuBar();
          } else {
            const input = document.querySelector<HTMLInputElement>(".danmaku-bar input");
            input?.focus();
          }
          break;
        case "p":
          e.preventDefault();
          void togglePip();
          break;
        case "+":
        case "=":
          e.preventDefault();
          zoomBy(1.25);
          break;
        case "-":
        case "_":
          e.preventDefault();
          zoomBy(0.8);
          break;
        case "0":
          e.preventDefault();
          resetZoom();
          break;
        case " ":
          e.preventDefault();
          {
            const v = videoRef.current;
            if (v) {
              if (v.paused) void v.play().catch(() => undefined);
              else v.pause();
            }
          }
          break;
        default:
          break;
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [fsUi, dmBarOpen, muted]);

  // ---- 录制 / 截图 / 文件 ----

  async function toggleRecord(): Promise<void> {
    const recorder = recRef.current;
    if (recorder.recording) {
      const blob = await recorder.stop();
      if (recTimerRef.current) clearInterval(recTimerRef.current);
      recTimerRef.current = null;
      const name = `linkcast-view-${new Date().toISOString().replace(/[:.]/g, "-")}.webm`;
      downloadBlob(blob, name);
      setRec({ recording: false, elapsed: 0, bytes: blob.size });
      toast(`录制已保存（${formatBytes(blob.size)}）`, "success");
      return;
    }
    const stream = videoRef.current?.srcObject as MediaStream | null;
    if (!stream || !hasVideo) {
      toast("暂无可录制的画面", "warning");
      return;
    }
    recorder.start(stream, { audio: true });
    setRec({ recording: true, elapsed: 0, bytes: 0 });
    recTimerRef.current = setInterval(() => {
      setRec((prev) => ({ ...prev, elapsed: recorder.elapsedMs, bytes: recorder.bytes }));
    }, 1000);
  }

  async function takeScreenshot(): Promise<void> {
    if (!videoRef.current) return;
    const blob = await screenshot(videoRef.current);
    if (!blob) {
      toast("截图失败：画面尚未就绪", "warning");
      return;
    }
    const name = `linkcast-${Date.now()}.png`;
    downloadBlob(blob, name);
    toast(`截图已保存 ${name}`, "success");
  }

  async function sendFile(file: File): Promise<void> {
    if (!fileUploadGranted) {
      toast("需要发送端（房主）允许上传文件后才能发送", "warning");
      return;
    }
    const link = linkRef.current;
    if (!link || !link.session.channelReady) {
      toast("通道未就绪", "warning");
      return;
    }
    try {
      await link.transfer.send(file);
      toast(`文件 ${file.name} 已发送`, "success");
    } catch (err) {
      toast(`发送失败：${(err as Error).message}`, "danger");
    } finally {
      setOutFileProg(null);
    }
  }

  /** 观看端确认接收/拒绝文件；只有接收后才开始传输 */
  function respondFileOffer(offer: IncomingFileOffer, accept: boolean): void {
    setFileOffers((prev) => prev.filter((o) => o.key !== offer.key));
    offer.ack(accept, accept ? undefined : "观看端拒绝接收");
    toast(accept ? `正在接收 ${offer.name}…` : `已拒绝 ${offer.name}`, accept ? "info" : "warning");
  }

  /** 接收完成后由用户点击保存；同时回传「已下载」状态给发送端 */
  function downloadReceivedFile(file: ReceivedFile): void {
    downloadBlob(file.blob, file.name);
    file.transfer.notifyDownloaded(file.fileId);
    setReceivedFiles((prev) => prev.map((f) => (f.key === file.key ? { ...f, downloaded: true } : f)));
    toast(
      isDesktopDownloads() ? `已保存 ${file.name}` : `已保存 ${file.name}（浏览器默认下载目录）`,
      "success",
    );
  }

  /** 接收到的文件：保存 / 打开 / 打开所在文件夹 */
  function receivedFileActions(file: ReceivedFile) {
    if (!file.downloaded) {
      return (
        <button type="button" className="btn btn-primary btn-sm" onClick={() => downloadReceivedFile(file)}>
          保存文件
        </button>
      );
    }
    return (
      <div className="file-list-actions">
        <span className="tag success">已下载</span>
        <button type="button" className="btn btn-sm" onClick={() => openDownloadedFile(file.blob, file.savedPath)}>
          打开文件
        </button>
        {file.savedPath && (
          <button type="button" className="btn btn-sm btn-ghost" onClick={() => revealDownloadedFile(file.savedPath!)}>
            打开所在文件夹
          </button>
        )}
      </div>
    );
  }

  const pendingFileOffer = fileOffers[0] ?? null;
  const undownloadedFiles = receivedFiles.filter((f) => !f.downloaded).length;

  useEffect(() => {
    if (!pendingFileOffer) return;
    const timer = setTimeout(() => {
      setFileOffers((prev) => prev.filter((o) => o.key !== pendingFileOffer.key));
      pendingFileOffer.ack(false, "等待超时");
      toast("文件接收请求已超时", "warning");
    }, 55_000);
    return () => clearTimeout(timer);
  }, [pendingFileOffer]);

  /** 离开房间前确认（全屏时误触右上角会直接退出观看） */
  async function requestHangup(): Promise<void> {
    const ok = await confirmDialog({
      title: "退出观看？",
      message: "将断开与发送端的连接，可凭房间码再次加入。",
      okText: "退出观看",
      danger: true,
    });
    if (ok) hangup();
  }

  /** 重连：重建信令与画面连接（画面卡住/黑屏时使用），会自动重新入房 */
  function refreshConnection(): void {
    teardownLink();
    setHasVideo(false);
    setJoining(true);
    const sig = signalRef.current;
    if (!sig) {
      toast("信令尚未就绪，请稍后重试", "warning");
      return;
    }
    sig.reconnectNow();
    toast("正在重新连接房间…", "info");
  }

  function hangup(): void {
    if (document.fullscreenElement === stageRef.current) void document.exitFullscreen().catch(() => undefined);
    if (recRef.current.recording) void recRef.current.stop();
    signalRef.current?.send("room.leave", { reason: "hangup" });
    teardownLink();
    setRoom(null);
    setHasVideo(false);
    location.hash = "/";
  }

  function diagItems(): DiagItem[] {
    return [
      { label: "信令", status: signalStatus === "open" ? "ok" : "fail", detail: signalStatus === "open" ? "已连接" : signalStatus },
      {
        label: "画面",
        status: hasVideo ? "ok" : "warn",
        detail: hasVideo ? `${sample?.codec ? sample.codec.toUpperCase() : "—"} · ${sample?.bitrateKbps ?? 0} kbps · ${sample?.fps ?? 0} fps` : waitingApproval ? "等待房主审批" : "未收到画面",
      },
      {
        label: "延迟",
        status: latencyMs <= 120 ? "ok" : latencyMs <= 300 ? "warn" : "fail",
        detail: latencyMs > 0 ? `端到端 ${latencyMs}ms（RTT ${sample?.rttMs ?? 0}ms，丢包 ${sample?.lossPct ?? 0}%）` : "测量中",
      },
      { label: "连接", status: connState.conn === "p2p" ? "ok" : connState.conn === "turn" ? "warn" : "idle", detail: connState.conn === "turn" ? "经加密中继（跨网计费）" : connState.conn === "p2p" ? "局域网直连（免费）" : connState.state },
    ];
  }

  // ---------- JSX ----------

  if (waitingApproval) {
    return (
      <div className="page-center">
        <div className="card" style={{ textAlign: "center" }}>
          <div className="card-title" style={{ justifyContent: "center" }}>
            <span className="spinner" /> 等待房主批准加入
          </div>
          <p className="caption">房间 {joinCode ?? "（扫码加入）"} · 房主审批后画面自动上屏</p>
          <button className="btn btn-sm" onClick={() => (location.hash = "/")}>
            返回首页
          </button>
        </div>
      </div>
    );
  }

  if (passwordReq) {
    return (
      <div className="page-center">
        <div className="card stack">
          <div className="card-title">该房间需要密码</div>
          <input
            type="password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            placeholder="请输入房间密码"
            onKeyDown={(e) => e.key === "Enter" && doJoin(password)}
            autoFocus
          />
          <button className="btn btn-primary" onClick={() => doJoin(password)}>
            加入
          </button>
          <button className="btn" onClick={() => (location.hash = "/")}>
            返回
          </button>
        </div>
      </div>
    );
  }

  return (
    <div className="stack">
      <div className="card">
        <div className="card-title">
          观看 {room ? `房间 ${room.roomCode}` : ""}
          <span className={`tag ${hasVideo ? "success" : "warning"}`}>{hasVideo ? "播放中" : joining ? "加入中…" : "等待画面"}</span>
          <span className="tag" title="页面构建版本（排障用）">{WEB_BUILD}</span>
          <span className="tag primary" title="软件版本">v{__APP_VERSION__}</span>
          {hasAudio ? (
            <span className={`tag ${muted ? "warning" : "success"}`}>
              {muted ? "有系统声音 · 点「开启声音」" : "🔊 系统声音播放中"}
            </span>
          ) : hasVideo ? (
            <span className="tag warning">发送端未共享声音</span>
          ) : null}
        </div>

        <div className="row viewer-actions">
          <button
            className="btn btn-sm"
            disabled={!hasAudio}
            title={hasAudio ? "开启/关闭系统声音" : "发送端未共享声音"}
            onClick={() => setMuted(!muted)}
          >
            {!hasAudio ? "🔇 无声音" : muted ? "🔊 开启声音" : "🔇 静音"}
          </button>
          <button className="btn btn-sm" onClick={() => void takeScreenshot()}>
            📷 截图
          </button>
          <button className="btn btn-sm" onClick={() => void toggleRecord()}>
            {rec.recording ? "■ 停止录制" : "● 录制"}
          </button>
          <button
            className="btn btn-sm"
            title="如果页面没有更新（热更新失效/旧缓存），点这里强制重新加载"
            onClick={() => window.location.reload()}
          >
            ⟳ 刷新页面
          </button>
          <button className={`btn btn-sm ${fsUi ? "btn-primary" : ""}`} onClick={() => void toggleFullscreen()}>
            {fsUi ? "✕ 退出全屏" : "⛶ 全屏"}
          </button>
          <button
            className="btn btn-sm"
            title="画中画：边看边做别的（快捷键 P）"
            onClick={() => void togglePip()}
          >
            ⧉ 画中画
          </button>
          <button
            className="btn btn-sm"
            title="查看收到的文件并保存下载"
            onClick={() => setFilePanelOpen(true)}
          >
            📁 文件{undownloadedFiles > 0 ? ` (${undownloadedFiles})` : ""}
          </button>
          <button
            className="btn btn-sm"
            title="重建信令与画面连接（画面卡住/黑屏时点我）"
            onClick={() => refreshConnection()}
          >
            ⟳ 重连
          </button>
          <span className="spacer" />
          <button className="btn btn-sm btn-danger" onClick={() => void requestHangup()}>
            挂断
          </button>
        </div>

        {fileProg && (
          <div className="file-incoming-progress">
            <div className="caption">
              正在接收 {fileProg.name} · <span className="num">{formatBytes(fileProg.sent)}</span> /{" "}
              <span className="num">{formatBytes(fileProg.total)}</span>
            </div>
            <div className="progress">
              <i style={{ width: `${fileProg.total ? (fileProg.sent / fileProg.total) * 100 : 0}%` }} />
            </div>
          </div>
        )}

        <div
          className={`viewer-stage ${pseudoFs ? "pseudo-fullscreen" : ""} ${zoom > 1.001 ? "zoomed" : ""} ${fsUi && !controlsVisible ? "controls-hidden" : ""}`}
          ref={stageRef}
          onPointerDown={onStagePointerDown}
          onPointerMove={onStagePointerMove}
          onPointerUp={onStagePointerUp}
          onPointerCancel={onStagePointerUp}
          onDoubleClick={(e) => {
            // 阻止浏览器把 <video> 双击当成原生视频全屏（那样页面按钮会被全屏图层盖住）
            e.preventDefault();
            e.stopPropagation();
            if (ctrlGranted) return;
            if (zoomRef.current > 1.001) {
              resetZoom();
              return;
            }
            if (!fsUi) {
              void toggleFullscreen();
              return;
            }
            applyView(2, 0, 0);
          }}
        >
          <CastCanvas
            ref={videoRef}
            fit={fit}
            hasVideo={hasVideo}
            capture={ctrlGranted}
            onCaptureRef={(el) => {
              canvasElRef.current = el;
            }}
            placeholder={joining ? "正在加入房间…" : "等待发送端画面（保持此页面打开）"}
            overlay={
              <StatsBar
                latencyMs={latencyMs}
                estimated={latencyEstimated}
                bitrateKbps={sample?.bitrateKbps ?? 0}
                fps={sample?.fps ?? 0}
                codec={sample?.codec ?? ""}
                conn={connState.conn}
                state={connState.state}
              />
            }
          />
          <DanmakuLayer
            items={danmakuItems}
            visible={danmakuOn && danmakuShow}
            fontSize={Number(dmSize) || 18}
            speed={dmSpeed}
          />

          {pausedBySender && (
            <div className="cast-paused">
              <span>⏸</span> 发送端已暂停共享
            </div>
          )}

          {/* 全屏快捷弹幕：小胶囊输入条，10 秒无操作自动收起 */}
          {dmBarOpen && (
            <div
              className="dm-quick"
              onPointerDown={(e) => e.stopPropagation()}
              onDoubleClick={(e) => e.stopPropagation()}
            >
              <input
                ref={dmInputRef}
                className="dm-quick-input"
                value={danmakuText}
                maxLength={200}
                placeholder={danmakuOn ? "发条弹幕，回车发送…" : "弹幕已关闭"}
                onChange={(e) => {
                  setDanmakuText(e.target.value);
                  resetDmIdle();
                }}
                onKeyDown={(e) => {
                  if (e.key === "Enter") {
                    e.preventDefault();
                    sendDanmaku();
                  } else if (e.key === "Escape") {
                    closeDanmakuBar();
                    showControls();
                  }
                }}
              />
              <button
                type="button"
                className="dm-quick-send"
                disabled={!danmakuOn || !danmakuText.trim()}
                onClick={() => sendDanmaku()}
              >
                发送
              </button>
              <button
                type="button"
                className="dm-quick-color"
                style={{ background: dmColor }}
                title="切换弹幕颜色"
                aria-label="切换弹幕颜色"
                onClick={() => {
                  cycleDanmakuColor();
                  resetDmIdle();
                }}
              />
              <button
                type="button"
                className="dm-quick-close"
                aria-label="关闭弹幕输入"
                onClick={() => {
                  closeDanmakuBar();
                  showControls();
                }}
              >
                ✕
              </button>
            </div>
          )}

          <div className={`stage-actions ${fsUi && !controlsVisible ? "is-hidden" : ""}`} onDoubleClick={(e) => e.stopPropagation()}>
            <button
              className="stage-btn"
              title="缩小（也可在画面上滚动滚轮）"
                  aria-label="缩小"
                  onClick={() => {
                    zoomBy(0.8);
                    showControls();
                  }}
                >
                  −
                </button>
                <button
                  className={`stage-btn zoom-pct ${zoom > 1.001 ? "active" : ""}`}
                  title="恢复原始大小（双击画面也可以）"
                  aria-label="恢复原始大小"
                  onClick={() => {
                    resetZoom();
                    showControls();
                  }}
                >
                  {Math.round(zoom * 100)}%
                </button>
                <button
                  className="stage-btn"
                  title="放大（也可在画面上滚动滚轮 / 双指捏合）"
                  aria-label="放大"
                  onClick={() => {
                    zoomBy(1.25);
                    showControls();
                  }}
                >
                  +
                </button>
                <button
                  className={`stage-btn zoom-pct ${fit !== "fit" ? "active" : ""}`}
                  title={
                    fit === "fill"
                      ? "当前：铺满（裁掉边缘，无黑边）· 点切换回等比"
                      : "当前：等比（完整画面，可能有黑边）· 点切换为铺满"
                  }
                  aria-label={fit === "fill" ? "切换为等比" : "切换为铺满"}
                  onClick={() => {
                    setFit(fit === "fill" ? "fit" : "fill");
                    showControls();
                  }}
                >
                  {fit === "fill" ? "铺满" : fit === "raw" ? "原始" : "等比"}
                </button>
                <button
                  className={`stage-btn ${dmBarOpen ? "active" : ""}`}
                  disabled={!danmakuOn}
                  title={danmakuOn ? (dmBarOpen ? "收起弹幕输入" : "发弹幕") : "房主已关闭弹幕"}
                  aria-label="发弹幕"
                  onClick={() => {
                    if (dmBarOpen) closeDanmakuBar();
                    else openDanmakuBar();
                    showControls();
                  }}
                >
                  💬
                </button>
                <button
                  className="stage-btn"
                  disabled={!hasAudio}
                  title={hasAudio ? (muted ? "开启声音" : "静音") : "发送端未共享声音"}
                  aria-label={hasAudio ? (muted ? "开启声音" : "静音") : "无声音"}
                  onClick={() => {
                    setMuted(!muted);
                    showControls();
                  }}
                >
                  {hasAudio ? (muted ? "🔇" : "🔊") : "🔇"}
                </button>
                <button
                  className="stage-btn"
                  title="截图"
                  aria-label="截图"
                  onClick={() => {
                    void takeScreenshot();
                    showControls();
                  }}
                >
                  📷
                </button>
                <button
                  className="stage-btn"
                  title={rec.recording ? "停止录制" : "开始录制"}
                  aria-label={rec.recording ? "停止录制" : "开始录制"}
                  onClick={() => {
                    void toggleRecord();
                    showControls();
                  }}
                >
                  {rec.recording ? "■" : "●"}
                </button>
                <button
                  className={`stage-btn ${orientation === "portrait" ? "active" : ""}`}
                  title="竖屏"
                  aria-label="竖屏"
                  onClick={() => void rotateTo("portrait")}
                >
                  竖
                </button>
                <button
                  className={`stage-btn ${orientation === "landscape" ? "active" : ""}`}
                  title="横屏"
                  aria-label="横屏"
                  onClick={() => void rotateTo("landscape")}
                >
                  横
                </button>
            <button
              className={`stage-btn ${inPip ? "active" : ""}`}
              title={inPip ? "退出画中画" : "画中画（边看边做别的）"}
              aria-label="画中画"
              onClick={() => {
                void togglePip();
                showControls();
              }}
            >
              ⧉
            </button>
            <button
              className={`stage-btn ${filePanelOpen ? "active" : ""}`}
              title="收到的文件（接收/保存下载）"
              aria-label="收到的文件"
              onClick={() => {
                setFilePanelOpen(true);
                showControls();
              }}
            >
              文件{undownloadedFiles > 0 ? ` ${undownloadedFiles}` : ""}
            </button>
            <button
              className="stage-btn"
              title={fsUi ? "退出全屏" : "全屏观看"}
              aria-label={fsUi ? "退出全屏" : "全屏观看"}
              onClick={() => void toggleFullscreen()}
            >
              {fsUi ? "✕" : "⛶"}
            </button>
          </div>
        </div>

        {(buffering || statusNotice) && (
          <div className="viewer-status" role="status" aria-live="polite">
            {buffering ? (
              <span className="tag warning">起播缓冲中…</span>
            ) : statusNotice ? (
              <span className={`tag ${statusNotice.kind === "warning" ? "warning" : "primary"}`}>
                {statusNotice.text}
              </span>
            ) : null}
          </div>
        )}

        <div className="row" style={{ marginTop: 10 }}>
          <span className="caption">画面适配</span>
          <button className={`btn btn-sm ${fit === "fit" ? "btn-primary" : ""}`} onClick={() => setFit("fit")}>
            等比
          </button>
          <button className={`btn btn-sm ${fit === "fill" ? "btn-primary" : ""}`} onClick={() => setFit("fill")}>
            铺满
          </button>
          <button className={`btn btn-sm ${fit === "raw" ? "btn-primary" : ""}`} onClick={() => setFit("raw")}>
            原始比例
          </button>
          <span className="caption" style={{ marginLeft: 12 }}>观看延迟</span>
          <select
            value={watchDelaySec}
            onChange={(e) => changeWatchDelay(e.target.value)}
            disabled={usageMode !== "watch"}
            title="观看模式下允许的延迟秒数；越大越抗卡顿，但画面越滞后"
            style={{ maxWidth: 90 }}
          >
            {Array.from({ length: 30 }, (_, i) => i + 1).map((s) => (
              <option key={s} value={s}>
                {s}s
              </option>
            ))}
          </select>
          <span className="caption" style={{ marginLeft: 12 }}>观看缓冲</span>
          <select
            value={bufferMode}
            onChange={(e) => changeBuffer(e.target.value)}
            title="缓冲越大越抗卡顿，但端到端延迟更高；缓冲不会提升画面清晰度"
            style={{ maxWidth: 150 }}
          >
            <option value="follow">自动（{usageMode === "watch" ? "观看优先" : "控制优先"}）</option>
            <option value="150">低延迟 150ms</option>
            <option value="400">流畅 400ms</option>
            <option value="600">很流畅 600ms</option>
            <option value="800">极稳 800ms</option>
            <option value="1500">稳定 1500ms</option>
            <option value="2500">公网稳定 2500ms</option>
          </select>
          <span className="caption num" title="当前实际生效的缓冲；自动模式会按抖动/丢包动态调整">
            {effectiveBufferMs}ms · {usageMode === "watch" ? "观看模式" : "控制模式"} ·{" "}
            {senderMode === "lan" ? "局域网" : "公网 C"}
          </span>
          <span
            className="caption num"
            title="接收端实测：抖动缓冲停留时间 / 网络抖动 / 累计冻结 / 丢包 / 平均解码耗时"
          >
            实测 视 {sample?.jitterBufferDelayMs ?? 0}ms / 音 {sample?.audioJitterBufferDelayMs ?? 0}ms · 抖动{" "}
            {sample?.jitterMs ?? 0}ms · 冻结 {sample?.freezeCount ?? 0} · 丢包 {sample?.lossPct ?? 0}% · 解码{" "}
            {sample?.decodeTimeMs ?? 0}ms
          </span>
          {bufferUnsupported && (
            <span className="tag danger" title="当前浏览器不支持 jitterBufferTarget/playoutDelayHint，观看模式的大缓冲无效">
              浏览器不支持大缓冲
            </span>
          )}
          {bufferCapped && (
            <span className="tag warning" title="浏览器原生 jitterBufferTarget 上限 4s；超过部分依赖 playoutDelayHint，实际值看“实测”">
              超过 4s 上限，实测为准
            </span>
          )}
          {senderMode === "wan" && (
            <span className="tag warning" title="公网 C 需要服务端 SFU/QUIC 通道；未配置时当前为大缓冲稳定回退">
              C 通道待配置
            </span>
          )}
          <span className="spacer" />
          {rec.recording && (
            <span className="tag success">
              ● 录制 <span className="num">{formatDuration(rec.elapsed)}</span> · <span className="num">{formatBytes(rec.bytes)}</span>
            </span>
          )}
        </div>

        <div className="row danmaku-bar">
          <button
            className={`btn btn-sm ${danmakuOn && danmakuShow ? "btn-primary" : ""}`}
            disabled={!danmakuOn}
            title={danmakuOn ? "显示/隐藏自己看到的弹幕" : "房主已关闭弹幕"}
            onClick={toggleDanmakuShow}
          >
            {!danmakuOn ? "房主已关闭弹幕" : danmakuShow ? "弹幕显示中" : "弹幕已隐藏"}
          </button>
          <button
            type="button"
            className={`btn btn-sm ${dmSettingsOpen ? "btn-primary" : ""}`}
            title="弹幕字号 / 速度 / 颜色"
            aria-expanded={dmSettingsOpen}
            onClick={() => setDmSettingsOpen((v) => !v)}
          >
            ⚙ 弹幕设置
          </button>
          <input
            type="text"
            value={danmakuText}
            onChange={(e) => setDanmakuText(e.target.value)}
            onKeyDown={(e) => e.key === "Enter" && sendDanmaku()}
            placeholder={danmakuOn ? "发条弹幕，房间里所有人都能看到…" : "弹幕已关闭"}
            disabled={!danmakuOn}
            maxLength={200}
            style={{ flex: 1, color: dmColor }}
          />
          <button className="btn btn-sm btn-primary" disabled={!danmakuOn || !danmakuText.trim()} onClick={sendDanmaku}>
            发送弹幕
          </button>
        </div>

        {dmSettingsOpen && (
          <div className="dm-settings">
            <div className="dm-settings-row">
              <span className="dm-settings-label">字号</span>
              {[
                { v: "14", t: "小" },
                { v: "18", t: "中" },
                { v: "22", t: "大" },
                { v: "28", t: "特大" },
              ].map((o) => (
                <button
                  key={o.v}
                  type="button"
                  className={`btn btn-sm ${dmSize === o.v ? "btn-primary" : ""}`}
                  onClick={() => setDmSize(o.v)}
                >
                  {o.t}
                </button>
              ))}
            </div>
            <div className="dm-settings-row">
              <span className="dm-settings-label">速度</span>
              {[
                { v: "slow", t: "慢" },
                { v: "normal", t: "正常" },
                { v: "fast", t: "快" },
              ].map((o) => (
                <button
                  key={o.v}
                  type="button"
                  className={`btn btn-sm ${dmSpeed === o.v ? "btn-primary" : ""}`}
                  onClick={() => setDmSpeedRaw(o.v)}
                >
                  {o.t}
                </button>
              ))}
            </div>
            <div className="dm-settings-row">
              <span className="dm-settings-label">颜色</span>
              {DANMAKU_COLORS.map((c) => (
                <button
                  key={c.value}
                  type="button"
                  className={`dm-color-dot ${dmColor === c.value ? "active" : ""}`}
                  style={{ background: c.value }}
                  title={c.label}
                  aria-label={`弹幕颜色 ${c.label}`}
                  onClick={() => setDmColor(c.value)}
                />
              ))}
              <span className="caption" style={{ marginLeft: 4 }}>
                颜色会跟着弹幕发给所有人
              </span>
            </div>
          </div>
        )}

        <hr className="sep" />
        <div className="row">
          {senderCaps?.control.canReceiveInput ? (
            ctrlGranted ? (
              <label className="row caption" style={{ gap: 6 }}>
                <input type="checkbox" checked={ctrlActive} onChange={(e) => setCtrlActive(e.target.checked)} />
                控制模式（在画布上点击/滚动/按键将回传；Web 端仅注入发送端页面）
              </label>
            ) : (
              <button className="btn btn-sm" disabled={ctrlRequested} onClick={requestControl}>
                {ctrlRequested ? "等待授权…" : "请求控制"}
              </button>
            )
          ) : (
            <span className="tag warning">发送端不支持被控（能力边界）</span>
          )}
          <span className="spacer" />
          <button type="button" className="btn btn-sm" onClick={() => setFilePanelOpen(true)}>
            📁 收到的文件{receivedFiles.length > 0 ? ` (${receivedFiles.length})` : ""}
          </button>
        </div>
      </div>

      <div className="card">
        <div className="card-title">
          文件传输
          {receivedFiles.length > 0 && (
            <span className={`tag ${undownloadedFiles > 0 ? "warning" : "success"}`}>
              {undownloadedFiles > 0 ? `${undownloadedFiles} 个待保存` : `${receivedFiles.length} 个已下载`}
            </span>
          )}
        </div>
        <div className="file-section">
          <div className="file-section-head">
            <div>
              <div className="file-section-title">发送文件给发送端</div>
              <div className="caption">拖拽或选择文件；发送端接收后会保存到它的下载目录。</div>
            </div>
          </div>
          {!fileUploadGranted ? (
            <div className="file-permission-banner">
              <div style={{ minWidth: 0 }}>
                <strong>需要房主授权</strong>
                <div className="caption">发送文件前，需要发送端（创建房间的人）允许你上传。</div>
              </div>
              <button
                type="button"
                className="btn btn-sm btn-primary"
                disabled={fileUploadRequested}
                onClick={requestFileUpload}
              >
                {fileUploadRequested ? "等待房主允许…" : "请求上传权限"}
              </button>
            </div>
          ) : (
            <div className="file-permission-banner granted">
              <span className="tag success">已获上传权限</span>
              <span className="caption">可以直接选择文件发送给发送端</span>
            </div>
          )}
          <div
            className={`file-drop ${recvDragOver && fileUploadGranted ? "drag" : ""} ${!fileUploadGranted ? "disabled" : ""}`}
            role="button"
            tabIndex={0}
            onClick={() => {
              if (fileUploadGranted) recvFileInputRef.current?.click();
              else requestFileUpload();
            }}
            onKeyDown={(e) => {
              if (e.key !== "Enter" && e.key !== " ") return;
              if (fileUploadGranted) recvFileInputRef.current?.click();
              else requestFileUpload();
            }}
            onDragOver={(e) => {
              if (!fileUploadGranted) return;
              e.preventDefault();
              setRecvDragOver(true);
            }}
            onDragLeave={() => setRecvDragOver(false)}
            onDrop={(e) => {
              e.preventDefault();
              setRecvDragOver(false);
              if (!fileUploadGranted) return;
              const f = e.dataTransfer.files?.[0];
              if (f) void sendFile(f);
            }}
          >
            <div className="file-drop-icon">↑</div>
            <div className="file-drop-text">
              <strong>选择文件</strong> <span>或拖到这里</span>
              <div className="caption">
                {fileUploadGranted ? "发送给当前发送端" : "需要房主允许上传文件"}
              </div>
            </div>
            <button
              type="button"
              className="btn btn-sm"
              disabled={!fileUploadGranted}
              onClick={(e) => {
                e.stopPropagation();
                if (fileUploadGranted) recvFileInputRef.current?.click();
                else requestFileUpload();
              }}
            >
              浏览…
            </button>
            <input
              ref={recvFileInputRef}
              className="file-input-hidden"
              type="file"
              disabled={!fileUploadGranted}
              onChange={(e) => {
                const f = e.target.files?.[0];
                if (f) void sendFile(f);
                e.target.value = "";
              }}
            />
          </div>
          {outFileProg && (
            <div className="file-out-progress">
              <div className="caption">
                正在发送 {outFileProg.name} · <span className="num">{formatBytes(outFileProg.sent)}</span> /{" "}
                <span className="num">{formatBytes(outFileProg.total)}</span>
              </div>
              <div className="progress">
                <i style={{ width: `${outFileProg.total ? (outFileProg.sent / outFileProg.total) * 100 : 0}%` }} />
              </div>
            </div>
          )}
          {receivedFiles.length > 0 && (
            <div className="file-received-strip">
              <div className="row" style={{ justifyContent: "space-between" }}>
                <span className="caption">收到的文件</span>
                <button type="button" className="btn btn-sm btn-ghost" onClick={() => setFilePanelOpen(true)}>
                  查看全部
                </button>
              </div>
              <div className="file-list">
                {receivedFiles.slice(0, 3).map((f) => (
                  <div className="file-list-item" key={f.key}>
                    <span className="file-item-icon small">FILE</span>
                    <div className="file-list-main">
                      <div className="file-list-name" title={f.name}>
                        {f.name}
                      </div>
                      <div className="caption">
                        {formatBytes(f.size)} · 来自 {f.fromName}
                        {f.downloaded
                          ? f.savedPath
                            ? ` · 已保存：${f.savedPath}`
                            : " · 已保存到浏览器默认下载目录"
                          : f.reminded
                            ? " · 对方提醒下载"
                            : ""}
                      </div>
                    </div>
                    {receivedFileActions(f)}
                  </div>
                ))}
              </div>
            </div>
          )}
        </div>
      </div>

      <div className="grid-2">
        <div className="card">
          <div className="card-title">同房间设备</div>
          <PeerList peers={others} selfId={selfId} />
        </div>
        <DiagPanel items={diagItems()} />
      </div>

      {pendingFileOffer && (
        <div className="modal-scrim" role="presentation">
          <div className="modal file-offer-modal" role="dialog" aria-modal="true" aria-label="收到文件">
            <div className="modal-title">收到文件</div>
            <div className="file-offer-card">
              <span className="file-item-icon">FILE</span>
              <div className="file-offer-info">
                <strong title={pendingFileOffer.name}>{pendingFileOffer.name}</strong>
                <div className="caption">
                  {formatBytes(pendingFileOffer.size)} · 来自 {pendingFileOffer.fromName}
                </div>
              </div>
            </div>
            <div className="modal-body">
              接收后文件会先保存在本页，需要你点「保存文件」才会下载到电脑。
              {fileOffers.length > 1 ? ` 还有 ${fileOffers.length - 1} 个文件请求排队中。` : ""}
            </div>
            <div className="modal-actions">
              <button type="button" className="btn" onClick={() => respondFileOffer(pendingFileOffer, false)}>
                拒绝
              </button>
              <button
                type="button"
                className="btn btn-primary"
                autoFocus
                onClick={() => respondFileOffer(pendingFileOffer, true)}
              >
                接收
              </button>
            </div>
          </div>
        </div>
      )}

      {filePanelOpen && (
        <div className="modal-scrim" role="presentation" onClick={() => setFilePanelOpen(false)}>
          <div
            className="modal file-panel-modal"
            role="dialog"
            aria-modal="true"
            aria-label="收到的文件"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="modal-title">
              收到的文件
              <span className="tag" style={{ marginLeft: 8 }}>
                {receivedFiles.length}
              </span>
            </div>
            {receivedFiles.length === 0 ? (
              <div className="modal-body">还没有收到文件。发送端选择文件并向你发送后，会在这里出现。</div>
            ) : (
              <div className="file-list">
                {receivedFiles.map((f) => (
                  <div className="file-list-item" key={f.key}>
                    <span className="file-item-icon small">FILE</span>
                    <div className="file-list-main">
                      <div className="file-list-name" title={f.name}>
                        {f.name}
                      </div>
                      <div className="caption">
                        {formatBytes(f.size)} · 来自 {f.fromName}
                        {f.downloaded
                          ? f.savedPath
                            ? ` · 已保存：${f.savedPath}`
                            : " · 已保存到浏览器默认下载目录"
                          : f.reminded
                            ? " · 对方提醒下载"
                            : ""}
                      </div>
                    </div>
                    {receivedFileActions(f)}
                  </div>
                ))}
              </div>
            )}
            {receivedFiles.some((f) => f.downloaded && !f.savedPath) && !isDesktopDownloads() && (
              <div className="caption" style={{ marginTop: 8 }}>
                浏览器会保存到默认下载目录；在下载记录里点「在文件夹中显示」即可找到文件。
              </div>
            )}
            <div className="modal-actions">
              <button type="button" className="btn" onClick={() => setFilePanelOpen(false)}>
                关闭
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
