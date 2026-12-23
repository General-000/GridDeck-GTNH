# GridDeck Ext VEH-2 实施任务书 — `ext.vehicle` 陆地载具、路径点导航与网页方向直控

- **文档版本**：v1.0
- **对应发布版本**：`v1.0.0-alpha.9`
- **基线依赖**：GridDeck Core API v2（**Core 零改动**）、`ext.vehicle` VEH-1（`1.0.0-alpha.8`，100% 向下兼容既有无人机存档与协议）；可选软依赖 `rts.anchor.v1` / `rts.marker.v1`
- **目标环境**：GT New Horizons 2.9.0+（MC 1.7.10 · Forge `10.13.4.1614` · Java 25 / lwjgl3ify · Jabel Java 8 字节码 · 零 Mixin）
- **包边界红线**：`ext/vehicle/` 内 **严禁** 任何 `ext.rts` / `ext.ae` 导入；客户端渲染严格限定于 `client/render/`（`@SideOnly(Side.CLIENT)`）。

---

## 1. 目标与核心能力

遵循 `GridDeck-需求与技术方案-v1.4.md` 第 10 节（**VEH-2 陆地载具：路径点导航、开阔地形移动、方向直控**）：

1. **统一空地载具体系（`vehicleClass`: `air` / `ground`）**：
   - 在不破坏 VEH-1 任何飞行无人机实体、存档与 RPC 的前提下，为 `ext.vehicle` 新增重型履带陆地载具，共用统一存档索引（`<worldDir>/data/griddeck_vehicles.json`）、统一 `rts.anchor.v1` 移动锚点同步、统一编队/权限/配额治理。
2. **确定性地形贴合与安全制动（无原版地面寻路卡死）**：
   - `EntityGroundRover extends Entity` 直接执行轻量化地面物理：平滑贴合地表、自动攀爬 1 格台阶、温和下坡（`<= 2` 格）、自动检测前方实心高墙/熔岩/深水/超过 3 格的悬崖，开阔地形自动尝试 ±35°/±70° 绕障，无法通过时安全进入 `OBSTACLE_HOLD`（障碍/危险制动），抵达未加载区块边缘严格进入 `EDGE_HOLD`（绝不隐式加载区块）。
3. **网页实时方向直控（WASD / 方向键 / 触屏方向盘）**：
   - 新增低延迟直控 RPC `ext.vehicle.vehicle.drive`（`throttle ∈ [-1, 1]`, `steer ∈ [-1, 1]`, `brake`），独立限流桶（每会话 40 次/10 秒，支持流畅 5–8 Hz 按键驾驶）。
   - **650ms 失联自动刹车护栏（Dead-Man Switch）**：松开按键或断网超过 650ms 自动平缓刹停并切回 `IDLE_HOVER`/待命，绝不会失控冲入熔岩或悬崖。
4. **双面板协同体验**：
   - **独立机库（`vehicle.hangar`）**：支持「全部 / ✈ 无人机 / 🚜 陆地载具」筛选、Mk.I/Mk.II 履带车投放、16 航点路径巡航编辑，以及内置 **WASD + 刹车驾驶台**。
   - **RTS 沙盘（`rts.sandbox`）**：3D 视口以装甲履带车（含雷达与朝向箭头）区分于空中四旋翼，小地图以琥珀色方块标绘；左侧载具编队栏新增 **「🎮直控」** 按钮，开启后自动绑定 3D 跟随镜头 + WASD/悬浮方向盘实时驾驶陆地载具穿越工厂并实时展开移动视野！

---

## 2. 游戏内实体、物品与客户端渲染（M1）

### 2.1 `ItemGroundRover`（`griddeck:ground_rover`）
| Meta | 名称（中文 / 英文） | 视野半径 | 最大能量 | 最高车速 | 特性 |
|---:|---|---:|---:|---:|---|
| `0` | 重型履带巡逻车 Mk.I / Heavy Patrol Rover Mk.I | `14` 格 | `600,000` | `0.26` 格/tick（5.2 格/秒） | 1 格爬阶、16 航点路径巡航、WASD 方向直控 |
| `1` | 重型工程勘探车 Mk.II / Heavy Engineering Rover Mk.II | `18` 格 | `1,500,000` | `0.34` 格/tick（6.8 格/秒） | 更大移动视野、高速巡航、长续航、WASD 方向直控 |

- 潜行空手右键实体可安全回收为保留 `droneId`/`name`/`energy`/`tier` 的物品（仅所有者或 OP）。

### 2.2 `EntityGroundRover` 地面物理与安全状态机
- 新增 `DroneMode` 状态：`DIRECT_DRIVE`（直控驾驶中）、`OBSTACLE_HOLD`（前方障碍/悬崖/危险制动）。
- **每 tick 地面步进流程**：
  1. 能量管理：距 `homePos <= 4.0` 格自动快充（`+400/tick`）；待机 `1/tick`，行驶 Mk.I `5/tick` / Mk.II `8/tick`；电量 `< 15%` 自动返航（`infiniteEnergy=true` 时免耗电）。
  2. 危险与地形探测：前进目标格 `(nx, y, nz)` 所在区块未加载 → 立即 `EDGE_HOLD`；检测到熔岩/水体或前方跌落超过 3 格悬崖 → 立即制动（直控前进受阻不坠崖，自动寻路尝试 ±35°/±70° 侧向绕行，均不可行则切入 `OBSTACLE_HOLD`）。
  3. 攀爬与贴地：目标格脚部有实心方块且上方 2 格通畅 → 自动平稳爬升 1 格台阶；脚下悬空 1..2 格 → 自动平稳下落贴合地面。
- **客户端履带车模型（`RenderGroundRover`，`@SideOnly(Side.CLIENT)`）**：
  - 双侧深钢履带 + 随行进滚动的履带齿块、装甲底盘、倾斜驾驶舱与双前照灯、顶置旋转雷达碟、型号涂装条（Mk.I 琥珀橙 / Mk.II 亮青金）与实时状态 LED。

---

## 3. 服务端统一抽象与直控协议（M2）

- 新增 `GridDeckVehicleEntity` 接口统一承载 `EntityScoutDrone` 与 `EntityGroundRover`，`DroneSaveIndex` 无缝持久化 `vehicleClass`（旧存档无该字段自动默认 `"air"`）。
- `VehicleSettingsStore` 默认 `maxMobileRadius = 18`（钳制 `6..32`），完整释放 Mk.II 履带车 `r=18` 移动视野。
- 新增 RPC **`ext.vehicle.vehicle.drive`**：
  - 参数：`{ droneId, throttle (-1..1), steer (-1..1), brake (boolean) }`
  - 校验：所有者/OP 归属校验、实体在线校验、仅允许陆地载具直控（空中无人机返回 `ground_only` 提示）、独立高频限流桶（40 次/10 秒，不挤占编队指令桶）。
- `ext.vehicle.drone.spawn` 新增可选参数 `vehicleClass: "air" | "ground"`（默认 `"air"`）。
- `vehicle.fleet.v1` 契约输出新增 `airCount`、`groundCount` 与每条记录的 `vehicleClass`。

---

## 4. 实机验收矩阵（M5 — 先过验收再同哈希发布）

| 编号 | 验收项 | 通过标准 |
|---|---|---|
| **G1** | 编译边界与单测 | `verifyCoreBoundary`、`VehicleServicesUnitTest`（含 VEH-2 陆地直控与空地混编用例）全绿 |
| **G2** | 向下兼容回归 | 既有 VEH-1 飞行无人机（`工业巡检一号`）在升级后完整保留、照常巡航与同步移动锚点 |
| **G3** | 陆地载具投放与移动锚点 | 实机投放 Mk.II 履带车并自动注册 `mobile:vehicle:<id>`（`r=18`, `hasChunkLoader=false`） |
| **G4** | 开阔地形路径点导航 | 下发 `move` 与 `patrol_set` 指令，履带车真实贴地行驶、跨台阶并同步移动锚点坐标 |
| **G5** | 网页方向直控与自动刹车 | 发送 `vehicle.drive`（前进+转向）验证真实位移与偏航角变化；停止输入 > 700ms 后自动触发 Dead-Man 刹停 |
| **G6** | 安全与权限护栏 | 非所有者/非 OP 调用 `vehicle.drive` 返回 `forbidden`（零熔断）；对空中无人机调用返回 `ground_only` |
| **G7** | 回收注销与公开契约 | 回收履带车后移动锚点立即移除；`ext.example.test_vehicle_fleet` 正确返回 `airCount` / `groundCount` |
| **G8** | 浏览器双面板实机验收 | `无人机机库` 筛选栏 + WASD 驾驶台与 `RTS 指挥沙盘` 3D 履带车模型 + 左侧 **`🎮直控`** 悬浮方向盘 + 跟随视角全程零报错、零 404/500、稳态带宽 `< 5 KB/s` |
| **G9** | 同哈希正式发布 | 使用通过 G1–G8 的同一 CI 产物（字节级一致 SHA-256）发布 `v1.0.0-alpha.9` Release |
