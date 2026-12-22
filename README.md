# GridDeck（网格中枢）

面向 **GT New Horizons 2.9.0+**（Minecraft 1.7.10 · Forge `10.13.4.1614` · Java 25 / lwjgl3ify）的**可扩展网页与基地指挥控制平台**。

> **核心定位**：**主体只是平台，功能全部是扩展。主体负责让所有扩展兼容、稳定地跑起来。**  
> 零 Mixin · 轻量双端单包 JAR · 单端口 HTTP + WebSocket（Text JSON + Binary 12B 双帧复用）

---

## 分支与版本说明

| 分支 / 标签 | 说明 |
|---|---|
| `main`（当前 **`2.0.0` 正式稳定版**） | 全栈 **GridDeck 2.0 微内核基地指挥控制平台（Core API v3 · 纯 GTNH 2.9.0 原版 · 全部 12 大内置扩展 · 20+2 全功能入口 + PWA 离线清单）**：`ext.ae`（存储/流体/源质/CPU 14 天/三栏样板 54 格缓存/下单/拓扑 4 视图）+ `ext.gt`（无线 EU/LSC 电力/全局机器/链接扫描器）+ `ext.recipe`（GT5U 337 分类分块配方库 + IndexedDB）+ `ext.quest`（BetterQuesting 任务书与 AE Escrow 提交领奖）+ `ext.planner`（计划器）+ `ext.monitor`（网页监视器绑定）+ `ext.social`（双向聊天与截图）+ `ext.alerts`（多通道规则告警与加密 Webhook）+ `ext.ai`（多模型 AI 工业指挥官与确认制全栈工具流）+ `ext.rts`（3D 指挥沙盘）+ `ext.vehicle`（无人机与陆地履带车） |
| `legacy/v0.3` / 标签 `v0.3.0` | 早期单体型 WebAE 原型归档（完整保留，可随时切回或下载 Release JAR） |

---

## 当前已完成：P0 平台主体（`1.0.0-alpha.1`）

- **单端口双帧通信（Netty `4.0.10.Final`）**：
  - HTTP/1.1 托管预压缩 `.gz` SPA 静态资源、带 `ETag` 的 32×32 PNG 图标缓存、`/api/auth/*`（`HttpOnly Cookie`）、`/api/health`（非 OP 自动脱敏）；
  - 单条 WebSocket `/ws` 同时承载文本 JSON 帧与 12 字节头二进制帧（支持手动 Deflate 压缩、每会话独立 Channel 分配与断连回收）；
  - 全守护线程 + `FMLServerStoppedEvent` 同步停机，退档/停服零残留线程、端口秒释放。
- **扩展宿主与十项稳定保障**：
  - `ServiceLoader` 发现、版本协商（`minCoreApi`）、`preInit` 方块注册保留（禁用或熔断扩展绝不丢存档方块）；
  - 完整状态机（`DISCOVERED` / `REJECTED` / `REGISTERED` / `WAITING_DEP` 自动依赖恢复 / `DISABLED` / `ENABLED` / `DEGRADED` / `TRIPPED`）；
  - 异常舱壁隔离、60 秒 10 次异常自动熔断与冷却重试、2ms 全局 / 1ms 单扩展每 tick 预算、50ms 主线程慢任务看门狗；
  - 跨扩展零耦合契约总线（异步 `CompletableFuture` 主接口 + `MAIN_THREAD / ASYNC` 双模式 + 嵌套调用防死锁检测）；
  - 编译期包边界硬校验（Gradle `verifyCoreBoundary` 拦截 `core/` 与跨扩展违规引用）。
- **核心级分级与限流框架（`L1 / L2 / L3 / Custom`）**：
  - 核心零业务硬编码，各扩展自主注册 `INT / FLOAT / BOOL / STRING / ENUM / MULTI_SELECT` 参数，前端动态生成 Custom 面板；
  - 服主硬上限（`serverLimits`）自动钳制，支持零订阅休眠与慢客户端背压保护。
- **内置前端壳（`web/`）**：Vite + Preact + TypeScript，构建产物 Gzip < 15 KB、零外部 CDN，内置 `PanelErrorBoundary` 面板错误隔离与 OP 专享平台状态管理页。

---

## 路线图

| 阶段 | 状态 | 内容 |
|---|---|---|
| **P0 平台主体** | ✅ 已完成 (`v1.0.0-alpha.1`) | GridDeck Core 微内核、稳定保障、分级框架、前端壳、示例扩展与 CI 门禁 |
| **AE-1** | ✅ 已完成 (`v1.0.0-alpha.3`) | `ext.ae` 只读终端：AE 网络中枢方块、现代 `IAEStack` 统一物品/流体/源质、紧凑方格、独立服中文名同步与中英拼音搜索、已装终端检测、规模自动分级、零订阅休眠、对外只读契约 `ae.storage.query.v1` |
| **AE-2** | ✅ 已完成 (`v1.0.0-alpha.4`) | `ext.ae` 合成与接口：中键下单（`ICraftingCallback` + `IGNORE_MISSING`/`liteMode`）、ME 接口样板总览、递归材料树、CPU 监控与暂停/取消、下单历史持久化、公开 `ae.craft.v1`（Core 零改动） |
| **AE-3** | ✅ 已完成 (`v1.0.0-alpha.5`) | `ext.ae` 网页合成与样板终端：实体终端严格联动解锁（含 OP 覆盖）、网页 3×3 工作台合成（含配方库一键填入、MODULATE 失败回滚、容器/GT 工具返还）、网页写工作台/多槽物品+流体样板并按稳定 `interfaceId` 一键直塞 ME 接口、接口样板载入重编与移出/洗白（Core 零改动） |
| **RTS-1** | ✅ 已完成 (`v1.0.0-alpha.6`) | Core API v2 兼容增量 + `ext.rts` 只读 3D 沙盘：可升级范围节点（T1 16 / T2 32 / T3 64 + 区块常驻卡）、按存档隔离索引、多票引用计数治理、水平圆柱零隐式加载扫描与按需 Y 剖面补片、GT5U 反射识别、一会话一高熵随机主题二进制流 v2、Three.js 懒加载 3D 渲染、公开宿主可信 `rts.anchor.v1` |
| **RTS-2** | ✅ 已完成 (`v1.0.0-alpha.7`) | `ext.rts` 网页 RTS 强化：客户端真实方块贴图图集 ↔ 工业战术简模双视觉切换、45° 正交/自由透视双相机、左键框选/双击同类/1..9 编队/右键战术菜单、右下角 2D 战术小地图与 IndexedDB 3 级战争迷雾、节点插件化工具模块卡（软锤/检修/AE 联动）、GT5U 批量调度、跨扩展 `ae.craft.v1` 补货与持久化战术标记 `rts.marker.v1` |
| **VEH-1** | ✅ 已完成 (`v1.0.0-alpha.8`) | `ext.vehicle` 独立飞行/悬停无人机扩展（Core 零改动、零 `ext.rts` 耦合）：`EntityScoutDrone` 四旋翼越障悬停（零隐式加载护栏）、Mk.I/Mk.II 部署物品与客户端渲染、按存档持久化索引、归属/电量/返航充电/配额校验、经由 `rts.anchor.v1` 自动同步移动视野锚点、公开 `vehicle.fleet.v1`、独立懒加载「无人机机库」与 RTS 沙盘 3D 跟随/右键派遣联动 |
| **VEH-2** | ✅ 已完成 (`v1.0.0-alpha.9`) | `ext.vehicle` 陆地载具扩展：重型履带巡逻/勘探车（Mk.I r=14 / Mk.II r=18）、确定性地形贴合/1 格爬阶/熔岩悬崖防护/零隐式加载护栏、16 航点路径巡航、网页 WASD/悬浮方向盘方向直控（650ms 失联自动刹车）及 RTS 3D 实时跟随驾驶 |
| **Wave 1 (2.0)** | ✅ 已完成 (`v2.0.0-alpha.1`) | Core API v3 平台升级 + 赛博工业 UI 2.0（20+2 侧边栏、中/EN、4 主题预设、浏览模式）+ 可拖拽自由仪表盘 + 9 项管理控制台（TPS/MSPT 分阶段性能诊断、内置零依赖 JVM 热点采样与对比、OP 服务端后台含高危二次确认与审计、Owner/Guest 访问令牌、AES-256-GCM 密钥库、多网络 ACL、资源中心、QQ 机器人 SPI 预留位） |
| **Wave 2 (2.0)** | ✅ 已完成 (`v2.0.0-alpha.2`) | 纯 GTNH 2.9.0 原版：`ext.gt` 新扩展（GT5U 无线 EU + LSC 电力监控趋势图、全局 GT 机器监控与远程启停、轻量游戏内链接扫描器 `griddeck:link_scanner`）+ `ext.ae` 终极强化（独立流体趋势页、Thaumcraft 源质 Aspect 色彩页、CPU 14 天历史与 P50/P95 容量规划、三栏样板含原槽回写/槽位交换/54 格物理缓存、独立 AE 下单中心、网络拓扑 4 视图并打通一键跳转 3D RTS 沙盘聚焦） |
| **Wave 3 (2.0)** | ✅ 已完成 (`v2.0.0-alpha.3`) | 纯 GTNH 2.9.0 原版：4 大全新独立扩展 — `ext.recipe`（纯反射采集 GT5U `RecipeMap.ALL_RECIPE_MAPS` + 原版工作台/熔炉，400 条/块磁盘分块缓存 + 浏览器 IndexedDB 拼音/模糊检索 + 一键导入三栏样板编辑器）、`ext.quest`（BetterQuesting 全反射只读图谱 + 虚拟托管 Escrow 原子化 AE 扣除提交与退还 + 奖励防溢模拟校验直领入 AE）、`ext.planner`（工业任务分组、勾选与目标材料 AE 实时缺口联动 + `planner.manage.v1`）、`ext.monitor`（网页遥测监视器槽位绑定 + 240 点环形缓存 6 种实时 SVG 图表预览） |
| **Wave 4 (2.0)** | ✅ 已完成 (`v2.0.0-alpha.4`) | 纯 GTNH 2.9.0 原版：2 大全新独立扩展 — `ext.social`（网页 ↔ Minecraft 双向实时聊天、在线玩家目录与坐标 3D 定位、认证截图上传/魔数校验与 30 张 FIFO 淘汰灯箱预览 + `social.broadcast.v1`）、`ext.alerts`（6 指标跨扩展规则引擎、500 条持久化告警历史、全局网页 Toast + 浏览器桌面通知 + 游戏内聊天广播 + AES-256-GCM 加密多模板 Webhook 投递 + `alerts.emit.v1`；QQ 群机器人维持 Core SPI 预留位） |
| **Wave 5 (2.0 正式版)** | ✅ 已完成 (`v2.0.0`) | `ext.ai` 多模型 AI 工业指挥官（OpenAI/Gemini/Anthropic 三协议纯 Java 客户端、OP 共享多配置 AES-256-GCM 故障切换、浏览器个人直连、零密钥离线工业词典回退、只读基地运维简报、强制二次确认全栈工具流：AE 下单/取货防满原子回滚/计划器/载具巡检调度 + 3D RTS 一键定位 + 性能分析「AI 瓶颈解读」）+ 零外链离线 PWA (`manifest.webmanifest`) 与移动端响应式适配 |

---

## 游戏内命令（`/gd` / `/griddeck`）

| 命令 | 权限 | 说明 |
|---|---|---|
| `/gd code` | 所有玩家 | 生成 5 分钟有效 6 位一次性网页登录码（控制台可用 `/gd code <玩家名>`） |
| `/gd passwd <密码>` | 所有玩家 | 设置长期网页密码（PBKDF2-HMAC-SHA256 存储） |
| `/gd token [guest <名>] [小时]` | 所有玩家 | 签发主人 (`gdo_`) 或只读访客 (`gdg_`) 访问令牌（`/gd token list` 查看，`/gd token revoke <id>` 撤销） |
| `/gd ext list` | OP | 查看所有已发现扩展的状态、版本与运行时覆盖标记 |
| `/gd ext enable <id> [persist]` | OP | 启用扩展（默认仅内存生效，加 `persist` 写入 `config/griddeck.cfg`） |
| `/gd ext disable <id> [persist]` | OP | 关闭扩展（方块注册保留，不破坏存档） |
| `/gd ext reset <id>` | OP | 重置熔断/故障计数并重新启用 |
| `/gd ext reload` | OP | 重新评估所有 `WAITING_DEP` 扩展 |

---

## 项目目录与构建

```text
GridDeck-GTNH/
├── docs/                            # 需求基线 (v1.4)、P0 任务书、GTNH 多版本调研报告
├── web/                             # GridDeck Web SPA 源码（Vite + Preact + TS）
├── src/main/java/.../core/          # 平台主体微内核（verifyCoreBoundary 强制零业务依赖）
├── src/main/java/.../ext/           # 内置业务扩展（通过 GridDeckExtension SPI 接入）
├── src/faulttest/                   # 故障注入测试扩展（仅 -PenableFaultTest 编译）
└── src/test/                        # SPI 契约测试与核心单元测试
```

### 本地 / CI 构建命令

```bash
# 1. 构建前端 SPA 并预生成 .gz
cd web && npm install && npm run build && cd ..

# 2. 边界校验 + 单元测试 + 打正式包（不含 FaultTestExtension）
./gradlew verifyCoreBoundary test build -x spotlessCheck

# 3. 可选：构建包含故障注入扩展的验收测试包
./gradlew verifyCoreBoundary jar reobfJar -PenableFaultTest -x spotlessCheck
```

---

## 相关文档

- [需求与技术方案 v1.4（定稿基线）](docs/GridDeck-需求与技术方案-v1.4.md)
- [P0 平台实施任务书](docs/GridDeck-Core-P0-任务书.md)
- [AE-1 只读终端实施任务书](docs/GridDeck-Ext-AE-1-任务书.md)
- [AE-2 合成与接口实施任务书](docs/GridDeck-Ext-AE-2-任务书.md)
- [AE-3 网页合成与样板终端实施任务书](docs/GridDeck-Ext-AE-3-任务书.md)
- [RTS-1 只读 3D 沙盘实施任务书](docs/GridDeck-Ext-RTS-1-任务书.md)
- [RTS-2 网页 RTS 沙盘强化与工厂调度任务书](docs/GridDeck-Ext-RTS-2-任务书.md)
- [VEH-1 飞行/悬停无人机扩展实施任务书](docs/GridDeck-Ext-VEH-1-任务书.md)
- [VEH-2 陆地载具与网页方向直控实施任务书](docs/GridDeck-Ext-VEH-2-任务书.md)
- [GridDeck 2.0 · Wave 1 平台底座与运维诊断中心任务书](docs/GridDeck-Wave1-任务书.md)
- [GridDeck 2.0 · Wave 2 GT 电力/机器/扫描器与 AE 终极强化任务书](docs/GridDeck-Wave2-任务书.md)
- [GridDeck 2.0 · Wave 3 配方库、BetterQuesting 任务书、计划器与监视器任务书](docs/GridDeck-Wave3-任务书.md)
- [GridDeck 2.0 · Wave 4 双向聊天、截图共享与多通道告警引擎任务书](docs/GridDeck-Wave4-任务书.md)
- [GridDeck 2.0 · Wave 5 AI 工业指挥官与 PWA 正式版任务书](docs/GridDeck-Wave5-任务书.md)
- [GTNH 多版本实况与可行性调研报告](docs/GTNH多版本实况与GridDeck可行性调研报告.md)
- [版本更新日志](CHANGELOG.md)
