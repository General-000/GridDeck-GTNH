# GridDeck v2.6.0 实机兼容矩阵与反射桥自检记录

> 本文件记录 GridDeck **`v2.6.0`**（Core API `v4` · 协议 `1.3`）在 **GT New Horizons 2.9.0**（MC `1.7.10` · Forge `10.13.4.1614` · `lwjgl3ify` · **JDK 25 / Jabel Java 8 字节码**）上的完整依赖兼容基线、20 条反射桥自检矩阵、`v2.6.0` 严格隔离与纯服务端模式差异说明，以及升级自检方法。
> 历史版本 `v2.5.x` 兼容表仍保留于 [COMPATIBILITY_v2.5.md](COMPATIBILITY_v2.5.md)。

---

## 1. 核心基线环境（纯原版 GTNH 2.9.0）

| 组件 | `modid` | 实测版本 | 反射桥名 | 实机状态 | 说明 |
|---|---|---|---|---|---|
| 整合包 / Minecraft / Forge | `Forge` | GTNH `2.9.0` / MC `1.7.10` / Forge `10.13.4.1614` | — | — | `lwjgl3ify` + JDK 25 运行时（Jabel 输出 Java 8 字节码，零 Java 9+ 标准库调用）；`verifyCoreBoundary` 禁止 `core/` 与非 `bridge/` 扩展代码引用 `net.minecraft.client.` / `org.lwjgl.`，杜绝无头专用服 `NoClassDefFoundError` |
| Applied Energistics 2 | `appliedenergistics2` | `rv3-beta-1095-GTNH` | `ae/ae2` | `ACTIVE` | 现代 `IAEStack` / `AEStackTypeRegistry` / `IInterfaceViewable`；纯服务端模式改由 `LoadedChunkTeScanner` 跨维度水平衡扫描 `ChunkProviderServer.loadedChunks`（完整覆盖非 Tick `TileCableBus` / `AEBaseTile` 且不饿死个人维度 DIM 180） |
| GregTech 5 Unofficial | `gregtech` | `5.09.54.265` | `gt/gt5u` | `ACTIVE` | `IGregTechTileEntity` / `WirelessNetworkManager` / LSC / 电池箱 / 多方块维护与远程启停；受 `v2.6.0` 永久严格多人归属隔离保护 |
| GregTech 配方引擎 | `gregtech` | `5.09.54.265` | `recipe/gt_recipes` | `ACTIVE` | `RecipeMap.ALL_RECIPE_MAPS`（实机采集 120,000 条 / 300 分块）+ 原版工作台/熔炉 |
| BetterQuesting | `betterquesting` | `3.8.92-GTNH` | `quest/betterquesting` | `ACTIVE` | UUID Base64-URL 官方汉化键（49 章 4,085 任务）、Virtual Escrow 原子 AE 扣交/退还与 `simulate_inject` 防溢领奖，严格按登录玩家/队伍隔离 |
| 3D RTS 指挥沙盘 | `griddeck` | `mc1.7.10` / `serverOnlyMode` | `rts/rts_nodes` | `ACTIVE` | 双端 `BlockRtsNode` 实体方块；纯服务端自动切换持久化虚拟坐标锚点 + `ForgeChunkManager` 按需租约（关闭 5s 释放）；视野节点与标记按归属隔离 |
| 载具与无人机编队（实验） | `griddeck` | `mc1.7.10` | `vehicle/vehicle_entities` | `ACTIVE`（默认关） | 新服默认 `ext.vehicle.enabled = false`；开启后注册四旋翼无人机与重型履带车（纯服务端模式自动跳过实体注册）；严格校验归属权 |
| 平台演示扩展 | `griddeck` | `mc1.7.10` | — | `DISABLED`（默认关） | `v2.6.0` 起 `ext.example` 默认关闭（`defaultEnabled = false`），仅开发/验收按需开启 |

---

## 2. 14 个可选社区拓展模组实机联调矩阵（8 大可选扩展）

> **零干扰门控规则**：纯原版 GTNH 2.9.0 未安装以下模组时，对应扩展在 `ExtensionHost` 启动阶段直接进入 `WAITING_DEP` 静默休眠（零 `onEnable`、零反射、零 Tick 消耗，4 个可选侧栏入口与嵌入卡片全部隐藏）；安装对应模组后自动激活并在启动日志、`/gd ext list` 与「管理控制台 → 状态」输出如下自检报告。

实机验证汇总：**`total=20 (ACTIVE=20, FALLBACK=0, FAILED=0, SKIPPED=0)`**（GTNH 2.9.0 + 14 拓展模组测试服）。

| 所属扩展 | 激活语义 | 目标 `modid` | 实测版本 | 反射桥名 | 实机状态 | 关键探测类 / API | 升级降级与 `v2.6.0` 隔离说明 |
|---|---|---|---|---|---|---|---|
| `ext.gtswn` | AND | `gtswn` | `v2.1.45` | `gtswn/gtswn` | `ACTIVE` | `MonitorApi` / `DeviceManager` (DIT) / 量子控制器 / 无线节点 | 若包名调整降级为 `FALLBACK`；网络/Profile 严格按归属过滤，OP 安全开关仅 `ADMIN_OP` |
| `ext.gtnl` | AND | `sciencenotleisure` | `0.2.7` | `gtnl/gtnl` | `ACTIVE` | 无限蒸汽 `WorldSavedData` / `WirelessNetworkManager` (ME) / 能量监视器 / 星辉升级树 | 4 个子系统独立探测；无线 ME 节点读写严格校验所有者归属 |
| `ext.tst` | AND | `TwistSpaceTechnology` | `0.8.3` | `tst/tst` | `ACTIVE` | `DSP_DataStorageMaps`（**7 大星系戴森球** `BigInteger`）/ `WirelessDataPacket`（无线算力） | 戴森球与无线算力独立探测；太阳帆超容自动触发 `alerts.emit.v1` |
| `ext.gtmb` | AND | `gtmb` | `v0.3.62` | `gtmb/gtmb` | `ACTIVE` | 公共蓝图库引擎（`contract=1`）、蓝图结构解析、作业队列、崩溃恢复凭证 | 绝不从网页触发世界放置；防符号链接原子替换；蓝图/作业遵循归属隔离与 OP 运维边界 |
| `ext.storage_plus` | **OR** | `functionalstorage` | `1.2.3-local16-highlight` | `storage_plus/functionalstorage` | `ACTIVE` | `DrawerControllerTile` / `AdaptiveMatrixTile` / `ControllableDrawerTile` / `IBigFluidHandler` / `EnderSavedData` | 经 `LoadedChunkTeScanner` 发现非 Tick 抽屉；抽屉查看与锁定遵循严格归属隔离 |
| `ext.storage_plus` | **OR** | `ae2patterngen` | `1.7` | `storage_plus/ae2patterngen` | `ACTIVE` | `storage.RecipeCacheService` / `storage.PatternStorage` / `encoder.PatternEncoder` | 批量生成硬上限 64 份/次；校验目标 AE 网络写权限 |
| `ext.storage_plus` | **OR** | `aeinfinitycell` | `1.0.7` | `storage_plus/aeinfinitycell` | `ACTIVE` | `InfinityCellStorage` + 存档 `.dat` 孤儿盘只读审计 | 磁盘 `.dat` 审计纯只读且仅 OP / 授权网络可见 |
| `ext.storage_plus` | **OR** | `ae2thing` | `1.2.15-pre3` | `storage_plus/ae2thing` | `ACTIVE` | `StorageManager` / `TileWirelessDistributor` / `CraftingDebugHelper` | 与 `wtct` 联合提供无线拓展拓扑，受网络 ACL 保护 |
| `ext.storage_plus` | **OR** | `wtct` | `1.0.63-rc1` | `storage_plus/wtct` | `ACTIVE` | `common.nethub.NetHubStorage` / `util.PatternMappingStore` | 类变更时自动回退只读状态探测 |
| `ext.gtsr` | AND | `gtsr` | `v1.21.1` | `gtsr/gtsr` | `ACTIVE` | 全部 5 类控制器：`SteamHub` / `WaterHub` / `DrillingHub` / `LogisticsCluster` / `TCDS` | 已屏蔽传送与回收等高危操作；全部读写受归属与 `AccessMode` 校验 |
| `ext.dh` | AND | `distanthorizons` | `3.3.5-dev` | `dh/distanthorizons` | `ACTIVE` | `SharedApi` / `ThreadPoolUtil`（**6 大线程池**）/ `WorldChunkUpdateManager` / `ServerPlayerStateManager` / `dh_sqlite.JDBC` | SQLite 强制只读 + 30s 缓存异步扫描；全接口声明 `ADMIN_OP` 仅 OP 可用 |
| `ext.addons` | **OR** | `programmablehatches` | `0.2.1p9` | `addons/programmablehatches` | `ACTIVE` | 6/7 核心类（含区块锚告警器 `TileAnchorAlert` 与总成类） | `LoadedChunkTeScanner` 有界公平扫描 |
| `ext.addons` | **OR** | `MessTech` | `3.4` | `addons/messtech_reactor` | `ACTIVE` | `com.MessTech.common.machine.MTReactor`（热页温度、熔毁倒计时、两步确认紧急停堆） | 反应堆状态与 SCRAM 操作均受归属隔离与二次确认保护 |
| `ext.addons` | **OR** | `123technology` | `2.3.0` | `addons/oth_123tech` | `ACTIVE` | 诗云轨道纠缠点数据 + `OTEVoidNexusMatrix`（8/8 遥测方法） | 纯只读遥测，零写操作 |

---

## 3. `v2.6.0` 纯服务端模式 (`compat.serverOnlyMode = true`) 兼容清单

| 维度 | 双端完整模式 (`false`) | 纯服务端模式 (`true`) |
|---|---|---|
| 原版无 Mod 客户端进服 | 不允许 | 允许（跳过自定义方块/物品/载具注册） |
| 32×32 像素物品/方块图标与 `zh_CN` 客户端回传 | 支持 | 跳过（服务端仍加载内置 `mods/*.jar` + `txloader` 汉化基线） |
| AE2 电网接入 | `ae_bridge` 物理方块（记录放置者归属） | 无方块自动扫描（`auto_<dim>_<x>_<y>_<z>`），**默认无主（仅 OP 可见）**，需由 OP 在「管理控制台 → 玩家网络」指派归属玩家 |
| 3D RTS 沙盘 | `rts_node` 物理方块 + 升级卡 | 持久化虚拟坐标节点（启动自动建出生点锚点）+ 按需区块租约 |
| 实验性载具 (`ext.vehicle`) | 可选开启 | 强制跳过实体注册 |
| 全部 8 个可选拓展模组 | 全功能可用 | 全功能可用（零新增方块/物品/实体） |

---

## 4. 模组升级后如何自检

1. 更新整合包内任意模组后重启服务端，在游戏内或控制台执行 `/gd ext list`，或打开网页「**管理控制台 → 状态 → 反射桥自检报告**」。
2. 若某项桥接由 `ACTIVE` 变为 `FALLBACK` 或 `FAILED`，单扩展舱壁隔离会保证其余模块与主服稳定运行，不会导致崩服；请将自检表中的 **探测版本** 与 **详情** 提交至 Issue 以便补齐新版本反射路径。
3. 如安装了新的可选社区拓展模组，正常重启服即可自动从 `WAITING_DEP` 切换为 `ENABLED`（也可使用 `/gd ext reload` 重新检查依赖）。
