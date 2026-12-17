# GridDeck · `RTS-1`（`ext.rts` 只读 3D 沙盘、可升级节点与 `rts.anchor.v1`）实施任务书（v1.1 修订定稿）

> **基线文档**：`GridDeck-需求与技术方案-v1.4.md`（定稿基线）· `RTS-1-任务书-评审补充.md`（ChatGPT / Codex 第三方评审）  
> **目标版本**：`griddeck-1.0.0-alpha.6`（前置纯平台兼容性增量 `CORE_API_VERSION = 2` + 全新独立扩展 `ext.rts`，与 `ext.ae` 零代码耦合）  
> **已拍板的核心架构决策（D1–D5）**：
> - **D1-A（观看会话隔离）**：不破坏现有广播 API，通过 `ext.rts.view.open` 为每个观看会话签发一次性高熵随机主题 `ext.rts:view:<randomViewId>:world`（绑定唯一 `sessionId`），共享底层世界扫描，按各会话有效半径与档位独立裁剪、限速与对账补帧；
> - **D2-B（可信契约调用方身份）**：前置独立里程碑 **S0（Core API v1 → v2，纯平台零业务、100% 向后兼容 `minCoreApi=1` 扩展）**，为 `ContractBus` 增加宿主可信 `ContractCallContext(callerExtId)`（覆盖异步 `call` 与主线程 `callOnMainSync`），`rts.anchor.v1` 同时校验宿主可信 `callerExtId` 与随机 `leaseToken`，直接为未来 RTS-2 / VEH-1 一步到位打牢信任底座；
> - **D3-B（空间几何形态）**：**水平圆柱 `dx² + dz² ≤ r²`**（`long` 整数运算，Y 范围 `0..255`，129×129 仅作包围盒），圆外方块/机器/实体逐格裁剪，前端绘制**真实圆形范围圈**（全高度可见地下区域已在多人服可见性口径中明确）；
> - **D4-A（Y 轴剖面保真）**：默认传输 6 邻面表面体素 + **GT 机器/多方块位置与状态独立保真（绝不被实心墙剔除）**；玩家拖动 Y 滑块时即时预览，停止拖动后按需请求 `ext.rts.view.slice` 窄带补片（`OP_SLICE_VOXELS`），确保完全封闭的地下/实心机房切开后真实可见；
> - **D5-B（离线节点持久索引）**：按存档目录隔离持久化固定节点索引（`<worldDir>/data/griddeck_rts_nodes.json`，绝不混入跨存档 `settings.json`），卸载后网页仍可见节点，点开时经鉴权与配额校验受控恢复中心区块并核验真实 TE。

---

## 1. S0 前置平台兼容性微增量（`CORE_API_VERSION = 2` · 纯平台零业务）

严格遵循 v1.4「接口只增不删、100% 向后兼容旧扩展、Core 零第三方/业务依赖」铁律，在 S1 前独立落地并单元测试验收以下 5 项纯平台补强：

| # | 变更模块 | 内容 | 解决的评审隐患 |
|---|---|---|---|
| 1 | `core/spi/ContractCallContext.java`、`ContextContractHandler.java`、`ContractRegistry.java`、`ContractBus.java` | 新增 `default void provideWithContext(String name, int version, ExecutionMode mode, ContextContractHandler handler)`；`call(...)` 与 `callOnMainSync(...)` 两条路径均注入宿主可信 `callerExtId`；旧 `provide(...)` 100% 保留兼容 | **D2-B / H15** |
| 2 | `core/spi/GridDeckExtension.java`、`GridDeckMod.java`、`GridDeckCore.java`、`ExtensionHost.java` | 新增 `default void onServerStopping() {}`，由 `FMLServerStoppingEvent`（世界存盘**之前**触发）派发给活跃扩展，使按需区块票据在世界落盘前干净释放 | **H02** |
| 3 | `core/session/SessionManager.java` | 主题订阅表 `topicSubscribers` 增删改加主题级同步锁消除 Netty 多 worker 并发丢映射窗口；会话断开时同步调用 `tierGovernor.removeSession(sessionId)` 消除内存泄漏 | **H07 / M02** |
| 4 | `web/src/core/GridDeckSocket.ts` | 按连接代（`connGen`）与 Channel 维护**串行异步解压队列**，确保压缩帧永不被后到的未压缩帧超车，且退订复用 Channel 后丢弃旧代在途解码结果；无 `DecompressionStream` 时明确报错 | **H11** |
| 5 | `web/src/App.tsx` | 给 `<PanelErrorBoundary key={activePanel}>` 补上 `key` 彻底修复多懒加载面板切换失效；顶栏规模徽章优先展示当前活跃扩展面板的规模报告 | **H18 / M03** |

> 独立验收：新增 `CoreV2CompatTest`，验证 `CORE_API_VERSION = 2` 下旧 `minCoreApi=1` 扩展（`ext.ae`、`ext.example`）零改动正常运行、验证 `callerExtId` 在异步与主线程同步路径均不可伪造、验证 `onServerStopping` 早于 `onDisable` 触发。

---

## 2. 开工前技术核实与实机约束（GTNH 2.9.0 实测）

已于 **2026-12-17** 对本地 `gregtech-5.09.54.265.jar`、`forge-10.13.4.1614`、`endlessids-1.7.4`、`hodgepodge-2.7.221` 与仓库源码完成双轮核实：

1. **只读世界扫描严禁隐式加载与创建 TE（H04）**：
   - 严禁对未知坐标调用 `World.getBlock()` / `World.getTileEntity()` / `Chunk.func_150806_e()`（Forge 路径可能同步读盘加载邻区块或隐式创建写回 TE）；
   - 强制仅通过 `ChunkProviderServer` 已加载区块表（`chunkExists` + `provideChunk` 仅对已存在区块，或只读反射查 `loadedChunkHashMap`）与 `chunk.chunkTileEntityMap` 直接读取已有且 `!isInvalid()` 的 TE；负坐标统一用 `x >> 4` 与 `x & 15`。
   - 圆柱范围外视为裁切边界不读真实邻块；圆柱范围内未加载邻区块标为 `unknown`（暂留外露面），邻区块装卸时将受影响的边界区块标脏。
2. **Forge 区块票据生命周期与多票配额（H01–H03）**：
   - `RtsExtension` 最小入口与 `META-INF/services` **提前到 S1 首个提交**；在 `onRegister()` 中用 `GridDeckMod.instance` 注册 `griddeck` 单一 `ForgeChunkManager` 回调（`modData` 带 `module="rts"`, `version`, `anchorId`, `dim`, `x,y,z`, `kind="ondemand"|"persistent"`, `ticketIdx`）；
   - Forge 加载回调发生在 `FMLServerStartingEvent` 之前，因此回调阶段统一归还旧临时票与过期票（绝不靠 `isOwnerActive()` 误判禁用），待 `onEnable()` 启动后仅依据当前存档索引 + 核验通过的真实 `TileRtsNode` 重建常驻票；
   - 分票严格检查 `getChunkListDepth()`、`getMaxChunkListDepth()`（默认 25）、剩余票数与 `requestTicket` 空返回值；按 `(world, dim, cx, cz)` 维护物理块引用计数，严格遵守 `maxForcedChunksPerNode`（默认 25）与 `maxForcedChunksGlobal`（默认 64），**移动锚点默认禁止强载区块**（仅读已加载区块防探图）。
3. **GT5U 反射桥接与真实字段语义（H06–H08）**：
   - `ext/rts/bridge/gt/` 采用 `GtApiProbe` 启动期反射缓存句柄，零新增 Gradle 传递依赖；
   - 严格区分 5 类 GT 对象：`BaseMetaPipeEntity/MetaPipeEntity`（管道，**`isActive()` 恒 false、储电恒 0，绝不标为故障或玩家所有**）、`MTEMultiBlockBase` 主控、`MTEHatch` 部件、普通单方块机器、其他/空 MTE；
   - 多方块功率同时兼容 `MTEMultiBlockBase.mEUt (int)` 与 `MTEExtendedPowerMultiBlockBase.lEUt (long)`，超过 `2^53 - 1` 的大 EU 值以十进制字符串安全下发；状态精确区分 `running / idle / disabled / warning(维护/未成型) / error(真实停机)`，空闲无配方不标红；
   - 独立服名称与 32×32 图标通过 `getStackForm(1L)` 提取注册名与完整 meta，**分别调用** `AssetRegistry.registerIconDescriptor` 与 `getLocalizedName/requestLocalizedName`；无人在线、204 冷缓存或非中文客户端时均优雅占位并随元数据刷新更新。
4. **EndlessIDs 兼容与扫描吞吐现实（H05 / H07 / H13 / H14）**：
   - `endlessids.cfg` 已启用扩展 ID（> 4096）；严禁截断低 12 位或把数字 ID 当 `paletteId`，统一用字符串键 `regName@fullMeta` / `gt:mte:<metaTileId>`（染色 `-1 → 0xFF`，变体变更刷新区块指纹）；
   - `CoreScheduler` 为协作式预算（单扩展 1ms，50ms 为事后看门狗）：采用公平轮转调度器共享重叠区块扫描，每扫描一小批列/section 即检剩余预算，**`voxelRefreshMs` 定义为脏队列/低频滚动复核间隔**（非“每秒全扫 81 块”）；
   - 单帧体素上限 `4096` 通过**分片（`partIndex / partCount`）无损拆包**而非丢弃体素，避免采样破坏场景，且所有 GT 机器/多方块额外走独立保真清单。

---

## 3. 包结构规划（S0 在 `core/` + `web/src/core/`，S1–S4 全部在 `ext/rts/` 与 `web/src/panels/rts/`）

### 3.1 后端文件清单

```text
core/（仅 S0 平台兼容增量，零业务依赖）
├── spi/ContractCallContext.java         # 宿主可信调用方上下文（callerExtId）
├── spi/ContextContractHandler.java      # 带 ContractCallContext 的契约处理器
├── spi/ContractRegistry.java            # 新增 default provideWithContext(...)
├── spi/GridDeckExtension.java           # 新增 default onServerStopping()
├── contract/ContractBus.java            # call & callOnMainSync 均透传宿主可信 callerExtId
├── host/ExtensionHost.java              # 转发 onServerStopping()
└── session/SessionManager.java          # 主题并发锁 + 断连清理 TierGovernor

ext/rts/（S1–S3 全量业务，零 ext.ae 引用）
├── RtsExtension.java                    # minCoreApi()=2, id="rts", panel="rts.sandbox"（S1 首个提交即接入）
├── model/                               # 纯 Java DTO（零 MC/GT 引用）
│   ├── RtsAnchorInfo.java               # anchorId("fixed:..."|"mobile:..."), kind, ownerExt, name, tier, radius, dim, x, y, z, hasChunkLoader, loaded, active, loadedChunks, forcedChunks, unloadedChunks, voxelCount, machineCount, faultCount
│   ├── RtsPaletteEntry.java             # id(u16), key, category, flags, r, g, b, displayName, enName, iconKey
│   ├── RtsChunkSnapshot.java            # dim, chunkX, chunkZ, contentHash, rev, voxels(6B packed), machines, state("loaded"|"loading"|"unloaded"|"quota_denied")
│   ├── RtsMachineInfo.java              # x, y, z, kind("multiblock"|"machine"|"hatch"|"pipe"|"ae"), metaTileId, displayName, enName, iconKey, facing, color, status, progress, maxProgress, storedEU(String), euCapacity(String), eut(String), mMachine, repairStatus, idealStatus, errorDisplayId, recipeMessage, shutDownReason, ownerName
│   ├── RtsEntityMarker.java             # id, kind, relX(f32), relY(f32), relZ(f32), yaw(f32), name
│   └── RtsBlockInspect.java             # 整数坐标、方块注册名/meta/中文名/图标 + 可选 RtsMachineInfo
├── service/                             # 纯 Java 逻辑层（零 MC/Forge/GT 导入，可 100% 离线 JUnit 单测）
│   ├── RtsGeometry.java                 # 水平圆柱 dx²+dz²≤r²（long 运算）、区块包围盒与交叉判定、负坐标 floor/shift 工具
│   ├── RtsSettingsStore.java            # config/griddeck/ext/rts/settings.json（全局配置上限）
│   ├── RtsAnchorRegistry.java           # 固定节点索引 + 移动锚点注册表（rts.anchor.v1：可信 callerExtId + leaseToken + generation + updateSeq + 单调时钟 TTL）
│   ├── RtsPaletteManager.java           # 每 epoch 单调追加 uint16 调色板（保留 0，满 65535 换代）
│   ├── RtsBinaryCodec.java              # 5 种私有帧编码（含 protoVer/epoch/requiredPaletteRev/分片头 + 6B 体素）
│   ├── RtsScaleProfiler.java            # MEGA -> LARGE -> MEDIUM -> SMALL 规模分级（带滞回与推荐档位）
│   └── RtsSandboxCoordinator.java       # 会话视图管理(view.open)、按会话半径/带宽裁剪、公平轮转分片扫描、脏块哈希增量、按需 Y 剖面补片、零订阅休眠
└── bridge/                              # ★ 唯一允许触碰 World/Chunk/ForgeChunkManager/GT5U 的隔离笼
    ├── RtsWorldBridge.java              # 纯 DTO 世界与票据门面
    ├── block/
    │   ├── BlockRtsNode.java            # RTS 指挥节点方块（安装/潜行卸载升级卡、原子扣还、满背包掉落安全）
    │   ├── ItemBlockRtsNode.java
    │   ├── ItemRtsUpgradeCard.java      # meta 0=T2(32) / 1=T3(64) / 2=区块常驻卡
    │   ├── TileRtsNode.java             # validate()/invalidate()/onChunkUnload()，复制 NBT 时自动重分配 nodeId
    │   └── RtsNodeAnchorTable.java      # 活跃 TileRtsNode 内存表 + 按存档隔离持久索引 (<worldDir>/data/griddeck_rts_nodes.json)
    ├── gt/
    │   ├── GtMachineAdapter.java
    │   ├── GtApiProbe.java              # 启动期缓存 GT5U 反射句柄（含 MTEExtendedPowerMultiBlockBase.lEUt）
    │   ├── Gt5uReflectAdapter.java      # 精准区分管道/主控/舱口/单机，通过 getStackForm(1L) 对接 AssetRegistry
    │   └── FallbackGtAdapter.java
    └── world/
        ├── RtsChunkTicketManager.java   # ForgeChunkManager 单一分发回调 + 多票深度检查 + 物理块引用计数 + onServerStopping/WorldUnload 释放
        ├── RtsSurfaceScanner.java       # 只读 loadedChunks/chunkTileEntityMap、6 邻面表面剔除、圆柱裁剪、按需 Y 窄带剖面扫描
        └── Rts1_7_WorldBridge.java
```

### 3.2 前端文件清单（独立懒加载 Chunk，主壳 `index.js.gz < 15 KiB`）

```text
web/package.json                         # 新增 three + @types/three（由 Vite 独立拆包，首次打开 RTS 前不加载）
web/src/App.tsx                          # 修复 <PanelErrorBoundary key={activePanel}> + 注册 'rts.sandbox' + 徽章按当前面板匹配
web/src/core/GridDeckSocket.ts           # 修复按 connGen + Channel 串行异步解压队列，防止乱序与旧帧污染
web/src/panels/rts/
├── RtsSandboxPanel.tsx                  # 顶栏节点切换/升级态/OP 配置 + 左侧图层与 Y 剖面滑块 + 中央 3D 视口 + 右侧检视抽屉
├── RtsBinaryDecoder.ts                  # 解码 Op 0x01~0x05、校验 epoch 与 requiredPaletteRev、重组分片、周期对账补帧
├── RtsSceneRenderer.ts                  # Three.js 按区块分批 InstancedMesh、真实圆形范围圈、状态光环、未加载区块线框、包围盒预筛+chunkRev 精确拾取、WebGL 显存完整释放
└── RtsInspectDrawer.tsx                 # 右侧只读检视面板（GT 中文名/图标/EU/进度/结构/维护/停机原因，预留 RTS-2 控制位）
```

---

## 4. 协议规范、二进制帧 v2 与 `rts.anchor.v1`

### 4.1 观看会话闭环（D1-A：一会话一高熵随机主题）
1. `ext.rts.view.open` 入参 `{ anchorId }` → 服务端校验登录、节点可见性与当前会话有效半径，生成 128-bit 随机 `viewId` 与递增 `epoch`，返回 `{ ok: true, viewId, epoch, topic: "ext.rts:view:<viewId>:world", anchor: RtsAnchorInfo, effectiveRadius }`；若节点未加载且配额允许，按需启动中心区块恢复并核验真实 TE。
2. 前端 `subscribe({ topic, wantBinary: true })` 收到 `subscribe.ok(binaryChannel)` 后立即绑定 `RtsBinaryDecoder(viewId, epoch)`，再发送 `ext.rts.node.sync({ viewId, epoch, knownPaletteRev, knownChunks })`。
3. 服务端仅向该会话的专属随机主题推送经过其**自身 `effectiveRadius` 与 `showPipes` 裁剪、按每会话预算限速**的帧；若检测到非持有人混入或心跳/续约超时或断连，立即撤销视图并释放按需票据。
4. 拖动 Y 轴滑块停止后，前端调用 `ext.rts.view.slice({ viewId, epoch, yMin, yMax })`（节流 250ms），服务端在锚点圆柱范围内按需补发 `OP_SLICE_VOXELS`（D4-A）。

### 4.2 扩展私有二进制帧布局（Big-Endian · 全部走 Core 异步池串行发布，单次 `compress=true`）

所有帧均携带统一 6 字节业务头：`u8 protoVer (0x02)` + `u32 epoch` + `u8 reserved`。

| Op | 名称 | 压缩 | Payload 核心字段（在 6B 业务头之后） |
|---|---|---|---|
| `0x01` | `OP_PALETTE` | Deflate | `u32 paletteRev` + `u8 isFullReset` + `u16 count` + `count × [u16 id, u8 cat, u8 flags, u8 r, u8 g, u8 b, u16 keyLen, utf8 key, u16 nameLen, utf8 displayName]`（同 epoch 只追加，不复用 ID） |
| `0x02` | `OP_CHUNK_VOXELS` | Deflate | `i32 cx, i32 cz, u32 chunkRev, u32 requiredPaletteRev, u16 partIdx, u16 partCount, u16 voxelCount` + `voxelCount × [u8 lx, u8 y, u8 lz, u16 paletteId, u8 tint]`（每片 ≤ 4096 体素，多片收齐后原子替换该区块） |
| `0x03` | `OP_ENTITIES` | Deflate | `u32 tickSeq, i32 originX, i32 originY, i32 originZ` + `u16 entityCount × [i32 id, u8 kind, f32 relX, f32 relY, f32 relZ, f32 yaw, u16 nameLen, utf8 name]` + `u16 machineCount × [i16 relX, i16 relY, i16 relZ, u8 kind, u8 statusCode, u8 progressPct]`（相对整数原点偏移，消除大坐标 f32 精度丢失） |
| `0x04` | `OP_CHUNK_UNLOADED` | Raw | `u32 stateRev, u16 count` + `count × [i32 cx, i32 cz, u8 reasonCode(1=unloaded, 2=loading, 3=quota_denied)]`（全量权威清单，非增量删除） |
| `0x05` | `OP_SLICE_VOXELS` | Deflate | `u32 sliceSeq, u8 yMin, u8 yMax, i32 cx, i32 cz, u32 requiredPaletteRev, u16 partIdx, u16 partCount, u16 voxelCount` + `voxelCount × [u8 lx, u8 y, u8 lz, u16 paletteId, u8 tint]`（D4-A 按需 Y 剖面补片） |

### 4.3 文本 RPC 消息与 `out_of_bounds` 信封（H17）
- `ext.rts.nodes.list`（分页可选）、`ext.rts.nodes.rename`（仅所有者或 OP）、`ext.rts.view.open`、`ext.rts.view.close`、`ext.rts.node.sync`、`ext.rts.view.slice`、`ext.rts.machines.list`（支持分页与状态筛选）、`ext.rts.inspect.block`、`ext.rts.settings.get` / `ext.rts.settings.set`（仅 OP）。
- **业务错误信封（不抛异常计入熔断）**：越界、未加载或视图过期均由主线程 Callable 正常返回结果对象：
  ```json
  { "type": "ext.rts.inspect.block.result", "reqId": "r7", "ok": true,
    "payload": { "ok": false, "code": "out_of_bounds", "message": "目标坐标超出 RTS 节点圆柱范围" } }
  ```

### 4.4 对外公开跨扩展契约：`rts.anchor.v1`（D2-B + H15/H16）
- **正确注册方式**：`ctx.contracts().provideWithContext("anchor", 1, ExecutionMode.MAIN_THREAD, (callCtx, payload) -> ...)`（Core 自动拼为 `rts.anchor.v1`，并通过 `callCtx.callerExtId()` 提供宿主可信调用方 ID）。
- **命名空间与安全约束**：
  - 固定节点 ID 前缀 `fixed:`，移动锚点前缀 `mobile:<callerExtId>:`，互斥不可覆盖；
  - `register`：校验半径（钳制至 `min(req, 24, maxRadius)`，拒绝非正/NaN/无穷）、每扩展及全局移动锚点配额、签发随机 `leaseToken`、`generation`、`effectiveRadius`、`expiresInMs`（TTL 默认 `30_000 ms`，上限 `120_000 ms`，`System.nanoTime()` 单调时钟判定；移动锚点默认禁止强载区块）；
  - `update` / `unregister`：强制同时校验**宿主可信 `callerExtId` 匹配 + `leaseToken` + `generation` + 严格递增 `updateSeq`**；注销或过期后旧续租绝不可复活；
  - `contains`：统一返回 `{ inside: bool, matchedAnchorId?: string }`（指定不存在 `anchorId` 返回 `ContractResult.error("not_found", ...)`），水平圆柱 `dx²+dz²≤r²` + `0≤y≤255` + 维度一致；
  - 即使零订阅也由低频异步清扫任务（每 5s）清理过期移动锚点；`ExampleExtension` 的 R8 测试钩子仅允许 OP 调用。

### 4.5 档位参数与规模分级
- 5 项参数：`maxVisibleRadius`（`16/32/64`）、`voxelRefreshMs`（`6000/2500/1000`，脏块/滚动复核周期）、`entityHz`（`1/2/5`）、`showPipes`（`false/true/true`）、`renderQuality`（`low/medium/high`）；会话级缓存参数值（经 `onSessionTierChanged` 失效），不在逐体素循环重复查询。
- 规模上报使用聚合脱敏 target（`rts:active`），绝不泄露私有节点坐标或用户名。

---

## 5. 分步实施计划（S0–S5）与量化验收 Checklist（R1–R10）

### 5.1 实施里程碑

| 里程碑 | 内容 | 核心产出与门禁 |
|---|---|---|
| **S0 Core v2 兼容增量与前端双 Bug 修复** | `ContractCallContext` 可信 `callerExtId`、`onServerStopping` 钩子、`SessionManager` 并发锁与断连清理、`GridDeckSocket` 串行解压队列、`App.tsx` `key={activePanel}` 修复 + `CoreV2CompatTest` | `verifyCoreBoundary` 绿灯，`ext.ae` 零改动通过全部旧单测 + 新 Core v2 单测 |
| **S1 `ext.rts` 入口、方块升级卡、按存档索引与多票治理** | `RtsExtension`（`minCoreApi=2`）接入 `ServiceLoader`、`BlockRtsNode`/`ItemRtsUpgradeCard`/`TileRtsNode`（`validate()` + 原子扣还升级卡）、按存档隔离节点索引、`RtsChunkTicketManager`（多票深度检查 + 物理块引用计数 + `onServerStopping` 清理） | S1 即可进服放置/升级节点，禁用重进存档保留方块且零残留票据 |
| **S2 只读安全圆柱扫描、剖面补片与 GT5U 反射桥** | `RtsGeometry`（`dx²+dz²≤r²`）、`RtsSurfaceScanner`（只查 `loadedChunks` + `chunkTileEntityMap`，零隐式加载/建 TE，支持按需 Y 剖面补片）、`GtApiProbe`/`Gt5uReflectAdapter`（区分管道/主控/舱口/单机，兼容 `lEUt:long`，对接 `AssetRegistry`） | `verifyCoreBoundary` 绿灯，零额外 Gradle 传递依赖 |
| **S3 会话视图、二进制协议 v2、`rts.anchor.v1` 与单测** | `RtsSandboxCoordinator`（`view.open` 一会话一高熵主题、逐会话裁剪/限速、`knownChunks` 对账自愈）、`RtsPaletteManager`、`RtsBinaryCodec`（5 种帧 v2）、`RtsAnchorRegistry`、`ExampleExtension` OP-only R8 钩子 + `RtsServicesUnitTest` | 纯 Java 单测覆盖圆柱边界、负坐标、EndlessIDs 高 ID、编解码往返、可信 `callerExtId`+`leaseToken`+单调时钟 TTL、`out_of_bounds` 不触发熔断 |
| **S4 Three.js 懒加载 3D 沙盘前端** | 引入 `three` + `@types/three`、实现 `RtsBinaryDecoder`、`RtsSceneRenderer`（分块 `InstancedMesh`、圆形范围圈、状态光环、未加载区块线框、包围盒+`chunkRev` 射线拾取、GPU 完整释放）、`RtsInspectDrawer`、`RtsSandboxPanel` | `tsc --noEmit && npm run build` 绿灯，入口 `index.js.gz < 15 KiB`，打开 RTS 前零 Three.js 下载 |
| **S5 候选包实机验收 → 同哈希正式发布 `v1.0.0-alpha.6`** | **严格先验后发**：CI 构建候选 JAR 并记录 SHA-256 → 双端部署至本地测试服逐条验收 R1–R9 与停服重进测试 → 全部通过后用**同一份 JAR** 发布 Tag & Release `v1.0.0-alpha.6` 并同步全部文档 | 正式 Release 与验收候选包 SHA-256 完全一致 |

### 5.2 量化验收 Checklist（R1–R10）

- [ ] **R1. 边界门禁与兼容性**：`verifyCoreBoundary`、全部 JUnit（含 `CoreV2CompatTest` + `Ae*` + `RtsServicesUnitTest`）、`tsc --noEmit` 与 Web 构建全绿；`core/` 零业务/第三方导入；`ext.ae` 与 `ext.rts` 零互引用；`ext.ae` 零改动兼容 `CORE_API_VERSION=2`。
- [ ] **R2. 节点生命周期与存档安全**：测试放置、T1→T2→T3 升级、撤卡、改名、破坏、满背包、复制 NBT 去重；测试禁用 `ext.rts` 重载存档方块保留且残留强载票据 = 0；测试多存档切换不串节点索引。
- [ ] **R3. 表面体素流、EndlessIDs 与主线程预算**：验证高 ID (> 4095) 方块、同方块不同 GT MTE 及染色正确渲染；默认配置下每会话 RTS 二进制实收 < 80 KiB/s（含文本 < 100 KiB/s）；主线程分片单扩展用时严守 ≤ 1 ms（看门狗告警 = 0），方块增删仅重发受影响区块。
- [ ] **R4. Three.js 渲染、真实 Y 剖面与显存回收**：验证 RTS 相机操控、真实圆形范围圈、Y 滑块拖动预览 + 停止后封闭地下机房补片可见（D4-A）；边界/负坐标/切片隐藏格点击拾取准确率 100%；AE↔RTS 切换 50 轮无 RAF/监听/WebGL 显存泄漏；入口 `index.js.gz < 15 KiB` 且进入 RTS 前无 Three.js 请求。
- [ ] **R5. GT5U 机器识别与独立服本地化**：实测单机、普通主控、扩展功率主控（`lEUt`）、舱口与管线（管线绝不误报停机故障）；在线中文客户端同步真实中文名与 32×32 PNG，冷缓存/204 占位与自动恢复正常。
- [ ] **R6. 按需多票与零订阅休眠**：验证单节点 25 / 全局 64 限额、物理块跨节点引用计数与超额未加载区块占位；扫描引起的额外非授权区块加载 = 0；多会话下 A 离开 B 正常，末人离开 5s 后释放按需票据且连续 60s 扫描/发帧 = 0；常驻卡重启核验 TE 后按约恢复。
- [ ] **R7. 圆柱越界铁律**：测试 `r−1`、`r`、`r+1`、四象限圆弧角点、负坐标、`Y=-1/0/255/256`、异维与缩圈；越界 `inspect` 均返回 `{ ok: true, payload: { ok: false, code: "out_of_bounds" } }`，连续 20 次越界扩展熔断计数 = 0，二进制流零越界披露。
- [ ] **R8. `rts.anchor.v1` 可信调用方与租约 TTL**：`ExampleExtension`（零 `ext.rts` 导入，OP-only 钩子）注册移动锚点、验证宿主可信 `callerExtId`（伪造 `ownerExt` 或错 `leaseToken`/旧 `updateSeq` 被拒）、单元测试 29,999/30,000 ms TTL 边界与实机 30s 自动消失，3D 沙盘同步显示并随过期移除移动圆形范围圈。
- [ ] **R9. 同节点异档多会话与断帧自愈**：会话 A（L1 半径 16）与会话 B（L3 半径 64）同看 T3 节点，A 不收 B 外圈数据、B 补帧不干扰 A；5 项参数与 `Custom` 抽屉生效且顶栏徽章匹配当前面板；注入丢首帧/尾帧/调色板/混发 Raw+Deflate/Channel 复用后自动对账恢复一致。
- [ ] **R10. 停服清理与同哈希发布**：活跃观看+持票状态下执行 `stop`，验证 `onServerStopping` 在落盘前清理临时票据、零残留线程、端口秒释放；使用通过 R1–R9 验收的**同一份候选 JAR（同 SHA-256）**发布 `v1.0.0-alpha.6` 并同步全部文档与双端。
