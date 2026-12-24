# GridDeck 故障排查手册 (`v2.6.0`)

本手册整理了 GTNH 2.9.0 生产与开发环境中最常见的问题、根因分析与精确修复步骤。

---

## 1. 访问网页或 WebSocket 返回 `403 Forbidden`（Host / Origin 校验失败）

### 症状
- 打开网页直接看到 `403 Forbidden`，或网页能打开但 WebSocket `/ws` 连接握手失败（浏览器控制台报错 `403`）。

### 常见根因与修复
1. **设了 `bindHost = 0.0.0.0` 但漏填 `publicHosts`**：
   - `HostOriginValidator` 不会把通配地址 `0.0.0.0` / `::` 视为合法 Host。
   - **修复**：在 `config/griddeck.cfg` 的 `core.network.publicHosts` 填写浏览器地址栏使用的精确域名或局域网 IP，例如：
     ```ini
     S:publicHosts=grid.example.com,192.168.1.10:8090
     ```
     然后执行 **`/gd config reload`** 立即生效（无需重启）。
2. **反代使用非 80/443 端口**：
   - `HostOriginValidator` 会比对精确的 `host:effectivePort`。若通过 `https://grid.example.com:8443` 访问，仅写 `grid.example.com` 会因端口不一致被拒。
   - **修复**：将带端口条目加入 `publicHosts`（如 `grid.example.com:8443`），并确认反代透传了 `Host: $http_host`。
3. **反向代理改写了 `Host` 头但未透传或缺少 `Host` 头**：
   - 检查 Nginx/Caddy 配置是否包含 `proxy_set_header Host $http_host;`（详见 [反向代理部署指南](DEPLOYMENT_REVERSE_PROXY.md)）。
4. **本地文件打开或跨站脚本发起请求 (`Origin: null`)**：
   - GridDeck 主动拦截空白 Origin、`"null"` Origin 及非 `http://` / `https://` Origin，防止 CSWSH。请始终通过浏览器正常 HTTP(S) URL 访问。

---

## 2. `serverOnlyMode = true` 下普通玩家看不到任何 AE 网络

### 症状
- 开启 `compat.serverOnlyMode = true` 后，OP 登录可以看到自动扫描到的 AE2 网络（ID 形如 `auto_0_120_64_-300`），但普通玩家（`OWNER`）或访客（`GUEST`）登录后 AE 网络列表为空或提示无权限。

### 根因
- 在 **`v2.6.0` 永久严格多人隔离模型** 下，**所有未分配归属的资源默认仅 OP 可见与可操作**。
- 双端模式下放置物理 `ae_bridge` 方块时会自动记录放置者作为所有者；而纯服务端模式下无方块自动发现的 ME 网络在初始状态下没有所有者字段。

### 修复步骤
1. 由服务端 **OP** 登录网页端，进入 **「管理控制台 → 玩家网络」**（`AdminConsolePanel`）。
2. 在列表中找到对应 `auto_<dim>_<x>_<y>_<z>` 网络，填写友好的别名并在 **所有者（Owner）** 栏指派对应的 Minecraft 玩家名并保存（自动原子写入 `config/griddeck/networks.json`）。
3. 如需授权某位只读访客，由该主人使用 `/gd token guest <别名>` 签发访客令牌即可（规范身份自动绑定为 `guest:<主人>:<别名>`，无需额外暴露给其他玩家）。

> 💡 如果自动扫描漏掉了位于 **个人维度（如 DIM 180）** 或无 ME 控制器纯线缆网络，确认目标区块已加载（GridDeck 绝不隐式加载未加载区块）；`v2.6.0` 的 `LoadedChunkTeScanner` 已采用跨维度水平衡扫描且能发现非 Tick 的 `TileCableBus` / `AEBaseTile`。

---

## 3. 反向代理后登录状态丢失、Cookie 不生效或多人共享限流

### 症状 A：登录成功返回 200，刷新页面立刻回到登录界面
- **根因**：开启了 `core.auth.secureCookie = true`，但浏览器实际是通过 **明文 `http://`**（非 HTTPS）访问，浏览器会拒绝保存带 `Secure` 标志的 `griddeck_sid` Cookie。
- **修复**：
  - 经 HTTPS 反代访问时确保浏览器地址栏为 `https://...`；
  - 纯局域网内明文 HTTP 调试时，将 `core.auth.secureCookie` 设为 `false` 并执行 `/gd config reload`。

### 症状 B：所有外部用户的审计 IP 都显示 `127.0.0.1`，或单人输错密码导致全服登录限流 / 报连接过多
- **根因**：未把反代服务器 IP 加入 `core.network.trustedProxyIps`，GridDeck 出于防伪造原则忽略了 `X-Forwarded-For` / `X-Real-IP`，导致所有连接按 `127.0.0.1` 计数（受单 IP 16 连接上限与每 IP 限流桶约束）。
- **修复**：将反代 TCP 对端 IP 加入 `config/griddeck.cfg`：
  ```ini
  S:trustedProxyIps=127.0.0.1,::1
  ```
  执行 `/gd config reload` 即刻生效。

### 症状 C：WebSocket 每隔 60~90 秒断开重连
- **根因**：反代缺少 `Upgrade` / `Connection` 升级头，或 Nginx `proxy_read_timeout` 过短（默认 60s），或反代开启了响应缓冲。
- **修复**：参考 [反向代理部署指南](DEPLOYMENT_REVERSE_PROXY.md) 配置 `location /ws` 的 `proxy_http_version 1.1`、`Upgrade`/`Connection`、`proxy_read_timeout 300s` 和 `proxy_buffering off`。

### 症状 D：本机单人/测试服在反代后无法点击「本地免密登录」
- **根因**：这是**预期安全行为**。检测到任何代理头（`X-Forwarded-For` / `X-Real-IP` / `Forwarded` / `CF-Connecting-IP`）时，GridDeck 会强制关闭本地免密登录。请使用 `/gd code`、密码或 `/gd token` 登录。

---

## 4. 离线严格 CSP 拦截 & 个人 AI 密钥代理 (`ext.ai`)

### 症状
- 在浏览器 DevTools 看到类似 `Refused to connect to 'https://api.openai.com/...' because it violates Content Security Policy directive: "connect-src 'self' ws: wss:"`（仅在旧缓存页面或手动扩展脚本中出现）。

### 原理与修复
- GridDeck 全站 HTML 强制下发严格离线 CSP：
  ```text
  default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline';
  img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self' ws: wss:;
  object-src 'none'; frame-ancestors 'none'; base-uri 'self'
  ```
- **`v2.6.0` 已改用无落盘服务端透传代理**：玩家使用个人 LLM API Key 时，前端仅与同源 GridDeck 通信，由服务端按单次请求直连目标模型提供商，**服务端绝不落盘、不缓存、不记录明文个人 Key**。
- 如果仍遇到旧版前端直接外连报错，请强制刷新页面（`Ctrl+Shift+R`）或清理浏览器站点缓存以确保加载了 `v2.6.0` 前端资源。

---

## 5. `SecretVault` 主密钥 Fail-Closed 锁定与恢复

### 症状
- 服务端日志出现：
  ```text
  [GridDeck] SecretVault FAIL-CLOSED: Existing secrets.master.key could not be read or decoded (...); refusing to overwrite
  ```
  或：
  ```text
  [GridDeck] SecretVault FAIL-CLOSED: GRIDDECK_MASTER_KEY must decode to exactly 32 bytes (got ...)
  ```
- 现象：OP 共享 AI 密钥与加密 Webhook URL 无法读取，保存新密钥抛出 `IllegalStateException: SecretVault is locked`。

### 根因
- 出于防止数据静默丢失的安全原则，当已有 `config/griddeck/secrets.master.key` 损坏/截断/权限不可读，或环境变量 `GRIDDECK_MASTER_KEY` 不是合法的 32 字节 Base64 时，`SecretVault` 会进入 **Fail-Closed 锁定态**，**绝不会自动覆写原有主密钥文件**。

### 恢复方案
1. **优先恢复正确主密钥（保留已有加密配置）**：
   - 若使用了环境变量 `GRIDDECK_MASTER_KEY`，确认其为合法 32 字节 Base64 字符串（44 字符，可由 `openssl rand -base64 32` 生成）且与最初加密时一致，修正环境变量后重启服务器。
   - 若使用磁盘密钥文件，从备份恢复原 `config/griddeck/secrets.master.key` 并确认运行用户具备只读/读写权限（Linux 下 `chmod 600 config/griddeck/secrets.master.key`），随后重启服务器。
2. **若原主密钥已彻底丢失且确定重建保险库**：
   - 停止服务器；
   - 备份后同时移除 `config/griddeck/secrets.master.key` 与 `config/griddeck/secrets.vault.json`（及 `.bak`）；
   - 启动服务器后 GridDeck 会自动生成全新的 256 位随机主密钥并施加密钥属主独占权限；
   - 由 OP 重新在网页端填入共享 LLM API Key 与 Webhook URL。

---

## 6. 本机 Ollama 或内网 LLM / Webhook 被 SSRF 护栏拒绝

### 症状
- 配置本机 `http://127.0.0.1:11434/v1`（Ollama）或局域网自建大模型 / 内部 Webhook 时报错：
  - `Plaintext http:// outbound URL rejected (use https:// or add host:port to outboundAllowedHosts)`
  - 或 `Outbound URL resolved to restricted/private address (127.0.0.1 / 192.168.x.x / ...)`

### 根因
- `OutboundUrlGuard` 默认仅允许公网 `https://` 目标，并通过 DNS 解析全面拦截回环（`127.0.0.0/8`、`::1`）、RFC1918 内网（`10/8`、`172.16/12`、`192.168/16`）、CGNAT（`100.64/10`）、云元数据地址（`169.254.169.254`）与 GridDeck 自身端口。

### 修复步骤
1. 在 `config/griddeck.cfg` 的 `core.network.outboundAllowedHosts` 中**精确加入需要放行的 `host:port`**（逗号分隔），例如允许本机 Ollama 和一台局域网推理机：
   ```ini
   S:outboundAllowedHosts=127.0.0.1:11434,192.168.1.50:8000
   ```
2. 执行 **`/gd config reload`** 即刻生效，无需重启服务器。
3. 安全提醒：切勿将云元数据 IP（`169.254.169.254`）或 GridDeck 自身端口（默认 `127.0.0.1:8090`）加入白名单。

---

## 7. 扩展未激活（`WAITING_DEP`）、熔断（`TRIPPED`）或反射桥 `FALLBACK`

1. 运行 **`/gd ext list`** 或打开 **「管理控制台 → 状态」**：
   - **`WAITING_DEP`**：目标可选模组未安装，属于纯原版 GTNH 下的正常零开销休眠状态；安装模组重启后会自动激活（或尝试 `/gd ext reload`）。
   - **`DISABLED`**：`ext.vehicle` 与 `ext.example` 在新服默认关闭；若需启用执行 `/gd ext enable <id> persist`。
   - **`TRIPPED`**：单扩展连续异常触发舱壁熔断以保护主服；查看 `logs/fml-server-latest.log` 定位堆栈后可执行 `/gd ext reset <id>` 恢复。
   - **`FALLBACK` / `FAILED`**：目标社区模组升级导致反射类/方法变更，请将反射桥自检表中的 **探测版本** 与 **详情** 反馈至 GitHub Issue。

---

## 8. 源码构建失败：`Missing built Web SPA assets` 或 `Stale Web SPA assets`

- `v2.6.0` 起 `./gradlew build` 会通过 `buildWebSpa` 自动构建前端 SPA（需本机安装 **Node.js 22+** 与 **JDK 25**）。
- 若传入了 `-PskipWebBuild` 但尚未生成 `src/main/resources/assets/griddeck/web/index.html`，`processResources` 硬门禁会直接中断构建。请先在 `web/` 下执行：
  ```bash
  cd web && npm ci && npm run typecheck && npm run build
  ```
  或去掉 `-PskipWebBuild` 直接运行 `./gradlew verifyCoreBoundary test build -x spotlessCheck`。
