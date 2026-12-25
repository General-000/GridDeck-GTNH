# GridDeck 稳定性评审与整改跟踪（v2.7.1）

> 基线提交：`4cf4c03`（`v2.7.0`）
> 执行规范：见根目录 [AGENTS.md](../AGENTS.md)
> 原则：每项独立提交（代码修复 + 对应回归测试同行），模拟测试与实机存档结果分开记录，未验证项不得写为通过。

---

## 1. 缺陷清单总览（GD-01 至 GD-08）

| 编号 | 优先级 | 问题摘要 | 适用条款 | 源码入口 | 修复提交 | 自动化验证 | 实机验证 | 状态 |
|---|---|---|---|---|---|---|---|---|
| **GD-01** | **P0** | 任务报超时失败后，排队中的 AE 扣料仍在下一 Tick 执行；执行中超时防重入与部分退款差额核算 | W1–W4 | `ContractBus.java` · `QuestCoordinatorService.java` · `QuestExtension.java` | `3182b8b` | 通过（5 项新增 + 228 项既有 = 233 项全绿） | 端点 `ext.quest.operation.status` 与跨权阻断实机通过；真实存档扣料/断线/部分退款未测 | `[~]` |
| **GD-02** | **P1** | 切换 AE 网络或刷新详情后，任务多选一奖励被重置为索引 0 | U1 | `QuestbookPanel.tsx` | `d3a297c` | 通过（4 项新增 Vitest 全绿） | 未测（前端状态与 DOM 回归已覆盖） | `[x]` |
| **GD-03** | **P1** | 计划器超过 512 个查询键被 AE 上限静默截断，误报缺货；局部失败未区分未知与零库存 | D2 | `PlannerService.java` · `AeNetworkManager.java` · `PlannerPanel.tsx` | `c2e6c4b` | 通过（6 项 Java + 1 项前端新增全绿） | 通过（隔离测试服 15 计划共 600 唯一键直查真实 AE2，第 600 项 `stockStatus=known` / 实际库存 214） | `[x]` |
| **GD-04** | **P1** | 首次 `platform.vitals` 读取失败，Bento 驾驶舱仍显示 20 TPS / 100% 健康度 / 运行平稳 | D1 | `DashboardPanel.tsx` | `92eb677` | 通过（3 项新增 Vitest 全绿） | 实机正常遥测展示通过（首次失败场景由模拟测试覆盖） | `[x]` |
| **GD-05** | **P1** | 单个已失败的 AE 网络同时被计入在线 1 和离线 1 | D3 | `DashboardPanel.tsx` · `dashboardMetrics.ts` | `92eb677` | 通过（3 项组件 + 1 项纯函数单测全绿） | 通过（实机 2 个健康 AE2 网络展示在线 2 / 离线 0；单网失败互斥由单测覆盖） | `[x]` |
| **GD-06** | **P1** | AI 副驾驶按对象解析 `metrics.alerts` 字符串数组，漏掉 JVM 简报告警并退化为 GT 故障数 | D4–D5 | `AiToolOrchestrator.java` · `AiCopilotDrawer.tsx` | `37a3165` | 通过（4 项新增 Vitest 全绿） | 通过（实机 `ext.ai.briefing` 返回字符串数组 1 条，AI 副驾驶正确显示「简报告警 1」及原文） | `[x]` |
| **GD-07** | **P2** | 从经典侧栏/悬浮 Dock 切换到顶部导航后，设置页未提交 JSON 输入被卸载清空 | U2 | `App.tsx` | `8f1503f` | 通过（3 项新增 Vitest 全绿） | 通过（实机浏览器设置页填入未提交 JSON，经经典→顶部→悬浮 Dock→经典全链路保留不变） | `[x]` |
| **GD-08** | **P0** | MC 1.7.10 生产混淆包中 `AeNetworkAnchor.getWorldObj()` 与 `TileEntity.getWorldObj()`（SRG `func_145831_w`）冲突，AE 合成模拟/工作台/样板编码/拓扑回退报 `AbstractMethodError` | V | `AeNetworkAnchor.java` · `TileAeBridge.java` · `ServerOnlyAeAnchor.java` · `Ae2_9x_*Bridge.java` | `a876944` | 通过（新增 `SrgInterfaceCollisionTest` 2 项 + `reobfJar` 字节码校验） | 通过（实机复测 `ext.ae.craft.simulate` 钻石块 ×64 返回 `byteTotal=192 / canSubmit=true`、`ext.ae.workbench.preview` 正常，零 `AbstractMethodError`） | `[x]` |

---

## 2. 维护与重构基线（M-01 至 M-03）

基线统计（`4cf4c03`）：
- `src/main` 与 `web/src` 中超过 800 行的 Java / TS / TSX 文件：**59 个**（作为拆分评审提示，改到或新增职责时优先拆离纯逻辑与视图）。
- `src/main/java` 中无可执行语句的 `catch` 块（JDK 25 AST 统计，含仅注释块）：**183 处**（优先排查物品转移、权限隔离、持久化与反射桥路径）。

| 编号 | 事项 | 适用条款 | 提交 | 状态 |
|---|---|---|---|---|
| **M-01** | 排查并清理物品转移、权限/隔离、持久化、反射桥路径中的无解释静默 `catch`，补充上下文日志与安全忽略说明 | E1–E2 | `6ee0f25` | `[x]` |
| **M-02** | 纯重构拆分 `DashboardPanel.tsx`（`dashboardMetrics.ts` + 单测 / `DashboardWidgets.tsx` / `DashboardBentoView.tsx` / `DashboardClassicView.tsx`）与 `App.tsx`（`navConfig.ts` + 单测 / `QuickPrefsPopover.tsx` / `NavChrome.tsx`） | C1–C3 | `6981ebc` · `126de4c` | `[x]` |
| **M-03** | 隔离 GTNH 2.9.0 测试服实机核验：OP + 2 名普通玩家 + 1 名访客多角色权限隔离对照、600 键超限分批实查真实 AE2、浏览器实机核验与双 JAR 门禁 | P1–P2, W1–W4, V | 本提交 | `[~]` |

---

## 3. 逐项验收记录

### GD-01（P0 · 契约排队超时防扣料 / 操作 ID 防重入 / 退款逐项核算）
```text
编号与适用条款    GD-01 · W1–W4
基线 → 修复提交   4cf4c03 → 3182b8b
影响范围与复现    ContractBus.call + ContractResult + QuestCoordinatorService + QuestExtension + ErrorCodes
预期值 / 实际值   修复前：排队超时后下一 Tick 仍扣料 64 且提示已全额退回；部分退款 40/64 仍报已全额退回。修复后：排队超时零扣料且报“未扣料”；执行中超时记为 UNCERTAIN 并凭 operationId / 持久账本阻断重复扣料；部分退款精准报告应退 64 / 已退 40 / 尚差 24。
自动化命令与结果  .\gradlew.bat verifyCoreBoundary test checkstyleMain checkstyleTest -PskipWebBuild --no-daemon → 通过（233 项 Java 单测含 5 项 QuestContractTimeoutRegressionTest 全绿）
实机环境与结果    隔离 GTNH 2.9.0 测试服实测：ext.quest.operation.status 只读查询与跨玩家/访客提交阻断（code=forbidden）通过；真实存档下实际 AE 扣料提交 BetterQuesting 与真断线/区块卸载核账未测。
剩余风险与回退    仅本提交独立可 git revert；真实存档 AE 扣料 + BetterQuesting 实提与断线核账仍待生产前用独立测试存档补测。
```

### GD-02（P1 · 切换 AE 网络保留多选一奖励）
```text
编号与适用条款    GD-02 · U1
基线 → 修复提交   4cf4c03 → d3a297c
影响范围与复现    QuestbookPanel.tsx loadDetail + reconcileChoiceSelections + Claim 按钮门控
预期值 / 实际值   修复前：切换 AE 网络后 choiceSelections 被重置为 0。修复后：按任务 + 奖励组 + 稳定选项标识保留选择（支持换网络、重排、中英切换）；原选项消失时清空并禁用领取要求重选；刷新中禁用提交；切至另一任务时完全隔离。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（RewardChoice.test.tsx 4/4 + 全量 49/49 全绿）
实机环境与结果    未测（纯前端状态交互，已用真实 Preact 组件与模拟接口覆盖）
剩余风险与回退    仅本提交独立可 git revert。
```

### GD-03（P1 · 计划器超 512 键分批查询与未知状态）
```text
编号与适用条款    GD-03 · D2
基线 → 修复提交   4cf4c03 → c2e6c4b
影响范围与复现    AeNetworkManager.queryStorageBatchContractOnMainThread + PlannerService.populateStockCache + PlannerPanel.tsx
预期值 / 实际值   修复前：513 种误报 1 项缺货、550 种误报 38 项缺货，AE 提供方静默截断，前端把未知库存展示为 0 与缺口。修复后：AE 超过 512 键显式报 BATCH_LIMIT_EXCEEDED；计划器按 ≤512 分批合并，511/512/513/550 零误报；局部失败标 unknown 且前端显示“库存未知”并排除出已确认缺口。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test + .\gradlew.bat verifyCoreBoundary test checkstyleMain checkstyleTest -PskipWebBuild --no-daemon → 通过（PlannerBatchQueryRegressionTest 6/6 + PlannerStockStatus.test.tsx 1/1 全绿）
实机环境与结果    隔离 GTNH 2.9.0 测试服实测通过：创建 15 个临时计划共 600 个唯一键，将真实 AE2 中存量 214 的钻石块放在第 600 项（越过 512 上限），实测返回 stockStatus="known"、aeAvailable=true、aeStock=214、deficit=0，随后清理全部临时计划。
剩余风险与回退    仅本提交独立可 git revert。
```

### GD-04 & GD-05（P1 · 仪表盘禁止伪造健康默认值 / AE 网络去重单次归类）
```text
编号与适用条款    GD-04 · D1；GD-05 · D3
基线 → 修复提交   4cf4c03 → 92eb677（重构拆分：6981ebc）
影响范围与复现    DashboardPanel.tsx + dashboardMetrics.ts + DashboardBentoView.tsx + DashboardClassicView.tsx
预期值 / 实际值   GD-04：首次失败显示“暂无数据”与“—”，不出现 20 TPS/100%/运行平稳；后续失败标明“已过期”且不追加重复历史采样。GD-05：按 networkId/bridgeId 合并去重，每网唯一归入在线/离线/过期/未知互斥桶。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（DashboardTelemetry.test.tsx 6/6 + dashboardMetrics.test.ts 4/4 全绿）
实机环境与结果    隔离 GTNH 2.9.0 测试服浏览器实测：Bento 驾驶舱正常展示实时 20.0 TPS / 0.4ms MSPT / 堆内存，2 个健康 AE2 网络显示在线网络 2、离线网络 0，无控制台异常；首帧失败与单网失败互斥已由自动化组件测试验证。
剩余风险与回退    两项修复独立集中于 92eb677，纯重构拆分独立于 6981ebc，各自可独立回退。
```

### GD-06（P1 · AI 副驾驶解析简报告警字符串数组）
```text
编号与适用条款    GD-06 · D4–D5
基线 → 修复提交   4cf4c03 → 37a3165
影响范围与复现    AiCopilotDrawer.tsx parseBriefingSnapshot + computeBaseHealth + 简报告警卡片
预期值 / 实际值   修复前：把 metrics.alerts 字符串数组当对象解析失败，退化取 gt.issueCount，漏掉 JVM 简报告警。修复后：直接解析 metrics.alerts 字符串数组并标注“简报告警”与展示原文，关键遥测缺失不给 100%，TPS/GT 扣分去重。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（AiCopilotBriefing.test.tsx 4/4 全绿）
实机环境与结果    隔离 GTNH 2.9.0 测试服实测通过：ext.ai.briefing 返回 metrics.alerts = ["检测到异常/维护中 GT 机器或设施: 1 台"]，浏览器右侧 AI 副驾驶显示「简报告警 1」并完整渲染该告警条文。
剩余风险与回退    仅本提交独立可 git revert。
```

### GD-07（P2 · 切换导航布局保留工作区未提交输入）
```text
编号与适用条款    GD-07 · U2
基线 → 修复提交   4cf4c03 → 8f1503f（重构拆分：126de4c）
影响范围与复现    App.tsx 统一 gd-main-col / gd-topnav-header 容器使 gd-workspace-row 保持稳定子节点位次
预期值 / 实际值   修复前：切换顶部导航导致 SettingsPanel 重挂载清空输入框。修复后：经典侧栏 → 顶部导航 → 悬浮 Dock → 经典侧栏全程保持同一 textarea DOM 实例与未提交内容不变。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（LayoutReview.test.tsx 3/3 + navConfig.test.ts 3/3 全绿）
实机环境与结果    隔离 GTNH 2.9.0 测试服浏览器实测通过：设置页 JSON 恢复框输入 {"m03":"keep-me"} 后依次切换顶部导航、悬浮 Dock、经典侧栏，每一步内容均保持原值不丢失。
剩余风险与回退    行为修复（8f1503f）与外壳拆分（126de4c）独立提交，可分别回退。
```

### GD-08（P0 · MC 1.7.10 SRG 混淆冲突导致 `TileAeBridge.getWorldObj()` 报 `AbstractMethodError`）
```text
编号与适用条款    GD-08 · V（实机混淆包验证）
基线 → 修复提交   5bbc15f → a876944
影响范围与复现    AeNetworkAnchor.getAnchorWorld() + TileAeBridge + ServerOnlyAeAnchor + Ae2_9x_CraftBridge / WorkbenchBridge / TopologyBridge
预期值 / 实际值   修复前：实机点击 AE 下单合成钻石块抛出 AbstractMethodError: Method TileAeBridge.getWorldObj()Lnet/minecraft/world/World; is abstract。修复后：接口改名为 getAnchorWorld() 并在 TileAeBridge / ServerOnlyAeAnchor 显式实现，reobfJar 字节码校验存在具体方法，永久单测拦截 TileEntity/Entity 子类接口同名冲突。
自动化命令与结果  .\gradlew.bat verifyCoreBoundary test build -PskipWebBuild -x spotlessCheck --no-daemon + javap reobfJar → 通过（235 项 Java 单测含 SrgInterfaceCollisionTest 2/2 全绿）
实机环境与结果    隔离 GTNH 2.9.0 测试服实测通过：ext.ae.craft.simulate（钻石块 x64）返回 ok=true、byteTotal=192、canSubmit=true；ext.ae.workbench.preview 返回 ok=true、availableInMe=214，零 AbstractMethodError。
剩余风险与回退    仅本提交独立可 git revert；全仓已排查所有继承 Minecraft 父类并实现接口的类（仅 TileAeBridge 与 AbstractGridDeckVehicle，后者零冲突）。
```

### M-01 / M-02 / M-03（维护清理、纯重构、双包门禁与隔离多角色实机核验）
```text
维护与重构提交    M-01: 6ee0f25（清理 10 个核心/持久化/权限/AE/Quest 桥接文件中的静默 catch，补充 Log4j2 上下文日志或安全忽略注释）
                  M-02a: 6981ebc（DashboardPanel.tsx 3063 → 845 行，拆出 dashboardMetrics.ts + 4 项纯单测 + Widgets/Bento/Classic 视图）
                  M-02b: 126de4c（App.tsx 1691 → 937 行，拆出 navConfig.ts + 3 项纯单测 + QuickPrefsPopover + NavChrome）
本地全量门禁      1. npm --prefix web run typecheck && npm --prefix web test && npm --prefix web run build → 11 文件 49/49 Vitest 通过；web/src 显式 any 计数 = 0；Vite 生产构建 + 预压缩通过。
                  2. .\gradlew.bat verifyCoreBoundary test build -PskipWebBuild -x spotlessCheck --no-daemon → verifyCoreBoundary(false)、233/233 JUnit、checkstyleMain/Test、reobfJar 全绿；普通 JAR 含 index.html / GridDeckMod.class / LICENSE / THIRD-PARTY-NOTICES.txt，且 faulttest=0。
                  3. .\gradlew.bat verifyCoreBoundary jar reobfJar -PenableFaultTest -PskipWebBuild -x spotlessCheck --no-daemon → verifyCoreBoundary(true) 通过，FaultTest JAR 含 FaultTestExtension.class=1；随后重跑普通 reobfJar 恢复 build/libs 为普通包（faulttest=0）。
隔离实机多角色    隔离 GTNH 2.9.0 测试服（Forge 10.13.4.1614 · lwjgl3ify · JDK 25）实测 4 角色：OP、非 OP 玩家 A、非 OP 玩家 B、归属玩家 A 的只读访客：
                  - OP 接口边界：玩家 A / 玩家 B / 访客访问 platform.status、platform.console.exec 全部拒绝（code=forbidden）；OP 正常通过。
                  - 无主 AE 网络：玩家 A / 玩家 B / 访客均拒绝（code=forbidden），仅 OP 可见。
                  - 归属隔离：分配网络 1 → 玩家 A、网络 2 → 玩家 B 后，玩家 A 与玩家 A 的访客仅可见并可读网络 1、对网络 2 拒绝（forbidden）；玩家 B 仅可见并可读网络 2、对网络 1 拒绝（forbidden）。
                  - 计划器隔离：玩家 A 创建的计划对玩家 B 不可见且删除被拒（forbidden）。
                  - 访客只读边界：访客对 ext.ae.networks.rename / ext.planner.create / ext.quest.submit / platform.tokens.list 全部拒绝（forbidden）。
                  - 跨网任务提交：玩家 B 对玩家 A 的 AE 网络调用 ext.quest.submit 被拒（forbidden）。
                  - 核验完毕后恢复两个 AE 网络原始归属、撤销临时访客令牌、删除全部临时计划，并优雅停服释放内存。
未验证项声明      1. 真实存档内使用真实 AE2 库存实际扣除物品提交 BetterQuesting 任务及部分退款/崩服恢复未在实机触发（仅通过确定性 JUnit 模拟测试 + 实机只读状态端点与跨权阻断验证）。
                  2. 线上/生产存档未触碰；远程 CI 与 GitHub Release（v2.7.1）已通过，本次复评边界补丁（v2.7.2 候选）仅提交于本地 `main`，尚未推送或打 tag。
```

---

## 4. `v2.7.1` 复评边界缺陷整改（`v2.7.2`，基线 `6defb40`）

> 复评来源：针对 `v2.7.1`（`6defb40`）开展独立对抗复评后确认的 4 项真实边界缺陷，按 `AGENTS.md` 规范逐项先复现 RED 再落盘独立原子提交（代码修复 + 永久回归测试同行）。

| 编号 | 优先级 | 复评边界问题 | 适用条款 | 源码入口 | 修复提交 | 自动化验证 | 实机验证 | 状态 |
|---|---|---|---|---|---|---|---|---|
| **GD-01 边界** | **P0** | 执行中超时后迟到 BQ 回执确认部分消耗（`ok=true`，实耗 40 / 余料 24），未退还余料即直接标记 `COMPLETED` | W1–W4 | `QuestCoordinatorService.java` | `fa68723` | 通过（`QuestContractTimeoutRegressionTest` 新增 3 项：同步余料退还、迟到回执余料退还、迟到退还缺口保持 `UNCERTAIN` + 重复查询幂等，238/238 JUnit 全绿） | 实机验证 `ext.quest.operation.status` 只读端点正常；真实存档实际扣料/迟到部分退款未测 | `[~]` |
| **GD-02 边界** | **P1** | 切换 AE 网络 A → B 且 B 的 `ext.quest.detail` 失败时保留了 A 的旧 `detail`，旧详情仍允许向 B 发起 `ext.quest.claim` | U1 | `QuestbookPanel.tsx` | `23bfbbf` | 通过（`RewardChoice.test.tsx` 增至 5/5，覆盖 `{ change: true, failRefresh: true }` 断言 `ext.quest.claim` 调用为 0；50/50 Vitest 全绿） | 实机浏览器任务书 49 章节与切网 `测试二号 → 测试一号` 刷新正常（只读）；刷新失败阻断领奖由 Vitest 覆盖 | `[x]` |
| **GD-03 边界** | **P1** | AE 适配器返回空映射（桥接离线 / `storageGrid == null`）或单批漏键时，`AeNetworkManager` 预填 0 并返回 `ok=true`，导致 `PlannerService` 把缺失库存误判为已确认 0 | D2 | `AeNetworkManager.java` · `PlannerService.java` | `1aa52a6` | 通过（`PlannerBatchQueryRegressionTest` 新增 3 项：第二批空响应标 `unknown`、第二批显式 0 标 `known`、单批部分漏键保留已知且漏键标 `unknown`；241/241 JUnit 全绿） | 通过（隔离 GTNH 2.9.0 实测：活跃桥 `测试一号` 返回 `diamond_block have=230/known` 与 `dragon_egg have=0/known`；离线/不存在桥返回 `aeAvailable=false/unknown`，临时计划已清理） | `[x]` |
| **GD-04 边界** | **P1** | `platform.vitals` 正常但 GT 电力、GT 机器、告警历史均失败时，Bento 驾驶舱顶部显示「降级 3」，下方却同时渲染绿色「GT5U 产线与电网状态正常」「暂无活跃告警事件」「全部正常」 | D1 | `dashboardMetrics.ts` · `DashboardPanel.tsx` · `DashboardBentoView.tsx` · `DashboardClassicView.tsx` · `DashboardWidgets.tsx` | `2fbce7c` | 通过（`DashboardTelemetry.test.tsx` 新增 4 项：3 源全失败/全成功对照、GT 半降级不报正常、成功后二次轮询失败标「已过期」并恢复；54/54 Vitest 全绿） | 实机浏览器 Bento 驾驶舱正常展示实时 TPS/AE/GT/告警（0 控制台错误）；3 源降级与二次轮询过期由 Vitest 覆盖 | `[x]` |

### `v2.7.2` 本地全量门禁与隔离实机复测记录
```text
提交区间          6defb40 (v2.7.1) → fa68723 (GD-01) → 23bfbbf (GD-02) → 1aa52a6 (GD-03) → 2fbce7c (GD-04) → a6f6518 → v2.7.2
前端门禁          npm --prefix web run typecheck && npm --prefix web test && npm --prefix web run build
                  → tsc 0 错误；11 文件 54/54 Vitest 全绿；web/src 显式 any = 0；Vite 生产构建 + 预压缩通过。
Java 与普通 JAR   .\gradlew.bat verifyCoreBoundary test build -PskipWebBuild -x spotlessCheck --no-daemon
                  → verifyCoreBoundary(false) 通过；241/241 JUnit（0 失败/错误）；checkstyleMain/Test 通过；
                  → griddeck-2.7.2.jar：index.html=2（含 .gz）、GridDeckMod.class=1、LICENSE=1、THIRD-PARTY-NOTICES.txt=1、FaultTestExtension.class=0；
                  → javap TileAeBridge：getAnchorWorld=1、getWorldObj=0。
FaultTest 与恢复  .\gradlew.bat verifyCoreBoundary jar reobfJar -PenableFaultTest -PskipWebBuild -x spotlessCheck --no-daemon
                  → verifyCoreBoundary(true) 通过，FaultTestExtension.class=1；
                  → 随后重跑普通 reobfJar 恢复 build/libs/griddeck-2.7.2.jar，确认 FaultTestExtension.class=0。
隔离实机复测      隔离 GTNH 2.9.0 测试服（Forge 10.13.4.1614 · lwjgl3ify · JDK 25）：
                  - 20/20 扩展 ENABLED，20/20 反射桥 ACTIVE（0 FALLBACK / 0 FAILED），latest.log 零 ERROR / Exception / AbstractMethodError。
                  - GD-08 复测：真实「测试一号」ext.ae.craft.simulate（钻石块 x64）返回 byteTotal=192 / canSubmit=true；浏览器模拟下单 1 个 3 B / 16 个 48 B（未下单）正常。
                  - GD-03 实机：真实「测试一号」返回 diamond_block known(230) & dragon_egg known(0)；不存在/离线桥接器返回 unknown / aeAvailable=false（临时计划已删除）。
                  - 浏览器实机：Bento 驾驶舱、任务书 49 章与切网刷新、AE 存储与合成模拟、计划器全链路 0 控制台报错、0 未捕获异常；验证后已优雅停服释放内存。
未验证项声明      1. 真实 GTNH 2.9.0 存档下 BetterQuesting 真实 AE 扣料提交与迟到部分退款/断线恢复仍未在实机存档触发（仅由确定性 JUnit 模拟测试 + 实机只读端点覆盖）。
```

---

## 5. `v2.8` 外部扩展底座、版本握手与实机全生命周期验证（基线 `f9dde4e`）

> 决策背景：结合针对 `v2.7.2` 的架构复审，确定官方继续保持**单包全量发行（方案 A）**，同时在 `v2.8` 补齐外部独立扩展 JAR 的发现故障隔离、跨主版本握手兼容、纯 SPI 编译期接口包与独立只读样例全生命周期验证。

| 序号 | 事项 | 源码入口 | 提交 | 自动化验证 | 实机验证（GTNH 2.9.0） | 状态 |
|---|---|---|---|---|---|---|
| **1** | `ExtensionHost` 逐提供者 `ServiceLoader` 故障隔离 + 来源 JAR 定位 + 管理控制台/命令诊断 | `ExtensionHost.java` · `ExtensionContainer.java` · `PlatformAdminDispatcher.java` · `CommandGridDeck.java` | `0a72eb0` | 通过（新增 `ExtensionDiscoveryIsolationTest` 2 项：坏包排最前不阻塞健康包、构造异常/重复 ID/高 API 版本精准指向来源 JAR；243/243 JUnit） | 通过（`aaa-broken-spi-test.jar` 排在主包与健康包之前报 `CLASS_NOT_FOUND`，准确隔离并报告来源 JAR，其余 21/21 正常扩展不受影响） | `[x]` |
| **2** | 解除 `GridDeckMod.isCompatibleVersion` 的 `major == 2` 硬编码并覆盖 2.x/3.x 握手矩阵 | `GridDeckMod.java` | `1547e82` | 通过（`ServerOnlyCompatTest` 新增跨主版本/预发布/非法版本矩阵，确认 `3.0.0 ↔ 3.0.0/3.1.0` 通过且跨主版本拒绝；244/244 JUnit） | 函数级与单测矩阵验证（实机联机握手待 `3.x` 双端发布前补充） | `[x]` |
| **3** | 新增编译期 `griddeckApiJar`（仅含 `core.spi`）与独立目录只读外部扩展示例 `spi_trial` | `build.gradle.kts` · `examples/external-spi-sample/**` | `27027aa` | 通过（新增 `ExternalApiSampleTest`：纯 `core.spi` + `gson` 以 `--release 8` 独立编译打包、零重复 SPI 类、全生命周期与启停清理通过；245/245 JUnit；`griddeck-api` 含 24 个 SPI 类、0 非 SPI 类） | 通过（隔离 GTNH 2.9.0 实机完成 `griddeck-spi-trial-1.0.0.jar` 装入 → `ext.spi_trial.summary` 实调 → 运行时停用/恢复 → 卸载重启回归 20/20 干净基线） | `[x]` |
| **4** | 统一前端扩展能力状态机（未安装/已关闭/缺依赖/故障/缺能力/可用）并在管理控制台展示来源 JAR 与发现异常表 | `navConfig.ts` · `App.tsx` · `AdminConsolePanel.tsx` | `9625441` | 通过（`navConfig.test.ts` 增至 5 项，覆盖 6 种能力状态与未知面板安全跳过；56/56 Vitest，0 显式 `any`） | 通过（实机浏览器访问「管理控制台 → 状态」截屏确认 `spi_trial` 显示 `griddeck-spi-trial-1.0.0.jar` 徽章与「运行中」，`扩展发现异常隔离报告 (1)` 显示 `aaa-broken-spi-test.jar`，0 控制台错误） | `[x]` |
| **5** | 修订 `EXTENSION_SPI.md`（重启生命周期、信任边界、按操作契约降级矩阵、修正过时 `TopicActivityListener` 示例） | `docs/EXTENSION_SPI.md` | `2717bad` | 文档核对一致 | — | `[x]` |

### `v2.8` 本地全量门禁与隔离实机生命周期记录
```text
提交区间          f9dde4e (v2.7.2) → 0a72eb0 → 1547e82 → 27027aa → 9625441 → 2717bad
前端门禁          npm --prefix web run typecheck && npm --prefix web test && npm --prefix web run build
                  → tsc 0 错误；11 文件 56/56 Vitest 全绿；web/src 显式 any = 0；Vite 生产构建 + 预压缩通过。
Java 与制品门禁   .\gradlew.bat verifyCoreBoundary griddeckApiJar test build -PskipWebBuild -x spotlessCheck --no-daemon
                  → verifyCoreBoundary(false) 通过；245/245 JUnit（0 失败/错误）；checkstyleMain/Test 通过；
                  → griddeck-2.7.2.jar：index.html=2、GridDeckMod.class=1、LICENSE=1、THIRD-PARTY-NOTICES.txt=1、FaultTestExtension.class=0；
                  → javap TileAeBridge：getAnchorWorld=1、getWorldObj=0；
                  → griddeck-api-2.7.2.jar：仅含 24 个 com/general000/griddeck/core/spi/*.class + LICENSE（0 非 SPI 类）；
                  → FaultTest 门禁确认 FaultTestExtension.class=1，随后恢复为普通包（FaultTestExtension.class=0）。
GTNH 实机生命周期 隔离 GTNH 2.9.0 测试服（Forge 10.13.4.1614 · lwjgl3ify · JDK 25）：
                  - Phase A+B（装入 griddeck-spi-trial-1.0.0.jar + 故障测试包 aaa-broken-spi-test.jar）：
                    · FML 加载 21/21 正常扩展（含 spi_trial/pure_spi=ACTIVE），同时精确隔离并上报 aaa-broken-spi-test.jar 的 CLASS_NOT_FOUND。
                    · 实机 WebSocket 调通 ext.spi_trial.summary（ok=true, coreApi=4, actor=Starshards456）；platform.ext.disable 后返回 extension_unavailable；platform.ext.enable 后立即恢复。
                    · 实机浏览器「管理控制台 → 状态」正常展示来源 JAR 徽章与「扩展发现异常隔离报告 (1)」，0 控制台报错。
                  - Phase C（移出两个测试 JAR 并重启）：
                    · 干净回归 20/20 ACTIVE 基线，0 发现异常，0 Missing-Block 警告，随后优雅停服释放内存。
未验证项声明      1. 真实 GTNH 2.9.0 存档下 BetterQuesting 真实 AE 扣料提交与迟到部分退款仍未在实机存档触发（仅由确定性 JUnit 覆盖）。
                  2. 以上提交目前位于本地 main，尚未升级版本号至 2.8.0、未更新 CHANGELOG、未推送至 GitHub 或打 tag。
```
