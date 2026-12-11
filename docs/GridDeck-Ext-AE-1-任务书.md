# GridDeck · `AE-1`（`ext.ae` 只读终端扩展）实施任务书

> **基线文档**：`GridDeck-需求与技术方案-v1.4.md`（定稿基线）· `GridDeck-Core-P0-任务书.md`（P0 已验收通过）  
> **目标版本**：`griddeck-1.0.0-alpha.2`（挂接在 GridDeck Core API `v1` 之上的**第一个真实业务扩展**）  
> **适用环境**：主攻 GTNH 2.9.0 / 2.9.2（`Applied-Energistics-2-Unofficial rv3-beta-1095-GTNH`），读路径源码级前向兼容 GTNH 2.10（`Applied-Energistics-2-NH`）  
> **交付边界**：**`ext.ae` 只读全链路**（AE 网络中枢方块、统一物品/流体/源质读取、已装终端检测、真实 32×32 游戏图标、拼音检索、进出速率、30 分钟趋势、规模自动分级 + `L1/L2/L3/Custom`、零订阅休眠、对外只读契约 `ae.storage.query.v1`）  
> **明确不在本阶段（归 `AE-2`）**：远程合成模拟与下单、鼠标中键下单弹窗、递归材料树、CPU 暂停/取消、ME 接口样板页、下单历史、`ae.craft.v1` 契约

---

## 1. 开工前技术核实：GTNH 2.9.0 vs 2.10（`AE2-NH`）逐方法对比

已于 **2026-12-11** 通过本地 `appliedenergistics2-rv3-beta-1095-GTNH.jar`（`javap`）与 `GTNewHorizons/Applied-Energistics-2-NH` 最新仓库源码逐方法核验，结论如下：

| 接口 | 核心方法 | GTNH 2.9.0 (`rv3-beta-1095`) | GTNH 2.10 (`AE2-NH`) | AE-1 编码规范 |
|---|---|---|---|---|
| `AEStackTypeRegistry` | `getSortedTypes()` / `getAllTypes()` / `getType(String)` | ✅ 存在 | ✅ 签名完全一致 | **唯一遍历入口**：循环 `getSortedTypes()` 自动支持物品、流体（AE2FC）、源质（ThaumicEnergistics）及未来自定义栈，**零第三方附属硬编码** |
| `IStorageMonitorable` | `getMEMonitor(IAEStackType<?>)` | ✅ `default IMEMonitor<?>` | ✅ 签名完全一致 | **强制使用 `getMEMonitor(type)`**，不再写旧版 `getItemInventory()` + `getFluidInventory()` 双套分支 |
| `IMEMonitor` | `getStorageList()` | ✅ `IItemList<T>` | ✅ 签名完全一致（`getAvailableItems` 已标 `@Deprecated`） | **只调用 `getStorageList()`**，远离 2.10 `@Deprecated` 方法 |
| `IAEStack` | `getStackSize()` / `isCraftable()` / `getStackType()` / `getDisplayName()` / `getUnlocalizedName()` / `getModId()` / `getItemStackForNEI()` / `hasTagCompound()` / `getTagCompound()` / `isItem()` / `isFluid()` | ✅ 全部存在 | ✅ 签名完全一致 | 统一按 `IAEStack<?>` 映射为内部纯 Java DTO `AeStackEntry` |
| `IAEStackType` | `getId()` / `getDisplayName()` / `getDisplayUnit()` / `getAmountPerUnit()` | ✅ 存在 | ✅ 存在 | 用 `getId()`（如 `item` / `fluid` / `essentia`）与 `getDisplayUnit()` 动态分类和格式化数量 |
| `IEnergyGrid` | `getIdlePowerUsage()` / `getAvgPowerUsage()` / `getAvgPowerInjection()` / `isNetworkPowered()` / `getStoredPower()` / `getMaxStoredPower()` | ✅ 存在 | ✅ 签名 100% 一致 | 功耗与储能读取 2.9.x / 2.10 通用 |
| `IGridNode` / `IGrid` | `getMachinesClasses()` / `getMachines(Class)` / `isActive()` / `meetsChannelRequirements()` | ✅ 存在 | ✅ 一致 | 用于终端探测与网络节点数统计 |

> **核实结论**：AE-1 只读路径在 2.9.0 与 2.10 之间 **100% 非弃用 API 对齐**，无需现在维护两套实现；仍全部隔离在 `ext/ae/bridge/` 内并保留 `AeApiProbe` + `FallbackAeBridge` 兜底。

---

## 2. 包结构、隔离笼与依赖规范

### 2.1 后端目录树（`src/main/java/com/general000/griddeck/ext/ae/`）

```text
ext/ae/
├── AeExtension.java                 # 实现 GridDeckExtension（id="ae"，注册服务、参数、契约、方块）
├── model/                           # 纯 Java DTO（严禁 import appeng.*）
│   ├── AeNetworkSummary.java        # bridgeId、名称、维度坐标、在线/供电、功耗、节点数、规模等级
│   ├── AeStackEntry.java            # key、stackType、displayName、modId、regName、meta、count、craftable、flowPerSec、iconKey
│   ├── AeTerminalInfo.java          # 终端类型（crafting/item/fluid/pattern/interface/essentia/wireless）、数量、在线数
│   ├── AeMetricsPoint.java          # 30 分钟滚动点（时间戳、avgPower、storedPower、entryCount）
│   └── AePageResult.java            # L1 服务端分页检索返回体（items、total、page、pageSize、rev）
├── service/                         # 纯业务逻辑（verifyCoreBoundary 强制严禁 import appeng.*）
│   ├── AeNetworkManager.java        # 管理所有中枢锚点、零订阅休眠开关、时间片采样调度
│   ├── AeDeltaEngine.java           # 物品哈希表比对 -> 生成增量 {upserts, removals} 与递增 rev
│   ├── AeQueryService.java          # L1 服务端分页/关键字/拼音/栈类型/排序过滤
│   ├── AeFlowRateTracker.java       # 20 秒滑窗计算进出速率（items/s），响应 flowRate 档位开关
│   ├── AeMetricsHistory.java        # 30 分钟（每 10 秒 1 点，最多 180 点）内存滚动趋势
│   └── AeScaleProfiler.java         # 按存储种类/节点数评定 SMALL/MEDIUM/LARGE/MEGA 并调 ctx.reportScale
└── bridge/                          # ★ verifyCoreBoundary 强制唯一允许 import appeng.* 的隔离笼
    ├── AeBridge.java                # 面向 service/ 的纯 DTO 门面
    ├── spi/
    │   ├── StorageReader.java       # 统一 IAEStack 存储快照读取接口
    │   ├── TerminalInspector.java   # 已挂载终端探测接口
    │   └── PowerReader.java         # 功耗/储能/节点规模读取接口
    ├── block/
    │   ├── BlockAeBridge.java       # AE 网络中枢方块（经 RegistrationContext 注册，停用时安全保留）
    │   ├── ItemBlockAeBridge.java   # 带中文提示的 ItemBlock
    │   ├── TileAeBridge.java        # 接入 ME 网格的 TileEntity（支持命名、NBT 持久化、网络注册）
    │   └── BridgeAnchorRegistry.java # 线程安全中枢注册表（按 dim:x:y:z 索引）
    ├── impl/
    │   ├── Ae2_9x_StorageReader.java    # 循环 AEStackTypeRegistry.getSortedTypes() + getMEMonitor(t).getStorageList()
    │   ├── Ae2_9x_TerminalInspector.java # 扫描网络中已装终端（兼容 AE2 / AE2FC / ThaumicEnergistics / 无线）
    │   └── Ae2_9x_PowerReader.java      # IEnergyGrid + IGrid 节点计数
    └── compat/
        ├── AeApiProbe.java          # 探测 Loader.isModLoaded("appliedenergistics2") 与关键方法，裁剪 capabilities
        └── FallbackAeBridge.java    # 未装 AE2 或探测失败时安全降级（不崩溃、不拖累 Core）
```

### 2.2 前端目录树（`web/src/panels/ae/` · 动态 `import()` 懒加载）

```text
web/src/panels/ae/
├── AeTerminalPanel.tsx              # 主视图：网络选择器、已装终端条、搜索/筛选/排序栏、方格区、迷你趋势条
├── AeSlotGrid.tsx                   # 真·AE2 紧凑 64×64 方格（真实图标、数量角标、速率点、置顶★、可合成+、MC 悬浮提示）
├── AeTerminalBar.tsx                # 实时展示游戏内 ME 网络已安装的终端类型与在线数量
├── AeMetricsMiniChart.tsx           # 纯 SVG 轻量 30 分钟功耗/存储趋势图（零图表库依赖）
├── pinyin.ts                        # 迁移自 legacy/v0.3 的本地中文拼音首字母检索
└── format.ts                        # AE 风格数量缩写（1.2K / 3.4M / 500 mB）与速率格式化
```

### 2.3 Gradle 依赖与边界校验
- `dependencies.gradle` 新增：
  ```groovy
  compileOnly("com.github.GTNewHorizons:Applied-Energistics-2-Unofficial:rv3-beta-1095-GTNH:dev") {
      transitive = false
  }
  ```
- **边界门禁生效**：P0 已实现的 `verifyCoreBoundary` 将自动确保：
  - `core/` 绝不 `import appeng.*` 或 `ext.ae.*`；
  - `ext/ae/model/` 与 `ext/ae/service/` 绝不 `import appeng.*`；所有 AE2 引用被硬锁在 `ext/ae/bridge/` 中。
- `META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension` 追加 `com.general000.griddeck.ext.ae.AeExtension`。

---

## 3. 架构数据流（含隔离笼与零订阅休眠）

```mermaid
flowchart LR
    subgraph MC["GTNH 2.9.x / 2.10 ME 网络"]
        TILE["TileAeBridge<br/>(BlockAeBridge · 保留注册)"]
        AE2["AEStackTypeRegistry<br/>getMEMonitor(type).getStorageList()<br/>IEnergyGrid / 终端节点"]
        TILE --> AE2
    end

    subgraph BRIDGE["ext/ae/bridge/（唯一允许 import appeng.*）"]
        PROBE["AeApiProbe + FallbackAeBridge"]
        READ["Ae2_9x_StorageReader / TerminalInspector / PowerReader"]
        PROBE --> READ
    end

    subgraph SVC["ext/ae/service/（纯 Java 业务）"]
        MGR["AeNetworkManager<br/>(onTopicActivity 零订阅休眠<br/>+ scheduleTickSliced 分片)"]
        DELTA["AeDeltaEngine<br/>(L2/L3 哈希增量)"]
        PAGE["AeQueryService<br/>(L1 服务端分页)"]
        FLOW["AeFlowRateTracker + AeMetricsHistory"]
        SCALE["AeScaleProfiler<br/>(ctx.reportScale)"]
        MGR --> DELTA
        MGR --> PAGE
        MGR --> FLOW
        MGR --> SCALE
    end

    subgraph CORE["GridDeck Core P0（零改动）"]
        CTX["GridDeckContext<br/>TierGovernor / ContractBus / AssetCache / WS"]
    end

    subgraph WEB["GridDeck Web (Lazy Chunk)"]
        UI["AeTerminalPanel<br/>紧凑方格 · 拼音 · 终端条 · L1/L2/L3 自适应"]
    end

    AE2 --> READ
    READ -->|"纯 Java DTO"| MGR
    SVC <-->|"SPI + ae.storage.query.v1"| CTX
    CTX <-->|"WS Text + HTTP 图标 ETag"| UI
```

---

## 4. 接入 Core P0 的档位参数、规模评级与性能护栏

### 4.1 注册至 `ctx.tiers().registerParams(...)` 的 4 项参数

| `key` | 中文标签 | 类型 | `L1` | `L2`（默认） | `L3` | 范围 / 选项 | 作用 |
|---|---|---|---|---|---|---|---|
| `deltaMs` | 存储刷新周期 (ms) | `INT` | `4000` | `1500` | `500` | `500–10000` | 控制增量/变更提示推送频次 |
| `pageSize` | 每页显示数量 | `INT` | `120` | `300` | `600` | `50–1000` | 服务端分页每页条数与前端渲染批次 |
| `flowRate` | 计算实时进出速率 | `BOOL` | `false` | `true` | `true` | — | 关闭时跳过 20s 滑窗计算省 CPU |
| `iconPreload` | 图标加载策略 | `ENUM` | `viewport` | `prefetch1` | `eager` | `viewport` / `prefetch1` / `eager` | 控制前端 HTTP 图标预取力度 |

> **同步模式单一判定规则（杜绝分页与增量混用冲突）**：不把分页开关作为独立可覆盖参数，而是由单一规则决定每个会话的 `syncMode`：
> - 当会话处于 **`L1` 预设** 或目标网络规模被评为 **`MEGA`** 时 → **`paged`（服务端分页模式）**，前端查询/翻页走 `ext.ae.storage.page`，订阅流仅推送轻量变更提示 `{mode: "paged", rev, changed: true}`；
> - 其余情况（`L2 / L3 / Custom` 且网络规模为 `SMALL / MEDIUM / LARGE`）→ **`delta`（全量快照 + 哈希增量模式）**，首次拉取 `ext.ae.storage.snapshot`，后续订阅流推送 `{mode: "delta", rev, upserts, removals}`。

### 4.2 自动规模评级（`AeScaleProfiler` → `ctx.reportScale`）

> **判定顺序**：严格按 **`MEGA → LARGE → MEDIUM → SMALL`** 从高到低依次检查，首个满足条件的等级即为结果；`SMALL` 需要「存储种类 < 1,500 **且** 节点 < 150」同时满足。

| 规模等级 | 判定条件 | 推荐档位 |
|---|---|---|
| `MEGA` | 存储种类 > 12,000 **或** 网络节点 > 1,500 | `L1`（自动强制 `paged` 模式） |
| `LARGE` | 存储种类 > 5,000 **或** 网络节点 > 600 | `L2` |
| `MEDIUM` | 存储种类 ≥ 1,500 **或** 网络节点 ≥ 150 | `L2` |
| `SMALL` | 存储种类 < 1,500 **且** 网络节点 < 150 | `L3` |

### 4.3 性能与主线程安全护栏
1. **零订阅休眠**：通过 `ctx.onTopicActivity("network:", ...)` 监听，每个 AE 网络在无任何网页会话订阅时完全停扫描（**0 TPS / 0 带宽**）。
2. **分片主线程采样**：在主线程通过 `ctx.scheduleTickSliced(...)` 读取 `getStorageList()` 快照并快速拷贝为轻量记录（每次单 tick 预算严格 ≤ Core 配额 1.0 ms），哈希 diff、速率统计、排序分页与 JSON 序列化全部放在 Core 异步线程执行。
3. **方块保留与未装 AE2 降级**：`BlockAeBridge` 在 `onRegister(RegistrationContext)` 注册；若管理员执行 `/gd ext disable ae` 或熔断，方块安全保留且右键提示「`ext.ae` 扩展当前未启用」；若环境未装 AE2，`AeApiProbe` 裁剪掉全部存储能力并返回优雅提示而非崩溃。

---

## 5. 协议契约与对外跨扩展契约

### 5.1 能力清单（`capabilities`）
- `ext.ae.networks.read`
- `ext.ae.storage.read`
- `ext.ae.terminals.detect`
- `ext.ae.metrics.read`

### 5.2 WebSocket 文本消息（前缀 `ext.ae.`）

| 消息 `type` | 方向 | 说明 |
|---|---|---|
| `ext.ae.networks.list` | C → S | 获取所有已注册的 AE 网络中枢（含维度、坐标、名称、在线状态、基础规模） |
| `ext.ae.networks.rename` | C → S | 重命名指定中枢（持久化到 `TileAeBridge` NBT；受权限校验） |
| `ext.ae.storage.snapshot` | C → S | 获取指定网络当前完整快照（`delta` 模式使用，明确返回体结构见下方 Schema） |
| `ext.ae.storage.page` | C → S | 服务端分页检索（`paged` 模式使用，入参：`bridgeId`, `query`, `stackType`, `craftableOnly`, `sortBy`, `sortDir`, `page`, `pageSize`） |
| `ext.ae.terminals.status` | C → S | 查询网络当前已挂载的各类终端（合成/物品/流体/样板/接口/源质/无线）及在线数 |
| `ext.ae.metrics.history` | C → S | 获取指定网络近 30 分钟功耗与存储趋势序列 |
| `subscribe` → `ext.ae:network:<bridgeId>:storage` | 订阅 | 服务端按会话 `deltaMs` 与 `syncMode` 推送 `ext.ae.storage.delta`（`delta` 推 `{mode:"delta", rev, upserts, removals}`；`paged` 推 `{mode:"paged", rev, changed:true}`） |
| `subscribe` → `ext.ae:network:<bridgeId>:overview` | 订阅 | 推送 `ext.ae.overview.update`（`AeNetworkSummary` + `terminals` 变更） |

#### 核心返回体 JSON Schema

```json
// 1. ext.ae.storage.snapshot.result
{
  "type": "ext.ae.storage.snapshot.result",
  "reqId": "r1",
  "ok": true,
  "payload": {
    "rev": 42,
    "syncMode": "delta",
    "stackTypes": [
      { "id": "item", "displayName": "物品", "unit": "" },
      { "id": "fluid", "displayName": "流体", "unit": "mB" }
    ],
    "items": [ /* List<AeStackEntry> */ ],
    "terminals": [ /* List<AeTerminalInfo> */ ],
    "overview": { /* AeNetworkSummary */ }
  }
}

// 2. ext.ae.storage.page.result (L1 / MEGA 服务端分页)
{
  "type": "ext.ae.storage.page.result",
  "reqId": "r2",
  "ok": true,
  "payload": {
    "rev": 42,
    "syncMode": "paged",
    "page": 1,
    "pageSize": 120,
    "total": 13580,
    "stackTypes": [ /* 同上 */ ],
    "items": [ /* 当前页 List<AeStackEntry> */ ],
    "terminals": [ /* List<AeTerminalInfo> */ ],
    "overview": { /* AeNetworkSummary */ }
  }
}

// 3. ext.ae.storage.delta (订阅增量推送)
{
  "type": "ext.ae.storage.delta",
  "topic": "ext.ae:network:0:10:64:20:storage",
  "payload": {
    "mode": "delta",
    "rev": 43,
    "upserts": [ /* 变更或新增的 List<AeStackEntry> */ ],
    "removals": [ "item:minecraft:cobblestone@0" ]
  }
}
```

### 5.3 对外公开跨扩展只读契约
- **`ae.storage.query.v1`**（`ExecutionMode.MAIN_THREAD`）：
  - 入参：`{ "bridgeId": "...", "key": "item:minecraft:iron_ingot@0" }`（省略 `bridgeId` 时查全部在线网络汇总）；
  - 返回：`{ "found": true, "count": 12450, "craftable": true, "stackType": "item", "displayName": "铁锭" }`；
  - 用途：为后续 `ext.alerts`（缺料告警）、`ext.screen`（游戏内大屏）、`ext.rts` 提供零耦合存量查询能力。

---

## 6. 前端 `AeTerminalPanel` 体验规范

1. **真·AE2 紧凑方格**：默认 64×64（可切列表视图）图标方格，左上/右下角标显示数量、可合成 `+` 徽章、置顶 `★`、实时进出速率小点（绿升/红降）；底部或悬浮显示原版风格 Tooltip（中英文名、Mod 名、精确数量、注册 ID、速率）。
2. **真实图标管线**：方格通过 Core 的 `/api/assets/icons?key=...` 按 `iconPreload` 档位懒加载 32×32 PNG，未命中时显示高对比度首字母占位并等待客户端自动补传，彻底不卡顿。
3. **已装终端状态条**：顶部直观列出该 ME 网络内实际安装的终端（物品/合成/流体/样板/接口/源质/无线）与在线数量，无则标灰。
4. **检索与筛选**：支持中文、英文、Mod 名、注册 ID 与**拼音首字母**（如 `zsk` → 钻石块）；按 `AEStackType` 动态生成「全部 / 物品 / 流体 / 源质 / …」标签页；支持「仅看可合成」「按数量 / 名称 / 速率排序」「置顶项优先」。
5. **只读提示边界**：AE-1 阶段右键菜单提供「置顶 / 取消置顶」「复制注册 ID」「查看详情」，明确标注「远程合成将在 AE-2 解锁」，无假按钮或报错入口。

---

## 7. 分步实施计划（A1–A5）与验收 Checklist（E1–E9）

### 7.1 实施里程碑

| 里程碑 | 内容 | 产出物 |
|---|---|---|
| **A1 隔离笼与方块** | `dependencies.gradle` 加 AE2 `compileOnly`；实现 `BlockAeBridge`/`TileAeBridge`、`Ae2_9x_*` 现代 `IAEStack` 读取器、`AeApiProbe`、`FallbackAeBridge` | `verifyCoreBoundary` 确认 `appeng.*` 仅存在于 `ext/ae/bridge/` |
| **A2 业务服务与接线** | 实现 `AeNetworkManager`（零订阅休眠 + 分片）、`AeDeltaEngine`、`AeQueryService`、`AeFlowRateTracker`、`AeMetricsHistory`、`AeScaleProfiler`、`AeExtension` + 单元测试 | 纯 Java 单元测试覆盖增量 diff、分页、滑窗速率、规模分级 |
| **A3 前端 AE 面板** | 实现 `web/src/panels/ae/*`（懒加载 chunk）、紧凑方格、终端状态条、拼音搜索、L1 分页与 L2/L3 增量双模式、30 分钟迷你趋势图 | `tsc --noEmit && npm run build` 绿灯且主壳包体积不膨胀 |
| **A4 CI 与 GitHub 发布** | 跑通 GitHub Actions（`verifyCoreBoundary` + 单元测试 + `griddeck-1.0.0-alpha.2.jar`），更新 `README.md` / `CHANGELOG.md` / Release | 正式单包 JAR 产出并发布 |
| **A5 双环境实机验收** | 在本地单人客户端 + `GTNH-2.9.0-Test` 独立服实测放置 AE 网络与中枢，逐条勾通 E1–E9 | 全部验收通过，进入 `AE-2` |

### 7.2 AE-1 验收 Checklist

- [ ] **E1. 隔离笼与核心零改动**：GridDeck Core（`core/`）**零行代码改动**；CI `verifyCoreBoundary` 绿灯，确认 `appeng.*` 仅出现在 `ext/ae/bridge/`。
- [ ] **E2. 方块接入与保留**：在 GTNH 2.9.0 放置 `AE 网络中枢` 紧邻 ME 线缆/控制器自动识别并上线；`/gd ext disable ae persist` 重启后方块安全保留不损坏存档、Core 与其他面板正常运行。
- [ ] **E3. 统一多栈读取**：ME 网络同时存入**物品、流体（AE2FC）、源质（如有）**时，网页自动按 `IAEStackType` 分类显示正确名称、数量、单位与真实 32×32 游戏图标。
- [ ] **E4. 实时增量同步与速率**：游戏内存/取物品后 1–2 秒内网页无闪烁增量更新，并正确显示正/负进出速率；支持拼音首字母检索与置顶。
- [ ] **E5. 已装终端探测**：游戏内往 ME 网络增减合成终端/流体终端/样板终端/接口终端时，网页顶部终端状态条实时同步数量与在线状态。
- [ ] **E6. 分级控制与服务端分页**：在顶栏切到 `L1`（或模拟 `MEGA` 规模）后，`syncMode` 自动切为 `paged`，网络不再推送全量列表，搜索/翻页走 `ext.ae.storage.page` 且订阅仅推轻量变更提示；顶栏正确显示 `AeScaleProfiler` 按 `MEGA → LARGE → MEDIUM → SMALL` 顺序评定的规模等级与推荐档位。
- [ ] **E7. 零订阅休眠**：关闭浏览器标签页或切走 AE 面板后，日志/诊断确认该 AE 网络自动停止后台采样（0 后台扫描开销）。
- [ ] **E8. 跨扩展只读契约（可执行验证）**：在 `ExampleExtension` 中通过 `ctx.contracts().call("ae.storage.query.v1", ...)`（零 `ext.ae` 包引用）执行 3 项断言：① 查询已存入 1,000 个的 `minecraft:iron_ingot`，断言 `found=true`、`count=1000` 且 `craftable` 与游戏内一致；② 查询不存在物品，断言 `found=false`；③ 省略 `bridgeId` 查询，断言返回全部在线网络汇总计数。
- [ ] **E9. 优雅停机与 GitHub 同步**：单人退档与 `GTNH-2.9.0-Test` 停服无残留线程；GitHub `main`、`README.md`、`CHANGELOG.md` 与 Release `v1.0.0-alpha.2` 同步更新。
