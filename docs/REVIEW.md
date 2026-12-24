# GridDeck 稳定性评审与整改跟踪（v2.7.1）

> 基线提交：`4cf4c03`（`v2.7.0`）
> 执行规范：见根目录 [AGENTS.md](../AGENTS.md)
> 原则：每项独立提交（代码修复 + 对应回归测试同行），模拟测试与实机存档结果分开记录，未验证项不得写为通过。

---

## 1. 缺陷清单总览（GD-01 至 GD-07）

| 编号 | 优先级 | 问题摘要 | 适用条款 | 源码入口 | 修复提交 | 自动化验证 | 实机验证 | 状态 |
|---|---|---|---|---|---|---|---|---|
| **GD-01** | **P0** | 任务报超时失败后，排队中的 AE 扣料仍在下一 Tick 执行；执行中超时防重入与部分退款差额核算 | W1–W4 | `ContractBus.java` · `QuestCoordinatorService.java` | `3182b8b` | 通过（5 项新增 + 222 项既有全绿） | 待实机 | `[~]` |
| **GD-02** | **P1** | 切换 AE 网络或刷新详情后，任务多选一奖励被重置为索引 0 | U1 | `QuestbookPanel.tsx` | `d3a297c` | 通过（4 项新增 + 24 项既有全绿） | 待复查 | `[x]` |
| **GD-03** | **P1** | 计划器超过 512 个查询键被 AE 上限静默截断，误报缺货；局部失败未区分未知与零库存 | D2 | `PlannerService.java` · `AeNetworkManager.java` · `PlannerPanel.tsx` | `c2e6c4b` | 通过（6 项 Java + 1 项前端新增全绿） | 待复查 | `[x]` |
| **GD-04** | **P1** | 首次 `platform.vitals` 读取失败，Bento 驾驶舱仍显示 20 TPS / 100% 健康度 / 运行平稳 | D1 | `DashboardPanel.tsx` | `92eb677` | 通过（3 项新增 + 全量 35 项全绿） | 待复查 | `[x]` |
| **GD-05** | **P1** | 单个已失败的 AE 网络同时被计入在线 1 和离线 1 | D3 | `DashboardPanel.tsx` | `92eb677` | 通过（3 项新增 + 全量 35 项全绿） | 待复查 | `[x]` |
| **GD-06** | **P1** | AI 副驾驶按对象解析 `metrics.alerts` 字符串数组，漏掉 JVM 简报告警并退化为 GT 故障数 | D4–D5 | `AiToolOrchestrator.java` · `AiCopilotDrawer.tsx` | `37a3165` | 通过（4 项新增 + 全量 39 项全绿） | 待复查 | `[x]` |
| **GD-07** | **P2** | 从经典侧栏/悬浮 Dock 切换到顶部导航后，设置页未提交 JSON 输入被卸载清空 | U2 | `App.tsx` | `8f1503f` | 通过（3 项新增 + 全量 42 项全绿） | 待复查 | `[x]` |

---

## 2. 维护与重构基线（M-01 至 M-03）

基线统计（`4cf4c03`）：
- `src/main` 与 `web/src` 中超过 800 行的 Java / TS / TSX 文件：**59 个**（作为拆分评审提示，改到或新增职责时优先拆离纯逻辑与视图）。
- `src/main/java` 中无可执行语句的 `catch` 块（JDK 25 AST 统计，含仅注释块）：**183 处**（优先排查物品转移、权限隔离、持久化与反射桥路径）。

| 编号 | 事项 | 适用条款 | 提交 | 状态 |
|---|---|---|---|---|
| **M-01** | 排查并清理物品转移、权限/隔离、持久化、反射桥路径中的无解释静默 `catch`，补充上下文日志与安全忽略说明 | E1–E2 | `6ee0f25` | `[x]` |
| **M-02** | 纯重构拆分 `DashboardPanel.tsx`（遥测请求 / 纯状态计算 + 单测 / 经典与 Bento 视图）与 `App.tsx`（导航布局组件） | C1–C2 | `6981ebc` + 本提交 | `[x]` |
| **M-03** | 隔离测试存档实机核验：2 普通玩家 + 1 访客 + OP 权限隔离对照；真实 AE 库存 + BetterQuesting 任务扣料与退款核账 | P1–P2, W1–W4, V | 待执行 | `[ ]` |

---

## 3. 逐项验收记录

### GD-01（P0 · 契约排队超时防扣料 / 操作 ID 防重入 / 退款逐项核算）
```text
编号与适用条款    GD-01 · W1–W4
基线 → 修复提交   4cf4c03 → fix(gd-01)
影响范围与复现    ContractBus.call + ContractResult + QuestCoordinatorService + QuestExtension
预期值 / 实际值   修复前：排队超时后下一 Tick 仍扣料 64 且提示已全额退回；部分退款 40/64 仍报已全额退回。修复后：排队超时零扣料且报“未扣料”；执行中超时记为 UNCERTAIN 并凭 operationId / 持久账本阻断重复扣料；部分退款精准报告应退 64 / 已退 40 / 尚差 24。
自动化命令与结果  .\gradlew.bat verifyCoreBoundary test checkstyleMain checkstyleTest -PskipWebBuild --no-daemon → 通过（全部 227 项 Java 单测含 5 项 QuestContractTimeoutRegressionTest 全绿）
实机环境与结果    未测（待隔离测试存档实机核对真实 AE 库存与 BetterQuesting 进度）
剩余风险与回退    仅本提交独立可 git revert；真实存档断线/区块卸载核账待 M-03 补测。
```

### GD-02（P1 · 切换 AE 网络保留多选一奖励）
```text
编号与适用条款    GD-02 · U1
基线 → 修复提交   4cf4c03 → fix(gd-02)
影响范围与复现    QuestbookPanel.tsx loadDetail + reconcileChoiceSelections + Claim 按钮门控
预期值 / 实际值   修复前：切换 AE 网络后 choiceSelections 被重置为 0。修复后：按任务 + 奖励组 + 稳定选项标识保留选择（支持换网络、重排、中英切换）；原选项消失时清空并禁用领取要求重选；刷新中禁用提交；切至另一任务时完全隔离。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（RewardChoice.test.tsx 4/4 + 全量 28/28 全绿）
实机环境与结果    未测（纯前端状态交互，已用真实 Preact 组件与模拟接口全覆盖）
剩余风险与回退    仅本提交独立可 git revert。
```

### GD-03（P1 · 计划器超 512 键分批查询与未知状态）
```text
编号与适用条款    GD-03 · D2
基线 → 修复提交   4cf4c03 → fix(gd-03)
影响范围与复现    AeNetworkManager.queryStorageBatchContractOnMainThread + PlannerService.populateStockCache + PlannerPanel.tsx
预期值 / 实际值   修复前：513 种误报 1 项缺货、550 种误报 38 项缺货，AE 提供方静默截断，前端把未知库存展示为 0 与缺口。修复后：AE 超过 512 键显式报 BATCH_LIMIT_EXCEEDED；计划器按 ≤512 分批合并，511/512/513/550 零误报；第二批失败时第一批准确、缺失项标 unknown 且前端显示“库存未知”并排除出已确认缺口。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test + .\gradlew.bat verifyCoreBoundary test checkstyleMain checkstyleTest -PskipWebBuild --no-daemon → 通过（29/29 前端 + 233/233 Java 全绿）
实机环境与结果    未测（已用真实调度器、契约总线与模拟 AE 桥全覆盖）
剩余风险与回退    仅本提交独立可 git revert。
```

### GD-04（P1 · 仪表盘首次失败禁止伪造健康默认值）
```text
编号与适用条款    GD-04 · D1
基线 → 修复提交   4cf4c03 → fix(gd-04/gd-05)
影响范围与复现    DashboardPanel.tsx vitals 状态、历史采样与经典/Bento 视图
预期值 / 实际值   修复前：首次失败仍显示 20.0 TPS、健康度 100%、服务端主循环运行平稳，后续失败继续把旧读数追加进历史曲线。修复后：首次失败显示“暂无数据”与“—”，不出现 20 TPS/100%/运行平稳；后续失败标明“已过期”与最后成功时间且不追加重复样本；恢复后清除过期标记并继续采样。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（DashboardTelemetry.test.tsx 6/6 + 全量 35/35 全绿）
实机环境与结果    未测（已用真实 DashboardPanel 与模拟 RPC 全覆盖）
剩余风险与回退    仅本提交独立可 git revert。
```

### GD-05（P1 · AE 网络按 ID 合并去重单次归类）
```text
编号与适用条款    GD-05 · D3
基线 → 修复提交   4cf4c03 → fix(gd-04/gd-05)
影响范围与复现    DashboardPanel.tsx classifyAeNetworks + AE 网络计数
预期值 / 实际值   修复前：单个 failed/active=false 网络同时显示在线 1、离线 1。修复后：按 networkId/bridgeId 合并去重，每个网络只归入唯一互斥状态（在线 / 离线 / 过期 / 未知），健康网络显在线 1 离线 0，失败网络显在线 0 离线 1，过期网络单列为过期 1。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（DashboardTelemetry.test.tsx 6/6 + 全量 35/35 全绿）
实机环境与结果    未测（已用真实 DashboardPanel 与模拟 RPC 全覆盖）
剩余风险与回退    仅本提交独立可 git revert。
```

### GD-06（P1 · AI 副驾驶解析简报告警字符串数组）
```text
编号与适用条款    GD-06 · D4–D5
基线 → 修复提交   4cf4c03 → fix(gd-06)
影响范围与复现    AiCopilotDrawer.tsx parseBriefingSnapshot + computeBaseHealth + 简报告警卡片
预期值 / 实际值   修复前：把 metrics.alerts 字符串数组当对象解析失败，又退化取 gt.issueCount=0，导致堆占 90% 时显示活跃告警 0 / 健康评分 100%。修复后：直接解析 metrics.alerts 字符串数组并明确标注“简报告警”与展示告警详情，缺失时显“未知”且关键遥测缺失不给 100%，评分按 TPS/GT 去重不重复扣分。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（AiCopilotBriefing.test.tsx 4/4 + 全量 39/39 全绿）
实机环境与结果    未测（已用 Java AiToolOrchestrator 真实产出字段样例验证组件）
剩余风险与回退    仅本提交独立可 git revert。
```

### GD-07（P2 · 切换导航布局保留工作区未提交输入）
```text
编号与适用条款    GD-07 · U2
基线 → 修复提交   4cf4c03 → fix(gd-07)
影响范围与复现    App.tsx 统一 gd-main-col / gd-topnav-header 容器使 gd-workspace-row 保持稳定子节点位次
预期值 / 实际值   修复前：切换顶部导航导致 gd-workspace-row 位置偏移，SettingsPanel 重挂载并清空输入框。修复后：经典侧栏 → 顶部导航 → 悬浮 Dock → 经典侧栏全程保持同一 textarea DOM 实例与未提交内容不变。
自动化命令与结果  npm --prefix web run typecheck && npm --prefix web test → 通过（LayoutReview.test.tsx 3/3 + 全量 42/42 全绿）
实机环境与结果    未测（已用真实 App + SettingsPanel 组件验证 DOM 节点身份与输入值）
剩余风险与回退    仅本提交独立可 git revert。
```
