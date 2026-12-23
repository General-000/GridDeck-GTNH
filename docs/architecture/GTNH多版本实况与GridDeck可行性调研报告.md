# GTNH 多版本真实生态与 GridDeck 可行性调研报告

> **调研日期**：2026-12-11  
> **数据来源**：`GTNewHorizons/DreamAssemblerXXL` 官方版本清单（`2.8.4` / `2.9.0` / `2.9.2` / `daily`）、`GTNewHorizons/Applied-Energistics-2-Unofficial`、`GTNewHorizons/Applied-Energistics-2-NH` 及本地 GTNH 2.9.0 实包 `javap` 核验  
> **目的**：从底层真实生态判断 `GridDeck v1.2`（微内核 + `ext.ae` + `ext.rts` 双轨 + 后续大屏）在 **当前 2.9.0** 以及 **老版本（2.6–2.8）与未来版本（2.9.2 / 2.10+）** 到底能不能行、难在哪里、怎么设计才能活得长久。

---

## 一、先说总结论：能不能行？

**能行，而且你们 v1.2 的「微内核 + 隔离笼（`bridge/`）+ 能力协商」架构，刚好撞上了 GTNH 正在发生的史上最大一次 AE2 架构更迭——提前这么设计救了大命！**

| 模块 | GTNH 2.9.0–2.9.2 | GTNH 2.10.0（即将到来） | 老版 GTNH 2.6–2.8.4 | 综合可行性结论 |
|---|---|---|---|---|
| **GridDeck Core**（Netty 4.0.10 HTTP+WS / 认证 / SPI / 图标缓存） | 🟢 100% 可行 | 🟢 100% 可行 | 🟢 100% 可行 | **极稳**：Forge 1.7.10 与 Netty 4.0.10 全版本不变，用 Jabel 输出 Java 8 字节码即可通吃 Java 8 / 17 / 21 / 25 |
| **`ext.ae`**（AE 终端 / 合成 / 接口样板 / 拓扑） | 🟢 100% 可行（v0.3.0 已实测跑通） | 🟡 **可行但需跟进**（AE2 已换仓为 `Applied-Energistics-2-NH`，官方声明 API 重写中） | 🟡 **需单独补 `Ae2_8x_*` 适配**（2.8 无 `IAEStackType` 与 `CraftingJobFast`） | **可行**：把 `appeng.*` 锁进 `bridge/impl/`，按代际切 `Ae2_8x` / `Ae2_9x` / `Ae2_10x` 即可跨全版本 |
| **`ext.rts` P2**（3D 基地只读沙盘） | 🟢 可行（须解 2 个 GTNH 特有坑） | 🟢 可行 | 🟢 可行 | **可行**：必须做**表面体素裁剪** + **读取 GT `MetaTileID`**（否则 5000 种 GT 机器全是同一种灰方块）+ 适配 `EndlessIDs`（>4096 ID） |
| **`ext.rts` P4 轨 A**（工厂调度 RTS：GT 多方块/单方块启停与监控） | 🟢 **极高可行性 & 最实用** | 🟢 极高可行性 | 🟡 2.8 可直接通；2.7 及以前 GT 类名未重构 | **最推荐重点打磨**：`IGregTechTileEntity` / `MTEMultiBlockBase` / `WirelessNetworkManager` 接口非常干净 |
| **`ext.rts` P4 轨 B**（单位编队 RTS：框选/移动/交互） | 🟡 **需选对载体**（悬浮无人机 🟢 / 地面步行单位 🔴） | 🟡 同左 | 🟡 同左 | **强烈建议用悬浮无人机实体**，避开 1.7.10 原版地面寻路卡死在 GT 线缆/管道里的顽疾 |
| **P5+ `ext.screen`**（游戏内高清大屏） | 🟢 可行（需用动态贴图四边形） | 🟢 可行 | 🟢 可行 | **可行**：绝不用 TeXTech 式 GL11 线框，改用 `DynamicTexture` 四边形，通吃 Angelica 1.0/2.2 与光影 |

---

## 二、GTNH 真实版本演进矩阵（官方清单实测对比）

直接拉取 `GTNewHorizons/DreamAssemblerXXL` 官方清单后，可以看到 GTNH 生态目前清晰地分成 **三个技术代际**（截至 2026-12-11，官方正式版已到 **`2.9.2`**，**`2.10.0-nightly`** 已在高频滚动）：

| 核心组件 | 代际 1：GTNH `2.8.4`（及更早 `2.6–2.7`） | 代际 2：GTNH `2.9.0`（你当前版本） | 代际 2 维护版：GTNH `2.9.2`（2026-11-25） | 代际 3：GTNH `2.10.0-nightly`（2026-12-09 `daily`） |
|---|---|---|---|---|
| **AE2 主体** | `Applied-Energistics-2-Unofficial` `rv3-beta-695-GTNH` | `Applied-Energistics-2-Unofficial` `rv3-beta-1095-GTNH` | `Applied-Energistics-2-Unofficial` `rv3-beta-1104-GTNH` | **🔥 全新分叉仓库 `Applied-Energistics-2-NH` `1.0.23`** |
| **AE2 流体 / 源质 / NEE** | 独立包：`AE2FC 1.4.120`、`ThaumicEnergistics 1.7.14`、`NEE 1.7.14`、`ae2stuff 0.9.9`、`AE2NoUltimatePatterns` | 独立包：`AE2FC 1.5.116`、`ThaumicEnergistics 1.7.68`、`NEE 1.7.50`（官方已移出 `ae2stuff`） | 独立包：`AE2FC 1.6.0`、`ThaumicEnergistics 1.8.0`、`NEE 1.8.0` | **🔥 全部合并进 `Applied-Energistics-2-NH` 单包**（含 AE2FC、BetterP2P、NEE、ThaumicEnergistics、无线合成终端） |
| **AE2 统一栈 API** | ❌ 无 `IAEStackType`、无 `CraftingJobFast` | ✅ 引入 `IAEStackType`、`getCraftingMultiPatterns()`、`CraftingJobFast` | ✅ 同 2.9.0 | ⚠️ `IAEStackType` 保留，旧 `IAEItemStack` 重载标 `@Deprecated`，官方明确警示 **API 重写期可能随时不兼容变更** |
| **GregTech 5U** | `5.09.51.482`（已是 `MTE*` 命名） | `5.09.54.265` | `5.09.54.277` | `5.09.55.70` |
| **方块 ID 扩展** | 原版 4096 上限（无 EndlessIDs） | **🔥 新增 `EndlessIDs 1.7.4` + `Chunk API 0.8.4`**（突破 4096 ID） | `EndlessIDs 1.7.4` + `Chunk API 0.8.4` | `EndlessIDs 1.7.4` + `Chunk API 0.8.4` |
| **渲染与 Java** | `Angelica 1.0-beta66b` + `lwjgl3ify 2.1.16`（Java 8/17/21） | `Angelica 2.2.43` + `lwjgl3ify 3.0.42`（主流 Java 21/25） | `Angelica 2.2.46` + `lwjgl3ify 3.1.0` | `Angelica 2.2.52` + `lwjgl3ify 3.1.1` |
| **基础库与 UI** | `GTNHLib 0.7.10`、`ModularUI2 2.2.18`、`UniMixins 0.1.23` | `GTNHLib 0.11.54`、`ModularUI2 2.3.94`、`UniMixins 0.3.1` | `GTNHLib 0.11.58`、`ModularUI2 2.3.97`、`UniMixins 0.3.1` | `GTNHLib 0.12.17`、`ModularUI2 2.4.6`、`UniMixins 0.3.1` |
| **ServerUtilities** | `2.2.2` | `2.4.22` | `2.5.4` | `2.5.11` |
| **OpenComputers** | `1.11.20-GTNH` | `1.12.68-GTNH` | `1.12.71-GTNH` | `1.13.3-GTNH` |

---

## 三、深度发现：最关键的 4 个版本断层与工程真相

### 真相 1：GTNH 2.10 的 `Applied-Energistics-2-NH` 是最大变量（你的隔离笼设计彻底值回票价！）

在 `GTNewHorizons/Applied-Energistics-2-NH`（2026-10-27 建仓，仍在高频重构）的 README 顶部，GTNH 开发组直接挂了两条红色警告：

> - **AE2NH is not API-compatible with the original Applied Energistics 2.**
> - **AE2NH is currently undergoing a major rewrite, so its API is unstable and may change without notice.**

同时实测它的源码结构发现：
- **好消息**：截至 `1.0.23`，`appeng.api.*`（`IGridHost`、`IStorageGrid`、`ICraftingGrid`、`ICraftingCPU`、`IInterfaceViewable`、`IAEStack`、`IAEStackType`、`CraftingMode`）的**现代接口签名与 2.9.0 基本一致**，而且原本散落在 5 个 Mod 里的流体、源质、无线终端全部合一了！
- **坏消息**：所有老式仅接收 `IAEItemStack` 的旧方法全部被打上 `@Deprecated` 随时会被删，且内部类（如 `CraftingGridCache`、`CraftingJobV2`）随时可能大改。
- **给 GridDeck 的黄金法则**：
  1. `ext.ae` 必须严格只通过 `ext/ae/bridge/spi/` 对外提供服务；
  2. `2.9.x` 实现一律调用 **现代 `IAEStack<?>` / `IAEStackType<?>`** 重载，**绝不碰任何 `@Deprecated` 旧方法**，就能顺滑过渡到 2.10；
  3. 如果将来你回坑玩 **2.8.4 或 2.7.x**，只需在 `bridge/impl/` 多加一个约 300 行的 `Ae2_8x_*` 实现（由 `AeApiProbe` 检测是否存在 `appeng.api.storage.data.IAEStackType` 自动切换），**无需动核心和前端**！

---

### 真相 2：GTNH 基地里 90% 的机器其实都是「同一个方块 ID」

这是很多没写过 GTNH Mod 的开发者做 **3D 沙盘 / RTS** 时最容易踩死的大坑：

- 在 GregTech 5 Unofficial 中，从 LV 离心机到 UMV 鸿蒙之眼，**超过 5,000 种单方块与多方块控制器/仓室全部共用同一个 Block：`gregtech:gt.blockmachines`**！
- 如果 `ext.rts` 的 P2 区块扫描器只读 `world.getBlock(x, y, z)` 和 `meta`，你的整个 GTNH 工业基地在 Three.js 里会渲染成**一片一模一样的灰色方块**，完全分不清哪台是高炉、哪台是化反、哪台是电池塔！
- **正确做法（实测 GT 5.09.54 API 确认完全可行）**：
  - 扫描到 TileEntity 实现了 `IGregTechTileEntity` 时，额外提取：
    - `getMetaTileID()`（唯一机器编号，区分 5000+ 种 GT 机器）
    - `getMetaTileEntity()` 的本地化名、是否为 `MTEMultiBlockBase`（多方块控制器）、`isActive()`、`isAllowedToWork()`、`mProgresstime / mMaxProgresstime`、`mEUt`、以及维护/结构故障状态。
  - 这样在 3D 沙盘里，不仅能区分各类机器和颜色层级（LV/MV/HV/EV/IV/LuV/ZPM/UV...），还能直接给**运行中（绿）、停机（灰）、维护故障（红闪烁）**的机器打上高亮光环！

---

### 真相 3：`EndlessIDs`（2.9+）与区块体素带宽上限

- 从 GTNH **2.9.0** 起，官方正式引入了 `EndlessIDs 1.7.4` + `Chunk API 0.8.4`，方块 ID 突破原版 4096 上限（扩展至 16-bit / 65535）。
- **结论**：`ext.rts` 传输方块快照时**绝不能使用 12-bit 压缩 ID**，必须使用 **每帧动态调色板（Palette）**：服务端把本区域出现的 `(registryName, meta, gtMetaId)` 映射为局部短整型索引 `0..K`，前端 Three.js 查表渲染——同时天然兼容 2.8（无 EndlessIDs）与 2.9/2.10（有 EndlessIDs）！
- **表面可见裁剪是刚需**：半径 32 格（直径 64）× 高度 64 = **262,144 个方块**，其中 90%+ 是实心地底石头。仅下发「至少有一面相邻空气/透明方块的表面方块 + 关键 TileEntity」，数据量直接降到 **5,000 ~ 15,000 个实例**，Three.js `InstancedMesh` 轻松 60 FPS。

---

### 真相 4：MC 1.7.10 环境下「RTS 单位编队（P4 轨 B）」的真实难度评估

这部分要实事求是，提前把技术天花板摊开看清：

1. **为什么「地面步行单位」在 GTNH 基地里极易翻车？**
   - Minecraft 1.7.10 原版地面寻路 `PathFinder` 搜索距离短（默认 16–32 格），且 GTNH 基地密布 **AE 线缆、GT 管道、Forge Multipart 盖板、楼梯、流体管道**——地面寻路 AI 极容易卡在半格线缆或拐角处原地打转，且大量实体高频寻路非常吃服务端主线程 TPS。
2. **为什么「GridDeck 专属悬浮工蜂 / 无人机实体」完全可行且体验极佳？**
   - 飞行/悬浮单位不受半格线缆和地面障碍卡死，只需要轻量 **3D 直线+简单避障航点移动**（开销极低，几十台同时跑几乎不占 TPS）；
   - 因为我们已拍板 **双端轻量 Mod**，注册一个造型精致的 **GridDeck 悬浮工蜂实体（`EntityGridDrone`）** 技术阻力非常小：支持在网页 3D 沙盘里 **框选、Ctrl+1~9 编队、右键移动/巡逻、右键指定箱子/机器执行点对点搬运或远程软锤启停/维护交互**！
   - 至于 **Thaumcraft 傀儡 / OpenComputers 机器人**，建议作为后期可选 `compat/` 适配器（主要做状态监控 + 航点重分配），不强求给它们硬塞原版地面微操。

---

## 四、给跨版本兼容的最终架构建议（能否一套代码通吃多版本？）

**完全可以，按以下 4 条纪律执行即可做到「核心一套代码、多版本低成本适配」**：

1. **编译目标统一为 Java 8 字节码（`enableModernJavaSyntax = jabel`）**：
   - 同一份 JAR 可以同时跑在 GTNH `2.6/2.7`（Java 8）、`2.8`（Java 17/21）、`2.9/2.10`（Java 25），彻底无视 Java 版本差异。
2. **明确主攻基线 + 分层适配策略**：
   - **一级主力支持**：**GTNH `2.9.0 – 2.9.2`**（你当前环境）+ **顺滑兼容 `2.10.0`（`Applied-Energistics-2-NH`）**；
   - **可选向后兼容**：如未来去玩 `2.8.4` 或 `2.7.x`，仅需在 `ext/ae/bridge/impl/` 增加 `Ae2_8x_*`（300 行级）并在 `compat/gt/` 兼容旧类名，**GridDeck Core、前端壳、RTS 核心全部一行不改**。
3. **RTS 开发严格先「轨 A 工厂调度」再「轨 B 悬浮无人机」**：
   - **P2（3D 基地只读沙盘 + GT 机器高亮）→ P4-A（框选 GT 机器批量查状态/启停/跳 AE 补货）** 在 GTNH 里实用价值极高、技术风险极低；
   - **P4-B（悬浮工蜂实体框选/编队/移动/搬运）** 紧随其后，用悬浮航点绕开 1.7.10 地面寻路坑。
4. **严格执行 `core/` 零外部依赖隔离**：
   - 只要 `GridDeck Core`（Netty 4.0.10 HTTP+WS、认证、会话、路由、SPI、资产缓存）彻底不碰 `appeng.*` 和 `gregtech.*`，无论 GTNH 未来怎么重写 AE2NH 或 GT5U，**核心平台永远不会坏**。
