<div align="center">

# GridDeck（网格中枢）

**面向 GT New Horizons 2.9.0+ 的全栈微内核网页与 3D RTS 基地指挥控制平台**

[![Release](https://img.shields.io/github/v/release/General-000/GridDeck-GTNH?style=flat-square&color=0891b2&label=Release)](https://github.com/General-000/GridDeck-GTNH/releases/latest)
[![CI Build](https://img.shields.io/github/actions/workflow/status/General-000/GridDeck-GTNH/build.yml?branch=main&style=flat-square&label=CI%20Build)](https://github.com/General-000/GridDeck-GTNH/actions/workflows/build.yml)
[![GTNH](https://img.shields.io/badge/GTNH-2.9.0%2B%20%E7%BA%AF%E5%8E%9F%E7%89%88-10b981?style=flat-square)](https://github.com/GTNewHorizons/GT-New-Horizons-Modpack)
[![MC](https://img.shields.io/badge/MC%201.7.10-Forge%20%C2%B7%20Java%2025-6366f1?style=flat-square)](#环境要求)
[![Zero Mixin](https://img.shields.io/badge/%E9%9B%B6%20Mixin-%E5%8D%95%E5%8C%85%E5%8F%8C%E7%AB%AF%20JAR-f59e0b?style=flat-square)](#核心架构)

> **核心理念**：主体只是稳定的微内核平台，所有业务能力均以零耦合扩展热插拔运行。  
> **纯 GTNH 2.9.0 原版生态** · 零 Mixin · 零外部 CDN · 内置预压缩 PWA 前端 · 单端口 HTTP + WebSocket 双帧复用

[快速安装](#-快速上手) · [功能一览](#-全站-12-大内置扩展与功能矩阵) · [实机截图](#-实机界面预览) · [命令手册](#-游戏内命令-gd) · [文档中心](docs/README.md) · [更新日志](CHANGELOG.md)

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

### 环境要求
- **整合包**：GT New Horizons **2.9.0+**（Minecraft `1.7.10` · Forge `10.13.4.1614` · lwjgl3ify / Java 25）
- **安装方式**：**双端单包 JAR**（服务端与客户端均放入同一份 JAR，零额外前置 Mod）

### 三步启用
1. 前往 [**Releases**](https://github.com/General-000/GridDeck-GTNH/releases/latest) 下载最新的 `griddeck-2.3.0.jar`（Beta 测试版）。
2. 将 JAR 放入服务端与客户端的 `mods/` 目录并启动游戏（默认监听 `http://127.0.0.1:8090`，可在 `config/griddeck.cfg` 修改绑定地址与端口）。
3. 在游戏内（或服务端控制台）输入 `/gd code`（控制台使用 `/gd code <玩家名>`）获取 6 位一次性登录码，浏览器打开 **`http://127.0.0.1:8090`** 即可登录；也可使用 `/gd passwd <密码>` 或 `/gd token` 长期访问。

> 💡 **单人存档**：在 `config/griddeck.cfg` 开启本地直连时可直接免密进入；**独立服务器**默认强制鉴权，建议配合反代 HTTPS 访问，支持主令牌 (`gdo_`) 与只读访客令牌 (`gdg_`) 权限隔离。

---

## 🧩 全站 12 大内置扩展与功能矩阵

GridDeck 2.x 提供 **22 个正式侧边栏入口**（支持全站中文/英文双语、10 套浅色/柔灰/工业主题 + 自定义调色盘、轻盈/立体/扁平三档质感、字体与字号自定义、自由拖拽仪表盘、浏览模式与离线 PWA）：

| 分类 | 扩展 ID | 核心能力 |
|---|---|---|
| **独家空间与载具** | `ext.rts` | 可升级 3D 视野节点（T1 16 / T2 32 / T3 64 + 区块常驻卡）、Three.js 3D 基地沙盘（真实方块贴图 ↔ 简模、战争迷雾小地图、框选编队、GT5U 批量调度与 AE 补货） |
| | `ext.vehicle` | 空中四旋翼无人机（Mk.I/II 悬停越障巡航）+ 陆地重型履带车（Mk.I/II 16 航点巡航 + 网页 WASD / 方向盘 650ms 失联自动刹车直控），自动同步 3D 移动视野 |
| **AE2 物流套件** | `ext.ae` | 现代 `IAEStack` 物品/流体/源质终端（中文名同步 + 拼音检索）、独立流体趋势图、Thaumcraft 真实 Aspect 色彩源质页、CPU 14 天历史与 P50/P95 容量规划、三栏样板工作台（原槽覆写不耗空白样板 / 跨接口槽位交换 / 54 格物理缓存）、独立下单中心、**网络拓扑 4 视图**（含 P2P CSV 导出与 2D 透视层） |
| **GregTech 工业** | `ext.gt` | GT5U 无线 EU + LSC 兰波顿超容趋势监控、已加载区块 GT 机器故障/6 项维护/远程启停监控、轻量零崩溃游戏内链接扫描器 (`griddeck:link_scanner`)，全视图支持一键 `🎯 3D 定位` |
| **配方 / 任务 / 规划** | `ext.recipe` | 纯反射采集 GT5U `RecipeMap.ALL_RECIPE_MAPS`（337 分类）+ 原版熔炉/工作台，400 条/块磁盘索引 + 浏览器 IndexedDB 毫秒级模糊检索，一键导入 `9×3` / `3×3` 样板编辑器 |
| | `ext.quest` | 纯反射适配原版 BetterQuesting：交互式缩放 SVG 前置路线图、AE 库存实时对比、**Virtual Escrow 原子化 AE 扣除提交/退还**与 `simulate_inject` 防溢领奖入网 |
| | `ext.planner` | 持久化工业产线计划分组、勾选与目标材料 AE 实时缺口进度条（一键跳转 AE 下单） |
| | `ext.monitor` | 零游戏内方块网页遥测监视器绑定：240 点环形历史采样 + 6 种实时 SVG 预览图（数值/进度/折线/柱状/饼图/表格） |
| **协作、告警与 AI** | `ext.social` | 挂接原版 Forge `ServerChatEvent` 的网页 ↔ 游戏双向实时聊天、在线玩家目录（坐标 3D 定位）、认证截图上传灯箱（PNG/JPEG/WEBP 魔数校验 + 30 张 FIFO 淘汰） |
| | `ext.alerts` | 6 指标跨扩展规则引擎（TPS / MSPT / LSC / 故障机器 / AE 功耗 / 载具电量）、500 条持久化历史、全局网页 Toast + 浏览器桌面通知 + 游戏内转发 + AES-256-GCM 加密多模板 Webhook（Generic / Discord / 飞书 / 钉钉） |
| | `ext.ai` | **多模型 AI 工业指挥官**：支持 OpenAI 兼容 / Gemini / Anthropic 三协议，提供 OP 共享多配置故障切换（AES-256-GCM 加密）/ 浏览器个人直连 / 零密钥离线工业词典回退；内置只读基地运维简报与强制 5 分钟二次确认制写操作（AE 下单、取货防满原子回滚、计划器、载具调度） |
| **平台微内核与运维** | `core` (+ `ext.example`) | 9 标签页 OP 管理控制台：分阶段 TPS/MSPT 诊断、内置零依赖 JVM 热点采样与对比（一键「🤖 AI 瓶颈解读」）、高危二次确认服务端后台、Owner/Guest 令牌管理、多网络 ACL、资源缓存中心、L1/L2/L3 带宽分级与 QQ 群机器人 SPI 预留位 |

---

## ⌨️ 游戏内命令 (`/gd`)

别名：`/griddeck`

| 命令 | 权限 | 说明 |
|---|---|---|
| `/gd code [玩家名]` | 所有玩家 / 控制台 | 生成 5 分钟有效 6 位一次性网页登录码 |
| `/gd passwd <密码>` | 所有玩家 | 设置长期网页登录密码（PBKDF2-HMAC-SHA256 哈希存储） |
| `/gd sync` | 所有玩家 / 控制台 | 向在线中文客户端触发 `zh_CN` 全量汉化与 32×32 图标同步，并查看缓存统计 |
| `/gd token [guest <名>] [小时]` | 所有玩家 | 签发主人 (`gdo_`) 或只读访客 (`gdg_`) 访问令牌（支持 `list` / `revoke <id>`） |
| `/gd ext list` | OP | 查看全部 12 个扩展的状态、版本与运行模式 |
| `/gd ext enable\|disable <id> [persist]` | OP | 动态启停扩展（禁用后保留存档方块；加 `persist` 写入配置文件） |
| `/gd ext reset\|reload [id]` | OP | 重置熔断计数或重新评估 `WAITING_DEP` 依赖 |

---

## 🏛 核心架构

- **严格微内核隔离（`verifyCoreBoundary` 编译期硬门禁）**：`core/` 零任何游戏 Mod 或业务扩展依赖；所有扩展间交互统一通过宿主校验的 `ContractBus` 异步契约总线完成，零跨扩展 Java 导入。
- **高可用运行治理**：单扩展异常舱壁隔离、自动熔断与冷却重试、每 tick 2ms 全局 / 1ms 单扩展时间预算、50ms 主线程慢任务看门狗、零订阅休眠与 `L1 / L2 / L3 / Custom` 动态带宽限流。
- **纵深安全设计**：Web 认证采用 `HttpOnly Cookie` + 访客只读路由器层强拦截；LLM API Key 与 Webhook URL 全部经由 Core `SecretVault`（AES-256-GCM）落盘加密且前端永不回传明文；AI 写操作与后台高危命令均强制二次确认与审计日志。

---

## 🛠 从源码构建

### 仓库结构
```text
GridDeck-GTNH/
├── docs/                            # 文档中心（架构蓝图、GTNH 调研、实机截图与历史任务书归档）
├── web/                             # 内嵌前端 SPA（Vite + Preact + TypeScript + Three.js + PWA）
├── src/main/java/.../core/          # 平台微内核（零业务/模组依赖）
├── src/main/java/.../ext/           # 12 大内置业务扩展（ServiceLoader 发现）
├── src/faulttest/                   # 故障注入测试扩展（仅 -PenableFaultTest 编译，不打入正式包）
└── src/test/                        # 100 项全栈 JUnit 单元测试与 SPI 契约测试
```

### 构建命令（需 Node.js 22+ 与 JDK 25）
```bash
# 1. 构建前端 SPA 并预生成 .gz 静态资源
cd web && npm install && npm run build && cd ..

# 2. 执行包边界门禁 + 全部 100 项单元测试 + 打正式双端 JAR
./gradlew verifyCoreBoundary test build -x spotlessCheck
```
正式构建产物输出至 `build/libs/griddeck-<version>.jar`。

---

## 📚 文档与分支归档

- 📖 **[文档中心索引](docs/README.md)** — 架构蓝图、需求基线 v1.4、GTNH 多版本调研及历史迭代任务书
- 📝 **[完整更新日志](CHANGELOG.md)** — `v2.1.0` 及全部历史迭代记录
- 🌿 **分支说明**：
  - `main`：GridDeck 2.x 当前开发/测试主线（最新版 [`v2.2.0`](https://github.com/General-000/GridDeck-GTNH/releases/tag/v2.2.0)，处于实机测试与持续打磨阶段）
  - `legacy/v0.3`：早期单体型 WebAE 原型归档（标签 [`v0.3.0`](https://github.com/General-000/GridDeck-GTNH/releases/tag/v0.3.0)）
