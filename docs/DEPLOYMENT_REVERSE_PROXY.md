# GridDeck 反向代理与公网生产部署指南 (`v2.6.0`)

GridDeck 内置单端口 HTTP/1.1 + WebSocket (`/ws`) 服务，默认仅绑定回环 `127.0.0.1:8090` 并采用 HTTP 明文传输。  
**任何公网或跨网段访问都强烈建议放在 TLS 反向代理（Nginx / Caddy / Cloudflare Tunnel）之后**，由反代统一终止 HTTPS/WSS 证书，而 GridDeck 自身继续只监听 `127.0.0.1:8090`。

---

## 1. 核心配置项速查 (`config/griddeck.cfg`)

在修改 `config/griddeck.cfg` 后：
- 标注 **[需重启]** 的配置项（`bindHost`、`port`、`serverOnlyMode`）需要重启服务器生效；
- 标注 **[可热重载]** 的配置项可由 OP 执行 **`/gd config reload`** 即刻生效，无需重启服务器！

```ini
core.network {
    # [需重启] 反代同机部署时请保持 127.0.0.1，不要暴露 8090 端口到公网！
    # 若反代位于独立主机或需局域网直连，才设为 0.0.0.0 或内网网卡 IP。
    S:bindHost=127.0.0.1
    I:port=8090

    # [可热重载] 必填！允许访问的公网域名或局域网 IP（支持非标准端口，逗号分隔）
    # 例：grid.example.com 或 grid.example.com:8443,192.168.1.10:8090
    S:publicHosts=grid.example.com

    # [可热重载] 信任的反代 TCP 对端 IP（逗号分隔，空值 = 忽略所有 X-Forwarded-* 请求头）
    # 同机 Nginx / Caddy / cloudflared 请填 127.0.0.1,::1
    S:trustedProxyIps=127.0.0.1,::1

    # [可热重载] 可选：允许服务端出站访问的内网/回环地址（如本机 Ollama）
    S:outboundAllowedHosts=
}

core.auth {
    # [可热重载] 专用服务必保持 false（且检测到任何代理头时会被强制禁用）
    B:allowLocalNoAuth=false

    # [可热重载] 经 HTTPS 反代对外提供服务时务必开启 true，强制会话 Cookie 携带 Secure 标志
    B:secureCookie=true
}

core.ops {
    # [可热重载] 默认 false！除非确有需要且已确认 OP 账号与公网防线，否则请保持关闭
    B:serverConsoleEnabled=false
}
```

### 为什么设置 `bindHost = 0.0.0.0` 仍必须填写 `publicHosts`？

为了彻底防御 **DNS Rebinding** 与 **跨站 WebSocket 劫持（CSWSH）**，`HostOriginValidator` 故意**绝不把通配地址 `0.0.0.0` / `::` / `*` 加入允许主机集合**！  
默认仅放行回环（`127.0.0.1`、`localhost`、`::1`）与显式非通配的 `bindHost`（例如 `192.168.1.10`）。因此：
- 只要使用了 `bindHost = 0.0.0.0` 或域名反代，就**必须**把浏览器地址栏实际使用的域名或局域网 IP（含非 80/443 端口）填入 `core.network.publicHosts`，否则请求会被直接拦截并返回 **`403 Forbidden`**。

### `trustedProxyIps` 与 `X-Forwarded-*` 信任边界

- GridDeck **仅**在 TCP 连接真实对端 IP 命中 `core.network.trustedProxyIps` 时，才采信 `X-Forwarded-For`、`X-Real-IP` 与 `X-Forwarded-Proto`。
- 若不填写 `trustedProxyIps`：
  1. 审计日志与登录爆破限流会把所有公网用户都视为 `127.0.0.1`（一人输错密码会导致全服限流，或触发单 IP 16 连接上限）；
  2. `X-Forwarded-Proto: https` 不会被采信，需依赖 `core.auth.secureCookie = true` 保证 Cookie 的 `Secure` 属性。
- 无论是否配置 `trustedProxyIps`，只要请求携带任意代理头（`X-Forwarded-For` / `Forwarded` / `X-Real-IP` / `X-Forwarded-Host` / `CF-Connecting-IP`），GridDeck 都会**强制禁用本地免密登录**，防止反代误配导致本地免密提权。

---

## 2. Nginx 反向代理配置（HTTPS + WebSocket）

适用于同机 Nginx（`core.network.bindHost = 127.0.0.1`，`trustedProxyIps = 127.0.0.1,::1`，`publicHosts = grid.example.com`，`secureCookie = true`）：

```nginx
map $http_upgrade $connection_upgrade {
    default upgrade;
    ''      close;
}

server {
    listen 80;
    listen [::]:80;
    server_name grid.example.com;
    return 301 https://$host$request_uri;
}

server {
    listen 443 ssl http2;
    listen [::]:443 ssl http2;
    server_name grid.example.com;

    ssl_certificate     /etc/letsencrypt/live/grid.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/grid.example.com/privkey.pem;
    ssl_protocols       TLSv1.2 TLSv1.3;

    # 允许上传认证聊天截图（单图上限 1.5 MiB Base64 编码后约 2.1 MiB）与 4 MiB WS 帧
    client_max_body_size 4m;

    # WebSocket 专用通道 (/ws)
    location /ws {
        proxy_pass http://127.0.0.1:8090/ws;
        proxy_http_version 1.1;

        # 必填：WebSocket 协议升级头
        proxy_set_header Upgrade           $http_upgrade;
        proxy_set_header Connection        $connection_upgrade;

        # 必填：保留原始 Host 与客户端真实信息
        proxy_set_header Host              $http_host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        # 保持长连接（GridDeck 服务端 WS 空闲超时 90s，前端自动心跳保活）
        proxy_read_timeout 300s;
        proxy_send_timeout 300s;
        proxy_buffering off;
    }

    # HTTP 静态资源与认证 API
    location / {
        proxy_pass http://127.0.0.1:8090;
        proxy_http_version 1.1;

        proxy_set_header Host              $http_host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        proxy_read_timeout 60s;
        # GridDeck 已经内置预压缩 .gz 与完整安全响应头，无需重复覆写 CSP
    }
}
```

> ⚠️ **注意非标准端口**：若 Nginx 监听在非 443 端口（如 `8443`），`proxy_set_header Host $http_host;` 会传入 `grid.example.com:8443`，请务必在 `publicHosts` 中也写明端口：`S:publicHosts=grid.example.com:8443`。

---

## 3. Caddy 反向代理配置（自动 HTTPS + 开箱 WebSocket）

Caddy v2 自动签发与续期 Let's Encrypt 证书，并自动处理 HTTP/1.1 WebSocket 升级与 `X-Forwarded-For` / `X-Forwarded-Proto` / `Host` 透传：

```caddyfile
grid.example.com {
    # GridDeck 已预压缩静态资源；直接透传可避免重复压缩开销
    reverse_proxy 127.0.0.1:8090 {
        header_up Host {http.request.host}
        header_up X-Real-IP {remote_host}
        header_up X-Forwarded-Proto {scheme}
        flush_interval -1
    }
}
```

对应的 `config/griddeck.cfg`：
```ini
S:bindHost=127.0.0.1
S:publicHosts=grid.example.com
S:trustedProxyIps=127.0.0.1,::1
B:secureCookie=true
```

---

## 4. Cloudflare Tunnel (`cloudflared`) 零公网端口部署

适合无公网 IP 或家用/内网穿透的 GTNH 服务器（无需开放任何入站端口，原生支持 WebSocket 与 HTTPS）：

1. 在服务器上安装并认证 `cloudflared`，创建 `/etc/cloudflared/config.yml`：
   ```yaml
   tunnel: <YOUR-TUNNEL-UUID>
   credentials-file: /etc/cloudflared/<YOUR-TUNNEL-UUID>.json

   ingress:
     - hostname: grid.example.com
       service: http://127.0.0.1:8090
       originRequest:
         # 将浏览器 Host 头原样透传给 GridDeck，配合 publicHosts 校验
         httpHostHeader: grid.example.com
         noTLSVerify: false
     - service: http_status:404
   ```
2. 在 Cloudflare DNS 为 `grid.example.com` 创建指向 `<YOUR-TUNNEL-UUID>.cfargotunnel.com` 的 CNAME（开启小黄云代理）。
3. 在 `config/griddeck.cfg` 中配置：
   ```ini
   S:bindHost=127.0.0.1
   S:publicHosts=grid.example.com
   S:trustedProxyIps=127.0.0.1,::1
   B:secureCookie=true
   B:allowLocalNoAuth=false
   ```
4. 在游戏内或控制台执行 `/gd config reload` 即刻生效。

> 💡 **进阶加固**：如果仅对特定小圈子开放，可在 Cloudflare Zero Trust 中为 `grid.example.com` 额外挂接一道 **Cloudflare Access** 身份门禁，形成双层防护。

---

## 5. 上线前安全与永久严格隔离检查清单

在将 GridDeck 接入生产反代之前，请逐项核对以下 8 条：

- [ ] **防火墙闭环**：确认宿主机防火墙已阻止外部直接访问 `8090` 端口（`bindHost = 127.0.0.1`），所有流量仅经 TLS 反代入站。
- [ ] **精确 Host/Origin 白名单**：`core.network.publicHosts` 仅列出真实使用的公网域名（含自定义端口），不要填写多余域名。
- [ ] **反代信任列表准确**：`core.network.trustedProxyIps` 仅填入反代本机/内网精确 IP，切勿填入通配符或外部地址。
- [ ] **Cookie 安全与禁免密**：`core.auth.secureCookie = true`、`core.auth.allowLocalNoAuth = false`。
- [ ] **远程控制台最小权限**：除非明确需要，保持 `core.ops.serverConsoleEnabled = false`；默认关闭 `ext.example` 与 `ext.vehicle`。
- [ ] **网络归属分配（尤其在 `serverOnlyMode = true` 下）**：`v2.6.0` 永久启用严格多人隔离——未分配归属的 AE 网络/资源默认仅 OP 可见；OP 请登录「**管理控制台 → 玩家网络**」为各队伍/玩家显式指派所有者。
- [ ] **保护 `SecretVault` 主密钥**：生产服建议通过启动脚本环境变量注入 32 字节 Base64 密钥 `GRIDDECK_MASTER_KEY`（例如 `openssl rand -base64 32`），或定期安全备份 `config/griddeck/secrets.master.key`（权限 `0600`）。
- [ ] **定期核查审计日志**：确认 `config/griddeck/audit/audit.jsonl` 正常记录登录、写操作与管理事件，必要时结合外部日志轮转与告警监控。
