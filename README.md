<div align="center">

# GridDeck（网格中枢）

**面向 GT New Horizons 2.9.0 的全栈微内核网页与 3D RTS 基地指挥控制平台**

[简体中文](README.md) · [English](README.en.md)

[![Release](https://img.shields.io/github/v/release/General-000/GridDeck-GTNH?style=flat-square&color=0891b2&label=Release)](https://github.com/General-000/GridDeck-GTNH/releases/latest)
[![CI Build](https://img.shields.io/github/actions/workflow/status/General-000/GridDeck-GTNH/build.yml?branch=main&style=flat-square&label=CI%20Build)](https://github.com/General-000/GridDeck-GTNH/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)
[![GTNH](https://img.shields.io/badge/GTNH-2.9.0%20%E5%AE%9E%E6%B5%8B%E5%AF%B9%E9%BD%90-10b981?style=flat-square)](#实测兼容矩阵)
[![MC](https://img.shields.io/badge/MC%201.7.10-Forge%20%C2%B7%20Java%2025-6366f1?style=flat-square)](#实测兼容矩阵)
[![Zero Mixin](https://img.shields.io/badge/%E9%9B%B6%20Mixin-%E5%8D%95%E5%8C%85%E5%8F%8C%E7%AB%AF%2F%E7%BA%AF%E6%9C%8D%E5%8A%A1%E7%AB%AF-f59e0b?style=flat-square)](#-核心架构)

> **核心理念**：主体只是稳定的微内核平台，所有业务能力均以零耦合扩展热插拔运行。  
> **纯 GTNH 2.9.0 原版零干扰 + 可选社区拓展「装即启用、缺即休眠隐藏」** · 零 Mixin · 零外部 CDN · 内置预压缩 PWA 前端 · 单端口 HTTP + WebSocket 双帧复用 · **`v2.8.0` 单包稳定发行 + 外部扩展故障隔离与 SPI 底座 + 视觉风格工作室（6 套现代风格 + 10 套经典保留 + 3 种导航布局 + Bento 驾驶舱 + AI 副驾驶）** · 永久严格多人隔离

[快速安装](#-快速上手) · [内置扩展](#-全站-12-大内置扩展与功能矩阵) · [可选社区拓展](#-可选社区拓展生态装了自动启用没装自动休眠隐藏) · [安全与隔离模型](#-永久严格隔离与安全模型op--owner--guest) · [命令手册](#-游戏内命令) · [反向代理部署](docs/DEPLOYMENT_REVERSE_PROXY.md) · [排障手册](docs/TROUBLESHOOTING.md) · [扩展 SPI](docs/EXTENSION_SPI.md) · [文档中心](docs/README.md) · [更新日志](CHANGELOG.md)

</div>

---

## 🖼 实机界面预览

| 3D RTS 指挥沙盘 & 载具 WASD 实时直控 | AI 工业指挥官（离线词典 / 多模型 + 确认制工具流） |
| :---: | :---: |
| ![3D RTS 指挥沙盘](docs/images/rts-sandbox.png) | ![AI 工业指挥官](docs/images/ai-commander.png) |
| **BetterQuesting 交互式任务书（49 章 SVG 路线图 + AE 提交领奖）** | **实时多通道告警中心（6 指标规则 + Toast / 加密 Webhook）** |
| ![BetterQuesting 任务书](docs/images/questbook.png) | ![实时告警中心](docs/images/alerts-center.png) |

---

## 🚀 快速上手

### 实测兼容矩阵

当前 `v2.8.0` 版本（Core API `v4` · 协议 `1.3`）面向以下 **GTNH 2.9.0** 环境完成字节码与实机测试（其他版本暂未实测，若降级可在「管理控制台 → 状态」查看反射桥自检报告）：

| 组件 | 实测版本 / 说明 |
|---|---|
| 整合包 / Minecraft / Forge | GT New Horizons **2.9.0** · MC `1.7.10` · Forge `10.13.4.1614` · `lwjgl3ify` |
| 运行时 JDK | **Java 25**（Jabel 编译输出 Java 8 字节码；CI 与本地统一使用 JDK 25） |
| Applied Energistics 2 | `rv3-beta-1095-GTNH`（现代 `IAEStack` API） |
| GregTech 5 Unofficial | `5.09.54.265`（GT5U + `RecipeMap.ALL_RECIPE_MAPS`） |
| BetterQuesting | `3.8.92-GTNH`（UUID Base64-URL 汉化键） |
| 14 个可选社区拓展 | 全部 20 条反射桥实机自检 **`20/20 ACTIVE`（0 FALLBACK / 0 FAILED）** — 详见完整 [v2.6.0 实机兼容矩阵与版本表](docs/COMPATIBILITY_v2.6.md) |
| 已知盲区 | 纯服务端模式下无 32×32 客户端物品图标、无客户端词典回传、无实验性 3D 载具实体；未实测 GTNH 2.8.x 旧版 |

### 两种部署方式（双端完整模式 vs 服务端 Only 模式）

1. **双端完整模式（默认，`compat.serverOnlyMode = false`）**：
   - 将 `griddeck-2.8.0.jar` 放入服务端与客户端 `mods/`，解锁全部功能（含 32×32 像素物品图标、`zh_CN` 自动回传、游戏内 `ae_bridge` / `rts_node` 实体方块与实验性载具实体）。
2. **服务端 Only 模式（允许无 Mod 原版客户端直接进服）**：
   - 仅将 JAR 放入服务端 `mods/`，在 `config/griddeck.cfg` 中设置 `compat.serverOnlyMode = true` 后重启；
   - 服务端将自动跳过全部自定义方块/物品/载具实体注册并放行无 Mod 客户端，对无 Mod 玩家静默跳过客户端同步包；
   - **无方块全功能打通**：
     - **AE2 套件**：自动启用无锚点已加载区块扫描（通过 `LoadedChunkTeScanner` 跨维度公平扫描非 Tick `IGridHost`/`TileController` 并按 `IGrid` 去重），**无需放置 `ae_bridge` 方块**即可照常使用存储/流体/源质/合成下单/样板工作台/网络拓扑，以及依赖 AE 的任务书提交、计划器与 GTMB 蓝图 BOM 缺口比对。注意：在 `v2.6.0` 永久严格隔离下，自动发现的无主 AE 网络默认仅 OP 可见，OP 需在「管理控制台 → 玩家网络」为其指派所有者玩家后方对对应玩家开放（详见 [排障手册](docs/TROUBLESHOOTING.md)）；
     - **3D RTS 指挥沙盘**：自动建立主世界出生点虚拟坐标节点，并支持在网页端通过「**+ 坐标节点**」自由创建/改名/删除持久化虚拟坐标节点（配合按需区块加载租约，关闭 5 秒后自动释放），**无需放置 `rts_node` 方块**即可正常打开 3D 沙盘；
     - 配方 / 任务书 / 电力 / GT 机器 / 聊天 / 告警 / AI / 管理控制台及全部 8 个可选拓展生态模块同样照常可用！
   - ⚠️ 仅建议对**尚未放置过 GridDeck 自定义方块或载具的存档**开启 `serverOnlyMode = true`。

### 三步启用
1. 前往 [**Releases**](https://github.com/General-000/GridDeck-GTNH/releases/latest) 下载最新的 `griddeck-2.8.0.jar`（可对照同发布页 `SHA256SUMS.txt` 校验完整性）。
2. 放入 `mods/` 启动游戏（默认仅监听回环 `http://127.0.0.1:8090`；如经反代域名或局域网访问，请在 `config/griddeck.cfg` 中配置 `core.network.publicHosts` 与 `core.network.trustedProxyIps`，执行 `/gd config reload` 热生效，详见 [反向代理与公网部署指南](docs/DEPLOYMENT_REVERSE_PROXY.md)）。
3. 在游戏内或服务端控制台输入 `/gd code [玩家名]` 获取 6 位一次性登录码，打开 **`http://127.0.0.1:8090`** 登录；也可使用 `/gd passwd <密码>`（建议登录后在 Web 界面改密）或 `/gd token` 长期访问。

> 💡 **默认关闭项说明**：出于存档安全与最小权限原则，新服默认关闭 `ext.vehicle`（实验性 3D 载具实体扩展，`ext.vehicle.enabled = false`）、`ext.example`（平台开发演示扩展，`ext.example.enabled = false`）与网页远程服务端控制台（`core.ops.serverConsoleEnabled = false`）。如需启用可在 `config/griddeck.cfg` 或 OP 命令 `/gd ext enable <id> persist` 按需开启；若停用或卸载 `ext.vehicle`，请先回收所有已部署无人机/履带车（或使用 `/kill @e[type=griddeck.scout_drone]` 清理残留实体）。

---

## 🧩 全站 12 大内置扩展与功能矩阵

GridDeck 2.7 提供 **22 个常驻 + 4 个按需可选扩展侧边栏入口（共 26 个）**（另含管理控制台按需动态注入的第 10 标签页「DH 远景运维」；支持全站中文/英文双语、**全新视觉风格工作室 6 套现代风格 + 10 套经典主题完整保留 + 自定义调色盘**、**经典侧栏 / 顶部导航 / 悬浮 Dock 三种布局**、**轻盈 / 立体 / 扁平 / 空间毛玻璃四种材质**、**纯 SVG Bento 驾驶舱 ↔ 经典卡片一键切换**、**可折叠右侧 AI 工业副驾驶**、字体与字号 `rem` 全局缩放、浏览模式与离线 PWA）：

| 分类 | 扩展 ID | 核心能力 |
|---|---|---|
| **独家空间与载具** | `ext.rts` | 可升级 3D 视野节点（T1 16 / T2 32 / T3 64 + 区块常驻卡）、Three.js 3D 基地沙盘（真实方块贴图 ↔ 简模、战争迷雾小地图、框选编队、GT5U 批量调度与 AE 补货） |
| | `ext.vehicle` | （默认关）空中四旋翼无人机（Mk.I/II 悬停越障巡航）+ 陆地重型履带车（Mk.I/II 16 航点巡航 + 网页 WASD / 方向盘 650ms 失联自动刹车直控），自动同步 3D 移动视野 |
| **AE2 物流套件** | `ext.ae` | 现代 `IAEStack` 物品/流体/源质终端（中文名同步 + 拼音检索）、独立流体趋势图、Thaumcraft 真实 Aspect 色彩源质页、CPU 14 天历史与 P50/P95 容量规划、三栏样板工作台（原槽覆写不耗空白样板 / 跨接口槽位交换 / 54 格物理缓存）、独立下单中心、**网络拓扑 4 视图**（含 P2P CSV 导出与 2D 透视层） |
| **GregTech 工业** | `ext.gt` | GT5U 无线 EU + LSC 兰波顿超容趋势监控、已加载区块 GT 机器故障/6 项维护/远程启停监控、轻量零崩溃游戏内链接扫描器 (`griddeck:link_scanner`)，全视图支持一键 `🎯 3D 定位` |
| **配方 / 任务 / 规划** | `ext.recipe` | 纯反射采集 GT5U `RecipeMap.ALL_RECIPE_MAPS`（337 分类）+ 原版熔炉/工作台，400 条/块磁盘索引 + 浏览器 IndexedDB 毫秒级模糊检索，一键导入 `9×3` / `3×3` 样板编辑器 |
| | `ext.quest` | 纯反射适配原版 BetterQuesting：交互式缩放 SVG 前置路线图、AE 库存实时对比、**Virtual Escrow 原子化 AE 扣除提交/退还**与 `simulate_inject` 防溢领奖入网 |
| | `ext.planner` | 持久化工业产线计划分组、勾选与目标材料 AE 实时缺口进度条（一键跳转 AE 下单） |
| | `ext.monitor` | 零游戏内方块网页遥测监视器绑定：240 点环形历史采样 + 6 种实时 SVG 预览图（数值/进度/折线/柱状/饼图/表格） |
| **协作、告警与 AI** | `ext.social` | 挂接原版 Forge `ServerChatEvent` 的网页 ↔ 游戏双向实时聊天、在线玩家目录（坐标 3D 定位）、认证截图上传灯箱（PNG/JPEG/WEBP 魔数校验 + 30 张 FIFO 淘汰） |
| | `ext.alerts` | 6 指标跨扩展规则引擎（TPS / MSPT / LSC / 故障机器 / AE 功耗 / 载具电量）、500 条持久化历史、全局网页 Toast + 浏览器桌面通知 + 游戏内转发 + AES-256-GCM 加密多模板 Webhook（Generic / Discord / 飞书 / 钉钉） |
| | `ext.ai` | **多模型 AI 工业指挥官**：支持 OpenAI 兼容 / Gemini / Anthropic 三协议，提供 OP 共享多配置故障切换（AES-256-GCM 加密）/ **个人密钥无落盘服务端透传代理**（完全遵守严格离线 CSP 与 SSRF 护栏）/ 零密钥离线工业词典回退；内置只读基地运维简报与强制 5 分钟二次确认制写操作（AE 下单、取货防满原子回滚、计划器、载具调度） |
| **平台微内核与运维** | `core` (+ `ext.example` 默认关) | 9+1 标签页 OP 管理控制台：分阶段 TPS/MSPT 诊断、内置零依赖 JVM 热点采样与对比（一键「🤖 AI 瓶颈解读」）、默认关闭且二次确认的服务端后台、Owner/Guest 令牌管理、多网络归属与 ACL、资源缓存中心、L1/L2/L3 带宽分级、QQ 群机器人 SPI 预留位与动态 DH 远景运维台 |

---

## 🔌 可选社区拓展生态（装了自动启用，没装自动休眠隐藏）

GridDeck 内置 **8 个零编译依赖、纯反射驱动的可选社区拓展扩展**（覆盖 14 个流行 GTNH 大型/中大型模组）。**纯原版 GTNH 2.9.0 下它们全部停留在 `WAITING_DEP` 零开销休眠，4 个可选侧栏入口与嵌入卡片完全隐藏、零菜单噪音，且不注册任何自定义方块/物品/实体**：

| 扩展 ID | 自动探测目标 Mod (`modid`) | 网页端呈现方式 | 核心能力 |
|---|---|---|---|
| `ext.gtswn` | `gtswn` (GT Simple Wireless Network) | 独立侧栏「无线与量子网」+ 电力页摘要卡 | 无线电网存储/吞吐曲线、多 Profile、设备明细、量子控制器拓扑、OP 安全保护开关 |
| `ext.gtnl` | `sciencenotleisure` (GTNotLeisure) | 嵌入电力页 & AE 拓扑页 | 无限蒸汽网络储量/速率、无线电网监视器、无线 ME 节点批量启停、星辰升级进度 |
| `ext.tst` | `TwistSpaceTechnology` (扭曲空间) | 嵌入电力页 | **7 大星系戴森球**太阳帆/节点/功率与超限自毁告警、无线算力网络上传/下载/星辰阵列 |
| `ext.gtmb` | `gtmb` (喵蓝图 GT-Miao-Blueprint) | 独立侧栏「喵蓝图库」 | Three.js 3D 体素 + 2D 分层蓝图预览、BOM vs AE 库存实时缺口、作业进度、OP 崩溃恢复与配额 |
| `ext.storage_plus` | `functionalstorage` / `ae2patterngen` / `aeinfinitycell` / `ae2thing` / `wtct` (OR 激活) | 独立侧栏「抽屉与自适应仓储」+ 样板/拓扑嵌入 | FunctionalStorage 抽屉监控与远程锁定、AE2PatternGen 虚拟样板批量生成、无限盘审计、无线终端映射 |
| `ext.gtsr` | `gtsr` (GT Steam Reborn) | 独立侧栏「蒸汽枢纽终端」 | 蒸汽枢纽联机阵列控制（重命名/模式/流速/容量）、奇点钻井枢纽启停、矿物物流与 TCDS 流量设定 |
| `ext.dh` | `distanthorizons` (Distant Horizons) | 管理控制台动态第 10 标签页「DH 远景运维」 | **6 大线程池实时监控**、玩家同步带宽、59 维度 SQLite 容量与信标分布、预生成启停与配置热调（OP） |
| `ext.addons` | `programmablehatches` / `MessTech` / `123technology` (OR 激活) | 嵌入电力页 / GT 机器页 / AE 拓扑页 | MessTech 核反应堆温度与两步确认紧急停堆横幅、ProgrammableHatches 诊断、OTH 纠缠能源遥测 |

> 📋 14 个拓展模组的精确实测版本号与 20 条反射桥自检记录，详见 **[docs/COMPATIBILITY_v2.6.md](docs/COMPATIBILITY_v2.6.md)**。

---

## 🔐 永久严格隔离与安全模型（OP / OWNER / GUEST）

自 **`v2.6.0`** 起，GridDeck 在全站默认并**永久启用严格多人隔离模型**（适用于单机、熟人服及多人共享联机服），彻底阻断跨玩家/跨队伍的未授权读取与修改：

| 角色 | 获取方式 | 允许能力 | 严格隔离约束 |
|---|---|---|---|
| **`OP`（管理员）** | 服务端 OP 玩家登录（实时校验 OP 状态） | 全站运维与管理权限：管理控制台、`/gd ext`、`/gd config reload`、`/gd sync`、全局配额/网络归属分配、AI 共享模型配置、`ext.dh`、以及需显式开启的网页远程控制台 | 仅服务端 OP 可持有；未分配归属的资源默认仅 OP 可见 |
| **`OWNER`（服内玩家）** | `/gd code`、`/gd passwd <密码>`（Web 界面可安全改密）或 `/gd token` | 仅可读写**归属本人/所属队伍**的资源：自有 AE 网络、GT 机器/电池/LSC、任务书、RTS 视野/标记、工业计划、监视器、蓝图、抽屉、反应堆、载具编队与个人 AI 会话 | **绝不可读取或修改其他玩家/队伍的资源，也不可访问无主资源**；不可访问管理控制台与 OP 运维接口；全部写操作落盘 `audit.jsonl` |
| **`GUEST`（只读访客）** | 由主人通过 `/gd token guest <别名>` 签发 | 仅可只读浏览签发主人 (`guestOwner`) 归属或显式白名单授权范围内的实时视图 | **非可伪造规范身份** `guest:<owner>:<alias>`，跨主人同名无法伪造或匹配；Core `MessageRouter` 与扩展层双重强制阻断全部写操作与管理接口 |

### `v2.6.0` 核心纵深防御特性
- **显式声明式路由鉴权 (`AccessMode`)**：所有扩展文本/二进制处理器均声明 `READ_ONLY` / `WRITE_OWNER` / `ADMIN_OP`，由 Core `MessageRouter` 在分发前集中强制拦截（未显式声明默认按 `WRITE_OWNER` 保护），彻底消除基于动作名后缀猜测的漏网风险。
- **个人 AI 密钥无落盘服务端透传代理**：全站 HTML 强制下发严格离线 CSP（`connect-src 'self' ws: wss:`），浏览器不会直接携带密钥请求第三方外域；使用个人 API Key 时通过受认证的服务端透传代理按单次请求直连目标模型，服务端绝不落盘、不缓存、不打印明文密钥，并统一受 `OutboundUrlGuard` DNS 解析 SSRF 护栏保护（本机 Ollama 需显式加入 `core.network.outboundAllowedHosts`，例如 `127.0.0.1:11434`）。
- **默认安全关闭项**：专用服默认关闭网页远程控制台（`core.ops.serverConsoleEnabled = false`）、默认关闭本地免密（`core.auth.allowLocalNoAuth = false`）、默认关闭演示扩展 `ext.example` 与实验性载具扩展 `ext.vehicle`。
- **主机头 / 反代 / 加密保险库加固**：`HostOriginValidator` 强制 Host/Origin 精确 `host:port` 权威匹配与无 DNS IPv6 规范化；`WebServerLayer` 仅信任 `core.network.trustedProxyIps` 列表内代理的 `X-Forwarded-*` 请求头并内置连接上限与空闲超时；`SecretVault` 优先读取 `GRIDDECK_MASTER_KEY` 环境变量并对损坏的 `secrets.master.key` 执行 **Fail-Closed 拒覆写锁定**；全站持久化 JSON 采用 `AtomicJsonStore`（`tmp` + `fsync` + `.bak` + 原子移动）防崩溃损档。
- **热重载配置 (`/gd config reload`)**：OP 修改 `config/griddeck.cfg` 中的 `publicHosts`、`trustedProxyIps`、`outboundAllowedHosts`、`secureCookie`、`serverConsoleEnabled`、`scanCadence` 与 Tick 预算后，直接执行 `/gd config reload` 即刻生效，无需重启服务器。

---

## 💻 游戏内命令

主命令 `/gd`（别名：`/griddeck`）

| 命令 | 权限 | 说明 |
|---|---|---|
| `/gd code [玩家名]` | 所有玩家 / 控制台 | 生成 5 分钟有效、单次使用且 5 次输错锁定的 6 位一次性网页登录码 |
| `/gd passwd <密码>` | 所有玩家 | 设置长期网页登录密码（至少 6 位，PBKDF2-HMAC-SHA256 存储；命令会提示避免日志留痕，建议今后在 Web 界面改密） |
| `/gd token [guest <名>] [小时]` | 所有玩家 | 签发主人 (`gdo_`) 或只读访客 (`gdg_`) 访问令牌（支持 `list` / `revoke <id>`，撤销即时踢线） |
| `/gd sync` | OP / 控制台 | 向在线中文客户端触发 `zh_CN` 汉化与 32×32 图标同步，并查看缓存统计（全服 60 秒冷却） |
| `/gd config reload` | OP / 控制台 | 热重载 `config/griddeck.cfg` 中全部非绑定配置项（`bindHost`/`port`/`serverOnlyMode` 仍需重启） |
| `/gd ext list` | OP / 控制台 | 查看全部 20 个内置与可选拓展的状态、版本、依赖模组与反射桥健康自检报告 |
| `/gd ext enable\|disable <id> [persist]` | OP / 控制台 | 动态启停扩展（禁用后保留存档方块；加 `persist` 写入配置文件） |
| `/gd ext reset\|reload [id]` | OP / 控制台 | 重置熔断计数或重新评估 `WAITING_DEP` 依赖 |

---

## 🏛 核心架构

- **严格微内核隔离（`verifyCoreBoundary` 编译期硬门禁）**：`core/` 零任何游戏 Mod 或客户端图形依赖；各扩展间零跨扩展 Java 导入，统一通过宿主校验的 `ContractBus` 异步契约总线交互；仅 `ext/<id>/bridge/` 桥接笼允许导入第三方 Mod 或客户端渲染包（`appeng.`、`gregtech.`、`betterquesting.`、`net.minecraft.client.`、`org.lwjgl.`），彻底杜绝无头专用服 `NoClassDefFoundError`。
- **Core API `v4` 共享基础库 (`core.util.*`)**：为全站内置与第三方扩展提供纯 Java / MC 服务端工具集（`LoadedChunkTeScanner` 跨维度水平衡非 Tick TE 扫描器、`AtomicJsonStore` 原子落盘、`ExtReflectUtil` 有界反射缓存、`ExtCommandUtil` 1.7.10 命令错误可靠捕获、`JsonParams` 防恶意嵌套类型安全取值、`CoreCryptoUtil` 常量时间比对与 JSON 深度校验、`OutboundUrlGuard` DNS 解析 SSRF 护栏）。
- **高可用与可观测性能治理**：单扩展异常舱壁隔离、自动熔断与冷却重试、默认 **每 tick 1.0ms 全局 / 0.5ms 单扩展**时间预算、50ms 慢任务看门狗、管理控制台「每扩展 MSPT 账单」与「反射桥自检报告」、零订阅休眠与 `L1 / L2 / L3 / Custom` 动态带宽限流。

---

## 🛠 从源码构建

### 仓库结构
```text
GridDeck-GTNH/
├── docs/                            # 文档中心（部署指南、排障手册、扩展 SPI、兼容矩阵、架构蓝图与归档）
├── web/                             # 内嵌前端 SPA（Vite + Preact + TypeScript strict + Three.js + Vitest + PWA）
├── src/main/java/.../core/          # 平台微内核（Core API v4，零业务/模组/客户端依赖）
├── src/main/java/.../ext/           # 12 大核心内置扩展 + 8 大可选社区拓展（ServiceLoader 发现）
├── src/faulttest/                   # 故障注入测试扩展（仅 -PenableFaultTest 编译，绝不打入正式包）
└── src/test/                        # 全栈 JUnit 单元测试与 SPI 契约测试
```

### 构建与测试命令（需 Node.js 22+ 与 JDK 25）
```bash
# 方式 A：一键全栈构建（Gradle 自动调用 buildWebSpa 执行 npm ci / typecheck / build，并注入一致版本号）
./gradlew verifyCoreBoundary test build -x spotlessCheck

# 方式 B：显式分步执行前端测试 + 后端构建（CI 同款流程）
cd web && npm ci && npm run typecheck && npm test && npm run build && cd ..
./gradlew verifyCoreBoundary test build -PskipWebBuild -x spotlessCheck
```
- 正式构建产物输出至 `build/libs/griddeck-2.6.0.jar`（自动内置预压缩前端资源、`META-INF/LICENSE` 与 `META-INF/THIRD-PARTY-NOTICES.txt`）。
- `processResources` 内置强制门禁：若缺少 `src/main/resources/assets/griddeck/web/index.html` 或源码较构建产物更新，将直接中断构建防止发布残缺包。

---

## 📚 文档与分支归档

- 🌐 **[English Documentation (README.en.md)](README.en.md)**
- 📖 **[文档中心总索引](docs/README.md)** — 架构蓝图、需求基线 v1.4、GTNH 多版本调研及历史迭代任务书
- 🔧 **[反向代理与公网部署指南](docs/DEPLOYMENT_REVERSE_PROXY.md)** — Nginx / Caddy / Cloudflare Tunnel 生产配置与安全检查清单
- 🩺 **[故障排查手册](docs/TROUBLESHOOTING.md)** — 403 Host/Origin、纯服务端无主 AE 指派、反代 Cookie/IP、CSP 与 AI 代理、SecretVault 锁死恢复、Ollama SSRF 白名单
- 🧩 **[第三方扩展开发 SPI 指南](docs/EXTENSION_SPI.md)** — `GridDeckExtension`、`AccessMode`、`SessionQuery`、`core.util` 与 `verifyCoreBoundary` 规范
- 📋 **[v2.6.0 实机兼容矩阵](docs/COMPATIBILITY_v2.6.md)** — 纯原版 GTNH 2.9.0 与 14 个可选社区拓展的 20 条反射桥状态对照表
- 📝 **[完整更新日志](CHANGELOG.md)** — `v2.6.0` 及全部历史迭代记录
- 🌿 **分支与开源协议**：
  - `main`：GridDeck 2.x 主线（最新版 [`v2.6.0`](https://github.com/General-000/GridDeck-GTNH/releases/tag/v2.6.0)）
  - `legacy/v0.3`：早期单体型 WebAE 原型归档（标签 [`v0.3.0`](https://github.com/General-000/GridDeck-GTNH/releases/tag/v0.3.0)）
  - 📄 **开源协议**：本项目基于 [MIT License](LICENSE) 开源；内置第三方前端库声明见 [THIRD-PARTY-NOTICES.txt](src/main/resources/META-INF/THIRD-PARTY-NOTICES.txt)。
