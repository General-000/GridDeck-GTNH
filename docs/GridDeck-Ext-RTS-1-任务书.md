# GridDeck · `RTS-1`（`ext.rts` 只读 3D 沙盘、可升级节点与 `rts.anchor.v1`）实施任务书

> **基线文档**：`GridDeck-需求与技术方案-v1.4.md`（定稿基线）· `GridDeck-Core-P0-任务书.md`  
> **目标版本**：`griddeck-1.0.0-alpha.6`（全新独立扩展 `ext.rts`，**`core/` 平台主体零行代码改动**，与 `ext.ae` 零代码耦合）  
> **交付内容**：落地 GridDeck 第二个核心扩展 **`ext.rts`（RTS-1 只读 3D 基地沙盘）**，贯通 Core P0 的**二进制帧 Channel 复用**与 **`TickSliceJob` 主线程分片调度**全链路：
> 1. **可升级 RTS 指挥节点方块（`griddeck:rts_node`）与升级卡（`griddeck:rts_upgrade_card`）**：T1 默认半径 16 格 / T2 中程卡 32 格 / T3 广域卡 64 格（受服主 `maxRadius` 钳制）+ 可选「区块常驻卡」，保留 `preInit` 注册防止关扩展毁存档；
> 2. **按需 `ForgeChunkManager` 区块票据治理**：默认「有人看才加载、离开即释放」，严格适配 Forge 默认每票 `25` 区块上限自动分票，并受每节点/全局强制加载区块配额硬约束；超配额未加载区块以淡色线框占位，绝不拖垮 TPS；
> 3. **分片表面体素扫描与二进制压缩流**：通过 Core `scheduleTickSliced` 严守每 tick ≤ 1ms 扩展配额，6 邻面表面剔除削减 85%–95% 内部体素，区域动态字符串调色板原生兼容 EndlessIDs（> 4096 ID），按区块哈希增量经 Core 二进制 Channel（手动 Deflate 压缩）流式下发，支持断帧/新会话自愈同步；
> 4. **GT5U 机器识别与只读状态采集（`ext/rts/bridge/gt/`）**：零编译期重依赖（`GtApiProbe` 启动期反射缓存句柄），准确区分多方块主控 / 单方块机器 / 管道线缆，复用 Core `AssetRegistry` 在独立服上自动显示中文机器名与 32×32 图标；
> 5. **Three.js 懒加载 3D RTS 指挥沙盘**：`InstancedMesh` 高性能渲染、RTS 视角操控、**Y 轴剖面切片滑块**、多图层开关、射线点击检视抽屉，打包为独立懒加载分包（主壳体积零增长、零外部 CDN）；
> 6. **对外公开跨扩展契约 `rts.anchor.v1`（`ExecutionMode.MAIN_THREAD`）**：统一管理固定节点与外部移动锚点（带租约 TTL 防泄漏），为后续 `VEH-1`（`ext.vehicle` 无人机）与 `RTS-2` 工厂调度铺好零耦合接口。

---

## 1. 开工前技术核实：GTNH 2.9.0 GT5U、Forge 区块票据与 Core 通道实测

已于 **2026-12-17** 通过本地 `gregtech-5.09.54.265.jar`（`javap`）与仓库 Core 源码核实：

| 模块 | 实测类 / 方法签名 | 核实结论与 RTS-1 落地策略 |
|---|---|---|
| **GT5U 通用 TileEntity** | `IGregTechTileEntity`（`BaseMetaTileEntity` & `BaseMetaPipeEntity` 均实现）：`getMetaTileID()`、`getMetaTileEntity()`、`getFrontFacing()`（`ITurnable`）、`getColorization()`、`isActive()`、`isAllowedToWork()`、`getProgress()`、`getMaxProgress()`、`getStoredEU()`、`getEUCapacity()`、`getAverageElectricInput()`、`getAverageElectricOutput()`、`getOwnerName()`、`wasShutdown()`、`getLastShutDownReason()` | **关键发现**：`IGregTechTileEntity` 与 `IMetaTileEntity` 在编译期继承了 `gtnhlib.CapabilityProvider`、`modularui.IGuiHolder`、`ic2.api.Direction`、`waila` 等 5+ 传递依赖。因此 `ext/rts/bridge/gt/` 采用 **`GtApiProbe` 启动期一次解析并缓存 `Method`/`Field` 反射句柄**（调用耗时 < 50ns，仅对扫描范围内 TE 执行），**无需向 Gradle 增加任何 GT5U 传递依赖**，天然免疫 2.9.0 / 2.9.2 / 2.10 接口传递变动 |
| **GT5U 机器名与图标** | `IMetaTileEntity.getLocalName()`、`getStackForm(long)` | 通过 `getStackForm(1L)` 取得 `ItemStack(gregtech:gt.blockmachines, 1, metaTileID)`，注册到 Core `AssetRegistry` 即可在独立服上自动同步中文机器名与真实 32×32 PNG 图标 |
| **GT5U 多方块状态** | `MTEMultiBlockBase`：`public boolean mMachine`、`public int mEUt`、`getErrorDisplayID()`、`getRepairStatus()`、`getIdealStatus()`、`getCheckRecipeResult()`（`CheckRecipeResult.wasSuccessful()` / `getDisplayString()`） | 全部为 `public`，完全避开 `protected hasStructureErrors()` |
| **Forge 区块票据上限** | `ForgeChunkManager.Ticket.getMaxChunkListDepth()`（Forge 默认 `25` 区块/票） | **关键换算**：T1 半径 16（≤ 9 区块）与 T2 半径 32（≤ 25 区块）单票可覆盖；T3 半径 64 最多覆盖 81 区块，**单票放不下**！因此票据管理器按 `getMaxChunkListDepth()` 自动分票，并引入硬配额 `maxForcedChunksPerNode`（默认 25）与 `maxForcedChunksGlobal`（默认 64）；已加载区块免费直读，超额未加载区块返回占位线框 |
| **Core 二进制通道与异常映射** | `ScopedContextImpl.publishBinary()`（`coalescable=true`，单会话默认 `512 KB/s`）与 `MessageRouter`（仅 `IllegalArgumentException`/`SecurityException` 不计熔断） | ① 体素流按区块打包 + `Deflater` 压缩 + 分片限速（< 80 KB/s），并由前端 `ext.rts.node.sync` 携带 `knownRevs` 实现丢帧自愈与新加入会话补帧，**Core 零改动**；② 坐标越界校验在响应体返回 `{ ok: false, code: "out_of_bounds", ... }`（`rts.anchor.v1` 返回 `ContractResult.error("out_of_bounds", ...)`），不抛未捕获异常触发熔断 |
| **包边界门禁** | `build.gradle.kts` `verifyCoreBoundary` | 仅允许 `ext/rts/bridge/` 内触碰 Minecraft 世界/TileEntity/GT5U 探测，`ext/rts/service/` 与 `ext/rts/model/` 保持纯 Java（零 MC/GT 强耦合），便于全量 JUnit 离线单测 |

---

## 2. 包结构规划（全部在 `ext/rts/` 内，严守 `bridge/` 隔离笼与 `core/` 零改动）

### 2.1 后端新增文件

```text
ext/rts/
├── RtsExtension.java                    # GridDeckExtension 入口（id="rts", panel="rts.sandbox", 注册 ServiceLoader）
├── model/                               # 纯 Java DTO（零 MC/GT 引用）
│   ├── RtsAnchorInfo.java               # anchorId、kind("fixed"|"mobile")、ownerExt、name、tier(1..3)、radius、dim、x、y、z、hasChunkLoader、active、loadedChunks、unloadedChunks、voxelCount、machineCount、faultCount
│   ├── RtsPaletteEntry.java             # paletteId(uint16)、key("minecraft:stone@0"|"gt:mte:1001")、category、rgb(int)、displayName、enName、iconKey、translucent
│   ├── RtsChunkVoxelData.java           # chunkX、chunkZ、rev、voxels(打包 6B/体素: lx,y,lz,paletteId,tint)
│   ├── RtsMachineInfo.java              # x、y、z、kind("multiblock"|"machine"|"pipe"|"ae")、metaTileId、displayName、enName、iconKey、facing、color、status("running"|"idle"|"warning"|"error"|"disabled")、progress、maxProgress、storedEU、euCapacity、eut、mMachine、repairStatus、idealStatus、errorDisplayId、recipeMessage、shutDownReason、ownerName
│   ├── RtsEntityMarker.java             # id、kind("player"|"mob"|"drone"|"item")、name、x、y、z、yaw、hp、maxHp
│   └── RtsBlockInspect.java             # 点击检视单格详情（基础方块信息 + 可选 RtsMachineInfo）
├── service/                             # 纯 Java 业务层（verifyCoreBoundary 严禁 import gregtech.*）
│   ├── RtsSettingsStore.java            # 持久化 config/griddeck/ext/rts/settings.json（maxRadius=64, maxForcedChunksPerNode=25, maxForcedChunksGlobal=64, allowPersistentChunkLoading=true）
│   ├── RtsAnchorRegistry.java           # 统一管理固定节点 + 外部移动锚点（rts.anchor.v1，含 30s 租约 TTL 自动过期清理与越界判定）
│   ├── RtsPaletteManager.java           # 区域动态字符串调色板（兼容 EndlessIDs > 4096，uint16 索引 1..65535）
│   ├── RtsBinaryCodec.java              # 编码 4 种扩展私有二进制帧（OP_PALETTE / OP_CHUNK_VOXELS / OP_ENTITIES / OP_CHUNK_UNLOADED）
│   ├── RtsScaleProfiler.java            # MEGA -> LARGE -> MEDIUM -> SMALL 规模评级（与 AE-1 同样严格降序判定）
│   └── RtsSandboxCoordinator.java       # 订阅生命周期、零订阅休眠、分片扫描调度、区块变更哈希对比、节流二进制下发、越界校验
└── bridge/                              # ★ 唯一允许触碰 World/Chunk/ForgeChunkManager/GT5U 的隔离笼
    ├── RtsWorldBridge.java              # 纯 DTO 门面：扫描单区块列、采集 GT 机器与实体、检视单方块、区块票据申请/释放
    ├── block/
    │   ├── BlockRtsNode.java            # RTS 指挥节点方块（右键查看状态 / 手持升级卡安装 / 潜行右键取出升级卡）
    │   ├── ItemBlockRtsNode.java        # 带 Tooltip 展示等级与范围
    │   ├── ItemRtsUpgradeCard.java      # 多子类型升级卡：meta 0=T2中程卡(32)、1=T3广域卡(64)、2=区块常驻卡
    │   ├── TileRtsNode.java             # 持久化 nodeId、customName、tier(1..3)、hasChunkLoader，onValidate/invalidate 自动注册注销
    │   └── RtsNodeAnchorTable.java      # 活跃 TileRtsNode 线程安全注册表
    ├── gt/
    │   ├── GtMachineAdapter.java        # 纯 DTO GT5U 适配器接口
    │   ├── GtApiProbe.java              # 启动期反射探测 GT5U 2.9.x/2.10 类与方法并缓存句柄
    │   ├── Gt5uReflectAdapter.java      # 零编译重依赖的反射实现（MetaTileID / mMachine / 维护 / 停机原因 / getStackForm 图标与中文名）
    │   └── FallbackGtAdapter.java       # 未装 GT5U 时平滑降级
    └── world/
        ├── RtsChunkTicketManager.java   # ForgeChunkManager 按需多票管理（遵循 getMaxChunkListDepth + 全局/单节点配额 + 停服/禁用全清）
        ├── RtsSurfaceScanner.java       # 6 邻面表面剔除扫描器（支持 Y 区间截断、仅扫已加载区块、区块内容快速指纹）
        └── Rts1_7_WorldBridge.java      # RtsWorldBridge 正式实现
```

### 2.2 前端新增文件（独立懒加载 chunk，主壳体积 0 KB 增长）

```text
web/package.json                         # 新增 three + @types/three（由 Vite 独立打包进懒加载 chunk，零外部 CDN）
web/src/App.tsx                          # 注册懒加载面板 'rts.sandbox'（"RTS 指挥沙盘"）
web/src/panels/rts/
├── RtsSandboxPanel.tsx                  # 主容器：顶栏节点切换/规模徽章/升级信息/强制重载 + 左侧图层与 Y 轴切片滑块 + 中央 3D 画布 + 右侧单格/机器检视抽屉
├── RtsBinaryDecoder.ts                  # 解码 4 种私有二进制帧（OP 0x01~0x04）+ Seq 断帧检测与 knownRevs 补帧触发
├── RtsSceneRenderer.ts                  # Three.js WebGL 渲染引擎：InstancedMesh 体素分块渲染、机器状态光环、实体/锚点范围圈、未加载区块线框、自定义 RTS 相机与射线拾取
└── RtsInspectDrawer.tsx                 # 右侧检视抽屉：显示方块/GT5U 机器图标、中文名、EU/进度/结构/维护/停机原因（预留 RTS-2 控制位）
```

---

## 3. 架构数据流（分片扫描 + 二进制 Channel + `rts.anchor.v1`）

```mermaid
flowchart LR
    subgraph WEB["GridDeck Web (RtsSandboxPanel · 独立懒加载 Chunk)"]
        UI["图层开关 / Y 轴剖面滑块 / 检视抽屉"]
        DEC["RtsBinaryDecoder<br/>(Op 0x01~0x04 · Seq 断帧自愈)"]
        THREE["RtsSceneRenderer<br/>(Three.js InstancedMesh · RTS 相机 · 射线拾取)"]
        DEC --> THREE
        UI <--> THREE
    end

    subgraph CORE["GridDeck Core P0（零改动）"]
        SCHED["CoreScheduler<br/>scheduleTickSliced (≤1ms/tick)"]
        BIN["Binary Channel Router<br/>12B Header + Manual Deflate"]
        BUS["ContractBus<br/>rts.anchor.v1 (MAIN_THREAD)"]
    end

    subgraph SVC["ext/rts/service/（纯 Java · 零 MC/GT 强耦合）"]
        ANC["RtsAnchorRegistry<br/>(固定节点 + 30s TTL 移动锚点)"]
        COORD["RtsSandboxCoordinator<br/>(零订阅休眠 · 区块哈希增量 · 越界拦截)"]
        PAL["RtsPaletteManager + RtsBinaryCodec"]
        ANC <--> COORD
        COORD --> PAL
    end

    subgraph BRIDGE["ext/rts/bridge/（唯一世界与 GT5U 隔离笼）"]
        TICK["RtsChunkTicketManager<br/>(按需分票 · 单节点25/全局64上限)"]
        SCAN["RtsSurfaceScanner<br/>(6邻面表面剔除 · 区块指纹)"]
        GT["Gt5uReflectAdapter<br/>(MetaTileID · mMachine · 维护/EU · 中文图标)"]
    end

    WEB <-->|"WS Binary Channel"| BIN
    BIN <--> PAL
    WEB <-->|"WS Text JSON (ext.rts.*)"| COORD
    BUS <-->|"VEH-1 / Example 零耦合调用"| ANC
    COORD <-->|"分片预算"| SCHED
    SCHED --> SCAN
    SCAN --> GT
    COORD <--> TICK
```

---

## 4. 协议规范、二进制帧格式与对外契约

### 4.1 扩展私有二进制帧（Channel 由 Core 订阅分配，Op 归 `ext.rts` 私有）

> 订阅主题：`ext.rts:node:<anchorId>:world`（`wantBinary: true`）。离开页面或切换节点自动退订，零订阅 5 秒后自动休眠并释放按需区块票据。

| Op | 名称 | 压缩 | 二进制 Payload 布局（Big-Endian） |
|---|---|---|---|
| `0x01` | `OP_PALETTE` | Deflate | `u32 paletteRev` + `u16 count` + `count × [u16 id, u8 category, u8 flags(bit0=translucent), u8 r, u8 g, u8 b, u16 keyLen, utf8 key, u16 nameLen, utf8 displayName]` |
| `0x02` | `OP_CHUNK_VOXELS` | Deflate | `i32 chunkX` + `i32 chunkZ` + `u32 chunkRev` + `u32 voxelCount` + `voxelCount × [u8 lx(0..15), u8 y(0..255), u8 lz(0..15), u16 paletteId, u8 tint(0..15 or 0xFF)]`（仅 6 字节/体素，单区块压缩后仅 ~0.6–2.5 KB） |
| `0x03` | `OP_ENTITIES` | Deflate | `u32 tickSeq` + `u16 entityCount` + `entityCount × [i32 id, u8 kind, f32 x, f32 y, f32 z, f32 yaw, u16 nameLen, utf8 name]` + `u16 machineOverlayCount` + `machineOverlayCount × [i32 x, i16 y, i32 z, u8 statusCode, u8 progressPct]` |
| `0x04` | `OP_CHUNK_UNLOADED` | Raw | `u16 count` + `count × [i32 chunkX, i32 chunkZ]`（范围内因超票据上限未加载的区块清单） |

### 4.2 文本 RPC 消息全集（`ext.rts.*`）

| 消息 `type` | 入参 / 返回体 Schema |
|---|---|
| `ext.rts.nodes.list` | 入参：`{}`<br>返回：`{ anchors: RtsAnchorInfo[], gtAvailable: bool, settings: { maxRadius, maxForcedChunksPerNode, maxForcedChunksGlobal } }` |
| `ext.rts.nodes.rename` | 入参：`{ anchorId, name }`<br>返回：`{ renamed: bool }` |
| `ext.rts.node.sync` | 入参：`{ anchorId, knownPaletteRev?: int, knownChunks?: { "cx,cz": rev } }`<br>返回：`{ accepted: bool, queuedChunks: int, totalInRangeChunks: int, unloadedChunks: int }`（触发增量/全量分片补发） |
| `ext.rts.machines.list` | 入参：`{ anchorId, status?: "all"\|"error"\|"warning"\|"running"\|"idle" }`<br>返回：`{ machines: RtsMachineInfo[] }`（严格过滤在锚点范围内） |
| `ext.rts.inspect.block` | 入参：`{ anchorId, x, y, z }`<br>返回：`{ ok: true, block: RtsBlockInspect }`；若坐标超出锚点半径，返回 `{ ok: false, code: "out_of_bounds", message: "目标坐标超出 RTS 节点范围" }` |
| `ext.rts.settings.get` / `ext.rts.settings.set` | 仅 OP 可写 `{ maxRadius, maxForcedChunksPerNode, maxForcedChunksGlobal, allowPersistentChunkLoading }`，持久化至 `config/griddeck/ext/rts/settings.json` |

### 4.3 扩展自主注册的 5 项档位参数（`TierRegistry`）

| 参数 `key` | 类型 | `L1` | `L2` | `L3` | 范围 / 选项 | 说明 |
|---|---|---|---|---|---|---|
| `maxVisibleRadius` | `INT` | `16` | `32` | `64` | `8..64` | 有效扫描与渲染半径上限（受节点实际等级与 `maxRadius` 钳制） |
| `voxelRefreshMs` | `INT` | `6000` | `2500` | `1000` | `500..15000` | 区块内容变化巡检间隔 (ms) |
| `entityHz` | `INT` | `1` | `2` | `5` | `1..10` | 实体与 GT 机器状态光环推送频率 (Hz) |
| `showPipes` | `BOOL` | `false` | `true` | `true` | — | 是否渲染管道/线缆类体素 |
| `renderQuality` | `ENUM` | `"low"` | `"medium"` | `"high"` | `low\|medium\|high` | Three.js 渲染质量（像素比/抗锯齿/光环细节） |

### 4.4 对外公开跨扩展契约：`rts.anchor.v1`（`ExecutionMode.MAIN_THREAD`）

- **定位**：固定节点与外部移动锚点（如未来 `ext.vehicle` 无人机）的统一注册与越界校验总线。
- **调用协议**：
  - `action: "list"` → `ContractResult.ok({ anchors: RtsAnchorInfo[] })`
  - `action: "register"` → 入参 `{ anchorId, ownerExt, name, dim, x, y, z, radius, ttlMs?(默认 30000, 上限 120000) }`；自动按 `maxRadius` 与移动锚点硬上限（默认 24 格）钳制半径，返回 `ContractResult.ok({ registered: true, effectiveRadius })`
  - `action: "update"` → 更新移动锚点坐标并续租 TTL；不存在返回 `ContractResult.error("not_found", ...)`
  - `action: "unregister"` → 立即注销移动锚点
  - `action: "contains"` → 入参 `{ anchorId?(可选), dim, x, y, z }`；返回 `ContractResult.ok({ inside: bool, matchedAnchorId })`，若指定 `anchorId` 且坐标越界，也可配合校验返回 `ContractResult.error("out_of_bounds", ...)`

### 4.5 能力清单（`capabilities`）与安全护栏
- 能力：`ext.rts.sandbox.read`、`ext.rts.nodes.upgrade`、`ext.rts.chunks.ondemand`、`ext.rts.gt.inspect`（按 `GtApiProbe` 动态上报）、`ext.rts.anchor.provider`。
- **安全与性能硬护栏**：
  1. **主线程分片预算**：`RtsSurfaceScanner` 每次 `runSlice(budgetNanos)` 最多扫描 1 个完整区块列（或在 `System.nanoTime() - start >= budgetNanos * 0.75` 时立即让出），绝不触发 Core 50ms 慢任务看门狗；
  2. **越界铁律**：所有扫描、机器清单、实体采集、点击检视均以 `RtsAnchorRegistry.isWithinAnchor(anchor, dim, x, y, z)` 为硬边界，范围外一格不漏；
  3. **区块票据防泄漏**：① 零订阅延迟 5s 自动释放按需票据；② 节点被破坏/`onChunkUnload` 时释放该节点全部票据；③ `onDisable()` / `FMLServerStoppedEvent` 一键回收所有票据；④ `ext.rts` 被禁用时 `ForgeChunkManager` 回调主动清理存档残留票据；
  4. **单帧体素封顶与内存保护**：单个区块数据包上限 4096 表面体素（超限按 Y 优先级采样），前端 `InstancedMesh` 释放旧区块 `BufferGeometry` 防止 WebGL 显存泄漏。

---

## 5. 分步实施计划（S1–S5）与验收 Checklist（R1–R10）

### 5.1 实施里程碑

| 里程碑 | 内容 | 产出物 |
|---|---|---|
| **S1 节点方块、升级卡与区块票据** | 实现 `BlockRtsNode`、`ItemRtsUpgradeCard`、`TileRtsNode`、`RtsNodeAnchorTable`、`RtsChunkTicketManager`（多票拆分 + 配额 + 禁用清理）、中英文 `lang` 与合成配方 | 游戏内可放置节点、右键升级 T1→T2→T3 与区块卡，关扩展不毁存档 |
| **S2 GT5U 反射桥与分片表面扫描** | 实现 `GtApiProbe`、`Gt5uReflectAdapter`（`MetaTileID`/`mMachine`/维护/停机原因/图标中文名）、`FallbackGtAdapter`、`RtsSurfaceScanner`（6 邻面剔除 + 区块指纹）、`Rts1_7_WorldBridge` | `verifyCoreBoundary` 绿灯，零新增 Gradle 传递依赖，主线程扫描耗时 < 1ms/tick |
| **S3 协调层、二进制编解码、`rts.anchor.v1` 与单测** | 实现 `RtsSettingsStore`、`RtsAnchorRegistry`、`RtsPaletteManager`、`RtsBinaryCodec`、`RtsScaleProfiler`、`RtsSandboxCoordinator`、`RtsExtension`（写入 `META-INF/services`）、`ExampleExtension` R8 契约测试钩子 + `RtsServicesUnitTest` | 纯 Java 单测覆盖表面剔除率、EndlessIDs 动态调色板、二进制编解码往返、移动锚点 TTL 过期、越界 `out_of_bounds` 拦截与规模评级 |
| **S4 Three.js 3D 沙盘前端（懒加载）** | 引入 `three` + `@types/three`，实现 `RtsBinaryDecoder`、`RtsSceneRenderer`（`InstancedMesh` + RTS 相机 + 射线拾取 + 状态光环 + 未加载区块线框）、`RtsInspectDrawer`、`RtsSandboxPanel`，注册到 `App.tsx` | `tsc --noEmit && npm run build` 绿灯，主壳 `index.js` 仍 < 15 KB gzip，Three.js 独立拆包 |
| **S5 CI 发布与 `GTNH-2.9.0-Test` 实机验收** | 跑通 GitHub Actions + Release `v1.0.0-alpha.6` + 双端部署 + 搭建含 GT5U 多方块（如高炉/发电机）与单方块机器的测试厂区，逐条验收 R1–R10 | 实机 3D 基地沙盘流畅运行，全部指标过关 |

### 5.2 RTS-1 验收 Checklist

- [ ] **R1. Core 零改动与边界门禁**：`src/main/java/com/general000/griddeck/core/` **零行改动**；CI `verifyCoreBoundary` 与全部 JUnit 单元测试绿灯；`ext.ae` 与 `ext.rts` 互无引用。
- [ ] **R2. 节点方块升级与方块保留**：游戏内放置 `griddeck:rts_node` 默认 T1（半径 16），手持 T2/T3/区块卡右键升级成功并持久化 NBT；禁用 `ext.rts` 重载存档后方块不丢失、不报错，且 `ForgeChunkManager` 残留票据被自动清理。
- [ ] **R3. 6 邻面表面体素二进制流与 EndlessIDs 兼容**：打开「RTS 指挥沙盘」后通过二进制 Channel 收到压缩体素流（网络带宽 < 100 KB/s，服务端 tick 耗时 < 2ms），EndlessIDs 高 ID 方块与 GT 机器正确着色显示；游戏内放置/破坏方块后仅变更区块增量刷新。
- [ ] **R4. Three.js 3D 沙盘交互与 Y 轴切片**：右键旋转、拖拽平移、滚轮缩放、WASD 移动流畅；拖动 Y 轴剖面滑块能实时切开地面/屋顶看地下机器；图层开关（地形/机器/管道/AE/实体）即时生效；主壳未加载 Three.js 仍 < 15 KB gzip。
- [ ] **R5. GT5U 机器识别与只读检视**：点击 3D 沙盘中的 GT5U 单方块机器与多方块控制器，右侧抽屉准确显示独立服中文名、32×32 图标、`MetaTileID`、EU 电量、进度、`mMachine` 结构状态、维护状态与停机原因；故障机器在沙盘中清晰标红/标黄。
- [ ] **R6. 按需区块票据与零订阅休眠**：观察 T2/T3 节点时按需申请票据（受单节点 25 / 全局 64 钳制），超额未加载区块显示线框占位；关闭/切走 RTS 页面 5 秒后按需票据全部释放、扫描任务自动休眠（0 TPS 消耗）。
- [ ] **R7. 越界铁律（`out_of_bounds`）**：对锚点半径外的坐标调用 `ext.rts.inspect.block` 返回 `code: "out_of_bounds"`，且沙盘绝不下发范围外任何方块/机器/实体数据。
- [ ] **R8. 跨扩展契约 `rts.anchor.v1`**：通过 `ExampleExtension`（零 `ext.rts` 导入）调用 `rts.anchor.v1` 注册模拟移动锚点、更新坐标、校验 `contains` 与验证 30s TTL 自动过期，并在网页 3D 沙盘中看到该移动锚点范围圈。
- [ ] **R9. 档位框架与规模上报**：`ext.rts` 的 5 项参数自动出现在 Core `Custom` 抽屉中，切换 `L1/L2/L3/Custom` 实时调整扫描半径、刷新周期、管道显示与渲染质量；顶栏正常显示 `rts:<SCALE>` 推荐档位徽章。
- [ ] **R10. 优雅停机与 GitHub 同步**：`stop` 关服释放全部区块票据、零残留线程；GitHub `main`、`README.md`、`CHANGELOG.md`、`docs/` 与 Release `v1.0.0-alpha.6` 同步到位。
