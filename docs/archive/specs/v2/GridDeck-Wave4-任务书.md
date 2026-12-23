# GridDeck 2.0 · Wave 4 实施任务书（`ext.social` 双向聊天与截图共享 + `ext.alerts` 实时多通道告警引擎）

> 版本目标：`2.0.0-alpha.4` · 严格限定纯 GTNH 2.9.0 原版生态 · 零 Mixin · 零非原版外部 Mod 依赖 · QQ 群机器人继续保留 Core SPI 预留位

---

## 1. 架构边界与并发分工

- **Core 兼容增补（100% 向下兼容 Core API v3）**：
  - `GridDeckContext` 新增 `default` 方法：`currentTps()`、`currentMspt()`、`perfVitals()` 以及扩展命名空间隔离的 `SecretVault` 存取方法（`putSecret`/`getSecret`/`getSecretMasked`/`hasSecret`/`deleteSecret`，底层自动加 `ext.<extId>.` 前缀并 AES-256-GCM 落盘加密，绝不向前端回传明文）。
- **子智能体 1（`ext.social` 后端 + 单测）**：严格拥有 `src/main/java/com/general000/griddeck/ext/social/**` 与 `src/test/java/com/general000/griddeck/ext/social/**`。
- **子智能体 2（`ext.alerts` 后端 + 单测）**：严格拥有 `src/main/java/com/general000/griddeck/ext/alerts/**` 与 `src/test/java/com/general000/griddeck/ext/alerts/**`。
- **子智能体 3（Wave 4 Web UI）**：严格拥有 `web/src/panels/social/ChatPanel.tsx` 与 `web/src/panels/alerts/AlertsPanel.tsx`。
- **协调者**：负责 `META-INF/services`、`build.gradle.kts`（`2.0.0-alpha.4`）、`App.tsx`（移除 `W4` 徽章 + 全局 `ext.alerts:live` 浏览器通知与 Toast 监听）、`AdminConsolePanel.tsx`、联调测试、实机验收与 Release。

---

## 2. 模块一：`ext.social`（网页 ↔ 游戏双向聊天、在线玩家与认证截图共享）

### 2.1 桥接层（`ext/social/bridge/`）
- `SocialChatBridge` 接口 + `McSocialChatBridge` 实现 + `FallbackSocialChatBridge`（无 MC 服务端环境用于单测）：
  - 注册 Forge `MinecraftForge.EVENT_BUS` 监听 `ServerChatEvent`（捕获游戏内玩家发言）与 `FMLCommonHandler.instance().bus()` 监听 `PlayerLoggedInEvent`/`PlayerLoggedOutEvent`（玩家上下线通知）。
  - 向游戏内广播格式化消息：`[Web] <user>: <message>`（使用原版 `ChatComponentText` + 颜色代码，主线程安全派发）。
  - 在线玩家查询：通过 `MinecraftServer.getServer().getConfigurationManager().playerEntityList` 读取玩家名、UUID、维度 ID、坐标（仅 OP/自身）、Ping、游戏模式与是否 OP。
  - 在 `onDisable()` 时安全注销事件总线监听，零泄漏。

### 2.2 服务与协议（`ext/social/service/`）
- **有界历史环**：内存中维护最近 200 条消息（`id`, `ts`, `source` = `"game"|"web"|"system"|"screenshot"`, `sender`, `role`, `text`, `attachmentId`, `attachmentExpired`），并持久化至 `config/griddeck/ext/social/chat-history.json`。
- **认证截图共享**：
  - 截图文件持久化至 `config/griddeck/ext/social/screenshots/<id>.png`（限制最大 30 张、单张上限 1.5 MiB、超过上限按 FIFO 淘汰旧图并在聊天记录中将旧附件标记为 `attachmentExpired=true`）。
  - 支持网页上传（粘贴/选择截图或图片，Base64 DataURL 校验 PNG/JPEG/WEBP 头）与游戏内联动。
- **实时主题**：`ext.social:chat:live`（推送新消息与在线玩家变化）。
- **RPC 清单**：
  - `ext.social.chat.history` (`limit`) → `{ messages, onlineCount, players }`
  - `ext.social.chat.send` (`text`, 可选 `attachmentId`) → 访客禁用、限流（每用户每 10 秒最多 10 条）、最大长度 300 字符、净化控制字符、广播到游戏内与所有订阅网页会话。
  - `ext.social.players.list` → `{ players, maxPlayers, onlineCount }`
  - `ext.social.screenshot.upload` (`filename`, `mimeType`, `dataBase64`, `caption`) → 校验大小/类型后存盘并自动发一条带附件的聊天消息。
  - `ext.social.screenshot.get` (`attachmentId`) → 返回 `{ found, expired, mimeType, dataBase64, filename, sender, uploadedAt }`（已认证会话专属访问）。
- **公开契约**：
  - `social.broadcast.v1`（供 `ext.alerts` 等扩展将系统告警可选同步至聊天频道/游戏内广播，零跨扩展 Java 导入）。
  - `social.ops.refresh.v1`（供管理控制台一键刷新）。

---

## 3. 模块二：`ext.alerts`（多源规则评估 + 持久化告警历史 + 多通道投递）

### 3.1 规则引擎与数据源（零跨扩展 Java 导入）
- 所有跨扩展指标全部通过 Core `ContractBus` 与 `GridDeckContext` 采集：
  - `server_tps_low`：直接读取 `ctx.currentTps()`（例如 `< 16.0`）
  - `server_mspt_high`：直接读取 `ctx.currentMspt()`（例如 `> 45.0`）
  - `gt_lsc_low`：经 `gt.power.query.v1` 读取 LSC 储电百分比（例如 `< 20%`）
  - `gt_machine_issue`：经 `gt.power.query.v1` 或 `gt.machines.summary` 检测故障/维护异常机器数（`> 0`）
  - `ae_power_usage_high`：经 `ae.power.query.v1` 检测 AE 电网耗电或未供电状态
  - `vehicle_low_battery`：经 `vehicle.fleet.v1` 检测在线载具最低电量（例如 `< 20%`）
- **规则持久化**：`config/griddeck/ext/alerts/rules.json`（上限 64 条，内置 4 条默认推荐规则：TPS 偏低、MSPT 偏高、LSC 储电告急、载具低电；默认支持一键启停、阈值、严重度 `info|warn|error`、冷却时间 `cooldownSec`、防抖去重）。
- **告警历史持久化**：`config/griddeck/ext/alerts/history.json`（有界 500 条，支持未确认数统计、按级别与关键字筛选、单条/全部确认 `ack`、清空）。

### 3.2 多通道投递（QQ 群机器人严格保持 Core SPI 预留位）
- **通道配置持久化**：`config/griddeck/ext/alerts/channels.json`（非敏感开关）+ Core `ctx.putSecret("webhook_url", ...)`（Webhook URL 加密存储于 AES-256-GCM `SecretVault`，对外仅回传 `webhookConfigured` + `webhookMasked` 掩码！）。
- 支持通道：
  1. **网页实时推送 & 浏览器通知**：通过 `ctx.publishText("live", "alert.fired", alertRecord)` 推送至前端全局监听，触发页面内 Toast 徽标 + 可选 Web Notification API 桌面弹窗。
  2. **游戏内聊天通知**：通过 `ContractBus` 调用 `social.broadcast.v1`（若 `ext.social` 可用）或主线程反射发送给在线玩家。
  3. **通用 HTTP Webhook**：纯 Java `HttpURLConnection` 异步 POST（支持 `generic` JSON、`discord` `{content}`、`feishu` `{msg_type:"text",content:{text}}`、`dingtalk` `{msgtype:"text",text:{content}}` 模板，强制 `https://` 或本机回环校验，5 秒超时，绝不阻塞主线程）。
- **RPC 清单**：
  - `ext.alerts.rules.list` / `ext.alerts.rules.save` / `ext.alerts.rules.delete` / `ext.alerts.rules.test`
  - `ext.alerts.history.list` / `ext.alerts.history.ack` / `ext.alerts.history.clear`
  - `ext.alerts.channels.get` / `ext.alerts.channels.save`
- **公开契约**：
  - `alerts.emit.v1`（允许其他扩展或 Wave 5 AI 主动发射结构化告警事件）
  - `alerts.ops.refresh.v1`（供管理控制台一键触发立即评估）

---

## 4. 模块三：Wave 4 前端页面（`ChatPanel` + `AlertsPanel`）

- **`web/src/panels/social/ChatPanel.tsx`**：
  - 赛博双栏布局：左侧实时消息流（区分游戏内玩家、网页玩家、系统通知与图片附件缩略图，点击弹出大图认证预览模态框；支持剪贴板粘贴图片或文件选择上传截图；访客/浏览模式下自动禁用发送并展示原因）；右侧实时在线玩家列表（维度、Ping、OP 徽章）。
- **`web/src/panels/alerts/AlertsPanel.tsx`**：
  - 三标签页专业运维界面：
    1. **告警历史**：未确认计数 KPI、按级别 (`all|error|warn|info`) 与状态过滤、单条确认、全部确认、OP 清空。
    2. **规则编辑器**：可视化新增/编辑/启停/删除规则、数据源指标选择、阈值与冷却秒数、一键「试触发测试告警」按钮（立即可在告警历史与顶部 Toast 看到完整闭环！）。
    3. **通知通道**：浏览器桌面通知权限申请与测试、游戏内聊天广播开关、通用 Webhook 模板选择 + 加密 URL 配置（仅展示脱敏掩码 + 清除按钮）+ QQ 群机器人 SPI 预留说明提示。
