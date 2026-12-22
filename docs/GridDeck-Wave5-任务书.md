# GridDeck 2.0 · Wave 5 实施任务书（`ext.ai` 多模型 AI 工业指挥官 + 基地运维简报 + 确认制全栈工具流 + PWA）

> 版本目标：`2.0.0`（正式稳定版）· 严格限定纯 GTNH 2.9.0 原版生态 · 零 Mixin · 零外部 CDN · 全栈 ContractBus 零耦合联动

---

## 1. 架构定位与安全基线

- **零跨扩展 Java 导入**：`ext.ai` 不得 import 任何 `ext.ae`/`ext.gt`/`ext.recipe`/`ext.quest`/`ext.planner`/`ext.vehicle`/`ext.rts`/`ext.alerts`/`ext.social` Java 类，所有跨扩展读/写能力全部经由 Core `ContractBus` 调用。
- **双模式密钥安全**：
  1. **服务端共享多配置故障切换（OP 配置）**：所有 LLM API Key 通过 Core `GridDeckContext.putSecret(...)` 写入 AES-256-GCM `SecretVault`，对外仅暴露 `apiKeyConfigured` 与末 4 位脱敏掩码 `apiKeyMasked`，绝不向浏览器回传明文。
  2. **浏览器个人直连模式**：用户自行在浏览器 `localStorage` 配置个人 API Key（仅允许 `https://` 或本机回环 `http://127.0.0.1` / `localhost`），服务端不留存个人 Key。
  3. **零密钥离线工业词典回退**：未配置任何云端 LLM Key 或上游超时不可用时，自动无缝回退至内置中英工业词典与本地工具引擎，确保基地简报、库存查询、故障巡检与确认制指令开箱即用。
- **强制服务端二次确认（`PendingConfirmation`）**：所有写操作（AE 合成下单/批量下单、AE 取货入在线玩家背包、计划器增改、载具巡检/召回）绝不在聊天回合中静默执行，必须先签发绑定 `(username, actionType, params)` 的 5 分钟一次性 `confirmToken`，由用户在网页确认卡片点击「确认执行」后方可执行；访客会话（`GUEST`）与浏览模式全面禁写。

---

## 2. 模块一：`ext.ai` 后端（`src/main/java/com/general000/griddeck/ext/ai/**`）

### 2.1 多协议纯 Java LLM 客户端 (`LlmProviderClient`)
- 支持 3 大协议：`openai`（`/chat/completions`，兼容 OpenAI/DeepSeek/硅基流动/OpenRouter/Ollama/vLLM）、`gemini`（`:generateContent` + `x-goog-api-key`）、`anthropic`（`/v1/messages` + `x-api-key`）。
- 强制 `https://` 或回环 `http://127.0.0.1`/`localhost`（回环强制 `Proxy.NO_PROXY`），超时保护（连接 15s / 读取 35s）。

### 2.2 基地运维简报与全栈工具编排 (`AiToolOrchestrator`)
- **只读基地运维简报 (`ext.ai.briefing`)**：有界汇总 Core `perfVitals()`（TPS/MSPT/堆内存/在线会话）、`gt.power.query.v1`（无线 EU、LSC 储电、异常 GT 机器坐标）、`ae.power.query.v1`、`ae.storage.query.v1`、`planner.manage.v1` 与 `vehicle.fleet.v1`，生成结构化指标卡片 + 中文/英文简报 + 可一键跳转 3D RTS 的 `focusTargets`。
- **只读工具查询**：库存检索（`ae.storage.query.v1`）、电力与机器故障巡检（`gt.power.query.v1`）、配方检索（`recipe.search.v1`）、任务进度（`quest.query.v1`）、计划列表（`planner.manage.v1`）、JVM 性能瓶颈解读。
- **确认制写操作工具**：
  - `ae_craft`：单品或批量（上限 8 项）经 `ae.craft.v1` 发起合成下单。
  - `ae_withdraw`：经 `ae.storage.transfer.v1`（`extract`）提取至在线玩家背包（`McAiPlayerInventoryBridge` 主线程安全放入），若背包满出现剩余物品则原子 `inject` 回滚入 AE 网络，绝不吞物。
  - `plan_create` / `plan_complete`：经 `planner.manage.v1` 创建或完成工业计划。
  - `vehicle_dispatch`（GridDeck 独家）：经 `vehicle.fleet.v1` 调度无人机/履带车飞往目标坐标巡检或一键返航。

### 2.3 RPC 与契约清单
- `ext.ai.config.get` / `ext.ai.config.save`（OP 专属）/ `ext.ai.profile.test`（OP 专属）
- `ext.ai.briefing` / `ext.ai.chat` / `ext.ai.confirm` / `ext.ai.cancel`
- `ext.ai.history.list` / `ext.ai.history.clear`
- 公开契约：`ai.ops.refresh.v1`

---

## 3. 模块二：前端 AI 指挥中心、运维瓶颈联动与 PWA

- **`web/src/panels/ai/AiAssistantPanel.tsx`**：
  - 支持「服务端共享 AI / 浏览器个人直连 / 纯本地工业词典」三模式切换；
  - 快捷指令条（`📋 基地运维简报`、`⚡ 检查电力与机器故障`、`📦 查询 AE 库存`、`🛸 调度载具巡检`、`🧭 规划下一步产线`）；
  - 结构化确认卡片（倒计时 + 确认执行/取消按钮）与回复内联 `🎯 3D 定位` 跳转徽章；
  - OP 专属多模型故障切换配置抽屉（AES-256-GCM 脱敏掩码 + 连通性测试）；
  - 消费 `sessionStorage.getItem('griddeck_ai_prompt')`，打通管理控制台「性能分析」页一键 **「🤖 AI 瓶颈解读」**。
- **PWA 零外链支持**：`web/public/manifest.webmanifest` + `web/index.html` 元信息与主题色 + `web/src/styles.css` 移动端小屏抽屉导航优化。
