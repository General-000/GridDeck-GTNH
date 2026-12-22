# GridDeck 2.0 · Wave 2 任务书（纯 GTNH 2.9.0 原版：`ext.gt` + `ext.ae` 终极强化 + 3D RTS 深度联动）

> **目标版本**：`v2.0.0-alpha.2` · **严格限定**：仅对接 GTNH 2.9.0 官方原版模组（`GT5-Unofficial` 含 `KekzTech(LSC)`、`Applied-Energistics-2`、`AE2FluidCraft`、`ThaumicEnergistics` + `Thaumcraft`、`Opis`），**零额外第三方 Mod 适配**，**零 Mixin**，`verifyCoreBoundary` 100% 通过。

## 1. 模块分工与零耦合边界

1. **`ext.gt` 新扩展 (`com.general000.griddeck.ext.gt.*`)**
   - 游戏内轻量物品 `ItemLinkScanner`（`griddeck:link_scanner`，零 TileEntity、零自定义渲染，右键扫描收藏方块/GT 机器/LSC/AE 设备并写入 `<worldDir>/data/griddeck_scanner.json`）。
   - `GtPowerService`：`ext.gt.power.snapshot` / `ext.gt.power.history` — 反射读取 GT5U 无线电网 `WirelessNetworkManager.getUserEU(UUID)`、已加载区块中的 `MTELapotronicSuperCapacitor`（LSC 存量/容量/入出 EU/t/无线模式）与电池箱，并通过 `ContractBus` 可选查询 `ae.power.query.v1`。
   - `GtMachineMonitorService`：`ext.gt.machines.list` / `ext.gt.machines.toggle` — 安全扫描已加载区块内 GT 单/多方块机器（进度、EU/t、6 项维护、停机原因、输入输出物品/流体，绝不隐式加载区块）。
   - `GtLinkScannerService`：`ext.gt.scanner.list|add|rename|delete|teleport` — 扫描书签管理、别名编辑与 OP 安全传送。
   - 公开契约：`gt.ops.refresh.v1`、`gt.power.query.v1`。

2. **`ext.ae` 终极强化 (`com.general000.griddeck.ext.ae.*`)**
   - 独立存储/流体/源质增强：`ext.ae.storage.overview`（多网络分开/合并）、`ext.ae.fluids.list|pin|history`（钉选流体趋势）、`ext.ae.essentia.list`（反射读取 `Thaumcraft Aspect` 真实 RGB 颜色、本源/复合分类）。
   - CPU 14 天历史与容量分析：`ext.ae.cpu.analytics`（持久化环形记录最长 14 天、并发峰值、P50/P95 耗时、严格 `unknown`/`truncated` 标记）。
   - 三栏样板工作台（纯原版 AE2 + AE2FC）：`ext.ae.pattern.overwrite`（原槽回写不耗新空白样板）、`ext.ae.pattern.swap`（跨接口/槽位交换）、`ext.ae.pattern.buffer.list|stash|pop`（54 格跨接口物理样板持久化缓存，绝非复制）。
   - 网络拓扑 4 视图：`ext.ae.topology.snapshot` — 频道预算逻辑图（控制器→32 致密干→4×8 智能车道→角色舱）、空间分区、P2P 频率配对表、2D 世界坐标分布（多方块聚合并支持一键跳转 3D RTS 沙盘）。
   - 公开契约：`ae.power.query.v1`。

3. **Web 2.0 新增独立专业面板 (`web/src/panels/gt/*`, `web/src/panels/ae/*`)**
   - `PowerPanel`、`GtMachinesPanel`、`LinkScannerPanel`、`AeFluidPanel`、`AeEssentiaPanel`、`AeTopologyPanel`、`AeCpuAnalyticsPanel`、`AePatternWorkbenchPanel`、`AeOrderingPanel`，全量支持 `onFocusInRts` 一键跳转 3D 指挥沙盘精准聚焦。
