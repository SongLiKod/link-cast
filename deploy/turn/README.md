# LinkCast TURN 中继（跨网络投屏）

同一局域网内是 P2P 直连，**不需要** TURN。  
当发送端和观看端不在同一网络（例如手机 4G、公司网络、双层 NAT）时，需要一台带公网 IP 的机器跑 coturn。

## 1. 部署 coturn

任选一种：

### Docker（推荐）

```bash
cd deploy/turn
# 修改 turnserver.conf 里的 static-auth-secret 和 realm
docker compose up -d
```

需要放行端口：
- `3478/tcp` + `3478/udp`（STUN/TURN）
- `49160-49200/udp`（中继端口段）

### 直接安装

```bash
sudo apt install coturn
sudo cp deploy/turn/turnserver.conf /etc/turnserver.conf
sudo systemctl enable --now coturn
```

## 2. 配置信令服务

让信令服务知道 TURN 地址与共享密钥（与 `turnserver.conf` 的 `static-auth-secret` 一致）：

```bash
# Linux / macOS
TURN_URL=turn:turn.example.com:3478 \
TURN_SECRET=请改成随机长字符串 \
npm run start -w signaling-server
```

```powershell
# Windows PowerShell
$env:TURN_URL="turn:turn.example.com:3478"
$env:TURN_SECRET="请改成随机长字符串"
npm run start -w signaling-server
```

配置好后，客户端在 ICE 失败时会自动请求 `relay.assign`，信令服务用 HMAC 临时凭证下发 TURN 账号（默认有效期 600 秒）。

## 3. 客户端使用

- **Web / Windows 发送端**：参数与传输 → 传输方式 → 「仅中继（需服务端 TURN）」（或保持自动，失败后自动尝试中继）。
- **安卓发送端**：投屏设置 → 传输方式 → 仅中继。
- 观看端无需配置。

## 4. 验证

```bash
# 是否在监听
nc -vz turn.example.com 3478

# 服务端日志出现 relay assigned / 5001 消失
```

投屏时在发送端「一键诊断」里，网络一项会显示「经加密中继（跨网计费入口）」。

## 5. 注意

- `static-auth-secret` 必须足够长且保密；泄露等于任何人可用你的中继。
- 中继走公网流量，带宽成本由你承担，建议配合限速（`max-bps`）。
- 如果只是同 Wi-Fi 使用，不配置 TURN 完全没问题。
