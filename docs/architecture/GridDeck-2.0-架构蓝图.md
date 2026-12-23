# GridDeck 2.0 全功能可行性评估与架构实现蓝图

> **归档说明**：本文为 GridDeck 2.0 立项前的可行性评估原稿。最终发布的 **`v2.0.0` 正式版** 已严格收敛为 **100% 纯 GTNH 2.9.0 原版生态**（不适配任何非原版第三方额外 Mod；QQ 群机器人保留 Core SPI 预留位；以轻量零崩溃 `griddeck:link_scanner` + 网页监视器替代游戏内全息方块）。最终落地细节请以 [README.md](../../README.md) 与 [Wave 1~5 任务书](../archive/specs/v2/) 为准。

> **目标环境**：GTNH 2.9.0+（MC 1.7.10 · Forge `10.13.4.1614` · Java 25 / lwjgl3ify · Jabel Java 8 字节码 · Netty `4.0.10.Final` · 零 Mixin）
> **基线版本**：GridDeck `v1.0.0-alpha.9`（已落地 `Core P0` + `ext.ae` + `ext.rts` + `ext.vehicle`）
> **验证依据**：已对本地 `GTNH-2.9.0-Test/mods/` 核心 JAR 进行 `jar tf` / `javap` 字节码实测，所有 API 均已核实存在，不依赖任何 Mixin 侵入。

---

## 1. 总结论：全部可实现，且架构更干净

截图中的 **20 个侧边栏功能 + 9 个管理控制台子页 + 顶栏交互（多网络切换、预设、中/EN、浏览模式）**，在 GTNH 2.9.0 上 **100% 均可实现**，且可以无缝融入 GridDeck 现有的「微内核 + ContractBus 扩展隔离」体系：

- **直接复用并强化的已有能力（6 项）**：存储、流体、源质、合成处理器、样板编辑器、AE 下单、GT 机器（已有节点内扫描，升级为全网络全局视图）、基础平台状态与设置。
- **全新开发的新扩展能力（14 项 + 9 个运维子页）**：仪表盘自由网格、电力监控（无线电网+LSC）、网络拓扑 4 视图、全量配方库（IndexedDB）、双向聊天与截图、链接扫描器、监视器绑定预览、生产计划器、BetterQuesting 任务书（含 AE 提交/领奖）、AI 助手、自动化告警与历史、管理控制台完整 9 项（性能诊断/JVM 热点分析/QQ 机器人/服务端后台/玩家网络/资源中心）。
- **继续保留并深度联动的 GridDeck 独家优势**：
  - **3D 基地 RTS 沙盘**（Three.js 实景贴图 + 战争迷雾小地图 + 编队批控）—— 与「网络拓扑」「GT 机器」「链接扫描器」一键双向定位！
  - **实体载具编队**（侦察无人机 + 履带漫游车网页 WASD 直控）—— 可由 AI 助手 / 告警规则 / 3D 沙盘联动调度！
  - **单 JAR 内置前端 + 零 Mixin + 扩展热插拔 + L1/L2/L3 带宽节流** —— 不需要额外下载解压外部 ZIP，也不污染 `core/` 边界。

### ⚠️ GTNH 2.9.0 实测需要注意的 4 个真实边界

| 项目 | GTNH 2.9.0 实测现状 | GridDeck 解决策略 |
|---|---|---|
| **Spark 性能分析** | GTNH 2.9.0 默认整合包**未预装 Spark**（预装的是 `Opis 1.4.12` 与 `LagGoggles 4.17.0`） | **内置零依赖 JVM `ThreadMXBean` 热点采样器 + MSPT 分段探针**（开箱即用，支持两次采样对比与 AI 诊断）；同时保留反射桥接，若服主自行安装 Spark 1.7.10 则自动启用 Spark 数据源 |
| **无线蒸汽监控** | GT5U 无线 EU (`WirelessNetworkManager`) 与 LSC (`MTELapotronicSuperCapacitor`) **原生存在**；无线蒸汽网 (SNL) 为可选第三方模组 | 电力页以 **GT 无线 EU + LSC 超级电容 + AE2 电网 + GT 电池箱/发电多方块** 为核心；可选反射检测蒸汽网络模组，存在才显示，绝不伪造容量数据 |
| **QQ 群机器人 & 外部告警** | 需要服主提供机器人凭证（QQ 官方 Bot AppID/Secret 或 OneBot v11 地址） | **双协议适配**：优先支持 **QQ 开放平台官方 WebSocket 网关**（无需公网回调/第三方进程），同时兼容 **OneBot v11 (NapCat/Lagrange)**；所有密钥使用服务端 **AES-GCM** 加密落盘，前端永不回显明文 |
| **AI 助手** | 需要外部 LLM API（支持 OpenAI-compatible / Gemini / Anthropic） | **双模式**：管理员服务端共享加密多 Profile（故障自动切换） + 浏览器个人直连模式；**离线/未配置 Key 时自动降级本地规则词库**，所有写操作（下单/取出/执行）强制服务端确认令牌 |

---

## 2. 全量 20 项侧边栏功能可行性与技术落地方案

| # | 功能模块 | 当前状态 | 可行性 | 归属扩展 | GTNH 2.9.0 实测 API 与核心实现方案 |
|---|---|---|---|---|---|
| 1 | **仪表盘 (Dashboard)** | 🆕 需新建 | ✅ 100% | `core` Shell + UI 引擎 | 引入轻量可拖拽网格（如自研/轻量 GridStack 风格布局，按需 lazy-load），支持自由增删/锁定/自适应组件（网络健康核心、电力流向、存储矩阵、GT 机群、CPU 队列、在线玩家、服务器体征、便签），所有卡片只消费各扩展既有推送快照，**零额外服务端 Tick 开销**；支持主题/布局预设与浏览模式 |
| 2 | **存储 (Storage)** | 🟡 已有需增强 | ✅ 100% | `ext.ae` | 在现有 `AeTerminalPanel` 基础上拆分出「存储容量概览（字节/类型/驱动器占比）」+「物品库存明细」，支持多 AE 网络**分开/合并**聚合、高级过滤、保留拼音搜索与中键快速下单 |
| 3 | **流体库存 (Fluid)** | 🟡 已有需增强 | ✅ 100% | `ext.ae` | 现有 `AEStackTypeRegistry` 已统一采集流体；新增独立侧边栏流体页：总量概览卡片 + **钉选流体变化趋势折线图**（服务端环形缓冲区采样）+ 流体明细与 AE2FC 下单入口 |
| 4 | **源质 (Essentia)** | 🟡 已有需增强 | ✅ 100% | `ext.ae` | 实测 `thaumicenergistics-1.7.68-GTNH.jar` + `Thaumcraft-4.2.3.5.jar` 均存在；在现有 `IAEStack` 采集上增加独立源质页，补充 **Thaumcraft `Aspect` 颜色、图标渲染采集与元素分类筛选** |
| 5 | **合成处理器 (CPUs)** | 🟡 已有需增强 | ✅ 100% | `ext.ae` | 现有 `AeCpuPanel` 已有实时状态与暂停/取消；新增：**CPU 历史任务与繁忙率持久化环形存储**（最长 14 天，写本地轻量 JSONL/SQLite）、详情抽屉、1h/6h/24h/7d/14d 容量窗口、并发峰值 / P50 / P95 耗时估算，并严格区分 `unknown` / `truncated` 语义 |
| 6 | **电力 (Power)** | 🆕 需新建 | ✅ 100% | `ext.gt` (新) | **已通过 `javap` 实测确认**：<br>• `gregtech.common.misc.WirelessNetworkManager.getUserEU(UUID)` 读取 GT5U 无线 EU（`BigInteger`）<br>• `kekztech.common.tileentities.MTELapotronicSuperCapacitor` 读取 `getStored()` / `getEnergyCapacity()` / `getEnergyInputValues()` / `getEnergyOutputValues()` / `isWireless_mode()`<br>• `appeng.api.networking.energy.IEnergyGrid` 读取 AE 电网储能与均耗<br>后端按固定窗口采样 EU/t 速率，前端展示双序列趋势图与目标阈值告警 |
| 7 | **网络拓扑 (Topology)** | 🆕 需新建 | ✅ 100% | `ext.ae` + `ext.rts` | **已通过 `javap` 实测确认**：遍历 `IGrid.getNodes()` + `appeng.me.GridNode.usedChannels()` + `IPathingGrid` + `appeng.parts.p2p.PartP2PTunnel` (`freq`/`isOutput()`)。<br>提供 **4 种视图**：① 频道预算逻辑图（控制器→32 致密干→4×8 智能车道→设备角色舱）② 空间分区视图 ③ P2P 频率配对表（支持 CSV 导出）④ 2D 世界地图+AE 透视层，**且独创一键「在 3D RTS 沙盘中聚焦」** |
| 8 | **GT 机器 (GT Machines)** | 🟡 已有需增强 | ✅ 100% | `ext.gt` (新) | 现有 `ext.rts` 已实现 GT5U `IGregTechTileEntity`/`IMetaTileEntity` 反射读取（进度、维护 6 项、配方、仓室）；抽离升级为独立 `ext.gt` 扩展，提供全网络/多锚点覆盖范围内的 **GT 机器全局搜索/筛选/排序表**（名称、状态、进度条、当前配方、输入输出仓物品与流体、维护告警），通过 `ContractBus` 与 `ext.rts` 共享（远程启停/维修/3D 跳转） |
| 9 | **配方 (Recipes)** | 🆕 需新建 | ✅ 100% | `ext.recipe` (新) | **客户端采集 + 服务端权威落盘 + 浏览器 IndexedDB 分块同步**：<br>• 服务端直接反射读取 `RecipeMaps`（含 GT5U / BartWorks / GoodGenerator / TecTech / Lanthanides / Intergalactic）+ 客户端补采 NEI/工作台配方上传落盘<br>• 前端点击「获取配方」按 chunk 流式写入 **IndexedDB**，本地零延迟模糊搜索（拼音/英文/ID/机器类别筛选），支持合并/缩略/详细视图与**一键导入样板编辑器** |
| 10 | **样板编辑器 (Pattern)** | 🟡 已有需增强 | ✅ 100% | `ext.ae` | 将现有 `AePatternTermPanel` + `AeInterfacePanel` 升级为 **三栏专业工作台**：<br>• 左栏：配方库搜索 / 网络现有样板切换<br>• 中栏：3×3 合成 & 9×3 处理编辑器，**支持原槽位编辑回写（不耗新空白样板）**，**原生适配 GTNH 2.9.0 已安装的 `programmablehatches-0.2.1p9.jar`（`prog_circuit` / 不消耗模具标记 `∞`）**<br>• 右栏：方块/面板 ME 接口槽位管理 + 拖放交换 + **54 格跨接口持久化样板缓存区**（服务端安全托管物理样板，非复制） |
| 11 | **AE 下单 (Ordering)** | 🟡 已有需增强 | ✅ 100% | `ext.ae` | 整合现有下单弹窗、合成树、历史记录为独立下单中心：指定 CPU / 自动分配 + 「按样板」「按物品」「递归材料缺口树」三标签页 + `ICraftingLink` 实时进度追踪 + 历史订单「再次下单」 |
| 12 | **聊天 (Chat)** | 🆕 需新建 | ✅ 100% | `ext.social` (新) | 监听 Forge `ServerChatEvent` + 在线玩家列表，实现 **网页 ↔ 游戏内实时双向聊天**（消息前缀 `[Web]`），并支持客户端命令把游戏窗口截图上传到服务端鉴权缓存，直接在网页聊天流中看大图 |
| 13 | **链接扫描器 (Scanner)** | 🆕 需新建 | ✅ 100% | `ext.rts` / `ext.gt` | 新增轻量游戏内物品「**网格链接扫描器**」（手持右键/Shift+右键扫描并收藏 GT 机器、LSC、AE 控制器、跨维度设备并命名别名）；网页端展示所有扫描收藏点、分类筛选、坐标状态，**可一键在 3D RTS 沙盘定位**（OP/配置许可支持游戏内传送） |
| 14 | **监视器绑定 (Monitor)** | 🆕 需新建 | ✅ 100% | `ext.monitor` (新) | 设计为 **「遥测看板槽位绑定系统」**：玩家可为关键指标（特定物品库存、无线 EU、LSC 电量、GT 产线进度、CPU 负载）创建绑定槽位，在网页端以数值/进度/折线/柱状/饼图/表格（≤240 点）预览，同时作为仪表盘数据源；后续可选配轻量游戏内显示牌方块（采用安全纯文字/低开销 2D 渲染，绝不引入客户端崩溃风险） |
| 15 | **计划器 (Planner)** | 🆕 需新建 | ✅ 100% | `ext.planner` (新) | 基地生产/阶段目标待办与材料计划器：支持分组、勾选进度、关联物品数量与 **AE 库存实时缺口对比**、一键跳 AE 下单，并与 AI 助手共享读写契约（可同步探索兼容 GTNH 2.9.0 自带的 `gtnhplanner-server-share-1.0.0.jar`） |
| 16 | **任务书 (Questbook)** | 🆕 需新建 | ✅ 100% | `ext.quest` (新) | **已通过 `javap` 实测 `BetterQuesting-3.8.92-GTNH.jar`**：直接读取 `QuestDatabase.INSTANCE`、`QuestLineDatabase.INSTANCE`、`PartyManager.INSTANCE`。<br>• 三栏 UI：任务线列表（含完成数 `12/42`）\| 可缩放拖拽 Canvas/SVG 路线图（主线菱形、外章虚线幽灵节点、悬停高亮前后置）\| 任务详情侧栏<br>• **深度 AE 联动**：从 AE 库存直接提交物品/流体（含**虚拟 Escrow 锁定防并发丢物**）、流体单元换算、前置链式提交、以及纯物品/多选一奖励一键 **「领取至 AE 网络」**（空间不足拒绝回滚，访客禁用） |
| 17 | **AI 助手 (AI Assistant)** | 🆕 需新建 | ✅ 100% | `ext.ai` (新) | 通过 `ContractBus` 统一调用各扩展能力（查 AE 库存、查配方、查电力、查 GT 故障、查计划、查任务、生成只读「基地运维简报」、发起下单/批量下单/取出物品/计划管理）。<br>• **多协议 HTTP 客户端**：原生支持 **OpenAI-compatible / Gemini / Anthropic**，服务端多 Profile 加密配置（AES-GCM + 故障切换）+ 浏览器个人直连双模式<br>• **安全护栏**：结构化 JSON 意图解析 + 离线规则词库兜底 + 写操作强制候选列表二次确认 + 访客严格只读 + 可选联网搜索 |
| 18 | **告警历史 (Alerts)** | 🆕 需新建 | ✅ 100% | `ext.alerts` (新) | 统一事件规则引擎（订阅各扩展 `ContractBus` 事件：AE 字节 ≥90%、无线 EU 骤降、GT 机器维护故障/停机、CPU 任务卡死/完成、TPS < 15、载具失联）。<br>• **多通道分发**：网页 Toast + 浏览器系统通知 + 游戏内聊天/HUD 弹窗 + QQ 机器人 + 通用 Webhook (飞书/钉钉/Discord/企微/SMTP)<br>• 所有触发记录持久化分页检索，外部 Webhook/密钥仅存服务端并脱敏 |
| 19 | **管理控制台 (Admin)** | 🟡 已有基础需大升级 | ✅ 100% | `core` + `ext.ops` (新) | 完整实现截图中全部 **9 个管理子标签页**（详见第 3 节逐项拆解），严格基于 OP / 管理员角色鉴权与操作审计 |
| 20 | **设置 (Settings)** | 🟡 已有需增强 | ✅ 100% | `core` Shell | 整合为统一设置中心：**中/EN 双语切换**、外观主题与一键设计预设、浏览模式、布局与偏好 JSON 导入导出、图标缓存与本机目录、AI Profile 与告警规则配置、**保留 GridDeck 独有的 `L1/L2/L3/Custom` 带宽治理抽屉**、PWA 移动端适配 |

---

## 3. 管理控制台 9 大子模块（截图 1 逐项拆解）

| # | 子标签页 | 实现方案与核心亮点 |
|---|---|---|
| 1 | **状态** | 汇总 Web HTTP/WS 服务状态、运行时间、在线连接数、已加载扩展启停状态（支持热启停）、当前网络与磁盘缓存用量 |
| 2 | **运维刷新** | 按网络/按扩展手动触发全量或增量快照重采（AE / GT / 拓扑 / 任务书 / 电力）、手动清理过期缓存，展示每次刷新耗时与结果 |
| 3 | **服务** | 查看与热更新非重启类配置、重启 HTTP/WS 监听、签发/管理/撤销 **主人 Token / 访客只读 Token / 6 位配对码** |
| 4 | **性能诊断** | **完整还原并超越截图 1**：<br>• 顶栏 6 KPI：`TPS`、`MSPT`、`任务队列`、`本 tick 任务`、`活跃网络`、`快照缓存条目`<br>• 配置摘要栏（各模块刷新周期与 Tick 预算）<br>• **Tick 阶段耗时表**（`serverTasks` / `snapshotScheduler` / `metrics` / 各扩展 Tick 探针：最近/平均/最大 ms、MSPT 占比、累计次数）<br>• **快照采集耗时表**（`ae` / `gt` / `power` / `topology` / `rts` 分项耗时）<br>• **网络健康诊断**（保守四态 `healthy` / `degraded` / `failed` / `unknown`）+ 可选性能日志落盘 |
| 5 | **Spark 性能分析** | **双引擎方案**：<br>① **内置零依赖 JVM 采样器**：使用 `ManagementFactory.getThreadMXBean()` 对 Server Thread 按 10~20ms 间隔采样堆栈，自动按模组包名分类（GT / AE2 / MC / GridDeck / 其他）输出热点方法、火焰占比、**两次采样 Diff 对比**、以及可选调用 `ext.ai` 生成瓶颈分析建议；<br>② **外部插件自动桥接**：反射探测服务器是否安装了 `Spark 1.7.10` / `LagGoggles` / `Opis`，若已安装则提供联动入口 |
| 6 | **QQ 群机器人** | **纯 Java Netty 实现（零额外重型依赖）**，支持两种接入模式二选一：<br>① **QQ 开放平台官方 Bot**：服务端主动连接官方 WebSocket Gateway（免公网 IP/HTTPS 回调，内置「获取目标 ID」短时监听）<br>② **OneBot v11 客户端/正向 WS**（适配 NapCat / Lagrange 等自托管生态）<br>功能：群内查 TPS/在线人数与名单/JVM 内存/运行时长、群内 AI 对话（按群+用户隔离会话与冷却）、定时状态播报、手动发公告、告警转发、AES-GCM 密钥加密、审计日志与严格只读权限隔离（绝不允许从 QQ 执行 OP 命令） |
| 7 | **服务端后台** | **仅 OP 可见**：在浏览器执行服务端控制台命令（经主线程安全分发并捕获返回输出）、实时控制台日志流、**共享常用命令收藏**、按在线/离线/全部筛选并一键插入玩家名或 UUID、高危命令（`/stop` `/op` `/ban` `/kill` 等）强制二次确认 + 有界审计日志 |
| 8 | **玩家网络** | **多玩家 / 多 AE 网络治理**（对应截图顶部 `星港主网络` 下拉切换器）：支持每个玩家/团队注册多个独立 AE 网络（按「核心锚点」或「ME 控制器」绑定并自定义名称），管理 Owner / 访客 ACL 权限、最大网络数与离线区块状态检测 |
| 9 | **资源** | 统一资源管理中心：① 配方库版本、上传进度与清空 ② 图标材质包（客户端 FBO 渲染上传、本地目录读取、NESQL PNG 导入、ZIP 打包导入导出，**修复 GT++/MetaItem 缺图问题**）③ 世界地图与 3D 贴图缓存管理 |

---

## 4. 微内核 + 扩展架构全景图（零破坏升级）

GridDeck 始终死守 **`core/` 零业务、零模组依赖** 与 **扩展间零直接 Java import（全走 `ContractBus`）** 两条铁律。升级后整体扩展版图如下：

```mermaid
flowchart TB
    subgraph Web["GridDeck Web 2.0 (React + Vite 按需懒加载单 JAR 内嵌)"]
        Shell["Core Shell: 侧边栏20项 + 顶栏多网络/预设/中EN/浏览模式 + 主题引擎 + 自由仪表盘"]
        LazyPanels["按需分包面板: AE / 电力 / 拓扑 / GT / 配方(IDB) / 样板 / 任务书 / AI / 聊天 / 告警 / 运维 / 3D RTS / 载具"]
    end

    subgraph Core["GridDeck Core (微内核 · verifyCoreBoundary 强制零模组依赖)"]
        Net["Netty HTTP + 双帧 WS (JSON/Binary) + L1/L2/L3 带宽节流"]
        Auth["多角色鉴权 (Owner / Guest只读 / OP管理员) + AES-GCM 密钥保险库"]
        Bus["ContractBus v2 (跨扩展请求/响应 + 事件发布订阅)"]
        Perf["Tick 预算调度器 + 分阶段耗时/MSPT 实时探针 + AssetCache"]
        NetRegistry["多网络/多锚点抽象注册表"]
    end

    subgraph Existing["既有核心扩展 (保留强化)"]
        AE["ext.ae: 存储/流体/源质 + CPU历史 + 3栏样板(+ProgHatch) + 下单 + 拓扑"]
        RTS["ext.rts: 独家 3D 沙盘 + 实景贴图 + 迷雾小地图 + 链接扫描器定位"]
        VEH["ext.vehicle: 独家 无人机 + 履带漫游车 WASD 网页直控"]
    end

    subgraph NewExts["新增领域扩展 (独立热插拔 · 零耦合)"]
        GT["ext.gt: 全局 GT 机器 + 无线EU/LSC 电力监控 + 链接扫描器"]
        REC["ext.recipe: GT/NEI 配方采集落盘 + 分块同步"]
        QUEST["ext.quest: BetterQuesting 路线图 + AE Escrow 提交/领奖"]
        PLAN["ext.planner + ext.monitor: 生产计划器 + 遥测看板绑定预览"]
        SOCIAL["ext.social + ext.alerts: 双向聊天/截图 + 自动化告警引擎"]
        OPS["ext.ops: 管理控制台9项 + 内置JVM热点分析 + QQ机器人 + 服务端后台"]
        AI["ext.ai: 多模型 AI 助手 (OpenAI/Gemini/Anthropic) + ContractBus 工具调用"]
    end

    Web <--> Net
    Core <--> Existing
    Core <--> NewExts
    Existing <-. ContractBus .-> NewExts
```

---

## 5. 分阶段实施路线图（推荐 5 个 Wave 稳步交付）

每完成一个 Wave 都按 GridDeck 铁律执行：**编译 + 单元测试 + 架构边界校验 + 本地 GTNH 2.9.0 实服启动验真 + 浏览器实机交互验收 + 同 SHA 推送 GitHub 与发布版本**，确保每个里程碑都稳定可用、绝不烂尾。

### Wave 1：平台底座升级 + UI 2.0 换壳 + 运维性能诊断中心（先搭好骨架与颜值）
- **Core & Shell 升级**：
  - 升级左侧可折叠专业侧边栏（对标截图暗黑青蓝赛博工业风）+ 顶栏（**多网络切换器**、预设、浏览模式、**中/EN 国际化**、连接状态、全屏）
  - 完善 **多网络注册表** + **Owner / Guest 只读 / OP 管理员** 三级权限模型 + **AES-GCM 服务端密钥保险库**
  - 核心嵌入 **Tick 阶段耗时探针 + 快照耗时探针**（零开销纳秒级滑动统计）
- **仪表盘（Dashboard）**：可拖拽自定义 Widget 网格 + 组合监控卡 + 主题预设 + 布局 JSON 导入导出
- **管理控制台核心 6 项**：状态、运维刷新、服务、**性能诊断（完整还原截图 1）**、服务端后台（OP 命令+审计）、玩家网络、资源中心
- **性能分析器**：内置零依赖 **JVM `ThreadMXBean` 热点采样与对比** + Spark/LagGoggles 反射兼容

### Wave 2：AE 终极强化 + 电力监控 + 全局 GT 机器 + 网络拓扑
- **`ext.ae` 强化**：
  - 拆分独立的 **存储 / 流体库存（带钉选趋势）/ 源质（带 Aspect 图标）** 页面 + 多网络分开/合并
  - **合成处理器历史与 14 天容量分析**
  - **三栏样板工作台**（原槽回写 + 54 格跨接口持久化缓存 + `ProgrammableHatches` 兼容）+ 独立 **AE 下单中心**
  - **网络拓扑 4 视图**（频道预算逻辑图 / 空间分区 / P2P 频率表 / 世界地图+AE 透视层）并打通 **一键跳转 3D RTS 沙盘**
- **`ext.gt` 新扩展**：
  - **电力监控**（GT5U 无线 EU + LSC 超级电容 + AE2 电网 + 双序列趋势图）
  - **全局 GT 机器监控表**（与 RTS 共享后端，支持远程控制与 3D 定位）
  - **链接扫描器**（游戏内扫描收藏方块 + 网页列表 + RTS 定位）

### Wave 3：全量配方库（IndexedDB）+ BetterQuesting 任务书 + 计划器 & 监视器绑定
- **`ext.recipe`**：GT5U `RecipeMaps` + 客户端 NEI 配方采集落盘 → 浏览器 IndexedDB 分块同步 → 毫秒级模糊搜索 + 一键填样板；图标材质包全面增强（兼容 NESQL 导入与 GT++ MetaItem 渲染）
- **`ext.quest`**：BetterQuesting 完整三栏路线图 + 网页端 AE 提交（含虚拟 Escrow 锁防并发）+ 流体单元换算 + 链式前置提交 + 奖励一键「领取至 AE 网络」
- **`ext.planner` + `ext.monitor`**：生产计划器（关联 AE 缺口）+ 遥测监视器槽位绑定与多图表只读预览

### Wave 4：告警引擎 + 双向聊天/截图 + QQ 群机器人
- **`ext.alerts`**：全扩展事件订阅 + 可视化告警规则编辑器 + 告警历史页 + 多通道推送（浏览器通知 / 游戏内聊天与 HUD / Webhook / SMTP）
- **`ext.social`**：网页 ↔ 游戏内实时双向聊天 + 在线玩家列表 + 游戏内截图分享预览
- **`ext.ops` QQ 机器人**：QQ 开放平台官方 WebSocket 网关 + OneBot v11 双模式、群查服/定时播报/公告/告警转发/会话审计

### Wave 5：多模型 AI 助手 + 全栈联动抛光
- **`ext.ai`**：
  - 支持 OpenAI-compatible / Gemini / Anthropic，服务端共享多 Profile 故障切换 + 浏览器个人直连 + 离线本地词库回退
  - 全域工具流：查库存/配方/电力/GT 故障/任务书、一键生成「基地运维简报」、下单/批量下单/取出物品/创建计划（强制候选确认）
  - 与 **Spark/JVM 性能分析**（AI 瓶颈诊断）、**QQ 群机器人**（群内受控只读 AI 问答）、**RTS 沙盘 & 载具**（自然语言调度无人机巡检/定位故障机器）全面联动！
- **PWA 移动端适配**与终极压测发布 `v2.0.0`。
