# GridDeck Ext VEH-1 实施任务书 — `ext.vehicle` 飞行/悬停无人机扩展

- **文档版本**：v1.0
- **对应发布版本**：`v1.0.0-alpha.8`
- **基线依赖**：GridDeck Core API v2（`1.0.0-alpha.6+`，**Core 零改动**）；可选软依赖 `rts.anchor.v1` 与 `rts.marker.v1`（装有 `ext.rts` 时自动接入 3D 沙盘移动视野，未装或禁用 `ext.rts` 时仍可完全独立运行）
- **目标环境**：GT New Horizons 2.9.0+（MC 1.7.10 · Forge `10.13.4.1614` · Java 25 / lwjgl3ify · Jabel Java 8 字节码 · 零 Mixin）
- **包边界红线**：`ext/vehicle/` 内 **严禁** 出现任何 `com.general000.griddeck.ext.rts.*` 或 `ext.ae.*` 导入；所有跨扩展协作 100% 通过 Core `ContractBus` 完成，由 `verifyCoreBoundary` 编译期硬门禁强制校验。

---

## 1. 目标与核心定位

遵循 `GridDeck-需求与技术方案-v1.4.md` 决议 D2（**载具是独立扩展，不属于主体，也不硬耦合于 RTS**）：

1. **先做飞行/悬停无人机（VEH-1）**：避开 MC 1.7.10 原版地面寻路在 GT 管道/线缆密集厂房中卡死的顽疾，采用确定性 3D 悬停与自动爬升避障飞控。
2. **双模式运行（独立机库 + RTS 沙盘联动）**：
   - **独立运行（无 `ext.rts`）**：提供独立懒加载网页面板 `vehicle.hangar`（「无人机机库」），支持编队管理、电量/姿态遥测、输入坐标或预设航点飞行、多点自动巡航（Patrol）、低电/一键返航（RTH）、改名与 OP 配额配置。
   - **联动作战（有 `ext.rts`）**：每台已加载在线的无人机通过 `rts.anchor.v1` 自动注册一个**移动小半径锚点**（`mobile:vehicle:<droneId>`，Mk.I `r=12` / Mk.II `r=16`），实时单调续租更新坐标，**绝不强制加载区块**；在 `RTS 指挥沙盘` 中支持 3D 无人机模型与航迹渲染、小地图标绘、选中/编队、**右键地形/机器派遣飞行**、**一键派遣至战术标记**以及**实时跟随无人机视角**。
3. **严格服务端校验与性能护栏**：
   - 归属权（仅所有者或 OP 可操控/改名/召回）、电量续航与基座自动充电、目标坐标合法性与单次航程上限、玩家/全局数量上限、每会话指令限流与审计日志全部在服务端强制执行。
   - 零订阅休眠：无前端订阅 `ext.vehicle:fleet:live` 时不推送任何遥测帧；无人机飞至未加载区块边缘自动悬停（`EDGE_HOLD`），零隐式加载区块。

---

## 2. 游戏内实体、物品与渲染设计（M1）

### 2.1 `ItemScoutDrone`（`griddeck:scout_drone`）
| Meta | 名称（中文 / 英文） | 视野半径 | 最大能量 | 巡航速度 | 特性 |
|---:|---|---:|---:|---:|---|
| `0` | 侦察无人机 Mk.I / Scout Drone Mk.I | `12` 格 | `100,000` | `0.30` 格/tick（6 格/秒） | 定点悬停、单点飞往、一键返航 |
| `1` | 工业巡检无人机 Mk.II / Industrial Scout Drone Mk.II | `16` 格 | `400,000` | `0.45` 格/tick（9 格/秒） | 额外支持多点循环巡航（Patrol，最多 12 个航点） |

- **部署**：游戏内手持右键任意方块表面，在 `(x+0.5, y+1.5, z+0.5)` 生成 `EntityScoutDrone`，绑定 `ownerName` 与返航基座 `homePos`，恢复物品 NBT 中保留的 `droneId`/`name`/`energy`（无则新建 12 位唯一 ID）。
- **回收**：所有者或 OP 游戏内潜行空手右键无人机，安全收回为携带原 NBT 状态的 `ItemScoutDrone`（背包满则安全掉落至玩家脚下），同时立即注销其 `rts.anchor.v1` 移动锚点。

### 2.2 `EntityScoutDrone extends Entity`
- 在 `VehicleExtension.onRegister()`（`preInit`）注册 `EntityRegistry.registerModEntity(..., "scout_drone", 0, GridDeckMod.instance, 96, 2, true)`，确保禁用扩展绝不丢存档实体。
- **状态机（`DroneMode`）**：`IDLE_HOVER`（悬停待命）、`MOVING`（飞往目标）、`PATROL`（多点巡航）、`RETURNING`（返航/低电自动返航）、`EDGE_HOLD`（抵达已加载区块边缘悬停）、`LOW_BATTERY`（零电保护悬停）。
- **3D 避障与零隐式加载飞控**：
  1. 若目标点或前进一步所在区块未加载（`!world.blockExists(nx, ny, nz)`），立即切入 `EDGE_HOLD` 悬停并等待区块加载或新指令，**绝不触发隐式加载区块**。
  2. 若水平前进格有实心阻挡方块（`blocksMovement()`），自动先向上爬升（每次最高越障 `+8` 格，受 `y <= 254` 限制）越过厂房墙体、管道桥架与多方块结构后再水平巡航，接近目标 XZ 后平滑下降至目标 Y。
  3. 距离 `homePos <= 3.5` 格时自动充电（`+250` 能量/tick）；电量低于 `15%` 自动进入 `RETURNING` 返航（若 OP 开启 `infiniteEnergy=true` 则不扣电）。
- **客户端四旋翼渲染（`RenderScoutDrone`，`@SideOnly(Side.CLIENT)`）**：
  - 在 `ClientProxy.onInit()` 注册，严禁服务端加载任何 `net.minecraft.client.*` 类。
  - 纯 GL11 工业四旋翼建模：深钢主体机舱、4 条对角机臂、4 组高速旋转桨叶、随状态变色的核心 LED（青色悬停 / 翠绿巡航 / 琥珀返航或边缘待命 / 红色低电）及平滑上下悬停呼吸动画。

---

## 3. 服务端架构、契约联动与 RPC 协议（M2）

### 3.1 包结构与边界
- `ext/vehicle/model/`：`DroneInfo`、`DroneWaypoint`、`DroneMode`
- `ext/vehicle/bridge/`：`VehicleWorldBridge`、`Vehicle1_7_WorldBridge`、`EntityScoutDrone`、`ItemScoutDrone`、`DroneSaveIndex`（按存档 `<worldDir>/data/griddeck_vehicles.json` 隔离持久化）
- `ext/vehicle/service/`：`VehicleSettingsStore`（`config/griddeck/ext/vehicle/settings.json`）、`VehicleRtsAnchorSync`（零 `ext.rts` 导入，纯 `ContractBus` 驱动 `rts.anchor.v1` 注册/心跳/更新/注销与自动重连恢复）、`VehicleFleetCoordinator`（指令校验、限流、审计、零订阅休眠遥测广播、`vehicle.fleet.v1` 契约）
- `ext/vehicle/VehicleExtension.java`：注册至 `META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension`
- `client/render/RenderScoutDrone.java`：客户端专属渲染器（由 `ClientProxy` 挂载）

### 3.2 `rts.anchor.v1` 移动锚点联动状态机（`VehicleRtsAnchorSync`）
- 每台在线（已加载区块）无人机独立维护租约句柄：`anchorId`（`mobile:vehicle:<droneId>`）、`leaseToken`、`generation`、`updateSeq`、`lastSentX/Y/Z/Radius/Name`、`lastRenewNanos`。
- **触发时机**：
  - 无人机上线且 `ctx.contracts().isAvailable("rts.anchor.v1")` → 调用 `register`（`id = droneId`, `radius = min(drone.radius, cfg.maxMobileRadius)`, `ttlMs = 30000`）。
  - 坐标位移 `>= 1` 格、或名称/半径变更、或距离上次续租 `>= 10s` → 以严格递增 `updateSeq` 调用 `update`。
  - 若 `update` 返回 `not_found` / `stale_generation`（例如 `ext.rts` 重载过）→ 自动清除旧句柄并重新 `register`。
  - 无人机回收、销毁、区块卸载、停服（`onServerStopping()`）或 `ext.vehicle` 禁用（`onDisable()`）→ 立即调用 `unregister` 释放移动锚点。

### 3.3 文本 RPC 列表（前缀 `ext.vehicle.`）
| RPC | 权限 | 说明 |
|---|---|---|
| `fleet.list` | 所有玩家 | 返回本存档所有无人机列表（含在线/离线、归属、电量、模式、航点、关联 `anchorId`）、`rtsAvailable`、全局配额设置 |
| `drone.spawn` | **仅 OP** | 便捷在指定坐标/锚点附近投放测试无人机（支持自动化验收与管理员快速部署，遵守全局配额） |
| `drone.command` | 所有者 / OP | 对 1..16 台选中无人机下发指令：`move`（含编队扇形偏移防重叠）、`hover`、`rth`、`patrol_set`（设置航点并循环巡航）、`patrol_clear`、`recall`（回收销毁并注销锚点） |
| `drone.rename` | 所有者 / OP | 重命名无人机（1..32 字符，同步更新 `rts.anchor.v1` 锚点名） |
| `settings.get` / `settings.set` | 全员可读 / OP 可写 | 配置 `maxDronesPerPlayer`（默认 4）、`maxDronesGlobal`（默认 16）、`maxMobileRadius`（默认 16）、`maxCommandDistance`（默认 256）、`infiniteEnergy`（默认 `false`） |

### 3.4 实时推送主题与档位参数
- **实时遥测主题**：`ext.vehicle:fleet:live`（`fleet.telemetry` 轻量 JSON 推送），**零订阅完全休眠**。
- **扩展自定义档位参数**：
  - `telemetryHz`（`INT`：L1=`1` / L2=`3` / L3=`5`，范围 `1..10`）
  - `showFlightPath`（`BOOL`：L1=`false` / L2=`true` / L3=`true`）
- **对外公开契约**：`vehicle.fleet.v1`（`ExecutionMode.MAIN_THREAD`，宿主校验 `callerExtId`），支持 `list` / `command`，附 `ExampleExtension` OP 专享验收入口 `ext.example.test_vehicle_fleet`。

---

## 4. 前端独立机库面板与 RTS 沙盘联动（M3 / M4）

1. **独立懒加载面板 `vehicle.hangar`（`VehicleHangarPanel.tsx`）**：
   - `App.tsx` 模块级常量懒加载 `loadVehiclePanel`，不增加主壳体积（主壳 `index-*.js.gz` 严守 `< 15 KiB`）。
   - 功能：无人机卡片列表（在线/离线状态、Mk.I/Mk.II、实时坐标、电量进度条、当前模式与航点）、多选与 `1..9` 机队编队（localStorage 持久化）、快速飞往 `(X, Y, Z)` 面板、多点巡航编辑器、一键悬停/返航/改名/回收、OP 投放与配额弹窗。
   - 当检测到 `ext.rts` 在线时，提供**「在 RTS 沙盘中追踪该机」**快捷跳转提示；当 `ext.rts` 禁用时页面 100% 正常工作无报错。
2. **RTS 沙盘零耦合可选联动（`RtsSandboxPanel.tsx` + `RtsSceneRenderer.ts` + `RtsMinimap.tsx`）**：
   - 仅当 `hello.extensions` 包含 `vehicle` 时激活订阅 `ext.vehicle:fleet:live`，无 `ext.vehicle` 时零请求、零渲染开销。
   - **3D 渲染**：在 3D 沙盘中渲染每台同维度在线无人机的发光四旋翼轮廓、选中外框、以及飞向目标的虚线航迹（受 `showFlightPath` 档位参数控制）。
   - **小地图**：在右下角 2D 战术小地图绘制醒目的品红/青色无人机三角标记与目标航线。
   - **操控与跟随视角**：
     - 左侧栏新增「无人机编队」快捷栏（点击选中、支持多选、一键切换 **「🎥 跟随视角」** 锁定镜头平滑追踪无人机飞行，并可一键切入该机移动锚点 `mobile:vehicle:<droneId>` 动态展开实时移动视野）。
     - 右键点击 3D 沙盘任意方块/机器弹出战术菜单时，新增 **「✈ 派遣选中无人机飞往此处」** 项；右侧「标记」页签每个战术标记新增 **「✈ 派机巡检」** 按钮。

---

## 5. 实机验收矩阵（M5 — 必须先过验收再同哈希发布）

| 编号 | 验收项 | 通过标准 |
|---|---|---|
| **V1** | 编译期边界与单元测试 | `verifyCoreBoundary`、`VehicleServicesUnitTest` 及全量 JUnit 全部通过，CI 全绿 |
| **V2** | 独立加载与热降级 | `ext.vehicle` 与 `ext.ae`、`ext.rts`、`ext.example` 同服稳定启用；禁用 `ext.rts` 时 `ext.vehicle` 无异常且 `vehicle.hangar` 正常工作 |
| **V3** | 实体投放与 `rts.anchor.v1` 自动注册 | 实机生成 Mk.II 无人机后自动在 `ext.rts.nodes.list` 出现 `mobile:vehicle:<id>` 锚点，半径受 `maxMobileRadius` 钳制 |
| **V4** | 3D 实机飞行、避障与移动锚点同步 | 下发 `move` 指令后，服务端实机实体真实移动至目标坐标，移动锚点坐标单调递增同步，且 `hasChunkLoader=false` |
| **V5** | 电量消耗、返航充电与多点巡航 | `move`/`patrol_set`/`rth` 实机验证电量正常变化、返航抵达 `homePos` 自动充电、低电/越界/超航程拦截 |
| **V6** | 归属权隔离与安全护栏 | 非所有者非 OP 玩家操控他人无人机返回 `forbidden` 业务错误（零熔断故障）；非 OP 无法调用 `drone.spawn` / `settings.set` |
| **V7** | 回收注销与停服清理 | `recall` 回收后实体消失、`rts.anchor.v1` 移动锚点立即移除；停服时无残留线程与异常 |
| **V8** | 公开契约 `vehicle.fleet.v1` | `ext.example.test_vehicle_fleet` 通过 Core `ContractBus` 调用通过（零 `ext.vehicle` 导入，非 OP 拒绝） |
| **V9** | 浏览器实机双面板验证 | `无人机机库` 面板与 `RTS 指挥沙盘` 无人机 3D 模型、航迹、小地图标记、右键派遣、跟随视角均渲染正常，零控制台报错、零 404/500、稳态带宽 `< 5 KB/s` |
| **V10** | 同哈希正式发布 | 使用通过 V1–V9 的同一 CI 产物（字节级一致 SHA-256）发布 `v1.0.0-alpha.8` Release |
