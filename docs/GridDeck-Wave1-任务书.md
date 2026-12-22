# GridDeck 2.0 · Wave 1 任务书（平台底座 2.0 + UI 2.0 换壳 + 自由仪表盘 + 9 项运维诊断中心）

> **目标版本**：`v2.0.0-alpha.1` · **Core API**：`v3`（向后兼容 v1/v2 扩展）· **WS 协议**：`1.3`
> **目标环境**：GTNH 2.9.0+（MC 1.7.10 · Forge 10.13.4.1614 · Java 25 / lwjgl3ify · Jabel Java 8 字节码 · 零 Mixin）

## 1. Wave 1 范围与交付清单

1. **Core 2.0 微内核能力升级（`core/` 零模组/零业务依赖，通过 `verifyCoreBoundary`）**
   - `PerfDiagnosticsProbe`：基于 `ServerTickEvent`（START/END）真实统计 TPS、MSPT、`serverTasks` / `snapshotScheduler` / `metrics` / `iconDispatch` 分阶段耗时与 MSPT 占比，支持扩展通过 `GridDeckContext.recordStageTiming("snapshot", ...)` 上报快照耗时，支持可选落盘 `logs/griddeck/perf-diagnostics.log`。
   - `NetworkRegistry`：多网络与玩家 ACL 注册表（持久化别名与访客白名单 `config/griddeck/networks.json`），严格执行保守四态健康诊断（`healthy` / `degraded` / `failed` / `unknown`，超时样本绝不伪装健康）。
   - `AuthLayer` RBAC 令牌体系：新增持久化的 **主人令牌 (`OWNER`)** 与 **访客只读令牌 (`GUEST`)**（`config/griddeck/web-tokens.json`，仅存 SHA-256 哈希，明文签发时仅展示一次），访客在路由器层强制拒绝写操作与管理接口；新增 `/gd token [guest <名>] [小时]`、`/gd token list`、`/gd token revoke <id>`。
   - `SecretVault`：服务端 **AES-256-GCM** 加密密钥保险库（`config/griddeck/secrets.master.key` + `secrets.vault.json`），对外仅返回脱敏掩码摘要。
   - `JvmHotspotProfiler`：零外部依赖的内置 **JVM `ThreadMXBean` 主线程热点采样器**（支持自定义时长/间隔、GT5U/AE2/GridDeck/世界/网络/JVM 自动归类、智能瓶颈提示、最多 50 份历史与双次采样 Diff 对比），同时自动反射探测 `Spark` / `LagGoggles` / `Opis`。
   - `ServerConsoleService`：OP 专用网页服务端命令执行器，主线程安全派发并捕获返回输出；高危命令（`stop`/`op`/`deop`/`ban`/`kill` 等）强制二次确认；支持共享常用命令模板、在线/离线/全部玩家名与 UUID 快捷插入、以及 200 条有界审计日志。
   - `QqBotSpiRegistry`：按用户决策预留 QQ 群机器人扩展位 SPI（兼容后续官方 WS 网关与 OneBot v11 插件化接入）。

2. **既有扩展遥测接入**
   - `ext.ae`、`ext.rts`、`ext.vehicle` 全部接入 `ops.refresh.v1` 契约与 Core 性能/网络健康上报，运维控制台「运维刷新」可实时触发并回传耗时。

3. **Web 2.0 赛博工业界面、自由仪表盘与管理控制台（单 JAR 内嵌，按需懒加载）**
   - 完整 20+2 项可折叠侧边栏（保留并突出 GridDeck 独有的 **3D 指挥沙盘** 与 **载具机库**，6 项 AE 子入口直接映射可用功能，Wave 2~5 入口诚实展示路线图与已验证目标 API）。
   - 顶栏升级：多网络下拉选择器 + 刷新、L1/L2/L3/Custom 紧凑切换、4 套主题预设、浏览模式锁定、**中/EN 双语切换**、带宽/RTT、连接状态、全屏与角色徽标。
   - **可拖拽仪表盘**：编辑态支持拖拽重排、1/2/3 跨列宽切换、锁定、增删组件、撤销/重做、重置；浏览模式自动隐藏编辑控件。
   - **9 标签页管理控制台**：状态 / 运维刷新 / 服务 / 性能诊断 / Spark 性能分析 / QQ 群机器人（预留位）/ 服务端后台 / 玩家网络 / 资源。
   - **设置中心**：主题预设、语言、浏览模式、紧凑密度、带宽治理抽屉入口、访问令牌自助管理与布局偏好 JSON 导入导出。

## 2. 验收门禁
- `npx tsc --noEmit && npm run build` 零错误且主入口保持轻量（`index-*.js.gz < 25 KiB`）。
- `./gradlew verifyCoreBoundary test build` 全绿，零架构边界违规。
- 真实 GTNH 2.9.0 测试服启动加载 `griddeck-2.0.0-alpha.1.jar` 无报错，浏览器实机登录验收仪表盘、中/EN、主题、管理控制台 9 标签页（含真实 TPS/MSPT、强制刷新、JVM 采样器采样与对比、OP 命令执行与高危拦截、Token 签发）。
