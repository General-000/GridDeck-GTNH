# GridDeck v2.5.x 实机兼容矩阵与反射桥自检记录

> 本文件记录 GridDeck `v2.5.0` / `v2.5.1 (Beta)` 在真实 **GT New Horizons 2.9.0**（Forge `10.13.4.1614` · `lwjgl3ify` · **JDK 25**）本地实机服务器上的逐项模组版本、反射桥自检状态与升级排障对照表。

---

## 1. 核心基线环境（纯原版 GTNH 2.9.0）

| 组件 | `modid` | 实测版本 | 反射桥名 | 实机状态 | 说明 |
|---|---|---|---|---|---|
| 整合包 / Minecraft / Forge | `Forge` | GTNH `2.9.0` / MC `1.7.10` / Forge `10.13.4.1614` | — | — | `lwjgl3ify` + JDK 25 运行时（Jabel 输出 Java 8 字节码） |
| Applied Energistics 2 | `appliedenergistics2` | `rv3-beta-1095-GTNH` | `ae/ae2` | `ACTIVE` | 现代 `IAEStack` / `AEStackTypeRegistry` / `IInterfaceViewable`；双端锚点与纯服务端无方块自动发现双路径验证 |
| GregTech 5 Unofficial | `gregtech` | `5.09.54.265` | `gt/gt5u` | `ACTIVE` | `IGregTechTileEntity` / `WirelessNetworkManager` / LSC / 电池箱 / 多方块维护与远程启停 |
| GregTech 配方引擎 | `gregtech` | `5.09.54.265` | `recipe/gt_recipes` | `ACTIVE` | `RecipeMap.ALL_RECIPE_MAPS`（实机采集 120,000 条 / 300 分块）+ 原版工作台/熔炉 |
| BetterQuesting | `betterquesting` | `3.8.92-GTNH` | `quest/betterquesting` | `ACTIVE` | UUID Base64-URL 官方汉化键（49 章 4,085 任务）、AE 原子扣交/领奖与队伍同步 |
| 3D RTS 指挥沙盘 | `griddeck` | `mc1.7.10` / `serverOnlyMode` | `rts/rts_nodes` | `ACTIVE` | 双端 `BlockRtsNode` 实体方块；纯服务端自动切换持久化虚拟坐标锚点 + `ForgeChunkManager` 按需租约 |
| 载具与无人机编队（实验） | `griddeck` | `mc1.7.10` | `vehicle/vehicle_entities` | `ACTIVE`（默认关） | 新服默认 `disabled`，开启后注册四旋翼无人机与重型履带车（纯服务端模式自动跳过实体注册） |

---

## 2. 14 个可选社区拓展模组实机联调矩阵（8 大可选扩展）

> **门控规则**：纯原版 GTNH 2.9.0 未安装以下模组时，对应扩展在 `ExtensionHost` 启动阶段直接进入 `WAITING_DEP` 静默休眠（零反射、零 Tick 消耗、网页入口完全隐藏）；安装对应模组后自动激活并在启动日志、`/gd ext list` 与「管理控制台 → 状态」输出如下自检报告。

实机验证汇总：**`total=20 (ACTIVE=20, FALLBACK=0, FAILED=0, SKIPPED=0)`**（2026-12-23，GTNH 2.9.0 + 14 拓展模组测试服）。

| 所属扩展 | 激活语义 | 目标 `modid` | 实测版本 | 反射桥名 | 实机状态 | 关键探测类 / API | 升级降级说明 |
|---|---|---|---|---|---|---|---|
| `ext.gtswn` | AND | `gtswn` | `v2.1.45` | `gtswn/gtswn` | `ACTIVE` | `MonitorApi` / `DeviceManager` (DIT) / 量子控制器 / 无线节点 | 若包名调整导致类未命中，降级为 `FALLBACK` 且不影响主服 |
| `ext.gtnl` | AND | `sciencenotleisure` | `0.2.7` | `gtnl/gtnl` | `ACTIVE` | 无限蒸汽 `WorldSavedData` / `WirelessNetworkManager` (ME) / 能量监视器 / 星辉升级树 | 4 个子系统独立探测，任一子系统缺类不影响其余子系统 |
| `ext.tst` | AND | `TwistSpaceTechnology` | `0.8.3` | `tst/tst` | `ACTIVE` | `DSP_DataStorageMaps`（7 星系戴森球 `BigInteger`）/ `WirelessDataPacket`（无线算力） | 戴森球与无线算力独立探测；太阳帆超容自动触发 `alerts.emit.v1` |
| `ext.gtmb` | AND | `gtmb` | `v0.3.62` | `gtmb/gtmb` | `ACTIVE` | 公共蓝图库引擎（`contract=1`）、蓝图结构解析、作业队列、崩溃恢复凭证 | 绝不从网页触发世界放置；写限速/配额强制防符号链接原子替换 |
| `ext.storage_plus` | **OR** | `functionalstorage` | `1.2.3-local16-highlight` | `storage_plus/functionalstorage` | `ACTIVE` | `DrawerControllerTile` / `AdaptiveMatrixTile` / `ControllableDrawerTile` / `IBigFluidHandler` / `EnderSavedData` | 若升级变更 `common.tile.*` 包路径，自动回退按类名前缀匹配 (`FALLBACK`) |
| `ext.storage_plus` | **OR** | `ae2patterngen` | `1.7` | `storage_plus/ae2patterngen` | `ACTIVE` | `storage.RecipeCacheService` / `storage.PatternStorage` / `encoder.PatternEncoder` | 批量生成硬上限 64 份/次；类变更时优雅降级只读状态 |
| `ext.storage_plus` | **OR** | `aeinfinitycell` | `1.0.7` | `storage_plus/aeinfinitycell` | `ACTIVE` | `InfinityCellStorage` + 存档 `.dat` 孤儿盘只读审计 | 磁盘 `.dat` 审计纯只读不删文件 |
| `ext.storage_plus` | **OR** | `ae2thing` | `1.2.15-pre3` | `storage_plus/ae2thing` | `ACTIVE` | `StorageManager` / `TileWirelessDistributor` / `CraftingDebugHelper` | 与 `wtct` 联合提供无线拓展拓扑 |
| `ext.storage_plus` | **OR** | `wtct` | `1.0.63-rc1` | `storage_plus/wtct` | `ACTIVE` | `common.nethub.NetHubStorage` / `util.PatternMappingStore` | 类变更时自动回退只读状态探测 |
| `ext.gtsr` | AND | `gtsr` | `v1.21.1` | `gtsr/gtsr` | `ACTIVE` | 全部 5 类控制器：`SteamHub` / `WaterHub` / `DrillingHub` / `LogisticsCluster` / `TCDS` | 已从网页侧屏蔽传送与回收等高危操作 |
| `ext.dh` | AND | `distanthorizons` | `3.3.5-dev` | `dh/distanthorizons` | `ACTIVE` | `SharedApi` / `ThreadPoolUtil`(6/6) / `WorldChunkUpdateManager` / `ServerPlayerStateManager` / `dh_sqlite.JDBC` | SQLite 强制只读 + 30s 缓存异步扫描；全接口仅 OP 可用 |
| `ext.addons` | **OR** | `programmablehatches` | `0.2.1p9` | `addons/programmablehatches` | `ACTIVE` | 6/7 核心类（含区块锚告警器 `TileAnchorAlert` 与总成类） | 已加载区块有界扫描（上限 20,000 TE） |
| `ext.addons` | **OR** | `MessTech` | `3.4` | `addons/messtech_reactor` | `ACTIVE` | `com.MessTech.common.machine.MTReactor`（热页温度、熔毁倒计时、两步确认紧急停堆） | 若未来拆包可自动回退 `com.MessTech.*` 动态匹配 |
| `ext.addons` | **OR** | `123technology` | `2.3.0` | `addons/oth_123tech` | `ACTIVE` | 诗云轨道纠缠点数据 + `OTEVoidNexusMatrix`（8/8 遥测方法） | 纯只读遥测，零写操作 |

---

## 3. 模组升级后如何自检

1. 更新整合包内任意模组后重启服务端，在游戏内或控制台执行 `/gd ext list`，或打开网页「**管理控制台 → 状态 → 反射桥自检报告**」。
2. 若某项桥接由 `ACTIVE` 变为 `FALLBACK` 或 `FAILED`，单扩展舱壁隔离会保证其余 19 个模块与主服稳定运行，不会导致崩服；请将自检表中的 **探测版本** 与 **详情** 提交至 Issue 即可快速补齐新版本类路径。
