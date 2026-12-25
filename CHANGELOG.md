# Changelog

> **TL;DR（最近 3 版速览）**
> - **`v2.8.0`**：外部扩展底座与架构加固版本（官方继续保持**单包全量发行**）——实现 **`ServiceLoader` 逐提供者故障隔离与来源 JAR 诊断**（损坏的外部 JAR 不再连坐正常扩展）、解除 `GridDeckMod` 联机握手 `major == 2` 硬编码、新增纯 SPI 编译期接口包任务 **`griddeckApiJar`** 与独立目录只读外部扩展示例 **`examples/external-spi-sample/`**（并在真实 GTNH 2.9.0 实机验证装入/故障并存/运行时启停/卸载重启全生命周期）、统一前端扩展能力状态机并在管理控制台展示来源 JAR 与发现异常隔离报告，同时修订 `EXTENSION_SPI.md` 生命周期、信任边界与契约降级矩阵。
> - **`v2.7.2`**：`v2.7.1` 独立对抗复评边界加固版本——补齐任务执行中超时后迟到部分消耗回执的余料异步退还与逐项守恒核算、任务书切网刷新详情失败阻断旧详情领奖/提交、AE 批量/单键查询逐键应答完整度（严格区分 `unknown` 与显式零库存），以及仪表盘 GT/告警独立降级与过期状态展示。
> - **`v2.7.1`**：稳定性与数据一致性加固版本——修复 MC 1.7.10 SRG 混淆导致 `TileAeBridge.getWorldObj()` 报 `AbstractMethodError`、契约超时延迟扣料与任务退款差额核算、计划器超 512 键分批、任务多选一奖励切网保活、仪表盘首帧防伪造与 AE 去重、AI 副驾驶简报告警解析与三套导航切换保活。

---

## [2.8.0] - 2026-12-25 (外部扩展发现故障隔离 · 编译期 SPI 接口包与独立样例 · 跨主版本握手兼容 · 统一扩展能力状态机)

### Added — Out-of-Tree External Extension Foundation (Official Distribution Remains Single-JAR)
- **编译期纯 SPI 接口包任务 `griddeckApiJar`（`build.gradle.kts`）**：
  - 新增 `.\gradlew.bat griddeckApiJar` 任务，产出仅包含 `com/general000/griddeck/core/spi/**`（24 个类）与 `META-INF/LICENSE` 的编译期接口包 `griddeck-api-2.8.0.jar`（零内部 `core` / `ext` 类泄漏）；运行期仍由官方单包 `griddeck-2.8.0.jar` 唯一提供 SPI，外部扩展无需也不得重复打包 SPI。
- **独立目录只读外部扩展示例（`examples/external-spi-sample/`）**：
  - 提供完全位于 `src/main` 之外、零方块/零物品/零实体的纯只读外部扩展 `SpiTrialExtension`（`id = "spi_trial"`），演示仅依赖 `griddeck-api` + `gson` 以 Java 8 字节码独立编译打包、声明 `AccessMode.READ_ONLY` RPC（`ext.spi_trial.summary`）、异步契约（`spi_trial.ping.v1`）与零订阅休眠主题。
  - 新增自动化回归 `ExternalApiSampleTest`：每次测试严格仅将 `core.spi` + `gson` 放上编译类路径以 `javac --release 8` 独立编译打包，校验零重复 SPI 类，并完整走通发现、激活、RPC、契约、运行时停用清理与重新启用闭环。
- **前端统一扩展能力状态机与管理控制台发现诊断（`navConfig.ts` · `App.tsx` · `AdminConsolePanel.tsx`）**：
  - 新增纯函数 `resolveExtensionStatus` 与 `filterKnownPanels`，统一区分扩展的「未安装 / 已关闭 / 缺依赖休眠 / 故障熔断 / 缺少能力 / 可用」6 种状态并安全跳过未知面板键（严格维持离线 CSP，不加载外部任意同源脚本）。
  - 管理控制台「状态」页新增每个扩展的**来源 JAR 徽章**与**「扩展发现异常隔离报告」**卡片，OP 可直观定位故障外部 JAR。

### Fixed — Host Discovery Isolation & Version Handshake Compatibility
- **修复 `ServiceLoader` 单个损坏外部 JAR 阻塞全部扩展发现（`ExtensionHost.java`）**：
  - 重做 `discoverFromServiceLoader`：按 `META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension` 资源逐个隔离加载与实例化提供者（捕获 `ClassNotFoundException`、`NoClassDefFoundError`、构造异常、非法类型、重复扩展 ID 与过高 `minCoreApi`），并在日志、`platform.status`、`/gd ext list` 与 `ExtensionContainer` 中精确定位来源 JAR。
  - 新增 `ExtensionDiscoveryIsolationTest`：动态编译测试 JAR 并将损坏 JAR 置于加载顺序最前，验证其余健康扩展不受任何连坐影响。
- **解除 `GridDeckMod.isCompatibleVersion` 的 `major == 2` 硬编码（`GridDeckMod.java`）**：
  - 改为解析并比对对端与本端语义化主/次版本号：保持 `2.1+` 现有联机兼容不变，同时正确支持未来 `3.0.0 ↔ 3.0.0 / 3.1.0` 同主版本互通并明确拒绝跨主版本（`2.x ↔ 3.x`）与非法版本串，补齐 `ServerOnlyCompatTest` 握手矩阵单测。

### Docs — SPI Specification & Degradation Clarity
- **修订 `docs/EXTENSION_SPI.md`**：修正「热插拔」表述（明确安装/升级/卸载 JAR 需重启服务端，已加载扩展支持运行时启停）、补充外部 JAR 信任边界与离线 CSP 策略、新增内置扩展按操作划分的跨扩展契约降级矩阵、修正文档中过时的 `TopicActivityListener` 签名示例。

### Verification
- **全量自动化门禁**：Vitest **56/56**（`web/src` 显式 `any` = **0**）· JUnit **245/245** · Checkstyle & `verifyCoreBoundary` 全绿 · `griddeck-api-2.8.0.jar`（24 SPI 类 / 0 非 SPI 类）与 `griddeck-2.8.0.jar` 普通包 / FaultTest 双包校验及 `TileAeBridge` SRG 字节码核验全绿。
- **隔离 GTNH 2.9.0 实机外部 JAR 全生命周期**：在 Forge `10.13.4.1614` + `lwjgl3ify` + JDK 25 实机完成 `griddeck-spi-trial-1.0.0.jar` 与故障包 `aaa-broken-spi-test.jar` 同装（21/21 扩展正常激活 + 故障包精确隔离上报 + `ext.spi_trial.summary` 实调与运行时启停 + 管理控制台浏览器截屏 0 报错）及卸载重启回归 20/20 干净基线验证。

---

## [2.7.2] - 2026-12-24 (边界稳定性加固 · 迟到部分消耗余料退还 · 切网失效领奖拦截 · AE 逐键完整度 · 仪表盘 GT/告警降级真实性)

### Fixed — Critical Anti-Loss & Settlement Consistency
- **修复任务执行中超时后迟到回执部分消耗漏退余料（GD-01 边界 · P0）**：
  - 统一 `QuestCoordinatorService` 同步与迟到回执的托管余料结算路径（`settleAppliedEscrowAsync` + 非阻塞 `transferAeAsync`），杜绝在 `whenComplete` 回调中阻塞 Minecraft 主线程。
  - 引入基于 `(operationId, taskSettlementKey)` 的任务结算幂等锁，防止状态轮询或重复回调触发二次退款。
  - 强制逐项执行守恒核算 `extracted == consumed + refunded + pendingShortfall` 并持久化写入操作账本（通过 `ext.quest.operation.status` 与 `submitQuestTask` 返回）；若迟到余料退还出现缺口或不确定状态，保持 `UNCERTAIN`（`uncertain=true`）绝不误标 `COMPLETED`。

### Fixed — Data Accuracy, Stale UI Action Guard & Telemetry Honesty
- **修复任务书切网刷新失败后仍用旧网络详情领奖/提交（GD-02 边界 · P1）**：
  - `QuestbookPanel` 为 `detail` 显式绑定 `{ questId, bridgeId }` 上下文并在 `loadDetail` 发起时立即失效旧上下文，派生 `isDetailActionable` 统一门控提交与领奖处理函数及按钮；切换网络 A → B 且 B 的 `ext.quest.detail` 失败时，保留用户多选一草稿但彻底阻断用 A 的旧详情向 B 发起 `ext.quest.claim` / `ext.quest.submit`。
- **修复 AE 离线/空映射与单批漏键被误判为已确认零库存（GD-03 边界 · P1）**：
  - `AeNetworkManager.queryStorageBatchContractOnMainThread` 与 `queryStorageContractOnMainThread` 按 key 统计目标桥接器实际应答数量，仅在全部目标均应答时输出 `known=true / stockStatus="known"`；离线空映射或部分漏键不再预填 0，而是记入 `missingKeys` 并从 `results` 中排除。
  - `PlannerService` 严格区分显式零库存（`stockStatus="known", have=0`）与未应答/未知库存（`stockStatus="unknown", aeAvailable=false`），同时优化流体键前缀回退逻辑并防止未知项被误计为已满足目标。
- **修复仪表盘 GT 与告警读取失败时仍展示绿色「正常/全部正常」（GD-04 边界 · P1）**：
  - 在 `dashboardMetrics.ts` 与 `DashboardPanel.tsx` 中为 GT 电网（`ext.gt.power.snapshot`）、GT 机器（`ext.gt.machines.list`）与告警历史（`ext.alerts.history.list`）独立追踪 `loaded` / `failed` / `lastOkAt` 状态。
  - 更新 `DashboardBentoView`、`DashboardClassicView` 与 `DashboardWidgets`：首次读取失败显示「暂无数据 / 部分降级」，历史成功后二次轮询失败标明「已过期（最后成功时间）」，仅在全部对应数据源最新拉取成功且无异常时才展示绿色健康/「全部正常」状态。

### Verification
- **自动化回归扩充**：Java JUnit 增至 **241 项**（新增迟到部分消耗余料退还/缺口/幂等 3 项 + AE 逐键空响应/显式零/部分漏键 3 项），前端 Vitest 增至 **54 项**（新增切网失败阻断领奖 1 项 + GT/告警全失败/半降级/过期恢复 4 项），`web/src` 显式 `any` = **0**，Checkstyle 与普通包 / FaultTest 双 JAR 门禁及 `TileAeBridge` SRG 字节码核验全绿。
- **隔离 GTNH 2.9.0 实机复测**：20/20 扩展 `ENABLED` & 20/20 反射桥 `ACTIVE`，实机验证真实 AE2 活跃网显式零库存 vs 离线/不存在桥接器返回 `stockStatus="unknown"`、AE 钻石块合成模拟（`byteTotal=192, canSubmit=true`）及浏览器 Bento 驾驶舱 / 任务书 / AE 下单 / 计划器零控制台报错。

---

## [2.7.1] - 2026-12-24 (稳定性与一致性加固 · SRG 混淆修复 · 契约超时与任务退款核算 · 计划器分批 · 遥测与副驾驶准确性 · 导航切换保活)

### Fixed — Critical Gameplay, Anti-Dupe & Reobfuscation Stability
- **修复生产混淆包 `TileAeBridge.getWorldObj()` `AbstractMethodError`（GD-08 · P0）**：
  - `AeNetworkAnchor` 接口的 `getWorldObj()` 与 `TileEntity.getWorldObj()`（MC 1.7.10 SRG `func_145831_w`）重名，导致生产 `reobfJar` 下 `TileAeBridge` 缺少未混淆方法实现，触发 AE 合成下单模拟、3×3 合成工作台、样板编码/覆写/提取与网络拓扑回退报错。
  - 将接口方法重命名为 `AeNetworkAnchor.getAnchorWorld()` 并在 `TileAeBridge` 与 `ServerOnlyAeAnchor` 显式实现，全量更新桥接调用方；新增 JVM 字节码级回归测试 `SrgInterfaceCollisionTest` 永久拦截 `TileEntity`/`Entity` 子类自定义接口与 Minecraft 原版方法重名冲突。
- **修复契约超时延迟扣料、重入风险与部分退款差额误报（GD-01 · P0）**：
  - `ContractBus` 为 `MAIN_THREAD` / `ASYNC` 契约引入原子 CAS 执行状态（`EXEC_PENDING → EXEC_STARTED | EXEC_TIMED_OUT`）与 `ContractResult.timeoutAfterStart(..., settlementFuture)`：排队阶段即超时后，下一 Tick 主线程直接跳过不再执行扣料；已启动后超时则明确标记不确定结果并暴露后台结算句柄。
  - `QuestCoordinatorService` 引入基于 `AtomicJsonStore` 持久化的 `operationId` 幂等账本（`quest-operations.json`），阻断 `IN_FLIGHT` / `UNCERTAIN` 重复点击与重启后的盲目重试，新增只读状态查询端点 `ext.quest.operation.status`，并逐项精准核算部分退款的 `requestedRefund` / `refunded` / `remaining` 差额（不再将部分退款或未扣料误报为「已全额退回」）。

### Fixed — Data Accuracy, Telemetry & UI State Preservation
- **修复计划器超过 512 个目标键静默截断误报缺货（GD-03 · P1）**：
  - `AeNetworkManager.queryStorageBatchContractOnMainThread` 超出 512 键上限时显式返回 `BATCH_LIMIT_EXCEEDED`（不再静默截断）；`PlannerService` 按 ≤512 键自动分批合并查询并将局部失败项标为 `stockStatus = "unknown"`；`PlannerPanel` 区分「库存未知」与零库存，不再将未知项计入已确认缺口或备齐统计。
- **修复任务书切换 AE 网络后多选一奖励被重置（GD-02 · P1）**：
  - `QuestbookPanel` 按 `questId` + `rewardIndex` + 稳定选项键保留多选一奖励选择（兼容切网、选项重排与中英切换），原选项消失时清空选择并禁用领取按钮要求重选，详情刷新期间禁用提交/领取，跨任务切换完全隔离。
- **修复仪表盘首次遥测失败伪造健康读数 & AE 网络重复计数（GD-04 / GD-05 · P1）**：
  - `DashboardPanel` 消除 `platform.vitals` 首次读取失败时的 `20.0 TPS / 100% 健康度 / 运行平稳` 假默认值，改为显示「暂无数据」与 `—`；后续刷新失败标明「已过期」与最后成功时间且不向历史曲线追加旧样本。
  - 新增纯函数 `classifyAeNetworks` 按 `networkId` / `bridgeId` 去重合并 `platform.vitals.networks` 与 `ext.ae.networks.list`，每个网络仅归入唯一的互斥状态桶（在线 / 离线 / 过期 / 未知）。
- **修复 AI 副驾驶漏解析简报告警字符串数组（GD-06 · P1）**：
  - `AiCopilotDrawer` 直接解析 `ext.ai.briefing` 返回的 `metrics.alerts` 字符串数组，明确标注「简报告警」并展示原始告警条文，不再退化取 `gt.issueCount`；关键遥测缺失时不显示 100% 健康度，并对 TPS 与 GT 告警去重防重复扣分。
- **修复切换导航布局卸载工作区清空未提交输入（GD-07 · P2）**：
  - 统一 `App.tsx` 中 `gd-main-col` / `gd-topnav-header` 容器结构，使 `gd-workspace-row` 在 `经典侧栏 ↔ 顶部导航 ↔ 悬浮 Dock` 切换时保持稳定子节点位次与 DOM 实例，设置页等表单草稿全程保留不丢失。

### Changed — Maintenance, Refactoring & Verification
- **关键路径静默异常处理清理（M-01）**：排查并清理权限解析（`OpResolver`）、原子落盘（`AtomicJsonStore`）、安全工具（`CoreCryptoUtil` / `OutboundUrlGuard`）及 AE / BetterQuesting 服务与桥接共 10 个 Java 文件中的静默 `catch`，补充上下文日志或安全忽略说明。
- **前端大文件纯重构拆分（M-02）**：
  - 将 `DashboardPanel.tsx`（3,063 → 845 行）拆分为 `dashboardMetrics.ts`（纯函数 + 单测）、`DashboardWidgets.tsx`、`DashboardBentoView.tsx` 与 `DashboardClassicView.tsx`。
  - 将 `App.tsx`（1,691 → 937 行）拆分为 `navConfig.ts`（纯过滤函数 + 单测）、`QuickPrefsPopover.tsx` 与 `NavChrome.tsx`。
- **工程规范与自动化回归扩展**：采纳仓库根目录 `AGENTS.md` 与 `docs/REVIEW.md` 评审跟踪表；Java 单测扩充至 **235 项**，前端 Vitest 扩充至 **49 项**（`web/src` 显式 `any` = 0），并在隔离 GTNH 2.9.0 实机环境下完成 4 角色隔离矩阵（OP / 2 名普通玩家 / 只读访客）、600 键真 AE 分批直查、AE 钻石块合成模拟与浏览器全流程核验。

---

## [2.7.0] - 2026-12-24 (全新视觉风格工作室 · 6 套现代风格包 · 3 种导航布局 · 纯 SVG Bento 驾驶舱 · 右侧 AI 副驾驶 · 100% 保留经典 UI)

### Added — UI Studio & 6 Curated Reference Visual Style Packs
- **全新视觉风格工作室 (`web/src/core/uiPrefs.ts` + `web/src/styles.css` + `SettingsPanel.tsx`)**：
  - 在 **100% 完整保留全部 10 套原有经典主题 (`gtnh-*`)、自定义调色盘、经典侧栏与经典仪表盘卡片** 的前提下，新增 **6 套现代参考级视觉风格包**，均支持 **「一键应用整套风格（含推荐布局/材质/背景）」** 与 **「仅换配色」**，并提供一键 **「恢复经典 GridDeck 外观」** 复位入口：
    1. **哑光炭黑监控台 (`studio-charcoal`)**：深炭黑低边框卡片、极细大字号 KPI、琥珀/青色高反差（默认搭配经典侧栏 + Bento 驾驶舱）。
    2. **暗夜黑曜石 SaaS (`studio-obsidian`)**：深蓝黑氛围光背景、顶边高光卡片与靛蓝高亮（默认搭配顶部双行导航 + Bento 驾驶舱）。
    3. **空间毛玻璃·暖橙 (`studio-glass-warm`)**：纯 CSS 暖焦糖/珊瑚光晕背景 + `glass` 空间毛玻璃材质与高光描边（默认搭配顶部导航 + Bento 驾驶舱）。
    4. **空间毛玻璃·钴蓝悬浮 (`studio-glass-cobalt`)**：深海钴蓝氛围背景 + 空间毛玻璃 + **左侧悬浮圆角胶囊 Dock**（点击分组图标展开防裁切高对比毛玻璃子菜单弹窗）。
    5. **浅色工业智能中枢 (`studio-industrial-light`)**：纯白立体轻盈卡片 + 内联等距工业底座线框 Banner + **默认展开右侧 AI 工业副驾驶**。
    6. **紫白轻盈 AI 工作台 (`studio-aurora-ai`)**：淡紫极光氛围背景 + 紫罗兰渐变高亮按钮与分段控件（默认搭配顶部导航 + Bento 驾驶舱）。
  - **严格离线零外部依赖**：全部氛围光背景、空间毛玻璃（`backdrop-filter` 严格限定在容器与卡片层，不作用于大表行以保持 60 FPS 流畅滚动）与圆角令牌（支持 `0px–20px` 连续调节）均由纯 CSS 驱动，零外部 CDN / 字体 / 图片请求，完整保留离线严格 CSP。

### Added — 3 Switchable Navigation Layouts & Right AI Industrial Copilot
- **3 种自由混搭导航布局 (`web/src/App.tsx`)**：
  - **`classic`（经典侧栏）**：原有 212px 工业侧栏与折叠/简洁模式 100% 保留。
  - **`topnav`（顶部双行导航）**：第一行 6 大主分组药丸 Tab + 网络/状态/AI 副驾/快捷菜单，第二行当前分组上下文子导航药丸。
  - **`floating_dock`（左侧悬浮胶囊 Dock）**：仿空间计算悬浮圆角图标栏，点击分组弹出高对比毛玻璃子菜单，支持宽屏无侧栏沉浸式指挥。
- **右侧可折叠 AI 工业副驾驶 (`web/src/shell/AiCopilotDrawer.tsx`)**：
  - 顶栏与悬浮 Dock 均提供一键展开/收起入口；**按需动态懒加载**（关闭时不挂载、不加载模块、零额外轮询），宽屏下与主工作区左右并排自适应，窄屏自动切换为带模糊遮罩的抽屉浮层。
  - 内置基地综合健康度半圆仪表盘（打开时按需拉取一次 `ext.ai.briefing` 并支持手动刷新）、4 个一键工业诊断芯片（全服健康体检 / 查异常 GT 机器 / 查 AE 合成堵塞 / 分析电网供需）与内联对话流，自动复用 `v2.6.0` 的服务端共享 AI 或个人临时密钥无落盘代理。

### Added — Pure-SVG Bento Visual Cockpit & Responsive Polish
- **纯 SVG Bento 视觉驾驶舱 (`web/src/components/BentoCharts.tsx` + `DashboardPanel.tsx`)**：
  - 零第三方图表库，新增 6 个主题自适应纯 SVG 组件：`AreaSparkline`（单调三次贝塞尔面积曲线 + 悬停数值浮层）、`CapsuleBarChart`（圆角胶囊柱状图，支持堆叠）、`SemiGauge`（半圆仪表盘）、`RingDonut`（环形占比甜甜圈）、`MilestoneTrack`（分段进度轨道）与 `<3 KB` 内联 `IsometricFactoryHero`。
  - 仪表盘顶栏支持在 **`Bento 驾驶舱`** 与 **`经典卡片`** 之间一键无损切换；复用 6 秒增量遥测在浏览器内存滚动累计 16 点历史趋势，零额外服务端 RPC。
- **快捷偏好菜单与宽屏体验优化**：
  - 顶栏右上角齿轮弹出面板升级为支持 6 套风格包一键切换、10 套经典主题色块快选、导航布局 / 仪表盘风格 / 表面材质快速切换与一键恢复经典外观。
  - 解除 `.gd-content` 旧版 `1560px` 左对齐宽度上限改为全宽自适应，修复 1920px+ 宽屏顶部导航模式下右侧留白问题；窄屏顶栏按钮全面防折行。
- **前端单元测试补充 (`web/src/core/__tests__/utils.test.ts`)**：新增 3 项风格包 / 布局 / 经典还原持久化与校验测试（前端 Vitest 总计 **24/24 通过**）。

---

## [2.6.0] - 2026-12-24 (永久严格多人隔离 · 纵深安全与反刷物加固 · Core API v4 · 前端严格类型与单测 · 全自动构建与文档升级)

### Security & Permanent Strict Multiplayer Isolation
- **永久严格多人隔离模型 (`NetworkRegistry` + `SessionQuery` + 全站内置/可选扩展)**：
  - 非 OP 玩家（`OWNER`）与访客（`GUEST`）严格禁止读取或修改其他玩家/队伍的 AE 网络、GT 机器、存储、任务、RTS 视野/标记、工业计划、遥测监视器、蓝图、抽屉、核反应堆与载具编队；**未分配归属的资源默认仅 OP 可见/可操作**，直至 OP 在管理控制台显式指派所有者。
  - **非可伪造访客规范身份 (`AuthLayer` + `SessionQuery`)**：访客令牌统一生成命名空间身份 `guest:<owner>:<alias>`，仅可只读访问其签发主人（`guestOwner`）归属或显式规范白名单授权的资源，杜绝同名跨主人伪造与宽泛通配符越权。
  - **显式声明式路由鉴权 (`AccessMode` + `MessageRouter`)**：新增 `AccessMode.READ_ONLY` / `WRITE_OWNER` / `ADMIN_OP`，由 Core 路由层在分发至扩展前集中强制执行（未声明接口默认按 `WRITE_OWNER` 保护），彻底取代脆弱的动作名后缀猜测。
- **个人 AI 密钥无落盘服务端透传代理 (`ext.ai` + 离线严格 CSP)**：
  - 全站 HTML 严格保持离线 CSP（`connect-src 'self' ws: wss:`），不再由浏览器直接外联第三方 LLM 域；个人 API Key 改为经认证会话按单次请求透传至服务端代理转发，**服务端绝不落盘、不缓存、不打印明文密钥**，并统一经由 `OutboundUrlGuard` DNS 解析 SSRF 护栏校验。
- **反代、网络边界与认证深度加固 (`WebServerLayer` + `HostOriginValidator` + `HttpStaticHandler` + `AuthLayer`)**：
  - `HostOriginValidator` 升级为精确 `host:effectivePort` 权威比对与无 DNS 查询 IPv6 规范化，严格拒绝空白/`"null"` Origin 与非 HTTP(S) 协议，并支持 `publicHosts` 携带显式端口。
  - `WebServerLayer` 强制全局 128 / 单 IP 16 连接上限、HTTP 15s / WS 90s 空闲断开、未认证 WS 10s 超时与 4 KiB 帧上限、Ping 125 B 与分片重组上限（4 MiB / 256 片）；**仅当 TCP 对端 IP 命中 `core.network.trustedProxyIps` 时才采信 `X-Forwarded-*` 头**，且检测到任意代理头时强制禁用本地免密登录。
  - `AuthLayer` 强化一次性登录码原子单次消费与 5 次输错锁定、PBKDF2 恒定时间虚拟哈希防用户名枚举、令牌 O(1) 哈希查表与上限限制、撤销令牌即时踢线、以及 `/api/health` 脱敏与 `/api/assets/icons` 强制鉴权；PBKDF2 密码校验下沉至工作线程池避免阻塞 Netty EventLoop。
  - `CoreCryptoUtil` 新增流式 `JsonReader` 最大嵌套深度检查（默认 32 层），防御深层嵌套 JSON 引发 `StackOverflowError` DoS。
- **DNS 解析 SSRF 护栏与 `SecretVault` Fail-Closed 加固 (`OutboundUrlGuard` + `SecretVault`)**：
  - 所有出站 HTTP(S)（LLM 节点、Webhook、AI 个人代理）统一经 `OutboundUrlGuard` 解析全部 DNS 记录并拦截回环、RFC1918 内网、CGNAT (`100.64.0.0/10`)、云元数据/链路本地 (`169.254.0.0/16`、`fe80::/10`)、IPv6 ULA/映射地址及 GridDeck 自身端口；本机 Ollama 等内网端点可通过 `core.network.outboundAllowedHosts` 精确白名单（如 `127.0.0.1:11434`）按需放行。
  - `SecretVault` 优先读取 `GRIDDECK_MASTER_KEY` 环境变量（32 字节 Base64），自动对新建 `secrets.master.key` 施加仅属主可读写权限（POSIX `0600` / Windows ACL），并在已有主密钥文件损坏或无法解码时**强制 Fail-Closed 锁定且绝不覆写原文件**。
- **默认最小权限收敛与热重载 (`CoreConfig` + `CommandGridDeck`)**：
  - 专用服默认关闭网页远程服务端控制台（`core.ops.serverConsoleEnabled = false`）、本地免密登录（`core.auth.allowLocalNoAuth = false`）与平台演示扩展 `ext.example`（`defaultEnabled = false`）。
  - 新增 OP 命令 **`/gd config reload`**，支持免重启热重载 `publicHosts`、`trustedProxyIps`、`outboundAllowedHosts`、`secureCookie`、`serverConsoleEnabled`、`scanCadence` 及 Tick 预算；`/gd sync` 收紧为 OP 专属（全服 60 秒冷却）；`/gd passwd` 增加服务端日志留痕提示并推荐在 Web 界面改密。

### Anti-Dupe & Data Integrity
- **全站崩溃安全原子落盘 (`AtomicJsonStore`)**：Core 配置、令牌、网络 ACL、密钥保险库与各扩展持久化状态统一采用 `tmp` + `FileDescriptor.sync()` + `.bak` + `Files.move(REPLACE_EXISTING)` 原子替换与 `.bak` 自动兜底恢复，杜绝异常断电导致 JSON 截断或数据丢失。
- **物品/样板/任务事务原子化加固**：进一步加固 AE2 物料提取/注入、三栏样板工作台跨接口物理迁移与 `ext.quest` Virtual Escrow 提交/领奖路径的并发互斥与失败回滚，杜绝竞争刷物或丢物；加强蓝图/文件读写的规范路径与防符号链接校验。

### Performance, Concurrency & Core API v4
- **Core API 升级至 `v4` (`GridDeckContext` + `core.util.*`)**：
  - 全部新增 SPI 方法均以向后兼容 `default` 方法提供（`canAccessNetwork`、`canAccessNetworkByActor`、`listAccessibleNetworkIds`、`scanCadenceMs`、`isScanningPaused`、`outboundAllowedHosts`、`serverPort`、`registerHandler(..., AccessMode, ...)`）。
  - 抽离 7 个跨扩展共享纯 Java / MC 服务端工具类至 `com.general000.griddeck.core.util.*`：
    - `LoadedChunkTeScanner`：直接遍历 `ChunkProviderServer.loadedChunks` -> `chunk.chunkTileEntityMap` 并采用跨维度水平衡配额分配，既可完整发现不参与 Tick（`canUpdate() == false`）的 AE2 `TileCableBus` / `AEBaseTile` 与抽屉方块，又可避免主世界挤占个人维度（如 DIM 180）与空间站配额。
    - `ExtReflectUtil`（有界反射缓存且绝不吞没 `VirtualMachineError`）、`ExtCommandUtil`（MC 1.7.10 命令结果与红色错误组件双重判定）、`AtomicJsonStore`、`JsonParams`、`CoreCryptoUtil`、`OutboundUrlGuard`。
- **并发与扫描治理**：全站尊重 `core.ops.scanCadence`（`1s` / `5s` / `paused`）与零订阅休眠回调，避免无网页会话或暂停扫描时的无谓主线程开销。

### MC 1.7.10 & GTNH 2.9.0 Compatibility
- **`verifyCoreBoundary` 编译期客户端隔离门禁扩容 (`build.gradle.kts`)**：在 `ext/<id>/` 下除 `bridge/` 笼外全面禁止直接导入 `net.minecraft.client.`、`org.lwjgl.` 与 `betterquesting.`（同步扩展至 `core/`），从编译期彻底杜绝无头专用服加载触发 `NoClassDefFoundError`。
- **精确兼容指标修正**：修正 `ext.tst`（**7 大星系戴森球**）与 `ext.dh`（**6 大线程池实时监控**）的统计与文档口径；保持全项目在 JDK 25 + Jabel 下 100% 输出 Java 8 兼容字节码。

### Frontend, TypeScript Strictness & i18n
- **零 `any` 严格 TypeScript 与 Vitest 前端单元测试 (`web/`)**：全站前端代码通过 `tsc --noEmit`（`strict: true` 且零 `any`），新增 `npm test`（Vitest + happy-dom）自动化前端测试套件。
- **单一事实来源版本号注入**：`web/vite.config.ts` 读取 Gradle/CI 传入的 `GRIDDECK_VERSION` 注入 `__APP_VERSION__`，彻底消除前后端版本脱节。
- **完整中英双语与隔离体验**：补齐前端全模块 `zh-CN` / `en-US` 文案，个人 AI 代理模式与严格隔离空态/权限提示全面适配。

### Build, CI/CD, Licensing & Documentation
- **Gradle 自动集成 Web SPA 构建 (`build.gradle.kts`)**：新增跨平台增量任务 `buildWebSpa`（自动识别 Windows `npm.cmd` / Linux & macOS `npm`，缺失 `node_modules` 时自动执行 `npm ci`，随后执行 `typecheck` 与 `build` 并透传 `GRIDDECK_VERSION`），接入 `processResources` 硬门禁（校验 `assets/griddeck/web/index.html` 存在且未陈旧，支持 `-PskipWebBuild`）。
- **合规分发声明 (`META-INF/LICENSE` & `META-INF/THIRD-PARTY-NOTICES.txt`)**：正式构建 JAR 自动打入根目录 MIT `LICENSE` 以及包含 Preact 与 Three.js 完整原文许可的 `META-INF/THIRD-PARTY-NOTICES.txt`。
- **Spotless & CI/CD 流水线升级 (`gtnhShared/spotless.gradle` + `.github/workflows/build.yml` + `release.yml`)**：
  - 移除 `spotless.gradle` 中指向不存在分支 `origin/master` 的 `ratchetFrom`，避免 `spotlessCheck` 在 `origin/main` 仓库报错。
  - `build.yml` 升级为 `npm ci` + `npm run typecheck` + `npm test` + `npm run build`、精确匹配 `griddeck-${VERSION}.jar`、强校验 Web SPA / `META-INF/LICENSE` / `THIRD-PARTY-NOTICES.txt` / 零 FaultTest 泄露，并将 `griddeck-release-jar`（含 `SHA256SUMS.txt`）与 `griddeck-faulttest-jar` 分离上传。
  - 新增 `.github/workflows/release.yml`：推送 `v*` 标签自动校验 Tag 与 `build.gradle.kts`、`web/package.json` 版本三方一致，执行全栈测试与构建并自动发布 GitHub Release（仅附带正式 JAR 与 `SHA256SUMS.txt`）。
- **文档全面升级**：修复 `README.md` 失效锚点与过期数字，新增英文主文档 [README.en.md](README.en.md)、[docs/COMPATIBILITY_v2.6.md](docs/COMPATIBILITY_v2.6.md)、[docs/DEPLOYMENT_REVERSE_PROXY.md](docs/DEPLOYMENT_REVERSE_PROXY.md)、[docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md) 与 [docs/EXTENSION_SPI.md](docs/EXTENSION_SPI.md)。

---

## [2.5.1] - 2026-12-23 (纯服务端模式真打通 AE2 无方块发现与 3D 沙盘虚拟锚点 · 权限文档与 14 模组兼容矩阵 · Beta)

### Fixed & Added (响应 CT106 v2.5.0 复核报告 P1–P3 全清)
- **P1 — 纯服务端模式 (`compat.serverOnlyMode = true`) 下 AE2 无方块自动发现 (`AeNetworkAnchor` + `ServerOnlyAeAnchor` + `BridgeAnchorRegistry`)**：
  - 抽象统一锚点接口 `AeNetworkAnchor`（物理 `TileAeBridge` 与无方块 `ServerOnlyAeAnchor` 共用），全部 4 个 AE2 桥（存储、合成/CPU/接口、工作台/样板、网络拓扑）无缝复用。
  - 开启 `serverOnlyMode` 时自动启用 2 秒节流、零隐式加载区块的世界已加载 `IGridHost` 扫描（上限 25,000 TE），按 `IGrid` 实例去重并按「ME 控制器 > 量子桥 > 驱动器/接口 > 线缆」+ 确定性坐标序选定代表节点（稳定 `auto_<dim>_<x>_<y>_<z>` ID），支持网页重命名并持久化至 `ae-virtual-names.json`；`ae/ae2` 反射桥自检同步显式标注无方块自动发现模式。
- **P1 — 纯服务端模式 (`compat.serverOnlyMode = true`) 下 3D RTS 沙盘虚拟坐标锚点 (`RtsNodeAnchorTable` + `Rts1_7_WorldBridge` + `RtsChunkTicketManager` + `RtsSandboxPanel.tsx`)**：
  - 为 `PersistedNodeRecord` 与 `RtsAnchorInfo` 引入 `virtual` 标记，启动时自动创建主世界出生点默认虚拟节点（`fixed:v_spawn`，默认半径 32，不占常驻区块），无需放置 `BlockRtsNode` 方块即可直接 `view.open` 打开 3D 沙盘并配合按需区块租约工作（关闭 5 秒后自动释放）。
  - 新增 `ext.rts.nodes.create` / `ext.rts.nodes.delete` 审计接口（上限 32 个虚拟节点；双端模式限制仅 OP 可手动创建），前端 3D 沙盘顶栏新增「**+ 坐标节点**」创建面板与虚拟节点删除按钮；`rts/rts_nodes` 反射桥在纯服务端模式下正式上报 `ACTIVE`。
- **P2 — 权限模型透明化 (`README.md`)**：新增「权限模型与安全边界（`OP / OWNER / GUEST`）」章节，明确熟人服 `OWNER` 与 `OP` 写操作边界及公服部署防误操作建议。
- **P3 — 14 拓展模组实机联调矩阵落盘 ([docs/COMPATIBILITY_v2.5.md](docs/COMPATIBILITY_v2.5.md))**：完整归档全部 20 条实机反射桥（`20/20 ACTIVE`）、14 个社区拓展精确 `modid × 版本 × 关键探测类 × 降级说明` 对照表。
- **新增单元测试**：新增 `ServerOnlyAeDiscoveryTest` 与 `ServerOnlyRtsVirtualAnchorTest` 验证无方块发现、去重、虚拟节点 CRUD 与权限拦截。

---

## [2.5.0] - 2026-12-23 (Wave A–D 可选社区拓展生态全家桶 · 装即启用 / 缺即休眠隐藏 · Beta)

### Architecture (Wave A — SPI 模组门控与前端动态显隐基座)
- **SPI 模组依赖自动门控 (`GridDeckExtension` + `ExtensionHost`)**：新增 `requiredMods()` 与 `matchAnyRequiredMod()`（支持 AND/OR 语义）。扩展宿主机在启动时通过 `Loader.isModLoaded(...)` 自动检测目标模组：缺失时直接进入 `WAITING_DEP` 静默休眠（零 `onEnable`、零反射、零 Tick 消耗），存在时自动激活并向管理控制台上报反射桥自检状态。
- **前端渐进增强动态隐藏 (`App.tsx` + 业务面板能力门控)**：侧栏新增「拓展生态」动态分组（纯原版 GTNH 2.9.0 下完全隐藏，不增加任何菜单噪音）；嵌入式卡片按 `hello.capabilities` 动态挂载；`MessageRouter.isMutatingAction(...)` 同步补齐访客只读拦截后缀。
- **零新增方块/物品/实体**：全部 8 个可选扩展均 100% 存档安全，完全兼容 `compat.serverOnlyMode = true`。

### Added (Wave B–D — 8 个可选社区拓展扩展 · 覆盖 14 个大型/中大型 Mod)
- **`ext.gtswn`（`gtswn` · 无线与量子网）**：独立「无线与量子网」面板 + 电力页摘要卡。接入无线电网存储/收支曲线、多 Profile 监控、`DeviceManager` 运行设备功率明细、量子网络控制器/并网/安全模块拓扑与在线无线传输节点，支持 OP 切换安全保护模式并审计落盘。
- **`ext.gtnl`（`sciencenotleisure` · GTNL 无线蒸汽与 ME）**：渐进嵌入电力页与 AE 拓扑页。监控全服/队伍无限蒸汽储量与速率曲线、无线电网监视器明细、`WirelessNetworkManager` 无线 ME 节点批量暂停/恢复（非访客+审计）及星辰/科技升级树进度。
- **`ext.tst`（`TwistSpaceTechnology` · TST 戴森球与无线算力）**：渐进嵌入电力页。展示 7 大星系戴森球太阳帆/节点/发电功率利用与超限自毁预警（联动 `alerts.emit.v1` 推送告警），以及全服无线算力网络上传/下载/裕度与星辰阵列状态。
- **`ext.gtmb`（`gtmb` · 喵蓝图库门户）**：独立「喵蓝图库」面板。读取服务器蓝图库并支持 **Three.js 3D 体素预览 + 2D 分层切片查看**、**BOM 清单实时比对 AE 库存缺口**（一键跳转 AE 下单或计划器）、活跃建造/拆除作业进度、OP 崩溃恢复凭证审计与在线限速/配额配置（安全红线：绝不从网页端盲目触发世界放置）。
- **`ext.storage_plus`（`functionalstorage` / `ae2patterngen` / `aeinfinitycell` / `ae2thing` / `wtct` · 抽屉与 AE2 仓储拓展，OR 语义激活）**：
  - 独立「抽屉与自适应仓储」面板：扫描已加载区块 FunctionalStorage 抽屉/控制器/压缩抽屉与装满率，支持非访客远程锁定/解锁。
  - 样板工作台嵌入 **AE2PatternGen 虚拟样板批量生成与配方表浏览**。
  - AE 拓扑页嵌入 **无限磁盘磁盘占用/UUID 审计** 与 **WTCT / AE2Things 无线终端与磁盘映射**。
- **`ext.gtsr`（`gtsr` · 蒸汽枢纽终端）**：独立「蒸汽枢纽终端」面板。完整网页化呈现蒸汽枢纽阵列与联机节点（支持安全写操作：重命名、输入/输出模式切换、流速/容量阈值调节）、奇点钻井枢纽启停、蒸汽矿物物流集群与 TCDS 流量设定点控制。
- **`ext.dh`（`distanthorizons` · DH 远景运维台）**：在管理控制台动态注入 OP 专属第 10 标签页「DH 远景运维」。实时监测 6 大线程池负载与队列、在线玩家远景同步队列与共享带宽、59 维度 `DistantHorizons.sqlite`（含 WAL/SHM）只读磁盘容量与信标分布，支持在线启停预生成并热调线程与带宽配置。
- **`ext.addons`（`programmablehatches` / `MessTech` / `123technology` · 特色拓展遥测包，OR 语义激活）**：
  - **MessTech 核反应堆熔毁安全横幅**（嵌入电力页与 GT 机器页）：实时监测最热页面温度与熔毁倒计时，提供两步确认制远程紧急停堆（SCRAM）。
  - **ProgrammableHatches 样板总线/输入总线/双接口诊断卡**（嵌入 AE 拓扑页与 GT 机器页）。
  - **123Technology / OTH 纠缠网络与量子能源遥测卡**（嵌入电力页）。

---

## [2.4.0] - 2026-12-23 (CI 绿灯与仓库修复 · 安全三件套 · 服务端 Only 模式 · 性能可观测与简洁模式 · Beta)

### Fixed (P0 — 仓库与 CI 完整性)
- **修复 `.gitignore` 误忽略源码包**：将 `.gitignore` 第 7 行 `griddeck/` 改为 `/griddeck/`，补提交自 `v2.1.0` 起被静默吞掉的 5 个核心 Java 源码文件与 2 个单测目录，彻底恢复 GitHub Actions 绿灯与全新 clone 可编译性。
- **CI 环境与协议对齐**：`.github/workflows/build.yml` 升级至 **JDK 25**（与本地和文档完全一致）并保留 `*-sources.jar` 构建产物；新增根目录 **MIT `LICENSE`**。

### Security (P1 — 安全三件套)
- **Host / Origin 白名单校验 (`HostOriginValidator` + `WebServerLayer`)**：防御 DNS Rebinding，默认放行 `127.0.0.1`/`localhost`/`[::1]` 与显式绑定地址，支持通过 `config/griddeck.cfg` 的 `core.network.publicHosts` 配置反代域名或局域网 IP；非法 Host 或跨站 WS/POST Origin 直接返回 `403 Forbidden`。
- **统一安全响应头 (`HttpStaticHandler.finishResponse`)**：全站响应追加 `X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY`、`Referrer-Policy: no-referrer`，HTML 响应附加离线严格 CSP。
- **全站持久化 JSONL 审计日志 (`AuditLogger`)**：写入 `config/griddeck/audit/audit.jsonl`（5 MiB × 3 自动轮转），统一记录登录成败+IP、AE 下单/样板/取货、任务提交/领奖、扩展启停与令牌管理、AI 确认写操作及控制台命令，并在管理控制台新增可按分类筛选的实时审计查询面板（`platform.audit.recent`）。

### Added & Changed (P1–P3 — 服务端 Only、性能可观测与产品体验)
- **真正可用的「服务端 Only 模式」(`compat.serverOnlyMode`)**：开启后通过 `@NetworkCheckHandler` 动态放行无 Mod 原版客户端，自动跳过全部自定义方块/物品/载具实体注册（杜绝 1.7.10 FML `Fatally missing blocks and items` 拒连），并对无 Mod 玩家静默跳过客户端图标/词典同步包。
- **默认 Tick 预算收紧 + 每扩展 MSPT 账单**：默认主线程预算由 `2.0 / 1.0ms` 收紧至 **`1.0 / 0.5ms`**（支持服主在线调整与扫描频率档位 `1s / 5s / paused`）；管理控制台「性能诊断」新增「每扩展 MSPT 账单」与一键停用入口。
- **反射桥自检报告 + 实测兼容矩阵**：新增 `GridDeckContext.reportBridgeHealth(...)`，启动日志、`/gd ext list` 与管理控制台「状态」页实时展示 AE2 / GT5U / BetterQuesting / Recipe / RTS / Vehicle 反射桥的 `正常 / 降级回退 / 失败 / 已跳过` 与探测版本号；`README.md` 更新精确 GTNH 2.9.0 实测矩阵。
- **风险分层与简洁导航**：`ext.vehicle` 默认配置调整为 `false`（标「实验」，新服默认不写入载具实体，可一键开启）；侧栏/顶栏齿轮/设置页新增一键 **「简洁模式 / 完整模式」** 切换（简洁模式聚焦仪表盘/存储/配方/任务书/电力/告警/设置）。

<details>
<summary><strong>展开查看 v2.1.0 ~ v2.3.1 历史版本详单</strong></summary>

## [2.3.1] - 2026-12-23 (全站字号统一 `rem` 缩放、修复偏小字体与防旧版前端缓存 · Beta)

### Fixed & Improved
- **全面消除偏小文字并统一全站 `rem` 缩放 (`styles.css` + `uiPrefs.ts` + 全站 38 个前端文件 649 处)**：
  - 将默认基准字号由 `13.5px` 提升至 **`14px`**，全局字号滑块扩展至 **`12.5px`–`20px`**（快捷档位：小 `13` / 标准 `14` / 偏大 `16` / 大号 `18`）。
  - 抬高侧栏分组标题（`0.86rem`）、版本小字（`0.82rem`）、徽章（`0.86rem`）与内联 `<code>` 标签（`0.96em`）的中文可读下限，并将全部 38 个前端文件里原有的 649 处写死 `10px`–`12px` 字号统一转换为按比例缩放的 `rem`（仅保留 44×44/60×60 像素物品槽角标固定像素），现在调整字号时整站文字同步放大缩小，不再出现「部分字大、部分字极小」的割裂。
  - 同步优化「柔雾石板（推荐）」主题卡片标题长度，避免三色块换行。
- **彻底解决服务端升级后浏览器仍停留在旧版页面缓存的问题 (`HttpStaticHandler.java` + `App.tsx`)**：
  - 对 `/index.html` 响应补强 `Cache-Control: no-store, no-cache, must-revalidate`、`Pragma: no-cache`、`Expires: 0`。
  - 前端内嵌构建版本号并与服务端 `modVersion` 自动比对：检测到服务端升级时自动触发一次无死循环刷新，并在顶部展示可点击的版本更新提示条。

## [2.3.0] - 2026-12-23 (全站中文枚举彻底补全 · 轻盈质感 + 10 套浅/柔/深主题 + 自定义调色盘 + 字体字号自定义 · Beta)

### Added & Changed
- **全站中文显示彻底补全 (`i18n.ts` + `CustomTierDrawer.tsx` + `App.tsx` + `SettingsPanel.tsx` + 全量业务面板)**：
  - 彻底将自定义传输档位抽屉中的裸英文下拉项改为中文：**3D 渲染质量**（`low`/`medium`/`high` → 低画质/中画质/高画质）、**图标加载策略**（`viewport`/`prefetch1`/`eager` → 仅加载可见区域/预加载相邻页/全量积极预加载）、**沙盘默认视觉风格**（`textures`/`tactical` → 真实方块贴图/战术色块视角），并同步汉化扩展标题与档位名称。
  - 全站排查并汉化所有状态徽章、下拉选项与角色标签：网络状态（`healthy`→`正常`）、扩展状态（`ENABLED`/`WAITING_DEP`/`DEGRADED`→`运行中`/`等待依赖`/`已降级`）、用户身份（`OP`/`OWNER`/`GUEST`→`管理员`/`主人`/`访客`）、仪表盘快捷入口中文副标题、告警级别与通道模板、计划器优先级与状态、维度标识（`Dim N`→`维度 N`）等。
- **轻盈视觉质感 + 10 套精选主题 + 自定义配色工坊 (`uiPrefs.ts` + `styles.css` + `SettingsPanel.tsx`)**：
  - 针对默认界面偏沉重的反馈，将默认主题升级为更通透轻盈的 **「柔雾石板（轻暗）」(`gtnh-soft-slate`)**，默认视觉质感升级为 **「轻盈柔和」(`soft`)**（去重阴影、去厚重内凹边），同时保留 **「像素立体机壳」(`industrial`)** 与 **「极简扁平」(`flat`)** 三档一键切换，并支持 **卡片圆角（方正/标准/柔和/圆润）**、**背景工程网格开关** 与 **三档间距密度（紧凑/标准/舒展）**。
  - 扩充至 **10 套精选主题**，涵盖 **浅色清爽系**（纯净浅灰工作台、暖白羊皮任务书、清风浅薄荷）、**柔灰轻暗系**（柔雾石板、北欧霜蓝、静谧苔绿）与 **经典 GTNH 工业深色系**（GTNH 暗石板、蒸汽青铜高炉、AE2 蓝钢终端、高阶紫外黑曜），并针对浅色模式专项调优高对比度按钮、表格、徽章与任务书提示块。
  - 新增 **「自定义主题调色工坊」**：支持 9 项核心色彩取色器（背景、卡片、侧栏/顶栏、槽位/输入、边框、主文字、次文字、主强调色、辅助高亮色）、浅色/深色对比度切换及「以任意内置预设为基底复制微调」。
- **字体家族与全局字号自由缩放 (`uiPrefs.ts` + `styles.css` + `App.tsx`)**：
  - 新增 **界面主字体**（系统默认无衬线 / 雅黑思源 / 书卷衬线 / 等宽终端 / **自定义本机字体名称输入**，如霞鹜文楷、MiSans、楷体等）与 **数字/代码等宽字体** 选择（系统默认 / Cascadia Mono / JetBrains Mono / Consolas）。
  - 新增 **全局字号无级滑块（`12px`–`18px`，步进 `0.5px`）** 与 4 档快捷按钮，基于 CSS `rem` 实现全站文字流畅缩放而不模糊 3D WebGL 画布；顶栏快捷齿轮弹窗同步集成主题分组下拉、质感切换与 `A- / A+` 字号微调，并支持导出/导入 JSON 完整备份。

## [2.2.0] - 2026-12-23 (GTNH / MC 像素工业风全面视觉重构 · 精简顶栏与分组可折叠侧栏 · 基地总览仪表盘重做)

### Added & Changed
- **GTNH / MC 像素工业风设计系统 (`styles.css` + `uiPrefs.ts` + `LoginView.tsx` + `SettingsPanel.tsx`)**：
  - 全新默认主题 **`GTNH 暗石板工业 (gtnh-slate)`**（深石板灰机壳、24px 细网格背景、MC 3D 凹凸槽位与硬朗 3px 机壳边框、格雷 5U 全电压色阶 `ULV`–`UHV`、分段式能量进度条与 7px 暗色滚动条），同步提供「蒸汽青铜高炉」「AE2 蓝钢量子终端」「高阶紫外黑曜」4 套 GTNH 主题预设。
  - **精简 46px 单行顶栏 + 分组可折叠侧栏 (`App.tsx`)**：顶栏只保留当前页面标题、活跃网络选择器、连接延迟状态、账号身份与「快捷偏好弹窗」齿轮按钮（一键切换主题/语言/传输档位/只读浏览/全屏）；侧栏支持按 5 大业务分组独立折叠并记忆状态，自定义像素网格 `GD` 工业徽标，显著释放主工作区视野。
  - 重构 **GTNH 工业终端登录门户 (`LoginView.tsx`)**（顶部格雷电压色带、四角机壳铆钉、三模式凹槽切换与 `/gd` 命令提示）与可视化色块 **系统设置页 (`SettingsPanel.tsx`)**。
- **基地总览仪表盘重构 (`DashboardPanel.tsx`)**：
  - 新增顶部 **6 格实时基地状态带**（TPS/MSPT/内存、AE2 存储与 CPU、GT5U 电力与运行/异常机器、BetterQuesting 任务进度与待领奖数、NEI 配方索引规模、实时告警与在线玩家），点击直达对应模块。
  - 新增 **8 格高频工业快捷启动台**（电压色阶高亮图标一键直达存储、下单、样板、配方、任务书、电力、3D 沙盘与聊天），并扩展模块化拖拽仪表盘支持全部 9 类组件（含 `GT5U 电力与机器` 与 `实时告警中心`）。
- **高频业务页像素工业风深度统一**：
  - **AE2 核心终端组**（`AeTerminalPanel`、`AeTerminalBar`、`AeSlotGrid`、`AeOrderingPanel`、`AePatternWorkbenchPanel`）：全面切换为游戏内 AE2 凹陷槽位与暗石板终端面板，重构三栏样板工作台的 3×3 合成 / 9×3 处理面板视觉区分。
  - **NEI 配方库、BetterQuesting 任务书与聊天页**（`RecipesPanel`、`QuestbookPanel`、`ChatPanel`）：彻底清除旧版赛博暗蓝硬编码配色，落地正统 GT5U 电压徽章色彩、石板网格任务画布与硬朗工业聊天气泡及内联图片框。

## [2.1.2] - 2026-12-23 (聊天窗口直接内联展示图片 + 2.1.x 双端小版本兼容)

### Changed
- **聊天窗口直接渲染图片 (`ChatPanel.tsx`)**：聊天消息中的截图附件改为自动懒加载并在气泡内直接展示图片缩略图（发送后 0ms 本地直出，点击图片弹出全屏灯箱查看大图），隐藏无配文时冗余的 `[截图] 文件名` 文字占位，并修复长系统消息换行溢出。
- **双端 `2.1.x` 兼容范围 (`GridDeckMod.java`)**：添加 `acceptableRemoteVersions = "[2.1.0,2.2.0)"`，后续纯网页或服务端小补丁升级不再强制重启客户端。

## [2.1.1] - 2026-12-23 (WebSocket 分片帧重组修复 — 解决大图截图上传超时)

### Fixed
- **修复 `WebServerLayer` 对 Netty 4.0.10.Final RFC 6455 分片 WebSocket 帧的重组**：浏览器发送超过 128 KiB 的 Base64 截图（如 `ext.social.screenshot.upload`）时会自动拆分为 `TextWebSocketFrame(final=false)` + `ContinuationWebSocketFrame`；新增有界 `FrameReassembler`（上限 4 MiB），完整支持文本与二进制分片重组，彻底解决聊天页上传大图超时（15000ms）的问题，并补充 `WebSocketFragmentationTest` 单元测试。

## [2.1.0] - 2026-12-23 (全量中文汉化同步 · 实时像素物品图标 · 游戏内级 BetterQuesting 任务书与 NEI 配方体验)

### Added & Changed
- **独立服 `zh_CN` 全量中文汉化引擎 (`LangTranslationService` + `ClientLangSyncer` + `/gd sync`)**：
  - 服务端启动自动分层加载：① `mods/*.jar` 内嵌 `assets/*/lang/zh_CN.lang` 基线、② `config/txloader/**/zh_CN.lang`、③ `config/griddeck/lang/*.lang` 管理员汉化目录、④ 客户端自动同步落盘的 `config/griddeck-lang-zh_cn.gz`；实机 174ms 加载 104,844 条 GTNH 2.9.0 中文词条。
  - 新增 Forge 通道数据包 `PacketLangSyncCheck`（ID 4）与 `PacketUploadLangChunk`（ID 5，22 KiB GZIP 分块 + SHA-256 指纹去重）：中文客户端进服后后台线程自动打包 `Locale` + `GregTech.lang` + `txloader` 汉化表上传服务端并持久化，新增 `/gd sync` 与运维接口 `platform.resources.sync`。
- **实时 32×32 像素物品/流体图标管道 (`<GameIcon>` / `<SvgGameIcon>` + `icons.ready` 推送)**：
  - 服务端图标下发提速至每 2 tick 24 图标 + 128 物品名（多玩家轮询），客户端提速至每帧 6 图标 + 128 物品名并修复断线重连 `SEEN` 未清理问题，`/api/assets/icons` 204 响应补充 `Cache-Control: no-store`。
  - 服务端实时经 WebSocket 广播 `icons.ready` 与 `lang.updated` 事件；前端统一 `<GameIcon>` / `<SvgGameIcon>` 自动监听并热刷新，彻底解决 204 占位后图标不再刷出的问题（覆盖配方库、任务书、AE 存储/流体/下单/样板工作台与计划器）。
- **游戏内级 BetterQuesting 任务书升级 (`ext.quest` v2.1.0 + `QuestbookPanel`)**：
  - 完整实现 GTNH 2.9.0 BetterQuesting UUID Base64-URL-No-Pad 官方汉化键映射（`betterquesting.questline.<b64>.name/.desc` 与 `betterquesting.quest.<b64>.name/.desc`），全 49 章 4,085 项任务原汁原味中文展示，同时保留英文原名对照与双语检索。
  - 新增全 49 章跨章全局搜索 (`ext.quest.search`)、**一键领取全部奖励** (`ext.quest.claim.all`，自动跳过多选一并沿用 AE `simulate_inject` + 原子回滚保护)、复选框任务一键勾选（无需 AE 网络）、双向可点击 **前置任务 / 后续解锁** 跨章跳转、队伍信息、本地任务追踪书签 (`★`) 与状态筛选。
  - 全新无 `dangerouslySetInnerHTML` 富文本渲染器支持 `[note]`、`[warn]`、`[url]`、`%n` 换行与 `§` 颜色格式；智能缩放标签策略彻底消除 SVG 任务节点文字重叠；每个任务材料行内置 **`R 查配方`** 与 **`AE 下单`** 直达按钮。
- **游戏内级 NEI 配方与用途查询 (`ext.recipe` v2.1.0 + `RecipesPanel` + IndexedDB v2)**：
  - 配方采集上限提升至 **120,000** 条（300 分块）并引入核心 GT5U 机器优先配额，内置 110+ 原版与 GT5U 机器中文映射表与无重建动态汉化叠加。
  - 新增精确 NEI 检索接口 `ext.recipe.lookup`（支持精确 `itemKey`、通配 meta、机器分类计数 `categoryCounts` 与实时中文/图标排队）；前端全面修复右侧窄屏溢出，实现左键 **`R` 查合成** / 右键 **`U` 查用途** / `Backspace` 历史面包屑栈、**真 3×3 工作台合成格**、熔炉卡片、GT5U 电压等级/耗时/总 EU/高炉炉温 `K`/催化剂 `C#N`/概率 `%` 徽章，以及任务书/AE/计划器一键双向跳转。

## [2.0.0] - 2026-12-22 (Wave 5 · GridDeck 2.0 公开测试版：纯 GTNH 2.9.0 原版全栈功能落地 · `ext.ai` 多模型 AI 工业指挥官 + 确认制全栈工具流 + 离线 PWA)

### Added & Changed
- **全新独立扩展 `ext.ai`（多模型 AI 工业指挥官 · 零跨扩展 Java 导入 · 零外链依赖）**：
  - **三协议纯 Java LLM 客户端 (`LlmProviderClient`)**：原生支持 `openai`（OpenAI/DeepSeek/硅基流动/OpenRouter/Ollama）、`gemini`（Google Gemini `:generateContent`）与 `anthropic`（Claude `/v1/messages`），严格强制 `https://` 或本机回环（回环自动绕过系统代理）。
  - **三模式灵活运行**：
    1. **OP 服务端共享多配置故障切换**：最多 8 套按优先级排序的模型配置，API Key 严格经由 Core AES-256-GCM `SecretVault` 加密持久化，前端永不回传明文，支持一键测试连通性；
    2. **浏览器个人直连模式**：个人 Key 仅存本地 `localStorage`，直连前自动拉取只读基地简报上下文；
    3. **零密钥离线工业词典回退**：无 API Key 或上游故障时无缝回退至中英工业词典与本地工具引擎，开箱即用。
  - **只读基地运维简报 (`ext.ai.briefing`)**：经 `ContractBus` 安全聚合 TPS/MSPT/堆内存、GT5U 无线 EU/LSC/异常机器坐标、AE2 电力与库存、工业计划与载具编队，生成结构化指标与一键 `🎯 3D 定位` 跳转目标。
  - **强制服务端二次确认制写操作 (`PendingConfirmation`)**：所有写操作（`ae_craft` 批量下单、`ae_withdraw` 在线玩家取货含背包满原子回滚入 AE、`plan_create`/`plan_complete`、`vehicle_dispatch` 载具巡检/悬停）必须经由 5 分钟一次性用户绑定 `confirmToken` 显式确认后执行，访客与浏览模式全面禁写。
- **管理控制台联动与离线 PWA**：
  - 管理控制台「性能分析」页新增 **「🤖 AI 瓶颈解读」** 快捷入口，一键携带当前热点采样报告跳转 AI 指挥官分析卡顿根因。
  - 新增零外链离线 PWA 清单 `manifest.webmanifest`（内嵌 SVG 图标零 404）与移动端小屏响应式适配，20+2 侧边栏入口全部接入可用。

</details>

---

<details>
<summary><strong>展开查看 2.0.0 开发里程碑历史（v2.0.0-alpha.1 ~ v2.0.0-alpha.4）</strong></summary>

## [2.0.0-alpha.4] - 2026-12-22 (Wave 4: 纯 GTNH 2.9.0 原版 · `ext.social` 双向聊天/截图共享 + `ext.alerts` 实时规则引擎与多通道告警)

### Added & Changed
- **Core API v3 向下兼容增补（`GridDeckContext` 默认方法，零破坏性）**：
  - 暴露 `currentTps()` / `currentMspt()` / `perfVitals()` 供扩展读取服务端实时健康指标；暴露扩展命名空间隔离的 `putSecret`/`getSecret`/`getSecretMasked`/`hasSecret`/`deleteSecret`，将敏感密钥统一交由 Core AES-256-GCM `SecretVault` 加密持久化。
- **全新独立扩展 `ext.social`（网页 ↔ 游戏双向聊天、在线玩家与认证截图）**：
  - `McSocialChatBridge` 安全监听 `ServerChatEvent` 与玩家上下线事件（停用自动注销零泄漏），支持 `[Web] <user>: <msg>` 双向广播、每用户 10 条/10 秒滑动限流与控制字符/`§` 净化，200 条有界历史持久化落盘。
  - 认证截图共享：严格校验 MIME 白名单与文件魔数（PNG/JPEG/WEBP）、单张上限 1.5 MiB、最多保留 30 张 FIFO 淘汰（旧记录自动标记过期），前端 `ChatPanel` 支持剪贴板粘贴/选图上传与全屏灯箱预览；在线玩家列表支持 OP/自身坐标一键 `🎯 3D 定位`；公开契约 `social.broadcast.v1`、`social.ops.refresh.v1`。
- **全新独立扩展 `ext.alerts`（多源规则评估、告警历史与多通道投递）**：
  - 经由 Core 与 `ContractBus` 跨扩展无耦合采集 6 项核心指标（`server_tps`、`server_mspt`、`gt_lsc_pct`、`gt_machine_issues`、`ae_power_usage`、`vehicle_min_battery_pct`），内置 4 条默认推荐规则（上限 64 条）、冷却防抖与 500 条持久化历史（按级别/状态筛选、单条/全部确认、OP 清空）。
  - 多通道投递：全局实时 WS 推送（`ext.alerts:live` → 页面内顶部 Toast + 可选 Browser `Notification` API 桌面弹窗）、经 `social.broadcast.v1` 转发游戏内聊天、以及纯 Java 异步 HTTP Webhook（支持 `generic`/`discord`/`feishu`/`dingtalk` 四种模板，强制 `https://` 或回环地址，URL 由 OP 经 AES-256-GCM 加密存储且仅返回脱敏掩码）；QQ 群机器人继续保留 Core SPI 预留位；公开契约 `alerts.emit.v1`、`alerts.ops.refresh.v1`。

## [2.0.0-alpha.3] - 2026-12-22 (Wave 3: 纯 GTNH 2.9.0 原版 · `ext.recipe` 分块配方库 + `ext.quest` BetterQuesting 任务书 + `ext.planner` 计划器 + `ext.monitor` 监视器绑定)

### Added & Changed
- **跨扩展安全物料转移契约 (`ext.ae` `ae.storage.transfer.v1`)**：
  - `ext.ae` 公开 `ae.storage.transfer.v1`（支持物品与流体的 `extract` / `inject` / `simulate_inject` 及 NBT 匹配），使任务书等外部扩展无需任何 `ext.ae` Java 编译依赖即可安全与 AE 网络交互。
- **全新独立扩展 `ext.recipe`（纯反射采集 GT5U + 原版配方 · 零额外 Mod 依赖）**：
  - 服务端纯反射扫描 `RecipeMap.ALL_RECIPE_MAPS`、`CraftingManager` 与 `FurnaceRecipes`，按 400 条/块落盘分块并启用 8 块内存 LRU 上限，提供 `ext.recipe.meta/rebuild/clear/chunk/search` 与跨扩展契约 `recipe.search.v1`、`recipe.ops.refresh.v1`。
  - 前端 `RecipesPanel` + 零依赖 `recipeDb.ts`（IndexedDB `griddeck_recipes_v1`）：支持分块进度条与取消同步、本地毫秒级中英拼音模糊检索、多分类筛查、紧凑/详细/按产物合并三视图，以及 **一键「导入样板编辑器」直填三栏样板工作台**。
- **全新独立扩展 `ext.quest`（纯反射适配 GTNH 2.9.0 原版 BetterQuesting `3.8.92`）**：
  - 全反射读取 `QuestDatabase` / `QuestLineDatabase` / `PartyManager` 与任务/奖励模型；支持多章节列表、前置依赖拓扑图谱（主线菱形节点、外部前置虚线幽灵节点、悬停关联高亮）及任务材料与 AE 实时库存对比。
  - **AE 虚拟托管 Escrow 原子事务**：每个 `(player, quest)` 独立互斥锁保护提交与领奖，提交前从 AE 提取失败或退还余额自动原路回滚，领奖至 AE 前强制 `simulate_inject` 防溢预检；公开契约 `quest.query.v1`、`quest.ops.refresh.v1`。
- **全新独立扩展 `ext.planner`（工业计划器与 AE 实时缺口联动）**：
  - 持久化 `config/griddeck/ext/planner/plans.json`（上限 200 条），通过 `ae.storage.query.v1` 实时计算目标材料 AE 库存与缺口进度条并一键跳转 AE 下单中心；公开 `planner.manage.v1`（供 Wave 5 AI 助手调用）与 `planner.ops.refresh.v1`。
- **全新独立扩展 `ext.monitor`（网页遥测监视器槽位绑定，零游戏内方块）**：
  - 持久化 `config/griddeck/ext/monitor/bindings.json`（上限 120 条），后台采样 `ae.storage.query.v1` 与 `gt.power.query.v1` 写入 240 点环形缓存，前端支持 6 种只读 SVG 实时预览图（`value`/`progress`/`line`/`bar`/`pie`/`table`）。
- **Core 安全增强**：`MessageRouter.isMutatingAction` 补全 Wave 2/3/4/5 所有写操作路由保护，确保只读访客令牌严格隔离；管理控制台运维刷新新增「重建配方」「刷新任务书」一键入口。

## [2.0.0-alpha.2] - 2026-12-22 (Wave 2: 纯 GTNH 2.9.0 原版 · `ext.gt` 电力/全局机器/链接扫描器 + `ext.ae` 终极强化 + 3D RTS 跨面板定位联动)

### Added & Changed
- **纯 GTNH 2.9.0 原版边界净化**：
  - 彻底移除 Wave 1 中对非原版额外 Mod（`Spark` / `LagGoggles`）的探测与标签文案，性能分析页专注于内置零依赖 JVM 热点采样器 + GTNH 2.9.0 原版 `Opis` 检测。
- **全新独立扩展 `ext.gt`（零 `gregtech.*` 编译依赖、全反射桥接、零隐式加载区块）**：
  - **电力监控 (`PowerPanel`, `7.05 KiB gz`)**：反射读取 GT5U 无线 EU（`WirelessNetworkManager` 含真实 ΔEU/t 速率）、兰波顿超级电容 LSC（`MTELapotronicSuperCapacitor` 存量/容量/入出速率/无线模式）与电池箱，并通过 `ContractBus` 可选消费 `ae.power.query.v1` 展示 AE2 电网；配备双序列 SVG 趋势图、本地阈值告警与一键 `🎯 3D 定位`。
  - **全局 GT 机器监控 (`GtMachinesPanel`, `5.49 KiB gz`)**：安全扫描已加载区块内 GT 单方块/多方块机器，实时展示进度、EU/t、6 项维护故障明细、输入/输出物品与流体、远程安全启停（访客隐藏）与一键 `🎯 3D 定位`。
  - **轻量游戏内链接扫描器 (`ItemLinkScanner` `griddeck:link_scanner` + `LinkScannerPanel`, `4.06 KiB gz`)**：零 TileEntity/零自定义 GL 渲染（0 崩溃风险），游戏内右键扫描收藏 GT 机器/LSC/AE 设备并持久化至 `<worldDir>/data/griddeck_scanner.json`，支持网页端分类筛选、别名编辑、手动添加、OP 安全传送与一键 `🎯 3D 定位`。
  - 公开跨扩展契约：`gt.ops.refresh.v1`、`gt.power.query.v1`。
- **`ext.ae` 终极强化（100% 纯原版 AE2 + AE2FC + ThaumicEnergistics/Thaumcraft，完全向下兼容 AE-1/2/3）**：
  - **独立流体库存页 (`AeFluidPanel`, `5.72 KiB gz`)**：总量概览 + 钉选流体多序列 SVG 趋势图（`fluid-pins.json` 持久化、180 点历史）+ 流体明细与快速下单。
  - **独立源质页 (`AeEssentiaPanel`, `3.56 KiB gz`)**：经 `ThaumcraftAspectProbe` 反射提取原版 `Aspect` 真实 RGB 色彩、本源/复合要素分类与合成要素标签。
  - **合成处理器 14 天历史与容量规划 (`AeCpuAnalyticsPanel`)**：持久化记录最长 14 天 CPU 繁忙率与任务生命周期（重启用保守 `unknown` 标记、超限明确标出 `truncated`），提供 1h/6h/24h/7d/14d 窗口、并发峰值、P50/P95 耗时与只读推荐 CPU 数估算。
  - **三栏样板工作台 (`AePatternWorkbenchPanel`, `8.10 KiB gz`)**：支持已有样板 **原槽位保存回写（不消耗新空白样板）**、跨接口 **槽位对调/移动**，以及 **54 格跨接口物理样板缓存区**（`pattern-buffer.json` 持久化，严格物理迁移绝不复制、失败自动回滚）。
  - **独立 AE 下单中心 (`AeOrderingPanel`, `6.15 KiB gz`)**：可选指定 CPU、按样板 / 按物品 / 递归材料缺口树三标签页、实时进度与历史订单一键「再次下单」。
  - **网络拓扑 4 视图 (`AeTopologyPanel`, `9.24 KiB gz`)**：频道预算逻辑图（控制器→32 致密干→4×8 智能车道→角色舱）、空间分区、P2P 频率配对表（支持 UTF-8 CSV 导出）及可缩放/平移 2D 世界坐标与 AE 透视层（控制器与 CPU 多方块自动聚合为 1 逻辑设备），**打通一键「在 3D RTS 沙盘中聚焦」**。
  - 公开跨扩展契约：`ae.power.query.v1`。
- **3D RTS 沙盘跨面板定位联动 (`RtsSandboxPanel`)**：支持从电力、GT 机器、链接扫描器与网络拓扑任意坐标一键跳转 3D 指挥沙盘，自动选择同维度最近锚点并将镜头聚焦到目标方块。

## [2.0.0-alpha.1] - 2026-12-22 (Wave 1: Core API v3 平台底座 2.0 + 赛博工业 UI 2.0 + 自由仪表盘 + 9 项管理控制台与 JVM 热点分析)

### Added
- **GridDeck Core 2.0 微内核能力升级（Core API `v3` · 协议 `1.3` · 零模组依赖，`verifyCoreBoundary` 100% 通过）**：
  - **`PerfDiagnosticsProbe` (`core/perf/`)**：挂接 `ServerTickEvent` START/END 真实统计 TPS、MSPT、任务队列深度、本 Tick 任务数，分阶段记录 `serverTasks` / `snapshotScheduler` / `metrics` / `iconDispatch` 与各扩展快照采集耗时及 MSPT 占比，支持可选持久化写入 `logs/griddeck/perf-diagnostics.log`。
  - **`JvmHotspotProfiler` (`core/perf/`)**：内置零外部依赖的 JVM `ThreadMXBean` 主线程热点采样器（开箱即用，不强制安装 Spark），自动按 GT5U / AE2 / GridDeck / 世界与实体 / 网络 / JVM 分类，输出 Top 热点方法、智能诊断建议、历史列表与双次采样 Diff 对比，并自动反射检测 `Spark` / `LagGoggles` / `Opis`。
  - **`NetworkRegistry` (`core/network/`)**：Core 级多网络与玩家 ACL 注册表（持久化别名与访客白名单 `config/griddeck/networks.json`），采用保守四态健康诊断（`healthy` / `degraded` / `failed` / `unknown`）。
  - **`AuthLayer` RBAC 与访问令牌 (`core/auth/`)**：新增持久化主人令牌 (`gdo_`) 与只读访客令牌 (`gdg_`)（`config/griddeck/web-tokens.json`，仅存 SHA-256 哈希，明文签发仅展示一次），访客在路由器层强制禁止写操作与 OP 管理接口；新增游戏内 `/gd token`、`/gd token guest <名>`、`/gd token list`、`/gd token revoke <id>` 命令。
  - **`SecretVault` (`core/security/`)**：服务端 AES-256-GCM 加密密钥保险库（自动生成主密钥，对外仅返回脱敏掩码）。
  - **`ServerConsoleService` (`core/ops/`)**：OP 专用网页服务端后台命令执行器，主线程安全派发并捕获返回输出，高危命令（`stop`/`op`/`ban`/`kill` 等）强制二次确认，支持持久化常用命令模板、在线/离线/全部玩家名与 UUID 快捷插入及 200 条有界审计日志。
  - **`QqBotSpiRegistry` (`core/ops/`)**：预留 QQ 群机器人可插拔扩展位 SPI（兼容后续官方 WS 网关与 OneBot v11）。
  - **既有扩展遥测与强制刷新联动**：`ext.ae`、`ext.rts`、`ext.vehicle` 均接入 Core API v3 性能/网络健康上报并公开 `*.ops.refresh.v1` 契约。
- **Web 2.0 赛博工业控制台（单 JAR 内嵌预压缩，按需懒加载，入口 `index-*.js.gz = 21.71 KiB`）**：
  - 全新 20+2 项可折叠暗黑赛博侧边栏（保留并突出 GridDeck 独家的 3D 指挥沙盘与载具机库；6 项 AE 子入口直连可用视图；Wave 2~5 页面清晰展示已验证 API 与路线图）。
  - 顶栏升级：多网络选择器 + 刷新、L1/L2/L3/Custom 紧凑档位、4 套主题预设（赛博青蓝 / 黑曜翠绿 / 格雷琥珀 / 高对比战情室）、浏览模式开关、**中 / EN 双语即时切换**、实时带宽/RTT、连接状态与全屏。
  - **可拖拽自由仪表盘 (`DashboardPanel`, `3.71 KiB gz`)**：编辑态支持拖拽排序、1/2/3 跨列调整、锁定、增删组件、撤销/重做、重置；浏览模式自动隐藏编辑控件。
  - **9 标签页管理控制台 (`AdminConsolePanel`, `8.58 KiB gz`)**：状态、运维刷新、服务、性能诊断、Spark/JVM 性能分析、QQ 群机器人（预留位）、服务端后台、玩家网络、资源。
  - **统一设置中心 (`SettingsPanel`, `3.20 KiB gz`)**：外观主题、语言、浏览模式、紧凑密度、带宽治理抽屉、访问令牌管理及 UI 布局偏好 JSON 导出/导入。
  - **3 模态登录页**：支持 `/gd code` 一次性登录码、`/gd passwd` 密码、`/gd token` 主人/访客令牌及单人本地直连。

</details>

<details>
<summary><strong>展开查看 1.0 早期基座与扩展历史（v1.0.0-alpha.1 ~ v1.0.0-alpha.9）</strong></summary>

## [1.0.0-alpha.9] - 2026-12-17 (`ext.vehicle` VEH-2 陆地履带载具、开阔地形路径点导航与网页方向直控)

### Added
- **`ext.vehicle` VEH-2 陆地载具与统一空地编队体系（Core 零改动、100% 向下兼容 VEH-1 存档与无人机）**：
  - **游戏内陆地载具与渲染 (`ext/vehicle/bridge/` & `client/render/`)**：
    - 注册 `ItemGroundRover`（`griddeck:ground_rover`：`meta 0` 重型履带巡逻车 Mk.I 视野 14 格 / 600K 能量；`meta 1` 重型工程勘探车 Mk.II 视野 18 格 / 1.5M 能量）与 `EntityGroundRover`（直接继承 `Entity`，规避 1.7.10 地面寻路死锁）。
    - 实现确定性地面贴合物理：1 格台阶自动攀爬、温和下坡、前方高墙/熔岩/深水/>3 格陡崖安全制动（`OBSTACLE_HOLD`）、路径点 ±35°/±70° 自动侧向绕障、**未加载区块边缘零隐式加载护栏**（`EDGE_HOLD`）、基座 4 格自动快充（`+400/tick`）及潜行右键保留 NBT 安全回收。
    - 新增客户端 `@SideOnly(Side.CLIENT)` 重型履带车渲染器 `RenderGroundRover`（双侧履带轮毂、装甲车体、双前照灯、顶置旋转雷达与模式 LED）。
  - **统一载具桥接与网页方向直控 (`ext/vehicle/service/`)**：
    - 新增 `GridDeckVehicleEntity` 统一抽象，空地载具共用 `<worldDir>/data/griddeck_vehicles.json` 持久化与 `rts.anchor.v1` 移动锚点同步（默认 `maxMobileRadius` 提升至 `18` 释放 Mk.II 陆地视野）。
    - 新增低延迟直控 RPC **`ext.vehicle.vehicle.drive`**（`throttle`/`steer`/`brake`），内置 **650ms 失联/松键自动刹车护栏（Dead-Man Switch）**、独立高频限流桶（40 次/10 秒）、严格所有者/OP 归属校验与空中机型拒绝（`ground_only`）。
    - `ext.vehicle.fleet.list` 与公开契约 `vehicle.fleet.v1` 新增 `vehicleClass`、`airCount`、`groundCount` 分类统计。
  - **双网页面板直控驾驶体验**：
    - `VehicleHangarPanel`（「载具与无人机机库」，`6.74 KiB gz`，主壳维持 `14.13 KiB gz < 15 KiB`）：新增全部/空中/陆地筛选、陆地载具 OP 投放、16 航点路径巡航编辑，以及支持键盘 WASD + 鼠标/触屏方向盘的**陆地载具方向直控驾驶台**。
    - `RtsSandboxPanel` / `RtsSceneRenderer` / `RtsMinimap`：3D 沙盘以装甲履带车（双履带+航向指示束）区分空中四旋翼、小地图以琥珀色带航向方块标绘；左侧载具编队新增 **「🎮直控」** 模式，自动锁定 3D 跟随镜头并将 WASD 与左下角悬浮方向盘直接接管为实机履带车驾驶。
  - **Verification**:
    - 扩展 `VehicleServicesUnitTest` 覆盖空地混编统计、直控归属拦截、空中拒绝及制动状态。

## [1.0.0-alpha.8] - 2026-12-17 (`ext.vehicle` VEH-1 独立飞行/悬停无人机扩展与 RTS 移动锚点联动)

### Added
- **全新独立扩展 `ext.vehicle`（Core 零改动、零 `ext.rts` 硬耦合，遵循 v1.4 决议 D2）**：
  - **游戏内无人机实体、物品与渲染 (`ext/vehicle/bridge/` & `client/render/`)**：
    - 注册 `ItemScoutDrone`（`griddeck:scout_drone`：`meta 0` 侦察无人机 Mk.I 视野 12 格 / 100K 能量、`meta 1` 工业巡检无人机 Mk.II 视野 16 格 / 400K 能量 / 支持多点自动巡航）与 `EntityScoutDrone`（直接继承 `Entity`，彻底规避 1.7.10 原版地面寻路在密集 GT 管道中卡死的问题）。
    - 实现确定性 3D 悬停与自动爬升越障飞控、**零隐式加载区块护栏**（飞至未加载区块边缘自动进入 `EDGE_HOLD` 安全悬停）、基座 3.5 格自动充电（`+250/tick`）、低于 15% 低电自动返航、所有者/OP 潜行右键安全回收（保留完整 NBT）及按存档隔离持久化索引 `<worldDir>/data/griddeck_vehicles.json`。
    - 新增客户端 `@SideOnly(Side.CLIENT)` 四旋翼工业模型渲染器 `RenderScoutDrone`（旋转桨叶、型号涂装、飞行模式 LED 指示灯与悬停呼吸动画）。
  - **服务端调度治理与 `rts.anchor.v1` 零耦合联动 (`ext/vehicle/service/`)**：
    - `VehicleRtsAnchorSync` 严格经由 Core `ContractBus` 调用 `rts.anchor.v1`，为每台在线加载的无人机自动注册移动锚点 `mobile:vehicle:<droneId>`，按移动/改名/10s 心跳单调递增 `updateSeq` 续租，并在 `ext.rts` 禁用或重载时优雅降级与自动重连，回收/卸载/停服时立即注销。
    - `VehicleFleetCoordinator` 强制执行归属权校验、单玩家/全服配额、单次航程上限、1..16 架编队扇形防重叠偏移、每会话 15 次/10 秒限流、服务端审计日志与零订阅休眠遥测推送（`ext.vehicle:fleet:live`，注册 `telemetryHz` / `showFlightPath` 档位参数）。
    - 公开宿主校验跨扩展契约 **`vehicle.fleet.v1`**（附 `ExampleExtension` OP 专享 `ext.example.test_vehicle_fleet` 验收入口）。
  - **前端独立机库面板与 RTS 沙盘可选联动**：
    - 新增独立懒加载面板 `vehicle.hangar`（「无人机机库」，`5.12 KiB gz`，主壳保持 `14.12 KiB gz < 15 KiB`）：即使禁用 `ext.rts` 也可完整管理无人机编队（1..9 机队槽位）、坐标飞行、多点循环巡航编辑、一键悬停/返航/改名/回收与 OP 投放/配额配置。
    - `RtsSandboxPanel` / `RtsSceneRenderer` / `RtsMinimap` 新增零耦合可选无人机层：3D 四旋翼与飞行航迹渲染、小地图菱形标绘、左侧无人机编队快捷栏（一键 **🎥 跟随视角** 与 **📡 切入移动视野**）、右键地形/机器 **✈ 派遣无人机飞往此处**、以及战术标记 **✈ 派机巡检**。
  - **Verification**:
    - 新增 `VehicleServicesUnitTest` 单元测试套件（设置钳制、移动锚点租约同步与重载重连、归属权/航程/配额/编队偏移与 `vehicle.fleet.v1` 契约）。

## [1.0.0-alpha.7] - 2026-12-17 (`ext.rts` RTS-2 Web RTS 沙盘强化、真实方块贴图、插件化工具模块与 GT5U 调度)

### Added & Changed
- **双视觉渲染模式（真实 Minecraft 方块贴图 ↔ 工业战术简模）**：
  - 复用 `AssetCacheService` + `IconSyncNetwork` 同步机制，新增通用 `bface:<reg>@<meta>` 描述符与客户端 `ClientIconRenderer.renderBlockFaceStripPng`（独立 `48×16` FBO 渲染 `[顶面|侧面|底面]` 三面贴图条，自动中立化草/叶染色并兼容 GT5U 自定义方块回退）。
  - 前端 `RtsTextureAtlas` 将已同步方块面贴图动态打包至 `1024×1024` `NearestFilter` 像素图集；`RtsSceneRenderer` 通过自定义双模式着色器（`V` 键或按钮零延迟切换）实现真实方块贴图与工业战术简模无感切换，未缓存或无客户端在线时优雅回退至 `MapColor` 且零 404。
  - 节点方块 `BlockRtsNode` 兼容追加 3 种插件化工具模块卡（`ItemRtsUpgradeCard` `meta 3/4/5`：`mallet` 软锤启停模块、`tool` 检修与工具模块、`aelink` AE 联动模块），支持右键插入、潜行空手按后进先出顺序弹出、破坏安全掉落与 NBT 持久化；支持 OP 配置 `requireNodeToolModules`（默认 `true`）与 `allowRemoteMaintenanceFix`（默认 `false` 保护 GTNH 平衡性）。
- **GT5U 反射控制、批量工厂调度与跨扩展 AE 补货**：
  - `Gt5uReflectAdapter` 扩展缓存 GT5U 2.9.0 反射句柄：`enableWorking/disableWorking`、`isMuffled/setMuffler/setMuffled`、`privateAccess/getOwnerName`、6 工具维护缺项（`mWrench..mCrowbar` + `hasMaintenanceChecks`）、批处理模式、机器模式切换、销毁模式、结构重检 `checkStructure` 与 `fixAllIssues`，严格拒绝管道且遵守私有锁归属校验。
  - 新增 `RtsControlService`（`ext.rts.control.batch`）：逐目标验证节点模块权限、圆柱边界、私有锁、单次批量上限 64 台、每用户每 10 秒 10 次限流与服务端审计日志。
  - 新增 `RtsAeBridgeService`（`ext.rts.ae.status/query/order`）：零 `ext.ae` Java 导入，严格通过 `ContractBus` 调用 `ae.storage.query.v1` 与 `ae.craft.v1` 在沙盘内直接一键查询/补货。
- **经典 RTS 操控体验、2D 战术小地图、3 级战争迷雾与持久化战术标记**：
  - `RtsSceneRenderer` 升级为 **45° 正交 RTS 视角（默认）↔ 自由透视视角（`O` 键切换）**，支持左键单选、左键拖拽 2D→3D 框选多台 GT 机器、双击同类全选、`Ctrl+1..9` / `1..9` 编队（双击聚焦）、中键/`Space`+左键/WASD 平移、右键拖拽旋转、短按右键呼出战术指令菜单。
  - 新增右下角 `RtsMinimap` 2D 战术小地图 + `RtsFogMemory`（浏览器 IndexedDB 按锚点持久化 3 级战争迷雾：未探索黑曜石色 / 已探索暗灰历史 / 当前圆柱视野高亮），支持点击与拖拽联动 3D 镜头跳转。
  - 新增底部 `RtsCommandBar`（编队槽位 + 节点模块指示灯 + 批量 GT 控制 + 标记/AE 补货快捷入口）、升级 `RtsInspectDrawer`（6 工具维护故障徽章 + 实时单机控制 + 标记页签）与 `RtsAeRestockModal`。
  - 新增按存档隔离的 `<worldDir>/data/griddeck_rts_markers.json` 战术标记/规划区存储（`rally`/`alert`/`zone`）及宿主校验的公开跨扩展契约 **`rts.marker.v1`**（附 `ExampleExtension` OP 专享 `ext.example.test_rts_marker` 验收入口）。
- **Verification & Bundle Budget**:
  - 新增 `RtsControlUnitTest` 并扩展 `RtsServicesUnitTest`；前端主壳维持 `14.05 KB gz (< 15 KiB)`，`RtsSandboxPanel` 独立懒加载（`159 KB gz`）。

## [1.0.0-alpha.6] - 2026-12-17 (Core API v2 Platform Increment + `ext.rts` RTS-1 3D Base Sandbox & `rts.anchor.v1`)

### Added & Fixed
- **S0 Core Platform Compatibility Increment (`CORE_API_VERSION = 2`, zero business/mod deps, 100% backward compatible with `minCoreApi = 1` extensions)**:
  - Added host-verified `ContractCallContext(callerExtId)` & `ContextContractHandler` (`provideWithContext`) on both async `call(...)` and sync `callOnMainSync(...)` paths so public contracts never trust caller-supplied extension identity (D2-B / H15).
  - Added `GridDeckExtension.onServerStopping()` dispatched from `FMLServerStoppingEvent` (before world save) so extensions release on-demand chunk tickets cleanly before `forcedchunks.dat` persists (H02).
  - Hardened `SessionManager` topic subscription map with per-topic synchronization and wired session removal cleanup into `TierGovernor.removeSession` (H07 / M02).
  - Fixed `GridDeckSocket.ts` out-of-order async Deflate vs Raw frames and recycled-channel stale frame leaks via per-channel sequential Promise queues + `connGen`/`binaryChannelGen` (H11).
  - Fixed `App.tsx` multi-lazy-panel switching via `<PanelErrorBoundary key={activePanel}>` and matched topbar scale badge to active panel's `extId` (H18 / M03).
  - Added `CoreV2CompatTest` unit suite.
- **`ext.rts` — RTS-1 Read-Only 3D Base Sandbox & Public `rts.anchor.v1` Contract (zero `ext.ae` coupling)**:
  - **Blocks, Upgrade Cards & Per-Save Node Index (D5-B)**:
    - Registered `BlockRtsNode` (`rts_node`, T1 r=16 default) and `ItemRtsUpgradeCard` (`rts_upgrade_card`: `meta 0` T2 r=32, `meta 1` T3 r=64, `meta 2` Persistent Chunk Loader Card) with atomic install/swap, sneak-eject, full-inventory drop safety, copied-NBT duplicate `nodeId` regeneration, and safe save retention when `ext.rts` is disabled.
    - Isolated per-save fixed node index at `<worldDir>/data/griddeck_rts_nodes.json` (never mixed into global `settings.json`); offline nodes remain visible in Web UI and restore/verify their center `TileRtsNode` on demand under quota.
  - **Multi-Ticket `ForgeChunkManager` Governance (`RtsChunkTicketManager`)**:
    - Single `griddeck` Forge callback in `onRegister()`; clears unvalidated persisted tickets before `onEnable()` rebuilds verified persistent-card tickets; enforces `getChunkList().size() < cap`, physical chunk `(dim, cx, cz)` ref-counting across overlapping nodes, `maxForcedChunksPerNode = 25`, `maxForcedChunksGlobal = 64`, `WorldEvent.Unload` & `onServerStopping()` cleanup, and 5-second delayed zero-subscriber ticket release.
  - **Zero-Implicit-Load Cylinder Scanner & GT5U Reflection Bridge**:
    - `RtsSurfaceScanner` reads exclusively from `ChunkProviderServer.loadedChunkHashMap` + `chunk.chunkTileEntityMap` (zero implicit chunk load or TE creation), clips strictly to horizontal cylinder `dx² + dz² <= r²` (`long` math, `0 <= y <= 255`, D3-B), preserves all non-pipe GT/AE machines against solid-wall culling, supports EndlessIDs (> 4096) string palettes, and serves on-demand Y-band cut fills (`ext.rts.view.slice` → `OP_SLICE_VOXELS`, D4-A).
    - `GtApiProbe` + `Gt5uReflectAdapter` caches GT5U reflection handles at startup (zero transitive Gradle deps), separates pipes (`status="pipe"`, never false-alarmed), multiblocks (supporting both `mEUt:int` and `MTEExtendedPowerMultiBlockBase.lEUt:long` with decimal-string EU formatting), hatches, and single-block machines, syncing localized names & 32×32 PNG icons via `getStackForm(1L)` → `AssetRegistry`.
  - **Per-Session Isolated Binary Stream v2 (D1-A) & Public `rts.anchor.v1`**:
    - `ext.rts.view.open` issues one 128-bit random topic `ext.rts:view:<viewId>:world` per viewing session, sharing underlying world scans while trimming/rate-limiting (`80 KiB/s`) per session's own `effectiveRadius` and `showPipes`, with lossless multi-part voxel splitting (`<= 4096` voxels/part) and `node.sync` gap reconciliation.
    - Out-of-bounds `inspect.block` returns `{ ok: false, code: "out_of_bounds" }` without tripping the extension circuit breaker.
    - `rts.anchor.v1` enforces host-verified `callerExtId`, disjoint `fixed:` / `mobile:<ext>:` namespaces, `leaseToken`, `generation`, monotonic `updateSeq`, and monotonic-clock TTL (default 30s, max 120s) with 5s background reaper.
  - **Three.js Lazy-Loaded 3D Sandbox Frontend (`RtsSandboxPanel`)**:
    - Isolated into its own lazy Vite chunk (`147 KB gz`, zero download until opened; main shell stays `14.0 KB gz < 15 KiB`).
    - Features chunked `InstancedMesh`, true circular cylinder range rings (+ live mobile anchor rings), GT machine status halos, unloaded/quota-denied chunk wireframes, Y-axis dual-slider with live preview + on-release `view.slice`, exact broad-phase AABB + `chunkRev` raycast picking, read-only GT inspector + machine list, OP quota modal, and full GPU disposal on unmount.
  - **Verification**:
    - Added `RtsServicesUnitTest` + OP-only `ext.example.test_rts_anchor` R8 verification caller (zero `ext.rts` imports).

## [1.0.0-alpha.5] - 2026-12-12 (AE-3 Web 3×3 Crafting Terminal, Web Pattern Terminal & Physical Terminal Gating)

### Added
- **`ext.ae` AE-3 Interactive Web Terminals** with **zero lines modified in `core/`**:
  - **Physical Terminal Gating (`AeTerminalAccess` & `AeSettingsStore`)**:
    - Upgraded `Ae2_9x_Bridge` and `Ae2_9x_WorkbenchBridge` to probe online (`isActive && meetsChannelRequirements`) physical terminals via strong AE2 interfaces (`ICraftingTerminal`, `IPatternTerminal`, `IPatternTerminalEx`, `IInterfaceTerminal`, plus `ae2fc` Fluid Pattern Terminals).
    - Persists `requirePhysicalTerminal` (default `true`) to `config/griddeck/ext/ae/settings.json`; OP can toggle override from Web UI (`ext.ae.settings.set`).
  - **Web 3×3 Crafting Terminal (`AeCraftingTermPanel` + `AeWorkbenchTransaction`)**:
    - Model A (read-only preview never locks items; atomic SIMULATE + MODULATE on craft, single-batch cap `1..64`).
    - Explicit **MODULATE mid-flight failure rollback** returning already-deducted ingredients to ME, multi-slot duplicate-ingredient merging, full-storage SIMULATE guard, and Forge `hasContainerItem`/`getContainerItem` handling (empty buckets + GT tool durability).
    - Built-in crafting recipe search (`CraftingManager`) with Web NEI `+` one-click 3×3 autofill prioritizing highest-stock ME OreDict matches.
  - **Web Pattern Terminal (`AePatternTermPanel` + `Ae2_9x_WorkbenchBridge`)**:
    - Supports both **Crafting Pattern (`encodedPattern`)** and **Multi-slot Item + Fluid Processing Pattern (`encodedUltimatePattern` via `IAEStack.toNBTGeneric()`)**, self-validated via `ICraftingPatternItem.getPatternForItem` before deducting 1 Blank Pattern from ME.
    - Dual-source picker (**ME stock** + **server-safe global Item/Fluid catalog** with 10m TTL cache and OP `ext.ae.catalog.reload`).
    - One-click direct insertion into ME Interface / Pattern Bus empty slots via stable `interfaceId` (`dim:x:y:z:side`, resolving multi-side `PartInterface` on the same cable), plus ME Interface pattern load-to-editor, remove-to-ME, and clear-to-blank-pattern actions.
  - **Verification**:
    - Added `AeWorkbenchUnitTest` covering mid-MODULATE rollback, multi-slot merge, full-ME rejection, container vs GT tool return semantics, physical terminal gating & OP override, and batch bounds.

## [1.0.0-alpha.4] - 2026-12-12 (AE-2 Crafting, CPU Control, ME Interfaces, Craft Tree & `ae.craft.v1`)

### Added
- **`ext.ae` AE-2 Complete Crafting & Interface Suite** with **zero lines modified in `core/`**:
  - **Strict `ext/ae/bridge/` Cage (`AeCraftBridge` / `Ae2_9x_CraftBridge` / `FallbackAeCraftBridge` / upgraded `AeApiProbe`)**:
    - Exclusively uses GTNH 2.9.x & 2.10 non-deprecated modern APIs (`ICraftingGrid.beginCraftingJob(..., IAEStack<?>, ICraftingCallback)`, `submitJob`, `getCpus`, `getCraftingMultiPatterns`, `ICraftingCPU.getFinalMultiOutput`, `ICraftingPatternDetails.getCondensedAEInputs/Outputs`, `IInterfaceViewable`).
    - Runtime probes GTNH 2.9.0 `CraftingGridCache` (`CraftingMode.IGNORE_MISSING` & `liteMode`) and `CraftingCPUCluster` (`cancel()` / `setSuspended()`), degrading smoothly if absent.
    - Resolves `AeInterfaceGroup` target machine names via `IInterfaceViewable.getName()` + `getDisplayRep()` localization + adjacent machine fallback (`ME 接口 → 目标机器`).
  - **Pure-Java Coordination & Persistence (`ext/ae/service/`)**:
    - `AeCraftCoordinator`: bounded 64-entry LRU simulation cache (60s TTL, single-use consumption anti-double-submit), 15s internal async timeout cancelling underlying AE2 `Future` (Scheme A), zero-subscriber hibernating CPU live push (`network:<bridgeId>:cpus`), and public `ae.craft.v1` (`ExecutionMode.ASYNC`) cross-extension contract with `maxBytes` guard.
    - `AeOrderHistoryStore`: JSON persistence to `config/griddeck/ext/ae/order-history.json` (up to 200 records).
    - `AeCraftTreeBuilder`: recursive dependency tree with cycle detection (`A → B → A`) and hard depth cap (`maxDepth = 8`).
  - **Lazy-Loaded Frontend UI (`AeTerminalPanel` chunk — 12.1 KB gzipped, main shell unchanged at 13.7 KB)**:
    - Sub-tabs: **存储终端** | **ME 接口与样板** | **合成 CPU** | **下单历史**.
    - `AeCraftModal`: middle-click / right-click quick order, quantity presets (`1..10K`), `IGNORE_MISSING` & `LiteMode` switches, real-time plan breakdown (stored/toCraft/missing), and CPU selector.
    - `AeCpuPanel`: real-time progress cards with two-click anti-misclick Pause/Resume & Cancel controls and auto-unsubscribe hibernation.
    - `AeInterfacePanel`: machine-grouped pattern explorer with Chinese/Pinyin search and middle-click direct ordering.
    - `AeCraftTreeModal` & `AeOrderHistoryPanel` with one-click reorder.
  - **Verification**:
    - Added `AeCraftUnitTest` (65-entry LRU eviction, single-use consumption, timeout cancellation, order history reload, cycle & depth truncation, `ae.craft.v1` contract).
    - Added `ext.example.test_ae_craft` C8 verification caller in `ExampleExtension` (zero `ext.ae` imports).

## [1.0.0-alpha.3] - 2026-12-11 (Dedicated Server Chinese Localization & Pinyin Search Fix)

### Fixed & Added
- **Client → Server Localized Display Name Sync (`config/griddeck-names.json`)**:
  - Solved Minecraft 1.7.10 Dedicated Server `en_US`-only localization limitation where all item/fluid names were English and broke Chinese / Pinyin search on dedicated servers.
  - Added additive `default` methods `getLocalizedName` / `requestLocalizedName` on `AssetRegistry` + lightweight non-GL client sync packets (`PacketRequestNames` / `PacketUploadNames`, up to 64 names/batch) resolved on the client thread.
  - `AeStackEntry` now carries both localized `displayName` (Chinese) and `enName` (English) plus fallback `modId` derived from `regName`; frontend search simultaneously matches Chinese, Pinyin initials, English, Mod ID, and registry ID, with IME `onCompositionEnd` support.

## [1.0.0-alpha.2] - 2026-12-11 (AE-1 Read-Only Terminal Extension)

### Added
- **`ext.ae` — GridDeck AE Terminal (Read-Only)** with **zero modifications to `core/`**:
  - Strictly isolated AE2 bridge cage (`ext/ae/bridge/` enforced by Gradle `verifyCoreBoundary`) using non-deprecated GTNH 2.9.x & 2.10 forward-compatible APIs (`AEStackTypeRegistry.getSortedTypes()`, `IStorageMonitorable.getMEMonitor(type)`, `IMEMonitor.getStorageList()`, `IEnergyGrid`).
  - `BlockAeBridge` + `TileAeBridge` registered via Core `RegistrationContext` (safely retained in world saves when `ext.ae` is disabled or tripped).
  - `AeApiProbe` + `FallbackAeBridge` soft-dependency guard when AE2 is absent or incompatible.
  - Pure-Java services: `AeScaleProfiler` (`MEGA -> LARGE -> MEDIUM -> SMALL`), `AeDeltaEngine`, `AeQueryService` (L1/MEGA server pagination), `AeFlowRateTracker` (20s sliding window), `AeMetricsHistory` (30m rolling power/entry chart), and `AeNetworkManager` (zero-subscriber hibernation).
  - 4 orthogonal tier parameters (`deltaMs`, `pageSize`, `flowRate`, `iconPreload`) + conflict-free single `syncMode` (`paged` for `L1`/`MEGA`, `delta` otherwise).
  - Public read-only cross-extension contract `ae.storage.query.v1` (`MAIN_THREAD`).
  - Lazy-loaded frontend chunk `AeTerminalPanel` (6.4 KB gzipped): 64×64 compact AE2 slot grid + list view, real 32×32 PNG icons, Chinese pinyin initials search, attached terminals bar, 30m SVG sparkline, pin `★`, and right-click context menu.
- Unit tests (`AeServicesTest`) verifying scale order, delta diff, server pagination, flow rates, and `ae.storage.query.v1` E8 assertions.

## [1.0.0-alpha.1] - 2026-12-11 (P0 Core Platform)

### Added
- **GridDeck Core Microkernel (`com.general000.griddeck.core`)**:
  - Single-port Netty `4.0.10.Final` HTTP/1.1 + WebSocket (`/ws`) server with daemon threads and synchronous graceful shutdown.
  - Pre-compressed `.gz` static asset serving with `ETag` and `/api/assets/icons` 32×32 PNG cache.
  - 12-byte big-endian binary WebSocket frame codec (`Ver | Op | Channel | Seq | Flags`) with manual `Deflater` compression and per-session `ChannelAllocator` (`1..N`, recycled on disconnect).
  - `AuthLayer` (PBKDF2-HMAC-SHA256, `/gd code`, IP rate limiting, `HttpOnly Cookie`, dedicated-server default `allowLocalNoAuth=false`) and `OpResolver` (case-insensitive `ops.json` matching + `opSource` reporting, `/api/health` redaction for non-OP).
  - `ExtensionHost` with `ServiceLoader` discovery, `minCoreApi` check, `preInit` block-retaining `RegistrationContext`, `WAITING_DEP` auto-recovery on `provide()`, circular dependency guard, `CircuitBreaker` (10 faults/60s → `TRIPPED` + cooldown retry), `ExtensionQuota`, and 50ms watchdog + 2ms/tick cooperative `CoreScheduler`.
  - `ContractBus` cross-extension RPC (`CompletableFuture` async-first with hard timeout, `MAIN_THREAD / ASYNC` execution modes, and `inMainSyncCall` nested-call guard).
  - `TierGovernor` dynamic tier framework (`L1 / L2 / L3 / Custom`), supporting `INT | FLOAT | BOOL | STRING | ENUM | MULTI_SELECT` descriptors, `serverLimits` clamping, and `scale.report`.
  - `/gd` platform management commands (`code`, `passwd`, `ext list|enable|disable|reset|reload`).
- **GridDeck Web Shell (`web/`)**:
  - Vite + Preact + TypeScript SPA (< 15 KB gzipped, zero external CDN), `GridDeckSocket`, `PanelErrorBoundary`, dynamic `CustomTierDrawer`, OP-only `PlatformStatusPanel`, and `ExamplePanel`.
- **Verification & Build**:
  - Gradle `verifyCoreBoundary` task enforcing core isolation, cross-extension isolation, and `bridge/` cages.
  - Conditional `-PenableFaultTest` source set (`FaultTestExtension`, `WaitingDepTestExtension`, `BadApiTestExtension`) excluded from release JARs.
  - 6 JUnit 4 unit & SPI contract test suites; live verified on GTNH 2.9.0 dedicated test server (`V1`–`V10`).

</details>

---

## [0.3.0] - 2026-12-10 (Legacy Prototype — archived on `legacy/v0.3`)

- Monolithic WebAE prototype for GTNH 2.9.0: AE2 terminal slot grid, middle-click crafting (`ICraftingCallback` bypassing `CraftingJobV2.get()` bug), SSE real-time push, real 32×32 FBO icons, terminal detector, interface/pattern explorer, pinyin search, topology diagnostics, and order history.
- Preserved intact on branch `legacy/v0.3` and tag `v0.3.0`.
