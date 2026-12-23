# GridDeck · `AE-3`（`ext.ae` 网页合成终端、样板终端与实体终端联动）实施任务书

> **基线文档**：`GridDeck-需求与技术方案-v1.4.md` · `GridDeck-Ext-AE-1-任务书.md` · `GridDeck-Ext-AE-2-任务书.md`（AE-2 已在 `v1.0.0-alpha.4` 实机验收通过）  
> **目标版本**：`griddeck-1.0.0-alpha.5`（继续在 `ext.ae` 内演进，**`core/` 平台主体零行代码改动**）  
> **用户核心诉求**：把游戏内真正的 **ME 合成终端** 和 **ME 样板终端** 搬进网页直接交互干活，并与游戏内该 ME 网络实际接入的终端方块严格联动：
> 1. **实体终端联动解锁（Physical Terminal Gating）**：游戏内 ME 网络实际接入并在线（有电 + 有频道）对应终端方块，才解锁对应网页功能页（同时保留 `config/griddeck/ext/ae/settings.json` 中的 `requirePhysicalTerminal` 开关，OP 可一键覆盖）；
> 2. **网页合成终端（Web Crafting Terminal）**：真正的 **3×3 工作台合成格** + 实时服务端配方匹配 + **内置工作台配方库检索与一键填入（Web NEI `+`）** + 从 ME 原子扣料合成（含容器返还、GT 工具耐久递减返还与满盘防吞物回滚）；
> 3. **网页样板终端（Web Pattern Terminal）**：支持 **工作台样板（`encodedPattern`）** 与 **机器处理样板（`encodedUltimatePattern`，原生支持物品 + 流体多槽混合）**，支持从 **ME 库存或全服物品/流体目录** 检索填入，消耗 ME 中的空白样板完成字节级原生编码，并支持 **一键直接塞入指定 ME 接口 / 样板总线空槽**（或存入 ME 存储）；
> 4. **ME 接口样板双向管理**：在「ME 接口与样板」页新增 **载入样板终端重编辑**、**移出回 ME 存储**、**洗白为空白样板回 ME** 操作。

---

## 1. 开工前技术核实：GTNH 2.9.0 AE2 实体终端、工作台与样板编码签名

已于 **2026-12-12** 通过本地 `appliedenergistics2-rv3-beta-1095-GTNH.jar` 与 `ae2fc-1.5.116-gtnh.jar`（`javap` + `jar tf`）逐类核实：

| 模块 | GTNH 2.9.0 实测类 / 方法 | 实测结论与 AE-3 策略 |
|---|---|---|
| **实体终端强类型探测** | `appeng.api.parts.ICraftingTerminal`、`IPatternTerminal`、`IPatternTerminalEx`、`IInterfaceTerminal`、`com.glodblock.github.common.parts.PartFluidPatternTerminal(Ex)` | 优先用 `instanceof` 匹配公开接口（辅以 `ae2fc` 类名兼容），且强制要求 `node.isActive() && node.meetsChannelRequirements()` 才计为在线解锁 |
| **空白样板定义** | `AEApi.instance().definitions().materials().blankPattern()` | 返回 `IItemDefinition`（`.maybeStack(1).orNull()`），通过 `IStorageGrid.getMEMonitor(ITEM)` 经 `Actionable.SIMULATE/MODULATE` 扣除 |
| **工作台编码样板** | `AEApi.instance().definitions().items().encodedPattern()` | 与 `PatternEncodingHelper.encode()` 字节级一致：`in`（9 格 `IAEStack.toNBTGeneric()`，空位为空 `NBTTagCompound`）、`out`（产物）、`crafting=true`、`substitute`、`beSubstitute`、`author` |
| **多槽/流体处理样板** | `AEApi.instance().definitions().items().encodedUltimatePattern()` | GTNH 2.9.0 原生支持物品 + 流体 + 源质混合（`IAEStack.toNBTGeneric()` 写入 `in`/`out`，`crafting` 不设为 `true`）；通过 `AeApiProbe` 探测存在则启用 `ext.ae.pattern.ultimate`，缺失时平滑回退 `encodedPattern()` |
| **样板合法性自检** | `ICraftingPatternItem.getPatternForItem(ItemStack, World)` | 编码完成、消耗空白样板前先实例化校验，若返回 `null` 则直接中止并报错，绝不生成损坏样板 |
| **工作台配方匹配与索引** | `CraftingManager.getInstance().findMatchingRecipe(InventoryCrafting, World)` 与 `getRecipeList()` | 覆盖 `ShapedRecipes`、`ShapelessRecipes`、`ShapedOreRecipe`、`ShapelessOreRecipe`；合成时自动处理 `Item.hasContainerItem(stack)` / `getContainerItem(stack)`（铁桶、GT 工具耐久递减返还） |
| **ME 接口样板写入** | `IInterfaceViewable.getPatterns()`（`IInventory`） | 仅写入 `getStackInSlot(i) == null` 的空槽位并调用 `markDirty()`；移出时置 `null` 并注入 ME 存储 |

---

## 2. 实体终端联动解锁规则（已拍板：默认严格联动 + OP 开关可覆盖）

每个 AE 网络（`bridgeId`）在快照与概览推送中新增 `terminalAccess` 字段：

| 网页功能页 / 写操作 | 需在线的实体终端（`requirePhysicalTerminal = true` 时） | 未接驳时的网页表现 |
|---|---|---|
| **存储终端 / 自动下单 / CPU / 下单历史** | 无需额外终端（放置 `griddeck:ae_bridge` 即可） | 始终可用 |
| **合成终端（3×3 实时合成）** | 在线 `crafting`（`ICraftingTerminal`）≥ 1 | 标签页显示 🔒 锁图标与引导卡片：「请在游戏内向该 ME 网络接入在线的 **ME 合成终端** 以解锁」 |
| **样板终端（在线写样板）** | 在线 `pattern`（`IPatternTerminal` / `IPatternTerminalEx` / `ae2fc` 流体样板终端）≥ 1 | 标签页显示 🔒 锁图标与引导卡片（接入扩展/流体样板终端时额外解锁 18 槽 + 流体处理模式） |
| **ME 接口样板写操作（直塞 / 移出 / 洗白）** | 在线 `interface`（`IInterfaceTerminal`）≥ 1（样板终端直塞接口需同时满足样板终端 + 接口终端在线） | 仍可只读浏览接口与中键下单，写按钮置灰并提示需接入 **ME 接口终端** |

- **持久化配置**：`config/griddeck/ext/ae/settings.json`，默认 `{ "requirePhysicalTerminal": true }`。
- **OP 覆盖**：OP 可在网页 AE 顶部设置条一键切换「严格联动游戏内终端 / 全局开放（覆盖）」；后端在**所有写操作主线程入口**实时二次鉴权，杜绝前端绕过。

---

## 3. 包结构增量（全部在 `ext/ae/` 内，`core/` 零改动）

### 3.1 后端新增文件

```text
ext/ae/
├── model/                           # 纯 Java DTO（零 appeng.* 引用）
│   ├── AeTerminalAccess.java        # craftingUnlocked、patternUnlocked、patternExUnlocked、interfaceManageUnlocked、requirePhysicalTerminal、onlineCounts
│   ├── AeWorkbenchSlot.java         # slot(0..8)、key、displayName、enName、iconKey、count、availableInMe
│   ├── AeWorkbenchPreview.java      # valid、output(AePatternInfo.StackRef)、maxCraftable、containersReturned、error
│   ├── AeWorkbenchCraftResult.java  # craftedBatches、totalProduced、output、returnedContainers、message
│   ├── AeRecipeSummary.java         # recipeId、output、grid(List<AeWorkbenchSlot>)、shapeless、craftableInMe
│   ├── AeCatalogEntry.java          # 全服物品/流体检索项（key、iconKey、displayName、enName、modId、regName、meta、stackType、unit、inStock）
│   └── AePatternEncodeResult.java   # encoded、destination("interface"|"storage")、interfaceName、slot、pattern、message
├── service/                         # 纯业务逻辑（verifyCoreBoundary 严禁 import appeng.*）
│   ├── AeSettingsStore.java         # 读写 config/griddeck/ext/ae/settings.json（requirePhysicalTerminal 等）
│   └── AeTerminalWorkbenchService.java # 校验终端权限、限流与参数边界（times 1..64、槽位上限）、协调工作台/样板/目录/接口写操作
└── bridge/                          # ★ 全仓库唯一允许 import appeng.* 的隔离笼
    ├── AeWorkbenchBridge.java       # 纯 DTO 门面：终端解锁检查、工作台预览/合成、配方检索、目录检索、样板编码与接口槽位读写
    ├── impl/
    │   └── Ae2_9x_WorkbenchBridge.java # CraftingManager 索引、InventoryCrafting 匹配、原子扣料+容器返还、PatternEncodingHelper 同源 NBT 编码、IInterfaceViewable 写槽
    └── compat/
        ├── AeApiProbe.java          # 扩展探测：blankPattern / encodedPattern / encodedUltimatePattern / IPatternTerminal
        └── FallbackAeWorkbenchBridge.java
```

### 3.2 前端新增文件（全部打入 `AeTerminalPanel` 懒加载 chunk，主壳体积零增长）

```text
web/src/panels/ae/
├── AeTerminalPanel.tsx              # 子页扩展为：「存储终端」|「合成终端」|「样板终端」|「ME 接口与样板」|「合成 CPU」|「下单历史」+ OP 终端联动开关
├── AeCraftingTermPanel.tsx          # 左右分栏：左为实时 ME 库存（点击填入/快捷搜索），右为 3×3 工作台 + 实时产物预览 + 1/16/64 合成按钮 + 可折叠「配方库一键填入（Web NEI +）」
├── AePatternTermPanel.tsx           # 模式切换（工作台样板 / 处理样板[物品+流体]）+ 原料/产物槽位编辑（支持数量、×2/÷2、允许替换开关）+ 双来源拾取器（ME 库存 / 全服目录）+ 空白样板余量显示 + 目标接口下拉直塞按钮
└── AeInterfacePanel.tsx             # 增强：当 interfaceManageUnlocked 时每张样板新增「载入样板终端编辑」「移出回 ME」「洗白回 ME」
```

---

## 4. 架构与关键数据流

```mermaid
flowchart LR
    subgraph WEB["GridDeck Web (AeTerminalPanel)"]
        T_CRAFT["AeCraftingTermPanel<br/>(3×3 工作台 + 配方库一键填入)"]
        T_PAT["AePatternTermPanel<br/>(工作台/多槽流体样板 + 直塞接口)"]
        T_IF["AeInterfacePanel<br/>(载入重编 / 移出 / 洗白)"]
    end

    subgraph SVC["ext/ae/service/（零 appeng.*）"]
        SET["AeSettingsStore<br/>(requirePhysicalTerminal)"]
        WBS["AeTerminalWorkbenchService<br/>(权限二次校验 · 批次上限 64 · 防误操作)"]
        SET --> WBS
    end

    subgraph BRIDGE["ext/ae/bridge/（唯一 import appeng.*）"]
        WB["Ae2_9x_WorkbenchBridge<br/>CraftingManager + InventoryCrafting<br/>IMEMonitor 原子扣料/容器返还<br/>encodedPattern / encodedUltimatePattern<br/>IInterfaceViewable 空槽写入"]
    end

    WEB <-->|"WS Text JSON (ext.ae.*)"| WBS
    WBS <-->|"ctx.runOnMainThread()"| WB
```

---

## 5. 协议全集、能力协商与防刷物/防吞物护栏

### 5.1 新增能力清单（`capabilities`）
- `ext.ae.workbench.craft`（3×3 实时合成与配方检索）
- `ext.ae.pattern.encode`（工作台与处理样板编码）
- `ext.ae.pattern.ultimate`（GTNH 原生多槽物品 + 流体处理样板 `encodedUltimatePattern`）
- `ext.ae.interfaces.manage`（ME 接口样板直塞 / 移出 / 洗白）

### 5.2 新增 WebSocket 文本消息 Schema

| 消息 `type` | 入参 / 返回体 Schema |
|---|---|
| `ext.ae.settings.get` / `ext.ae.settings.set` | 入参（`set` 仅 OP）：`{ requirePhysicalTerminal: bool }`<br>返回：`{ requirePhysicalTerminal: bool }` |
| `ext.ae.workbench.preview` | 入参：`{ bridgeId, slots: [{ slot: 0..8, key }] }`<br>返回：`AeWorkbenchPreview`（精确产物、中文名、图标、`maxCraftable`、容器返还列表） |
| `ext.ae.workbench.craft` | 入参：`{ bridgeId, slots: [{ slot: 0..8, key }], times: int (1..64) }`<br>返回：`AeWorkbenchCraftResult`（实际合成批次、总产出、返还容器、提示） |
| `ext.ae.workbench.recipes` | 入参：`{ bridgeId, query: string, limit?: int (默认 30, 上限 60) }`<br>返回：`{ recipes: AeRecipeSummary[] }`（支持中文/英文/拼音匹配产物名，并预标每个原料在 ME 中的库存） |
| `ext.ae.catalog.search` / `ext.ae.catalog.reload` | `search` 入参：`{ bridgeId, query: string, stackType?: "all"\|"item"\|"fluid", limit?: int (默认 40, 上限 80) }`，返回：`{ entries: AeCatalogEntry[] }`（合并 ME 现货优先 + 全服已注册物品/流体，零库存也能选）<br>`reload`（仅 OP）：主动清空并重建配方索引与全服目录缓存 |
| `ext.ae.pattern.encode` | 入参：`{ bridgeId, mode: "crafting"\|"processing", inputs: [{ slot, key, count }], outputs: [{ slot, key, count }], substitute?: bool, beSubstitute?: bool, destination: "interface"\|"storage", interfaceId?: string }`<br>返回：`AePatternEncodeResult`（其中 `interfaceId` 由 `ext.ae.interfaces.list` 按 `dim:x:y:z:side` 稳定生成，解决同坐标多面 `PartInterface` 冲突） |
| `ext.ae.interfaces.remove_pattern` | 入参：`{ bridgeId, interfaceId, slot, clearToBlank?: bool }`<br>返回：`{ removed: bool, returnedToStorage: bool, message: string }` |

### 5.3 安全、防刷物与防吞物硬护栏（必须逐条落到代码与单测）
1. **单次合成批次硬上限 `1..64`**：工作台实时合成一次最多执行 64 次循环（耗时 < 2ms，不触发 50ms 看门狗）；大批量需求请直接点按钮转写样板交给 AE 自动合成 CPU。
2. **原子防吞物事务 + MODULATE 中途回滚（已拍板：模型 A 预览不锁料，点击合成才原子扣料）**：
   - 预览阶段（`workbench.preview`）只读 ME 快照、不锁定也不扣除任何物品；
   - 合成执行前先将 3×3 槽位中同种原料合并计数，用 `IMEMonitor.extractItems(..., Actionable.SIMULATE)` 预检原料，并用 `injectItems(..., Actionable.SIMULATE)` 预检产物与返还容器容量（满盘直接拒绝）；
   - **MODULATE 中途失败回滚**：按合并后清单逐项 `extractItems(MODULATE)` 并记录已扣清单；任一项中途扣料不足或失败时，立即遍历已扣清单调用 `injectItems(MODULATE)` 原样退回 ME（退回失败记 `WARN` 日志并报错），保证物品守恒；
   - **容器类 vs GT 工具类语义区分**：严格遵循 Forge `Item.hasContainerItem(stack)` → `getContainerItem(stack)`（返回非 `null` 则返还空容器或扣耐久后的 GT 工具，返回 `null` 则正常消耗不返还）。
3. **空白样板与接口并发防吞（Pattern Encoding）**：
   - 先完整构建并调用 `ICraftingPatternItem.getPatternForItem(encodedStack, world)` 自检通过后，再从 ME 扣 1 张空白样板；
   - 若用户选择 `destination = "interface"`，先校验目标接口存在且有空槽再扣空白样板；若扣完后塞槽瞬间失败，立即将编码样板回存 ME（若 ME 也满则退回空白样板），绝不丢失样板。
4. **配方库与目录内存有界 + 缓存失效策略**：
   - 全服物品/流体目录与 `CraftingManager` 配方索引在首次查询时懒构建并做轻量元数据缓存（只保留轻量引用与字符串键，不深拷贝大 NBT），每次搜索返回上限 60–80 条；
   - **失效策略**：① `onDisable()`（含停服与热重载）自动清空；② 10 分钟 TTL 自动重建；③ OP 可通过 `ext.ae.catalog.reload`（网页端按钮，不改 Core 命令）手动立即重建。
5. **服务端权限二次校验**：
   - `workbench.craft`、`pattern.encode`、`interfaces.remove_pattern` 在服务端主线程均实时检查 `terminalAccess`；未满足条件且 `requirePhysicalTerminal == true` 时返回 `FORBIDDEN` 错误。

---

## 6. 分步实施计划（W1–W5）与验收 Checklist（T1–T9）

### 6.1 实施里程碑

| 里程碑 | 内容 | 产出物 |
|---|---|---|
| **W1 实体终端探测与配置存储** | 升级 `Ae2_9x_Bridge.inspectTerminals`（`ICraftingTerminal`/`IPatternTerminal`/`IInterfaceTerminal`/`ae2fc`）+ `AeTerminalAccess` + `AeSettingsStore` + `ext.ae.settings.*` | 每个网络实时输出精准 `terminalAccess` 解锁状态 |
| **W2 工作台与样板编码桥接（隔离笼）** | 实现 `ext/ae/model/*` 新 DTO、`AeWorkbenchBridge`、`Ae2_9x_WorkbenchBridge`（3×3 预览/原子合成/GT 工具耐久返还/配方检索/全服目录/`encodedPattern`+`encodedUltimatePattern` 原生编码/ME 接口直塞与移出）、升级 `AeApiProbe` | `verifyCoreBoundary` 绿灯，`appeng.*` 零外泄 |
| **W3 协调层、接线与纯 Java 单测** | 实现 `AeTerminalWorkbenchService`、`AeExtension` 接线与 `AeWorkbenchUnitTest`（终端权限拦禁、OP 覆盖、多格同料合并计数、满盘防吞物回滚、空白样板不足拦禁、批量上限 1..64） | 全部 JUnit 单元测试绿灯 |
| **W4 前端合成终端与样板终端** | 实现 `AeCraftingTermPanel`（3×3 + Web NEI `+` 配方库一键填入）、`AePatternTermPanel`（工作台/处理[物品+流体]双模式 + 全服目录拾取 + 一键直塞指定 ME 接口）、升级 `AeInterfacePanel`（载入编辑/移出/洗白）与 `AeTerminalPanel` 锁态引导 | `tsc --noEmit && npm run build` 绿灯，主壳体积零增长 |
| **W5 CI 发布与 `GTNH-2.9.0-Test` 实机验收** | 跑通 GitHub Actions + Release `v1.0.0-alpha.5` + 双端部署 + 实机逐条验证 T1–T9 | 网页直接合成与在线写样板直塞 ME 接口全链路跑通 |

### 6.2 AE-3 验收 Checklist

- [ ] **T1. 核心零改动与边界门禁**：`src/main/java/com/general000/griddeck/core/` **零行改动**；CI `verifyCoreBoundary` 与全部 JUnit 单元测试绿灯。
- [ ] **T2. 实体终端严格联动与 OP 覆盖**：未接入 ME 合成终端/样板终端的 AE 网络，网页对应标签页显示锁态且服务端拒绝写操作；在游戏内贴上并通电接入对应终端后，网页实时解锁；OP 切换覆盖开关后可绕过锁态并持久化至 `settings.json`。
- [ ] **T3. 3×3 工作台合成终端 + 配方库一键填入（模型 A：预览不扣料）**：在网页搜索工作台配方（中文/拼音，如“工作台”/“活塞”/“钻石块”）一键填入 3×3，预览阶段验证**不扣料、不锁料**，显示正确中文产物与可合成上限；点击合成 1 / 16 次后 ME 原料准确扣减、产物准确入库。
- [ ] **T4. 容器类与 GT 工具类返还验证**：分别验证①容器类（如铁桶：`hasContainerItem` 非 null，合成后空桶准确返还回 ME）；②GT 工具类（按 `getContainerItem` 返回扣耐久后的同款工具，或耐久耗尽返回 `null` 正常销毁，未吞也未刷工具）。
- [ ] **T5. 网页编码工作台样板并直塞 ME 接口**：在样板终端切至「工作台模式」，填入配方、勾选允许替换，选择目标「分子装配室」ME 接口点击编码，验证 ME 扣除 1 张空白样板、新样板直接出现在该接口空槽内，且游戏内立刻可中键下单。
- [ ] **T6. 网页编码物品 + 流体处理样板（零库存可写）**：切至「处理模式」，通过**全服目录**搜出 ME 中没有现货的物品与流体（如水/氧气 `1000 mB`），编写处理样板并直塞接口，在游戏内打开该 ME 接口确认样板为原生 `encodedUltimatePattern` 且物品/流体与数量完全正确。
- [ ] **T7. ME 接口样板反向编辑与移出**：在「ME 接口与样板」页点「载入样板终端编辑」准确回填原料与产物；点「移出回 ME」或「洗白回 ME」后游戏内接口槽位清空且样板/空白样板准确回到 ME 存储。
- [ ] **T8. 防吞物与异常护栏**：空白样板不足时提示清晰且不修改接口；ME 存储满盘时合成被原子拦截且不扣料；单次 `times > 64` 被拒绝。
- [ ] **T9. 优雅停机与 GitHub 同步**：`stop` 关服零残留线程；GitHub `main`、`README.md`、`CHANGELOG.md`、`docs/` 与 Release `v1.0.0-alpha.5` 同步到位。
