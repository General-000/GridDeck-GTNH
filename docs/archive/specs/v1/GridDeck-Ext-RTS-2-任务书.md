# GridDeck · `RTS-2`（网页 RTS 沙盘强化、插件化工具控制模块、小地图与 AE 联动）实施任务书（v1.0）

> **基线文档**：`GridDeck-需求与技术方案-v1.4.md` · `GridDeck-Ext-RTS-1-任务书.md`（`v1.0.0-alpha.6` 已实机验收发布）  
> **目标版本**：`griddeck-1.0.0-alpha.7`（**零 Core SPI 破坏性改动**，仅在 `client/icon/ClientIconRenderer.java` 新增 `block_face` 渲染分支 + 全量业务位于 `ext/rts/` 与 `web/src/panels/rts/`，与 `ext.ae` 绝对零代码导入耦合）  
> **用户已拍板的核心方向（RTS-2）**：
> 1. **聚焦网页 RTS 沙盘**（客户端游戏内上帝视角暂不做）；
> 2. **视觉双模式切换**：默认**客户端真实方块面贴图图集**（16×16 顶/侧/底像素风，类似迷你 BlueMap，离线无客户端时平滑回退 `MapColor`），**L1 档位或点击开关**一键切换至**工业战术简模**（轮廓线 + 3D 机器图标悬浮牌 + 状态脉冲）；
> 3. **经典 RTS 操控重构**（吸收 Reign of Nether / MineFortress 精华）：左键单选 / 拖框批量选 / 双击选同类 / `Ctrl+1..9` 编队 / 中键或 WASD 推镜头 / **正交 45° 战术视角 ↔ 自由透视切换** / 右键战术指令菜单；
> 4. **右下角 2D 战术小地图 + 三级战争迷雾**：未探暗黑 / 历史记忆灰暗（按存档+节点持久化至浏览器 `IndexedDB`）/ 实时视野高亮，支持点击/拖拽小地图秒切镜头；
> 5. **插件化工具与控制模块卡体系**：延续 `BlockRtsNode` 升级卡玩法，将**软锤启停、维护调校工具、AE 物流联动**全部做成可插拔的 RTS 节点模块卡（支持 OP 门禁开关覆盖），批量调度 GT5U 工厂；
> 6. **跨扩展联动 AE 补货 + 战术标记/规划区**：严格通过 Core `ContractBus` 调用 `ae.storage.query.v1` / `ae.craft.v1`；支持插集结点/警报/规划区并公开 `rts.marker.v1` 为未来 `ext.vehicle`（VEH-1）铺路。

---

## 1. 开工前实机核实（GTNH 2.9.0 · `gregtech-5.09.54.265.jar`）

已于 **2026-12-17** 通过 `javap` 对本地测试服 `gregtech-5.09.54.265.jar` 与 `ClientIconRenderer.java` 完成精确签名核实：

1. **GT5U 2.9.0 真实控制与诊断方法（全部经 `GtApiProbe` 启动期反射缓存，零编译重依赖）**：
   - `BaseMetaTileEntity`（单机 & 多方块主控共用）：
     - 软锤启停：`enableWorking()`、`disableWorking()`、`isAllowedToWork()`；
     - 消音控制：`isMuffled()`、`setMuffler(boolean)`（`MTEMultiBlockBase` 同时提供 `setMuffled(boolean)`）；
     - 私有权限校验：`privateAccess()`、`getOwnerName()`、`getOwnerUuid()`（**安全铁律**：凡 `privateAccess() == true` 的机器，仅机器所有者本人或 OP 可执行写操作，绝不绕过 GT 私有锁！）。
   - `MTEMultiBlockBase`（多方块主控）：
     - 6 项精确维护布尔字段：`mWrench`、`mScrewdriver`、`mSoftMallet`、`mHardHammer`、`mSolderingTool`、`mCrowbar`、`hasMaintenanceChecks`；
     - 工作模式与批处理：`supportsMachineModeSwitch()`、`getMachineMode()`、`nextMachineMode()`、`supportsBatchMode()`、`isBatchModeEnabled()`、`setBatchMode(boolean)`、`supportsVoidProtection()`、`getVoidingMode()`；
     - 结构复查与修复：`checkStructure(boolean, IGregTechTileEntity)`、`fixAllIssues()`（`fixAllIssues()` 默认受 OP 开关 `allowRemoteMaintenanceFix = false` 锁定，防止破坏 GTNH 生存平衡）。
2. **复用 Core `AssetCacheService` + `IconSyncNetwork` 实现零新增网络包的真实方块面贴图同步**：
   - 现有 `IconSyncNetwork.PacketRequestIcons / PacketUploadIcon` 已支持任意 `(key, kind, regName, meta)` 同步 ≤ 16 KiB PNG 并持久化于 `config/griddeck-icons/` + `/api/assets/icons?key=...`（自带 `ETag`）。
   - 仅需在 `client/icon/ClientIconRenderer.java` 新增 `kind = "block_face"`（`key = "bface:<regName>:<meta>"`）：
     - 从 `Block.getIcon(1, meta)`（顶）、`Block.getIcon(2, meta)`（侧）、`Block.getIcon(0, meta)`（底）提取或 FBO 渲染一张 **`48 × 16` 水平三面条带 PNG**（仅 300~900 字节！草方块/树叶自动叠加 `block.getRenderColor(meta)` 着色，避免灰白）；
     - 对 `gregtech:gt.blockmachines` 或无法获取 `IIcon` 的自定义方块，自动渲染其 `ItemStack` / GT `ITexture` 顶/正/侧面并打包至 `48 × 16`；
     - 每帧严格限流 `<= 2` 张（与 32×32 图标共享帧预算），绝不掉客户端 FPS；
     - 浏览器端将拉取到的 `48 × 16` 贴图动态拼入单张 **`1024 × 1024` `CanvasTexture` UV 图集**（`NearestFilter` 锐利像素风，可容纳 1,000+ 种方块），每区块仅 1~2 次 DrawCall 保持 60 FPS！

---

## 2. 插件化节点模块卡体系（`ItemRtsUpgradeCard` 无损扩展）

在 RTS-1 已有的 `meta 0~2` 基础上**无损追加 `meta 3~5`**（完全兼容已有存档与节点 NBT）：

| Meta | 物品键名 | 中文名称 | 解锁能力 | 权限 / 平衡门控 |
|---|---|---|---|---|
| `0` | `rts_upgrade_card.t2` | RTS 范围升级卡 T2 | 水平圆柱半径 32 | RTS-1 已有 |
| `1` | `rts_upgrade_card.t3` | RTS 范围升级卡 T3 | 水平圆柱半径 64 | RTS-1 已有 |
| `2` | `rts_upgrade_card.chunk` | RTS 区块常驻升级卡 | 范围内常驻强载 | 受 `allowPersistentChunkLoading` 与区块配额约束 |
| **`3`** | **`rts_upgrade_card.mallet`** | **RTS 软锤控制模块卡** | 解锁节点内 GT5U 单机/多方块**批量软锤启停** | 校验模块已安装（或 OP 关闭 `requireNodeToolModules`）+ 尊重 GT `privateAccess` |
| **`4`** | **`rts_upgrade_card.tool`** | **RTS 维护与调校模块卡** | 解锁 **6 工具维护明细诊断、批量消音、多方块模式切换、批处理开关、手动结构重检**（及可选服主授权远程修复） | 校验模块已安装（或 OP 覆盖）；`fixAllIssues` 额外要求 OP 开启 `allowRemoteMaintenanceFix` |
| **`5`** | **`rts_upgrade_card.aelink`** | **RTS 物流联动模块卡** | 解锁沙盘内一键通过 `ae.storage.query.v1` / `ae.craft.v1` **查库存与补货下单** | 校验模块已安装（或 OP 覆盖）+ 运行期自动检测 `ext.ae` 契约可用 |

> **节点方块交互增强**：
> - 手持任意新模块卡右键 `BlockRtsNode` 即原子安装并写入 `TileRtsNode` NBT（`GridDeckRtsModules` 字符串列表）及按存档索引 `griddeck_rts_nodes.json`；
> - 潜行+空手右键按「物流卡 → 维护卡 → 软锤卡 → 区块卡 → 范围卡」顺序安全取回（满背包自动原地掉落）；
> - 破坏节点方块时全部已装模块卡完整掉落；
> - 网页端左侧「当前节点信息」与顶栏直观显示已插模块徽章（未装某模块时，对应右键命令灰显并提示缺少哪张模块卡，引导玩家去游戏里给节点插卡！）。

---

## 3. 核心架构与协议设计

### 3.1 后端新增/增强模块清单

```text
client/icon/
└── ClientIconRenderer.java               # 新增 kind="block_face" 48×16 顶/侧/底三面条带 PNG 渲染（≤2/帧，含草/叶染色）

ext/rts/
├── RtsExtension.java                     # 注册新 RPC、rts.marker.v1、新增 tierParam "visualMode" (textures|tactical)
├── model/
│   ├── RtsAnchorInfo.java                # 新增 modules: List<String>（"mallet"|"tool"|"aelink"）
│   ├── RtsMachineInfo.java               # 新增 muffled, privateAccess, batchMode, supportsBatch, supportsModeSwitch, machineMode, voidingMode, maintFlags(6 项工具缺失明细)
│   ├── RtsControlResult.java             # 批量控制逐台回执（x,y,z, ok, code, message, newStatus）
│   └── RtsMarkerInfo.java                # 战术标记/规划区 DTO（id, anchorId, kind:"rally"|"alert"|"zone", name, color, dim, x,y,z, x2,z2, radius, owner, createdAt）
├── service/
│   ├── RtsSettingsStore.java             # 新增 requireNodeToolModules(true), allowRemoteMaintenanceFix(false), maxBatchControlCount(64)
│   ├── RtsControlService.java            # 纯 Java 控制门面：校验圆柱边界+模块门禁+批量上限(≤64)+限流(≤10次/10s)+审计日志
│   ├── RtsAeBridgeService.java           # 纯 Java 跨扩展 AE 联动：通过 ctx.contracts().call("ae.storage.query.v1" / "ae.craft.v1")，零 ext.ae 导入
│   ├── RtsMarkerStore.java               # 按存档目录隔离持久化 <worldDir>/data/griddeck_rts_markers.json + 公开 rts.marker.v1（可信 callerExtId）
│   └── RtsSandboxCoordinator.java        # 调色板下发附带 blockFaceKey("bface:...")；机器控制后立即标脏所在区块刷新 3D 光环
└── bridge/
    ├── RtsWorldBridge.java               # 新增 executeMachineAction(...) 批量接口 + 扩展 BlockRtsNode 模块状态同步
    ├── block/                            # ItemRtsUpgradeCard(+meta 3/4/5)、TileRtsNode(+modules NBT)、BlockRtsNode、RtsNodeAnchorTable
    └── gt/
        ├── GtApiProbe.java               # 增补缓存 enableWorking/disableWorking/setMuffler/setMuffled/privateAccess/mWrench..mCrowbar/batch/mode/checkStructure/fixAllIssues
        └── Gt5uReflectAdapter.java       # 补齐 6 项维护明细读取 + 安全执行控制命令（校验 privateAccess/ownerName + 拒绝管道）
```

### 3.2 新增文本 RPC 与契约清单

| 消息 / 契约 | 权限 & 模块校验 | 行为与约束 |
|---|---|---|
| `ext.rts.control.batch` | 登录 + 圆柱边界 + 模块卡 + GT `privateAccess` | 入参 `{ anchorId, viewId, action: "enable"\|"disable"\|"toggle"\|"muffle_on"\|"muffle_off"\|"batch_on"\|"batch_off"\|"next_mode"\|"check_structure"\|"fix_maintenance", targets: [{x,y,z}, ...] }`；最多 64 台/批；返回 `{ ok, succeeded, failed, results: RtsControlResult[] }`（越界/未加载/缺模块/无权均走业务错误信封，不计入扩展熔断）；成功后自动标脏受影响区块 |
| `ext.rts.ae.status` | 登录 | 通过 `ctx.contracts().isAvailable("ae.craft.v1")` 检测 `ext.ae` 是否在线，并返回节点是否已装 `aelink` 模块 |
| `ext.rts.ae.query` | 登录 + `aelink` 模块（或 OP 覆盖） | 通过 `ae.storage.query.v1` 查询某物品在 AE 中的库存与可合成状态（零 `ext.ae` 代码耦合） |
| `ext.rts.ae.order` | 登录 + `aelink` 模块（或 OP 覆盖） | 通过 `ae.craft.v1` 直接下达补货合成单（复用 AE-2 15s 内部超时 / 25s 兜底），审计记录下单玩家与来源机器坐标 |
| `ext.rts.markers.list` / `upsert` / `delete` | 登录（删除他人标记需 OP） | 读写当前存档的战术标记点与规划区（`<worldDir>/data/griddeck_rts_markers.json`，上限 128 条） |
| **公开契约 `rts.marker.v1`** | Core API v2 宿主可信 `callerExtId` | `action: "list" \| "upsert" \| "remove"`，允许未来 `ext.vehicle`（VEH-1）读取玩家插下的集结点/规划区并写入载具任务标记 |

### 3.3 二进制帧兼容策略（零破坏现有 v2 帧）

- 复用现有 `PROTO_VERSION = 0x02` 与 `OP_PALETTE (0x01)`：
  - 前端已有 `RtsPaletteEntry.key`（如 `"minecraft:grass@0"`、`"gt:mte:1000"`），服务端在扫描发现新方块调色板时自动调用 `ctx.assets().registerIconDescriptor("bface:" + regName + ":" + meta, "block_face", regName, meta)`；
  - 前端直接按 `key` 映射到 `/api/assets/icons?key=bface:...` 拉取 `48×16` 三面贴图条带，**无需改动二进制帧头布局**！
  - `OP_ENTITIES (0x03)` 保持兼容，前端通过 `ext.rts.machines.list` 与 `OP_ENTITIES` 同步驱动 3D 状态光环、2D 小地图机器点位与框选命中表。

---

## 4. 前端深度强化架构（`web/src/panels/rts/` · 保持主壳 `index.js.gz < 15 KiB`）

```text
web/src/panels/rts/
├── RtsTextureAtlas.ts       # 客户端动态 1024×1024 像素风 CanvasTexture 图集（按需拉取 48×16 三面贴图、ETag 缓存、204 静默重试、MapColor 回退）
├── RtsFogMemory.ts          # IndexedDB 按节点持久化三级战争迷雾（每列顶层颜色+高度历史记忆，重连/离视野后灰暗显示）
├── RtsMinimap.tsx           # 右下角 2D Canvas 战术小地图（地形+三级迷雾+视野圈+移动锚点+机器状态点+标记点+镜头视锥框，点击/拖拽秒切镜头）
├── RtsCommandBar.tsx        # 底部经典 RTS 指挥栏（框选批量机器汇总、编队标签 1..9、软锤启停/消音/模式/批处理/重检/AE补货/插标记按钮，缺模块明确提示）
├── RtsAeRestockModal.tsx    # 跨扩展 AE 补货弹窗（调 ext.rts.ae.query / ext.rts.ae.order，按物品名/关键词快速查库存并一键下单）
├── RtsSceneRenderer.ts      # 升级：双模式渲染（真实贴图自定义 Shader/UV vs 战术简模+轮廓线+3D 悬浮机器状态牌）、正交45°/透视双相机、左键拖框选择、双击选同类、Ctrl+1..9 编队高亮、3D 战术标记/规划区绘制
├── RtsInspectDrawer.tsx     # 升级：6 项 GT 维护工具图标明细、消音/批处理/模式状态、单台快捷控制按钮 + 批量选中清单视图
└── RtsSandboxPanel.tsx      # 整合右键上下文菜单、视觉模式开关、模块卡徽章、小地图与底部 RTS 指挥栏
```

### 4.1 经典 RTS 键鼠操控规范（吸收 Reign of Nether / MineFortress）

| 输入 | 行为 |
|---|---|
| **左键单击** | 选中单个方块/机器（显示详情抽屉）；点空白处取消框选 |
| **左键拖拽** | 绘制青色半透明 **2D 战术选择框**，松手批量选中框内所有可见机器（`Shift` 加选/反选） |
| **左键双击机器** | 选中当前视野内**同类型（同 `metaTileId` / 同类设备）全部机器** |
| **右键单击（有选中机器时）** | 在鼠标位置弹出**战术指令菜单**（软锤启动 / 软锤暂停 / 切换消音 / 切换批处理 / 切换工作模式 / 重检结构 / AE 补货 / 插标记） |
| **右键单击（无选中时）** | 弹出**地图指令菜单**（在此插集结点 / 插警报标记 / 开始拉规划区 / 居中镜头） |
| **右键拖拽（移动 > 5px）** | 旋转相机偏航与俯仰角（不误触右键菜单） |
| **中键拖拽 / `Space`+左键拖拽 / `WASD` / 方向键** | 平移战术镜头（可选开启屏幕边缘推屏） |
| **`Ctrl + 1..9` / `1..9`** | 绑定编队 / 选中编队（连按两次 `1..9` 镜头平滑飞抵该编队中心） |
| **`O` / 工具栏按钮** | 一键切换 **45° 正交战术相机 ↔ 自由透视相机** |
| **`V` / 工具栏按钮** | 一键切换 **真实贴图模式 ↔ 工业战术简模** |

---

## 5. 分步实施里程碑（M0–M5）与量化验收清单（U1–U10）

| 里程碑 | 内容 | 核心产出与门禁 |
|---|---|---|
| **M1 客户端 `block_face` 贴图同步 + 节点工具模块卡** | `ClientIconRenderer` `48×16` 三面贴图渲染（≤ 2/帧、含草叶着色）、`ItemRtsUpgradeCard` `meta 3/4/5` + 3 张新像素贴图 + 中英 lang、`TileRtsNode`/`BlockRtsNode`/`RtsNodeAnchorTable` 模块持久化与原子安装/卸卡/掉落 | 兼容旧存档节点，CI 绿灯，客户端进服自动上传 `bface:*` 且不掉帧 |
| **M2 GT5U 反射控制、批量调度服务、AE 契约联动与 `rts.marker.v1`** | `GtApiProbe`/`Gt5uReflectAdapter` 增补控制与 6 项维护明细、`RtsControlService`（边界/模块/私有锁/上限/限流/审计）、`RtsAeBridgeService`（零 `ext.ae` 导入）、`RtsMarkerStore` + `rts.marker.v1` + `RtsControlUnitTest` | `verifyCoreBoundary` 绿灯（零跨扩展导入），纯 Java 单测覆盖模块门禁、私有锁拒绝、越界零熔断、64 台批控限额、AE 降级、`rts.marker.v1` |
| **M3 网页双模式渲染（真实方块贴图图集 ↔ 工业战术简模）+ 正交/透视双相机** | `RtsTextureAtlas.ts` 动态 1024×1024 UV 图集 + `RtsSceneRenderer.ts` 贴图/简模双材质管线 + 3D 悬浮机器徽章 + 45° 正交/透视无缝切换 | 贴图模式呈现真实 MC 像素质感，无客户端时平滑回退纯色，L1 自动切换战术简模，主壳 `index.js.gz < 15 KiB` |
| **M4 经典 RTS 操控、底部指挥栏、2D 战术小地图与三级战争迷雾** | 左键拖框多选、双击选同类、`Ctrl+1..9` 编队、右键上下文指令菜单、`RtsCommandBar`、`RtsAeRestockModal`、`RtsMinimap`、`RtsFogMemory`（IndexedDB 历史记忆） | 50 轮 AE↔RTS 切换零显存/事件/IndexedDB 句柄泄漏，稳态带宽仍 < 5 KB/s |
| **M5 候选包 CI → 本地 GTNH 2.9.0 实机 & 浏览器验收 → 同哈希正式发布 `v1.0.0-alpha.7`** | 严格按 M07 先验后发：下载 CI 候选 JAR 记录 SHA-256 → 双端部署本地测试服实测 U1–U10 → 全部通过后用**同一份 JAR** 发布 `v1.0.0-alpha.7` | 正式 Release 与验收候选包 SHA-256 完全一致 |

### 量化验收 Checklist（U1–U10）

- [ ] **U1. 边界门禁与零耦合**：`verifyCoreBoundary` 全绿；`ext.rts` 零 `ext.ae` 导入；`core/spi` 零破坏性变更；全部旧单测 + 新 `RtsControlUnitTest` 通过；主壳 `index.js.gz < 15 KiB`。
- [ ] **U2. 模块卡生命周期与门禁**：实测 `meta 3/4/5` 三种模块卡安装、潜行卸卡、破坏掉落与重启持久化；未插软锤卡时网页灰显提示且后端拒绝越权调用（不触发熔断）；OP 关闭 `requireNodeToolModules` 后可立即解锁。
- [ ] **U3. 真实方块贴图图集与双模式切换**：客户端在线时草方块/石头/AE 控制器/GT 机器在 3D 沙盘中渲染真实像素面贴图；一键切至「工业战术简模」立即生效并呈现清晰轮廓线与状态徽章；无客户端离线缓存缺失时优雅回退 `MapColor` 且零 404/报错。
- [ ] **U4. 经典 RTS 操控体验**：验证 45° 正交 ↔ 透视平滑切换、左键拖框批量选中多台机器、双击选同类、`Ctrl+1..9` 编队与双击飞抵、中键/WASD 平移、右键弹出战术菜单（旋转视角不误触菜单）。
- [ ] **U5. 2D 战术小地图与三级战争迷雾**：验证右下角小地图实时绘制地形、视野圈、移动锚点、机器红/黄/绿点与视锥框；点击/拖拽小地图瞬间移动镜头；切出视野或重开网页后已探区域以灰暗历史快照保留。
- [ ] **U6. GT5U 批量软锤启停与安全锁**：实测框选多台 GT5U 单机/多方块一键软锤暂停与恢复，3D 光环与机器状态实时联动刷新；验证 GT `privateAccess` 私有机器拒绝非所有者普通玩家控制；验证单批 > 64 台或高频刷接口被正确限流拒绝。
- [ ] **U7. 维护明细诊断与调校工具**：实测检视未成型/缺维护多方块准确列出 6 项维护工具状态，并实测远程消音、批处理开关、模式切换与手动结构重检；验证 `fix_maintenance` 在 `allowRemoteMaintenanceFix=false` 时严格拒绝。
- [ ] **U8. 跨扩展 AE 补货联动**：选中机器点击「AE 补货」，通过 `ae.storage.query.v1` 查库存并通过 `ae.craft.v1` 下单成功，订单出现在 AE-2 历史记录中；禁用 `ext.ae` 后 RTS 沙盘完全不受影响并优雅隐藏补货入口。
- [ ] **U9. 战术标记/规划区与 `rts.marker.v1`**：在沙盘右键插集结点、警报点与规划区，验证 3D 与小地图同步渲染且重启存档持久化；验证 `ExampleExtension` 通过 `rts.marker.v1` 可读写标记且宿主可信 `callerExtId` 不可伪造。
- [ ] **U10. 性能、显存与同哈希发布**：开启真实贴图 + 小地图后 60 FPS 流畅、稳态带宽 < 5 KB/s、50 轮切换零显存泄漏、停服秒退；使用通过 U1–U9 验收的**同一份候选 JAR** 发布 `v1.0.0-alpha.7`。
