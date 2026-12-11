# GridDeck · `AE-2`（`ext.ae` 合成、CPU、接口样板与 `ae.craft.v1`）实施任务书

> **基线文档**：`GridDeck-需求与技术方案-v1.4.md` · `GridDeck-Ext-AE-1-任务书.md`（AE-1 已在 `v1.0.0-alpha.3` 实机验收通过）  
> **目标版本**：`griddeck-1.0.0-alpha.4`（继续在 `ext.ae` 内演进，**`core/` 平台主体零行代码改动**）  
> **交付内容**：把新版 AE 网页终端补全至**日常可完全替代游戏内终端的完全体**：
> 1. **远程合成模拟与下单**（强制 `ICraftingCallback` 绕开 2.9.0 `CraftingJobV2.get()` 源码 Bug，支持 GTNH `ignoreMissing` 忽略缺料与 `liteMode` 轻量计算，支持鼠标中键一键弹窗下单）；
> 2. **合成 CPU 监控与操控**（实时查看各 CPU 存储字节/并行处理器/当前产物/剩余数量/耗时/状态，支持一键**暂停/继续**与**取消任务**）；
> 3. **ME 接口与样板浏览器**（基于 `IInterfaceViewable` 按目标机器分组展示所有 ME 接口/双接口/GTNH 样板总线内样板，样板支持**鼠标中键直接下单**与中文/拼音搜索）；
> 4. **递归材料树与持久化下单历史**（右键查看完整多层原料合成树；`config/griddeck/ext/ae/order-history.json` 记录每次下单人、物品、数量、耗时与结果，支持一键复单）；
> 5. **对外公开跨扩展写契约 `ae.craft.v1`（`ExecutionMode.ASYNC`）**，为未来 `RTS-2` 工厂调度一键补货与 `ext.alerts` 自动补料铺好零耦合接口。

---

## 1. 开工前技术核实：GTNH 2.9.0 vs 2.10（`AE2-NH`）合成与样板 API 逐方法对比

已于 **2026-12-12** 通过本地 `appliedenergistics2-rv3-beta-1095-GTNH.jar`（`javap`）与 `GTNewHorizons/Applied-Energistics-2-NH` 最新源码核对：

| 接口 | 核心方法 | GTNH 2.9.0 (`rv3-beta-1095`) | GTNH 2.10 (`AE2-NH`) | AE-2 编码与降级策略 |
|---|---|---|---|---|
| `ICraftingGrid` | `beginCraftingJob(World, IGrid, BaseActionSource, IAEStack<?>, ICraftingCallback)` | ✅ 存在 | ✅ 非弃用、签名一致 | **强制走 `IAEStack<?>` 重载 + `ICraftingCallback`**（严禁调 `Future.get(timeout, unit)`，避开 `CraftingJobV2.get()` 单位反转 Bug） |
| `CraftingGridCache` *(GTNH 扩展)* | `beginCraftingJob(..., CraftingMode, boolean liteMode, ICraftingCallback)` | ✅ 存在（支持 `IGNORE_MISSING` & `liteMode`） | 待随 2.10 探测 | 放进 `bridge/compat/` 探针检测：存在则启用 `ext.ae.craft.ignore_missing`；探测失败则平滑回退标准 `ICraftingGrid.beginCraftingJob` |
| `ICraftingGrid` | `submitJob(ICraftingJob, ICraftingRequester, ICraftingCPU, boolean, BaseActionSource)` / `getCpus()` / `getCraftingFor(IAEStack<?>, ...)` / `getCraftingMultiPatterns()` | ✅ 全部存在 | ✅ 非弃用、签名一致 | 远离 2.10 标 `@Deprecated` 的 `IAEItemStack`-only 重载 |
| `ICraftingCPU` | `isBusy()` / `getAvailableStorage()` / `getUsedStorage()` / `getCoProcessors()` / `getName()` / `getFinalMultiOutput()` / `getRemainingItemCount()` / `getStartItemCount()` / `getElapsedTime()` / `isSuspended()` / `getSourcePlayer()` | ✅ 全部存在 | ✅ 非弃用、签名一致 | **使用 `getFinalMultiOutput()`**（不用 2.10 `@Deprecated` 的 `getFinalOutput()`） |
| `CraftingCPUCluster` *(控制)* | `cancel()` / `setSuspended(boolean)` | ✅ 存在 | 通过探针检测 | 仅在 `ext/ae/bridge/` 内用 `instanceof CraftingCPUCluster` + 探针控制 `ext.ae.cpu.control` 能力 |
| `ICraftingPatternDetails` | `getCondensedAEInputs()` / `getCondensedAEOutputs()` | ✅ 存在 | ✅ 非弃用、签名一致 | **只用 `getCondensedAE*()`**（不用 2.10 `@Deprecated` 的 `getCondensedInputs/Outputs()`） |
| `IInterfaceViewable` | `getLocation()` / `getPatterns()` / `getName()` / `rows()` / `rowSize()` / `shouldDisplay()` | ✅ 存在 | ✅ 签名一致 | 读取全网 ME 接口、双接口、GTNH 样板总线 |

---

## 2. 包结构增量（全部在 `ext/ae/` 内，严守 `bridge/` 隔离笼）

### 2.1 后端新增文件

```text
ext/ae/
├── model/                           # 纯 Java DTO（零 appeng.* 引用）
│   ├── AeCraftSimResult.java        # simId、targetKey、displayName、amount、byteTotal、simulation、canSubmit、plan、compatibleCpus、error
│   ├── AeCraftPlanItem.java         # key、displayName、enName、iconKey、stackType、unit、stored、toCraft、missing
│   ├── AeCpuInfo.java               # index、name、busy、suspended、storageBytes、usedBytes、coProcessors、outputName、outputIconKey、remaining、startCount、elapsedSec、sourcePlayer
│   ├── AeInterfaceGroup.java        # name、dim、x、y、z、rows、rowSize、patterns (List<AePatternInfo>)
│   ├── AePatternInfo.java           # slot、craftable(工作台/处理)、outputs、inputs（纯 DTO 含中英文名与 iconKey）
│   ├── AeCraftTreeNode.java         # 递归材料树节点（带最大深度 8 与环路剪枝保护）
│   └── AeOrderRecord.java           # 持久化下单历史记录（id、ts、player、bridgeId、key、displayName、iconKey、amount、cpuName、ignoreMissing、status、message）
├── service/                         # 纯业务逻辑（verifyCoreBoundary 严禁 import appeng.*）
│   ├── AeCraftCoordinator.java      # 管理模拟任务缓存（60s TTL + 上限 64 条防内存泄漏）、异步模拟超时守卫、下单与历史落盘、实现 ae.craft.v1
│   └── AeOrderHistoryStore.java     # 持久化至 ctx.dataDir()/order-history.json（最多保留 200 条）
└── bridge/                          # ★ 全仓库唯一允许 import appeng.* 的隔离笼
    ├── AeCraftBridge.java           # 纯 DTO 合成/CPU/接口/材料树门面接口
    ├── impl/
    │   ├── Ae2_9x_CraftBridge.java  # ICraftingCallback 模拟、submitJob、CPU 状态/取消/暂停、IInterfaceViewable 扫描、递归材料树构建
    └── compat/
        ├── AeApiProbe.java          # 扩展探测：CraftingGridCache(IGNORE_MISSING/liteMode) + CraftingCPUCluster(cancel/setSuspended) + IInterfaceViewable
        └── FallbackAeCraftBridge.java # 探测失败时安全降级
```

### 2.2 前端新增文件（全部打入 `AeTerminalPanel` 懒加载 chunk，主壳体积零增长）

```text
web/src/panels/ae/
├── AeTerminalPanel.tsx              # 顶部增加子标签：「存储终端」|「ME 接口与样板」|「合成 CPU」|「下单历史」
├── AeCraftModal.tsx                 # 中键/右键下单弹窗：数量快捷按钮(1/16/64/256/1K/10K)、忽略缺料/轻量模式开关、模拟计划明细(现有/待合成/缺失)、CPU 选择与确认下单
├── AeCpuPanel.tsx                   # 实时 CPU 卡片网格：进度条、字节/并行数、已耗时、一键暂停/继续与取消按钮
├── AeInterfacePanel.tsx             # 按目标机器分组的 ME 接口/样板总线视图：支持中文/拼音/机器名检索，样板中键直接下单
├── AeCraftTreeModal.tsx             # 递归材料树弹窗：折叠展开各级原料，标出库存充足/待合成/缺料
└── AeOrderHistoryPanel.tsx          # 历史下单记录表 + 一键「再次下单」快捷按钮
```

---

## 3. 架构数据流（异步 `ICraftingCallback` + `ae.craft.v1` 契约）

```mermaid
flowchart LR
    subgraph WEB["GridDeck Web (AeTerminalPanel 子页)"]
        M_CRAFT["AeCraftModal<br/>(中键下单 / 忽略缺料 / 轻量模式)"]
        P_CPU["AeCpuPanel<br/>(暂停/继续/取消)"]
        P_IF["AeInterfacePanel<br/>(ME 接口样板中键下单)"]
        P_HIS["AeOrderHistory + 材料树"]
    end

    subgraph CORE["GridDeck Core P0（零改动）"]
        ROUTER["MessageRouter (ext.ae.*)"]
        BUS["ContractBus<br/>ae.craft.v1 (ExecutionMode.ASYNC)"]
    end

    subgraph SVC["ext/ae/service/（零 appeng.*）"]
        COORD["AeCraftCoordinator<br/>(60s 模拟缓存 · 15s 异步超时)"]
        HIST["AeOrderHistoryStore<br/>(config/griddeck/ext/ae/order-history.json)"]
        COORD --> HIST
    end

    subgraph BRIDGE["ext/ae/bridge/（唯一 import appeng.*）"]
        CB["Ae2_9x_CraftBridge<br/>ICraftingCallback + submitJob<br/>CraftingCPUCluster + IInterfaceViewable"]
    end

    WEB <-->|"WS Text JSON"| ROUTER
    ROUTER <--> COORD
    BUS <-->|"RTS-2 / Alerts 零耦合调用"| COORD
    COORD <-->|"主线程启动 + 异步回调"| CB
```

---

## 4. 能力协商、协议契约与安全边界

### 4.1 新增能力清单（`capabilities` · 按 `AeApiProbe` 动态上报）
- `ext.ae.craft.simulate`（基础模拟与下单）
- `ext.ae.craft.ignore_missing`（GTNH `CraftingMode.IGNORE_MISSING` 与 `liteMode`）
- `ext.ae.cpu.read` / `ext.ae.cpu.control`（CPU 监控 / 暂停与取消）
- `ext.ae.interfaces.read`（ME 接口与样板视图）
- `ext.ae.craft.tree`（递归材料树）
- `ext.ae.orders.history`（持久化下单历史）

> 前端严格按 `hello.capabilities` 决定交互可用性：例如未探测到 `ext.ae.craft.ignore_missing` 时隐藏忽略缺料复选框，未探测到 `ext.ae.cpu.control` 时隐藏暂停/取消按钮。

### 4.2 WebSocket 文本消息全集

| 消息 `type` | 方向 | 入参 / 返回体 Schema |
|---|---|---|
| `ext.ae.craft.simulate` | C → S | 入参：`{ bridgeId, key, amount, ignoreMissing?: bool, liteMode?: bool }`<br>返回：`{ simId, targetKey, displayName, enName, iconKey, amount, byteTotal, simulation, canSubmit, error?, compatibleCpus: AeCpuInfo[], plan: AeCraftPlanItem[] }` |
| `ext.ae.craft.submit` | C → S | 入参：`{ bridgeId, simId, cpuIndex?: int (-1=自动选择空闲且字节足够的最小 CPU) }`<br>返回：`{ submitted: bool, cpuName, orderId, message }` |
| `ext.ae.craft.tree` | C → S | 入参：`{ bridgeId, key, amount?: long (默认 1), maxDepth?: int (上限 8) }`<br>返回：`{ root: AeCraftTreeNode, truncated: bool }` |
| `ext.ae.cpu.status` | C → S | 入参：`{ bridgeId }`<br>返回：`{ cpus: AeCpuInfo[] }` |
| `ext.ae.cpu.cancel` | C → S | 入参：`{ bridgeId, cpuIndex }`<br>返回：`{ cancelled: bool }` |
| `ext.ae.cpu.suspend` | C → S | 入参：`{ bridgeId, cpuIndex }`<br>返回：`{ suspended: bool }` |
| `ext.ae.interfaces.list` | C → S | 入参：`{ bridgeId, query?: string }`<br>返回：`{ groups: AeInterfaceGroup[], totalPatterns: int }` |
| `ext.ae.orders.history` | C → S | 入参：`{ bridgeId?: string, limit?: int (默认 50) }`<br>返回：`{ orders: AeOrderRecord[] }` |
| `subscribe` → `ext.ae:network:<bridgeId>:cpus` | 订阅 | 仅在用户停留在「合成 CPU」子页时订阅，每 1.5s 推送 `ext.ae.cpu.update`（切走自动退订，零订阅休眠） |

### 4.3 对外公开跨扩展写契约：`ae.craft.v1`（`ExecutionMode.ASYNC`）
- **为什么必须是 `ExecutionMode.ASYNC` 与超时分工（已拍板：方案 A，Core 零改动）**：
  - AE2 合成计算（`ICraftingCallback`）跨多个游戏 tick，异步执行绝不阻塞主线程；
  - **15 秒硬超时由 `AeCraftCoordinator` 自身管理**：内部挂接 `ScheduledFuture`（15 秒），超时主动调用 `aeFuture.cancel(true)` 释放 AE2 计算线程并返回 `ContractResult.error("timeout", ...)`；
  - **调用方兜底超时**：调用 `ctx.contracts().call("ae.craft.v1", payload, 25_000L)` 时须传入 `25000–30000ms` 作为外层 `ContractBus` 兜底（防止 handler 极端无响应），不得传默认 `0`（否则会落到 Core 100ms 默认值）。
- **契约调用协议**：
  - 入参：
    ```json
    {
      "action": "request",          // "simulate" | "request" (模拟并自动选 CPU 下单)
      "bridgeId": "22562970f5e9",   // 可选；省略时自动选第一个拥有该样板的在线网络
      "key": "item:minecraft:diamond_block@0",
      "amount": 16,
      "ignoreMissing": false,
      "liteMode": false,
      "maxBytes": 1048576,          // 可选安全上限（超出则拒绝自动下单）
      "requester": "ext.rts"        // 记入下单历史来源
    }
    ```
  - 返回：`ContractResult.ok({ submitted, simId, bridgeId, cpuName, byteTotal, missingCount, orderId, message })`；若缺料且 `ignoreMissing=false` 或无空闲 CPU，返回 `ContractResult.error("busy" | "invalid_payload", reason)`。

### 4.4 安全与防误操作护栏
1. **单次模拟缓存防泄漏（LRU 淘汰）**：`AeCraftCoordinator` 维护有界 `simId` 缓存（TTL 60 秒、上限 64 条，满额按 **LRU 淘汰最久未访问条目**而非拒绝新请求），提交一次即消费失效（防重复下单），超时自动淘汰。
2. **输入硬边界校验**：`amount` 限制 `1 ~ 10_000_000`；异步计算超时上限 15 秒（超时主动 `aeFuture.cancel(true)` 并返回 `timeout`，前端提示检查单人 `F3+P` 或降低数量/开启 `liteMode`）。
3. **跨线程零崩溃**：所有 AE2 API 调用均通过 `ctx.runOnMainThread(...)` 发起，回调中立即在安全时机把 `ICraftingJob` 转为纯 Java DTO，绝不在 Netty 线程触碰 `IGrid`。
4. **中文名复用**：模拟计划 `plan`、CPU 产物、接口样板产物/原料、材料树全部自动走 Core `AssetRegistry.getLocalizedName(...)`（未命中即触发客户端同步），确保在独立服上**全程显示中文名 + 真实 32×32 图标**。

---

## 5. 分步实施计划（B1–B5）与验收 Checklist（C1–C9）

### 5.1 实施里程碑

| 里程碑 | 内容 | 产出物 |
|---|---|---|
| **B1 隔离笼合成与接口桥** | 实现 `ext/ae/model/*` 新 DTO、`AeCraftBridge`、`Ae2_9x_CraftBridge`（`ICraftingCallback` + `IGNORE_MISSING`/`liteMode` + `CraftingCPUCluster` + `IInterfaceViewable` + 递归材料树）、升级 `AeApiProbe` & `FallbackAeCraftBridge` | `verifyCoreBoundary` 绿灯，`appeng.*` 零外泄 |
| **B2 业务协调层与 `ae.craft.v1`** | 实现 `AeCraftCoordinator`（60s 模拟缓存、15s 超时、下单与 `ae.craft.v1` 异步契约）、`AeOrderHistoryStore`、`AeExtension` 接线 + 单元测试 | 纯 Java 单元测试覆盖模拟缓存淘汰/防重复提交、历史持久化、材料树环路剪枝、`ae.craft.v1` 契约 |
| **B3 前端完整交互补齐** | 实现 `AeCraftModal`（中键/右键直达）、`AeCpuPanel`、`AeInterfacePanel`（样板中键下单）、`AeCraftTreeModal`、`AeOrderHistoryPanel` | `tsc --noEmit && npm run build` 绿灯，全部仍在 AE 懒加载分包内 |
| **B4 CI 构建与 GitHub 发布** | 跑通 GitHub Actions（`verifyCoreBoundary` + 全部单元测试 + `griddeck-1.0.0-alpha.4.jar`），同步更新 `README.md` / `CHANGELOG.md` / Release `v1.0.0-alpha.4` | 正式单包产出并发布 |
| **B5 `GTNH-2.9.0-Test` 实机验收** | 更新客户端与测试服 JAR，搭建含合成 CPU + 分子装配室 + ME 接口样板的真实 ME 网络，逐条验证 C1–C9 | 全部验收通过，新版 AE 终端达成日常可用完全体 |

### 5.2 AE-2 验收 Checklist

- [ ] **C1. 核心零改动与边界门禁**：`src/main/java/com/general000/griddeck/core/` **零行改动**；CI `verifyCoreBoundary` 与全部 JUnit 单元测试绿灯。
- [ ] **C2. 中键模拟与下单（无超时坑）**：在「AE 终端」方格上**鼠标中键**点击带样板物品（屏蔽浏览器中键滚屏），弹出模拟框显示正确中文名/字节/现有/待合成/缺失与兼容 CPU 列表，点确认后游戏内 CPU 立即开工并产出物品。
- [ ] **C3. 忽略缺料与轻量模式**：库存缺料时，默认模拟不可提交并红字标出缺料；勾选 `ignoreMissing` 后可正常提交缺料下单；勾选 `liteMode` 可正常完成模拟。
- [ ] **C4. CPU 监控与暂停/取消**：切换至「合成 CPU」子页实时看到正在合成的进度与剩余数量；点击「暂停」游戏内 CPU 立即暂停、点「继续」恢复、点「取消」立即终止并返还材料；切走该页自动退订 CPU 推送。
- [ ] **C5. ME 接口与样板视图**：切换至「ME 接口与样板」子页能按目标机器分组看到所有 ME 接口/样板总线中的样板（中文名 + 真实图标），支持中文/拼音检索，**中键点击样板**直接弹出下单框。
- [ ] **C6. 递归材料树与环路保护**：右键可合成物品选「查看材料树」正确展开多层原料与缺料标注；单元测试验证循环配方（A→B→A）与超深配方不会栈溢出。
- [ ] **C7. 持久化下单历史与复单**：下单后在「下单历史」子页可见记录，重启测试服后历史仍保留在 `config/griddeck/ext/ae/order-history.json`，点击「再次下单」可直接唤起模拟框。
- [ ] **C8. 跨扩展异步契约 `ae.craft.v1`**：`ExampleExtension` 经 `ctx.contracts().call("ae.craft.v1", payload, 25_000L)`（零 `ext.ae` 导入）发起 `action: "request"`，联合验证：① `ContractResult.ok` 且 `submitted = true`；② 游戏内对应 CPU 进入 `busy`（或产出入库）；③ `order-history.json` 出现 `requester = "example"` 的记录且不阻塞主线程。
- [ ] **C9. 优雅停机与 GitHub 同步**：`stop` 关服零残留线程、端口秒释放；GitHub `main`、`README.md`、`CHANGELOG.md`、`docs/` 与 Release `v1.0.0-alpha.4` 同步到位。
