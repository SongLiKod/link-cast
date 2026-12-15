# LinkCast（联投）· 跨端投屏

浏览器打开即用的跨端投屏：**局域网免费、全方向、低延迟、无广告、无水印**。

本仓库为 LinkCast 主仓库 `link-cast`，当前已实现 **MVP 全栈链路**（协议层 + 信令服务 + Web 收发端，含录制、截图、文件互传与控制通道）。

> 详细设计见 [docs/LinkCast开发文档.md](docs/LinkCast开发文档.md) 与 [docs/LinkCast投屏软件产品需求与设计规范.docx](docs/LinkCast投屏软件产品需求与设计规范.docx)。

## 仓库结构

```
link-cast/
├── packages/protocol/     协议层（唯一事实源）：信令消息、能力声明、数据通道帧
├── signaling-server/      信令与房间服务（Node + WebSocket，内存态）
├── web/                   Web 端：发送页 + 接收页（Vite + React + TypeScript）
├── android/               Android 发送端：Kotlin + WebRTC + MediaProjection（v0.2.0）
├── docs/                  PRD、开发文档
└── .github/workflows/     CI（typecheck / test / build）
```

## 一键启动（普通用户无需 Node / 无需手动启动服务）

现在普通用户只需要安装客户端，「信令服务 + 网页/接收页」已经内置在客户端里：

- **Windows 桌面端**：安装/运行 `LinkCast-Setup-<version>.exe` 或便携版即可。Electron 自带 Node 运行时，
  内置信令（`:8787`）与网页服务（默认 `:8790`），启动客户端就是一键启动全部服务；不再需要安装 Node、
  也不用运行 `linkcast-startup.bat`。
- **Android App**：首页新增「本机服务（一键启动 · 零依赖）」按钮。点击后手机 App 内置的 Kotlin 信令服务
  + 内嵌 Web 接收页会直接启动在 `:8787`，并自动把「电脑地址」填为 `127.0.0.1`、生成
  `http://<手机局域网IP>:8787` 的接收链接/二维码。其他设备用浏览器打开该地址，或在 App 里填
  `<手机IP>` 即可加入，**不需要电脑先开服务**。
- 两端仍会自动发现局域网内正在运行服务的设备（UDP `8789` 广播同时包含 `webPort/webScheme`）。

> 说明：`linkcast-startup.bat` 和 `npm run dev:server/dev:web` 现在仅用于开发调试；打包后的桌面端/Android
> 客户端不依赖 Node 环境。

### 方案建议（按场景选）

| 场景 | 推荐方案 | 说明 |
| --- | --- | --- |
| 家里/公司同一 Wi-Fi，离线可用 | **已内置到 App 的本机服务**（桌面 Electron 内置 / Android 一键本机服务） | 零依赖、零配置，数据不出局域网；手机也能当服务端 |
| 跨网络投屏、不想让用户开服务 | **云端统一部署信令服务 + TURN**（推荐生产形态） | 一台低配 VPS 部署 `signaling-server`（wss TLS）+ coturn，客户端内置默认服务器地址；用户只装 App，不感知服务 |
| 只有网页端、想给电脑双击运行 | 桌面端 Electron 或打包成单文件服务端（Node SEA / pkg） | Electron 已自带运行时；单文件服务端适合无界面 NAS/服务器 |

云端方案部署后，Web 端可通过 `VITE_SIGNALING_URL=wss://你的域名` 构建，Android/桌面端在「服务器/电脑地址」填入
域名或 `wss://你的域名` 即可；跨网中继配置见 [`deploy/turn/README.md`](deploy/turn/README.md)。

## 快速开始（开发调试）

要求 Node.js ≥ 20。

```bash
npm install          # 安装全部工作区依赖
npm run dev:server   # 信令服务 → ws://127.0.0.1:8787
npm run dev:web      # Web 端   → https://127.0.0.1:5173（自签名证书）
```

> **屏幕采集必须使用 HTTPS**：`getDisplayMedia` 只在安全上下文可用，用 `http://局域网IP:5173` 打开时浏览器不会暴露 `navigator.mediaDevices`，页面会提示改用 https。
> 首次打开 https 会提示证书不受信任，选择「高级 → 继续访问」即可（自签名证书，仅开发用）。
> 仅在 localhost 调试时可 `LINKCAST_HTTPS=0 npm run dev:web` 关闭 HTTPS；开发环境的信令走 Vite 同源代理 `/signal`，避免 HTTPS 页面直连 `ws://` 被混合内容拦截。

浏览器验证（本机开两个标签页）：

1. 标签页 A 打开 `https://localhost:5173/#/send`，点「开始投屏」选择屏幕/窗口 → 得到 6 位房间码与二维码。
2. 标签页 B 打开 `https://localhost:5173/#/join?code=房间码`（或扫二维码）→ 画面即上屏。
3. B 侧可：全屏观看（按钮或双击画面，Esc 退出；全屏 5 秒无操作自动隐藏按钮，点击屏幕重新显示；支持手动横/竖屏）、调整等比/铺满、看延迟码率帧率、录制、截图、请求控制、发送文件；A 侧可：授权/拒绝控制、踢除设备、录制本地、切画质档位。

> **房间号与弹幕**：创建房间时可手动输入 6 位房间号（留空自动生成，重复会提示占用）；房主可在房间内开关弹幕，观看端可发送弹幕，也可以只关闭自己看到的弹幕。Android 发送端/观看端同样支持自定义房间号和弹幕。

> **声音**：浏览器共享弹窗里要勾选「分享系统音频」（共享整个屏幕）或「分享标签页音频」（共享标签页），窗口共享通常没有声音；发送端会显示「🔊 含系统声音 / 🔇 无声音」。
> 观看端默认静音以绕过自动播放限制，画面右上出现「有系统声音 · 点「开启声音」」时点一下即可出声；若显示「发送端未共享声音」，需发送端重新共享并勾选音频。

常用命令：

```bash
npm run typecheck     # 全工作区 TypeScript 检查
npm test              # 协议/信令/传输 共 36 个测试
npm run build         # Web 生产构建（dist/）
npm run desktop:build # Windows 安装包 + 便携版 → release/*.exe
npm run desktop:start # 本机启动 Electron 桌面端（先构建 Web）
npm run dev:server     # 信令服务（tsx watch 热重载）
```

### Windows 桌面端（`desktop/`）

- **一键启动、零 Node 依赖**：`server.ts` 由 esbuild 打进 `signal.cjs`，随 Electron 安装包分发；Electron 自带 Node 运行时。
- Electron 窗口加载打包进应用的 Web UI（`http://localhost:<固定8790，占用时随机端口>`，属于安全上下文，屏幕采集可用）。
- 内置信令服务，固定监听 `:8787`；启动失败（端口被占用）会弹窗提示；UDP 发现会广播实际网页端口与 `http` 协议。
- 屏幕共享自动选择主屏，并带回环系统声音（Windows）。
- 二维码/接收链接自动替换为 `http://<局域网IP>:<Web端口>`，手机浏览器可直接打开观看（观看端不需要 HTTPS）。
- 若手机打不开接收链接，请在 Windows 防火墙中允许 LinkCast 的专用/专用网络入站。

### Android（`android/`）

```bash
# 需要 Android SDK（local.properties 里 sdk.dir 指向 SDK 路径）
# 首次需先生成 Web 接收页产物（会内嵌进 APK）
npm run build
gradle -p android assembleDebug     # 调试包 → android/app/build/outputs/apk/debug/
gradle -p android assembleRelease   # 发布包（沿用 debug 签名，可直接安装）
```

同时具备发送端与观看端两种模式：

- **一键本机服务（无需电脑）**：首页「本机服务（一键启动 · 零依赖）」启动内置 Kotlin 信令 + 静态接收页（单端口 `:8787` 同时处理 HTTP 与 WebSocket），自动写入本机地址；APK 构建时会把 `web/dist` 打包进 `assets/www`。可在「投屏设置/首页」随时停止。
- **发送**：填电脑局域网 IP（或使用本机服务自动填入的 `127.0.0.1`）→ 「开始投屏」授权屏幕采集 → 展示房间码/二维码。
- **观看**：首页「加入观看」支持三种方式：
  - 输入 6 位房间码（用上方「电脑地址」作为信令主机）
  - 粘贴接收页链接（`https://<电脑地址>:5173/#/join?code=xxxxxx`）
  - 点「扫描二维码」扫发送端的接收页二维码（`#/j/<qrToken>`）
  加入后全屏播放画面与远端声音，支持静音、密码房补密码、审批房等待批准；同一台手机不能同时发送和观看。全屏时点右下角「💬」会弹出居中的快捷弹幕输入条（10 秒无操作自动收起，不挡画面）；观看页还有「🔄 刷新 / ⟳ 重连」：卡帧/黑屏/从后台切回后画面不动时，点一下会重挂渲染管线并请求发送端重建会话、强制重出关键帧。
- **投屏设置页（与 Web/Windows 对齐）**：首页「投屏设置」进入真正的设置页，可调 **画质档位**（自动 1080p / 流畅 720p / 高清 1080p / 超清 1440p）、**帧率**（30/60）、**视频编码**（自动 / H.264 / VP8）、**传输方式**（自动直连 / 仅中继）、**系统声音**、**悬浮提示**、**观看内核**（原生 / 网页兼容），以及电池白名单/悬浮窗/系统设置入口。首页会显示当前参数摘要。
- **网页内核观看（🌐）**：观看页右上角「🌐」用 WebView 打开 Web 接收页（`https://<电脑地址>:5173/#/join?code=…`），走 Chrome 的 WebRTC 实现；自带沉浸式全屏、支持网页 HTML5 全屏，右上角「⛶」可把 video 直接铺满整屏。原生内核 10 秒没画面会弹窗询问是否切换。
- **观看端体验**：全屏时右下角「💬」弹出居中快捷弹幕条（10 秒无操作自动收起）；支持**画中画（PiP）**边看边做别的；快捷键 `F` 全屏 / `M` 静音 / `D` 弹幕 / `P` 画中画 / `空格` 暂停 / `Esc` 关闭弹幕条。
- **发送端暂停共享**：暂停后画面冻结但房间与连接保留，观看端显示「发送端已暂停共享」，恢复即继续，适合临时切到私密内容。
- **画质自动降档**：连续 3 秒检测到编码 CPU 受限时，自动从 1080p 降到流畅 720p 并提示，避免越播越卡。
- **局域网自动发现（免输 IP）**：信令服务每 2 秒在 `udp/8789` 广播一次（也支持手机主动探测即时回包）；安卓发送端首页会列出「附近的电脑」，点一下自动填入电脑地址与接收页地址。
- **安卓截图 / 录制**：发送端「📷 截图」把当前采集帧存到相册 `Pictures/LinkCast`；「● 录制」用采集轨 + MediaCodec 直接录 MP4 到 `Movies/LinkCast`（仅画面，不重新申请投屏权限）；观看端左上「📷」保存当前观看画面（PixelCopy）。
- **密码房 / 审批房（安卓）**：首页「准入方式」可选 开放 / 密码保护 / 需要我审批，审批房有人申请时弹窗允许/拒绝；点「观看端 N」可查看列表并移出设备。
- **跨网络投屏（TURN）**：见 [`deploy/turn/README.md`](deploy/turn/README.md)，部署 coturn 后把 `TURN_URL` / `TURN_SECRET` 配给信令服务即可，客户端无需改。
- **切页面不断投屏**：Web 发送页常驻，切到首页/观看页只隐藏不卸载，采集流与房间都会保留；首页显示「● 正在投屏 · 房间 xxxxxx」和「返回投屏页」。
- **首页可访问地址**：首页会列出本机所有可访问地址（多个 IPv4、IPv6、`.local` 主机名），每行可一键复制；信令服务默认监听 `::`（同时支持 IPv4/IPv6），并提供 `GET /net` 返回地址清单。三端（Web / Windows / Android）都会展示。
- **画质提升（投电视/大屏更清晰）**：① 采集改用**物理分辨率**（`getRealMetrics`），不再"先降采样再被大屏放大"；② 档位码率大幅提高：自动=原生 ≤2560/12 Mbps、高清=1080p/12 Mbps、超清=4K/25 Mbps；③ 编码码率下限提到 0.8–3 Mbps、`screencastMinBitrate` 提到 800 kbps，避免带宽一抖就被压糊；④ Web 端 `contentHint` 默认 `detail`（屏幕内容优先清晰）；⑤ 发送端日志会打印 `编码输出：WxH@kbps（采集 WxH）`，码率偏低时直接提示换档/换 5GHz。
- **流畅度优化**：① 采集预览的灰度自检只在预览可见时运行（之前后台也在每秒做一次 1080p GPU 回读，会周期性卡顿）；② 把高刷屏 90/120Hz 的采集源压到设定帧率；③ 每个观看端的视频 sender 设置 `maxFramerate`、`maxBitrate`、`MAINTAIN_FRAMERATE`（带宽不足时优先保帧率）；④ 日志打印 `qualityLimitationReason`（cpu / bandwidth）直接说明卡在哪。
- **观看端稳定播放**：渲染器与解码器共用进程内唯一的 EGL 上下文（不会因为退出/重进用到已释放上下文而黑屏）；退到后台或切到其他应用不会结束观看（返回时自动补挂渲染并立即恢复画面）；窗口背景为纯黑，Surface 重建不闪白；连接成功但拿不到可解码帧时自动自愈：**收到了 RTP 却解不出帧 → 自动改用 VP8 重新协商**（H.264 硬解不兼容的机型），连 RTP 都没收到 → 请求发送端重建会话重新出关键帧。顶部状态栏会显示当前编解码（如 `H264 · 1920×1080 · 2.1 Mbps · 30 fps`）。
- **后台稳定性**：投屏使用 `mediaProjection` 前台服务 + WakeLock + `START_STICKY`，并在开始投屏时引导开启悬浮提示权限与电池优化白名单；从最近任务划掉 App 不会停止服务。
- **全屏/旋转不断流（关键修复）**：`stream-webrtc-android` 的 `ScreenCapturerAndroid.changeCaptureFormat()` 内部是 `virtualDisplay.release()` + 重新 `createVirtualDisplay()`；Android 14+ 一个 MediaProjection 只能创建一个虚拟显示器，旧的已释放、新的建不起来 → **采集彻底停掉，观看端停在最后一帧（通常正是全屏切换那帧黑屏）**。现在改为反射取内部 `VirtualDisplay`，用 `VirtualDisplay.resize()` 原地改分辨率，不释放不重建；调整失败也保持原分辨率，绝不断流。
- **采集预览**：投屏后首页房间卡里有「采集预览」，显示的就是编码进视频流的画面（每秒一帧、带平均亮度）；亮度持续接近全黑时顶部横幅会变成「⚠ 采集画面几乎全黑（观看端也看不到）」，用于区分"采集端就黑"与"传输/渲染问题"。
- **网页内核观看（兜底，🌐）**：观看页右上角「🌐」会用 WebView 加载 Web 接收页（`https://<电脑地址>:5173/#/join?code=…`），走的是 **Chrome 的 WebRTC 实现**——和电脑网页端完全同一条解码/渲染路径。原生观看端在个别机型上解不出画面时，用这条路绕开原生解码器。
- **本机悬浮提示**：三档样式，可在「后台运行与悬浮提示设置」里切换 —— **关闭（默认）**：观看端完全没有遮挡；**小圆点**：14dp 绿点，观看端一个小黑点；**文字条**：`● 正在共享屏幕`，观看端一块黑色遮挡。原因：MediaProjection 会采集整个屏幕，唯一能把悬浮窗从录制里剔除的 API 是 `FLAG_SECURE`，被剔除的区域在观看端必然是黑色，**无法既本机可见又完全不影响画面**。关闭后可在通知栏和首页横幅确认投屏状态。窗口若被系统/目标应用移除，投屏期间每秒自检会自动补回来。
- 在首页「后台运行与悬浮提示设置」可随时检查/开启悬浮窗权限、忽略电池优化和应用系统设置；小米/华为/OPPO 等还需在系统设置中允许自启动/后台运行。

联调步骤：手机与电脑同一 Wi-Fi → 电脑跑 `npm run dev:server` + `npm run dev:web` → 手机安装 APK（`dist/LinkCast-<version>.apk`，版本号以 `dist/` 最新文件为准），填写电脑局域网 IP，点「开始投屏」→ 电脑浏览器打开接收页输入 6 位房间码（或扫手机上的二维码）→ 画面上屏。也可以反向：电脑发送 + 手机 App 用房间码/链接/扫码加入观看。接收页地址默认 `https://<电脑地址>:5173`（自签名证书需在浏览器中确认一次），可在首页「接收页地址」栏改成自己的端口/域名（留空即默认）；需要声音时勾选「转发系统声音」，需要被控时点「被控注入」去系统设置开启无障碍服务。

Windows/网页端连接另一台电脑：点右上角「服务器」，信令服务器填那台电脑的 `IP:8787`（如 `192.168.1.50:8787` 或 `ws://192.168.1.50:8787`），接收页地址可选填 `http://192.168.1.50:<网页端口>`；保存后加入房间和开始投屏都会连到该服务器。留空 = 自动连接本机。

### 发布（GitHub Actions）

`.github/workflows/build.yml` 会在 push/PR 时构建并测试 Web 与 Android APK；推送 `v*` tag 或手动运行 `Build & Release` 时自动创建 Release：

- `LinkCast-<version>.apk`（release）、`LinkCast-<version>-debug.apk`
- `LinkCast-Setup-<version>.exe`（Windows 安装包）、`LinkCast-<version>-portable.exe`
- `LinkCast-web-<version>.zip`（`web/dist` 静态产物）
- `SHA256SUMS.txt`

手动触发时可填 `version`（如 `v0.3.0`），留空则只构建并上传 artifact、不创建 Release；带 `-` 的版本（如 `v0.3.0-beta.1`）自动标记为 pre-release。Android release 目前沿用 debug 签名（可直接安装测试），配置正式签名后可直接替换。

服务端环境变量（`signaling-server`）：

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `PORT` / `HOST` | `8787` / `0.0.0.0` | 监听地址 |
| `ROOM_TTL_MS` | 7200000 | 房间有效期（2h） |
| `TURN_URL` / `TURN_SECRET` | 空 | coturn 地址与 static-auth-secret（未配置时 `relay.assign` 返回 5001） |
| `RELAY_REQUIRES_ENTITLEMENT` | `0` | 置 1 时校验跨网中继权益（PRD 付费入口） |
| `RELAY_FREE_QUOTA_BYTES` | `0` | 免费额度 |
| `LOG_LEVEL` | `info` | debug/info/warn/error |

Web 端可用 `VITE_SIGNALING_URL=ws://host:8787` 指定信令地址（默认取当前主机 `:8787`）。

## 已实现功能（对应开发文档 FR 编号）

| 编号 | 功能 | 状态 |
| --- | --- | --- |
| FR-DC-03/04 | 扫码配对、链接与 6 位房间码、二维码加入 | ✅ |
| FR-DC-05/08 | 跨网连接入口（信令 + TURN 凭证签发）、断线退避重连与 ICE restart | ✅（需配置 TURN 实测） |
| FR-DC-06 | 配对确认（开放/密码/审批三种准入、踢除） | ✅ |
| FR-MODE-01/02 | 整屏/窗口/标签页投屏（浏览器采集） | ✅ |
| FR-AV-01/02/07 | 画质档位（720p/1080p 免费、4K/120 进阶）、码率帧率、延迟/码率/帧率实时显示 | ✅ |
| FR-AV-04/05/06 | 系统声音转发、静音、等比/铺满/原始比例适配 | ✅ |
| FR-CTRL-01/05 | 控制通道（请求/授权/收回、seq 防重放）、iOS 类能力边界标注 | ✅（Web 端页面级注入；Android 端系统级注入见 FR-NATIVE-03） |
| FR-CTRL-03 | 文件互传（分片、sha256 校验、进度、背压） | ✅（Web↔Web、Web→Android 均可） |
| FR-REC-01/02/03 | 本地录制（webm 含音频）、PNG 截图、时长与大小显示 | ✅ |
| FR-MULTI-04 | 设备列表（在线、角色、控制能力、连接方式） | ✅ |
| FR-SEC-02/03 | SRTP/DTLS 加密、房间有效期/密码/审批、连接与断开日志 | ✅ |
| FR-WEB-01/02/05 | 免安装接收页、浏览器发送、房间页信息与诊断面板 | ✅ |
| FR-WEB-03/04 | 手机网页引导安装 App、电视能力探测提示 | ✅ 文案级 |
| NFR-USAB-01/02 | 三步连接引导、一键诊断（信令/采集/连接/延迟） | ✅ |
| — | 设计规范落地：浅/深色主题、语义色、字体层级、长辈模式、纯黑画布 | ✅ |
| FR-NATIVE-02 | **Android 发送端**（`android/`）：MediaProjection 整屏采集 + 硬编、前台服务常驻、房间码/二维码分享、断线重连与重入房、控制请求授权、实时码率/帧率/RTT | ✅ v0.2.0 |
| FR-AV-05 | Android 横竖屏/分屏切换自适应采集分辨率 | ✅ v0.1.1 |
| FR-DC-01/07 | mDNS/SSDP 局域网发现、USB 有线 | ⬜ 待原生端 |
| FR-NATIVE-* | 桌面 / iOS / TV 客户端 | ⬜ 待原生端 |
| FR-NATIVE-03 | Android 被控（无障碍服务注入）、系统声音转发、文件接收 | ✅ v0.2.0（能力边界见下） |
| FR-MULTI-02/03 | 多路同屏布局、会议模式 | ⬜ 协议已预留（maxPeers/审批） |

## 关键设计约束

- **协议层单一事实源**：所有信令/能力/数据通道帧定义在 `packages/protocol`，服务端与 Web 端共用；新增消息先改协议再实现。
- **免费边界**：局域网直连链路上没有权益校验点；权益只作用于 `relay.assign`（跨网中继）与进阶画质档位。
- **服务端不落媒体**：信令只转发 SDP/ICE/控制元数据，媒体走 P2P（SRTP），中继仅加密转发。
- **隐私**：录制落本地设备不经云端；控制注入默认关闭且可随时收回；日志不打印媒体/剪贴板/密码内容。

## 已知边界（MVP）

- Web 端反向控制只能注入**发送端页面**（浏览器无法注入系统输入），系统级注入由 Android/桌面原生端实现。
- 手机浏览器不能采集整屏（系统限制），页面引导安装 App。
- 信令服务当前为**内存态**（单节点）；多节点需要按开发文档 §10.1 引入 Redis 路由。
- 未配置 `TURN_URL` 时跨网中继不可用（返回 5001），局域网直连不受影响。
- 录制输出 webm（浏览器限制），原生端提供 MP4/MKV。

**Android 端 v0.2.0 能力边界（能力声明与界面均明示）：**

- **系统声音转发**：已接入 `AudioPlaybackCapture`（Android 10+，勾选"转发系统声音"并授予麦克风权限）。
  库未提供注入点，实现是在录音线程进读循环前把 WebRTC 自建的麦克风 `AudioRecord` 换成回放捕获实例
  （见 `SystemAudioCapture.kt` 注释）；换流失败则保持静音，不会把麦克风内容推给对端。
  `capture.audioSystem` 按「勾选 && Android 10+ && 已授权」求值，建房时一次性下发。
- **被控注入**：需在系统设置手动开启无障碍服务（首页"被控注入"按钮直达）。
  - 点击 / 拖拽 / 滚轮 → `dispatchGesture` 注入；拖拽为「抬起后一次性回放」，有 ≤800ms 延迟
  - `Esc` → 返回、`Home` → 主页（`performGlobalAction`）
  - **其余按键不支持**：Android 不向第三方开放全局按键注入（需 `INJECT_EVENTS` 系统签名权限），收到即记录日志
  - **粘贴** → 对焦点可编辑节点 `ACTION_SET_TEXT`（追加到末尾，精确落点需输入法），焦点不在输入框则记录失败
  - 无障碍服务未开启时不授权控制请求，对话框提供"去开启"入口；能力在建房时一次性下发，中途开启需下次会话生效
- **文件接收**：`meta → meta_ack(ok) → 分片 → done`，校验分片数/大小/sha256 后写入「下载」
  （Android 10+ 走 MediaStore；更老版本回退公共目录 / 应用私有目录），任一环节失败都回 `abort`，不静默挂起。
  单文件上限 2GB；分片 `FILE_CHUNK_SIZE = 64KB − 512B`（给二进制帧头留余量，整帧 ≤ SCTP `max-message-size` 65536）。
- **仅整屏采集**（`screen=true, window=false, tab=false`）：`MediaProjection` 不提供窗口/标签页粒度，
  属平台能力而非未实现；采集长边封顶 1920。
- **接收页链接可配置**：首页新增可选输入框，留空时仍为 `https://<电脑地址>:5173`（`npm run dev:web` 默认端口，自签名证书），
  换端口/换域名时直接填基址即可，6 位房间码入口不受影响。

## 测试

```bash
npm test
```

- `packages/protocol`：信封校验、能力协商、控制序号、文件分片编解码与帧尺寸上限、免费档约束（12 项）
- `signaling-server`：创建/加入/审批/密码/踢除/限流/RTC 转发/中继签发/健康检查/Android 契约（18 项，真实 WebSocket）
- `web`：文件传输往返与进度、控制收件箱防重放（6 项）

## 版本号

软件版本号统一由仓库根目录的 `version.properties` 管理：

```properties
version=<当前版本号>
```

升级版本时只需修改这一处。Android、Web、Windows 安装包在构建时会读取它；Windows 端执行 `npm run desktop:build` 会自动同步 `desktop/package.json` 与 `package-lock.json`。

## Android 正式签名（GitHub Actions）

仓库 `Settings → Secrets and variables → Actions` 添加以下 secrets：

| Secret | 内容 |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | `.jks` keystore 的 Base64 内容 |
| `ANDROID_KEYSTORE_PASSWORD` | keystore 密码 |
| `ANDROID_KEY_ALIAS` | key alias |
| `ANDROID_KEY_PASSWORD` | key 密码 |

生成 keystore：

```bash
keytool -genkeypair -v -keystore linkcast-release.jks -alias linkcast -keyalg RSA -keysize 2048 -validity 10000
```

Windows PowerShell 转 Base64：

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("linkcast-release.jks"))
```

CI 会还原 `android/app/linkcast-release.jks`，release APK 自动使用正式签名；未配置时仍使用 debug 签名。**从 debug 签名切换到正式签名后，旧安装包需要先卸载一次**（签名不同，Android 不允许覆盖安装）。

## 软件免责声明

本软件为个人兴趣爱好开发产物，仅供个人学习、娱乐、非商业性质免费使用。

本人对本软件享有全部合法知识产权，**未经作者本人书面许可，任何单位及个人不得对本软件进行二次开发、修改、复刻、衍生创作，不得将本软件及相关资源用于商业盈利、引流变现、付费售卖等一切牟利行为**，严禁任何违规商用、二次开发及非法传播行为。

本软件无任何商业用途及商业服务属性，使用者在使用本软件的过程中，需自觉遵守当地法律法规及网络使用规范。因违规使用、私自篡改软件内容、非法商用、不当操作软件所造成的一切直接或间接损失、法律责任、纠纷风险等，均由使用者本人自行承担，软件作者不承担任何连带法律责任与相关后果。

凡下载、安装、使用本软件，即代表本人已完整阅读、理解并自愿接受本声明全部条款。
