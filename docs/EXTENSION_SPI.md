# GridDeck 第三方扩展开发 SPI 指南（Core API `v4` / `v2.8`）

GridDeck 采用**微内核 + ServiceLoader 可发现扩展**架构。外部扩展无需修改 Core 源码，也不得使用 Mixin，只需依赖编译期接口包 `griddeck-api-<version>.jar` 实现唯一 SPI 接口 `GridDeckExtension` 并遵守包边界隔离规范，即可接入 GridDeck 的鉴权、路由、契约总线、带宽治理与性能监控体系。

> **生命周期与信任边界说明**
> - **安装 / 升级 / 卸载必须重启服务端**：扩展 JAR 随 Forge 1.7.10 类加载器在启动阶段由 `ExtensionHost` 发现；**不支持运行中热替换 JAR 文件**。已加载的扩展支持通过 `config/griddeck.cfg` 与 `/gd ext <enable|disable|reset|reload>` 在运行中启停或重检依赖。
> - **故障隔离与来源定位**：`ExtensionHost` 按提供者逐个隔离加载 `META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension`。单个损坏的外部 JAR（缺类、静态初始化报错、构造抛异常、重复 ID 或 API 版本过高）不会阻塞其余正常扩展，且会在日志、`/gd ext list` 与管理控制台的「扩展发现异常隔离报告」中精确定位来源 JAR。
> - **信任模型**：外部扩展 JAR 与服务端运行在同一个 JVM 内、具备完整 Java 权限，**必须由服主显式审查并信任后方可安装**。出于离线 CSP 安全边界，前端网页**不开放加载外部扩展自带的任意同源脚本**；未在宿主注册的 `providedPanels()` 键会被前端安全跳过。
> - **禁止重复打包 SPI**：外部扩展 JAR 仅在编译期依赖 `griddeck-api-<version>.jar`，**严禁将 `com/general000/griddeck/core/spi/**` 再打入扩展运行时 JAR**（运行期由宿主 `griddeck-<version>.jar` 唯一提供）。
> - **独立目录编译示例**：完整可复现的纯只读、无注册物外部扩展示例见 [`examples/external-spi-sample/`](../examples/external-spi-sample/README.md)（可通过 `.\gradlew.bat griddeckApiJar` 生成编译期 API 包）。

---

## 1. Java 8 字节码与编译约束

虽然 GridDeck 使用 **JDK 25 + Jabel** 构建，但目标运行时为 **Minecraft 1.7.10 / Forge 10.13.4.1614**：
- **必须保持 Java 8 标准库兼容**：禁止使用 Java 9+ 标准库 API（如 `List.of`、`Map.of`、`String.isBlank`、`Path.of`、`Files.readString`、`var` 等），请使用 Java 8 等价写法（`Arrays.asList`、`Collections.singletonMap`、`trim().isEmpty()`、`new File(...)`、`Files.readAllBytes`）。
- 扩展实现类必须提供 **public 无参构造方法**，供 `java.util.ServiceLoader` 加载。

---

## 2. `GridDeckExtension` 生命周期与 `META-INF/services`

### 2.1 服务发现注册
在扩展 JAR（或 `src/main/resources`）中创建文件：
```text
META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension
```
每行填写一个实现类的全限定名：
```text
com.example.myext.MyFactoryExtension
```

### 2.2 SPI 接口核心方法
`com.general000.griddeck.core.spi.GridDeckExtension` 定义了扩展的完整元数据与生命周期钩子：

| 方法 | 说明 |
|---|---|
| `String id()` | 全局唯一短 ID，匹配 `^[a-z][a-z0-9_]{1,23}$`（如 `my_factory`）；RPC 路由自动映射为 `ext.<id>.<action>` |
| `String displayName()` / `String version()` | 展示名称与语义化版本号 |
| `int minCoreApi()` | 最低所需 `GridDeckCore.API_VERSION`（`v2.6.0` 为 `4`）；若宿主较旧则安全拒绝加载 |
| `boolean defaultEnabled()` | 首次生成 `config/griddeck.cfg` 时的默认启用状态；实验性或写入存档实体的扩展应覆写返回 `false` |
| `Set<String> requiredMods()` | 依赖的 Forge `modid` 集合（默认 AND 语义）；任一缺失即静默进入 `WAITING_DEP` |
| `boolean matchAnyRequiredMod()` | 覆写为 `true` 时改为 OR 语义（任一目标模组存在即激活，适用于多模组联合拓展包） |
| `Set<String> requires()` / `optional()` | 跨扩展强/弱契约依赖键（如 `"ae.storage.query.v1"`） |
| `void onRegister(RegistrationContext reg)` | 仅在 Forge `FMLPreInitializationEvent` 触发；即使配置禁用了扩展仍会调用以保留方块/物品注册；若 `reg.isServerOnlyMode()` 为 `true` **必须跳过全部自定义方块/物品/实体注册** |
| `void onEnable(GridDeckContext ctx)` | 注册 RPC 处理器、二进制处理器、契约、档位参数、订阅监听与调度任务 |
| `void onServerStopping()` | 在世界最终保存**前**触发，用于释放临时区块租约与刷盘持久化数据 |
| `void onDisable()` | 停用清理（Core 同时会自动注销全部处理器、任务、契约与订阅） |
| `Set<String> providedPanels()` / `capabilities()` | 向前端声明面板键与运行能力（出现在 `hello.capabilities`） |

---

## 3. 声明式权限控制 (`AccessMode`)

自 Core API `v4` (`v2.6.0`) 起，所有扩展消息处理器都**必须显式声明 `AccessMode`**，由 Core `MessageRouter` 在分发前集中强制鉴权：

```java
import com.general000.griddeck.core.spi.AccessMode;

// 只读接口：OP / OWNER / GUEST 均可调用（处理器内仍须执行严格的资源归属过滤！）
ctx.registerHandler("summary", AccessMode.READ_ONLY, (sid, user, op, payload) -> ...);

// 写入/修改接口：仅允许 OP 与 OWNER，GUEST 会在路由层直接被拒（403）
ctx.registerHandler("machine.toggle", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> ...);

// 管理员运维接口：仅实时校验通过的 OP 可调用
ctx.registerHandler("quota.set", AccessMode.ADMIN_OP, (sid, user, op, payload) -> ...);
```

- 二进制通道同样支持 `ctx.registerBinaryHandler(AccessMode mode, BinaryMessageHandler handler)`。
- 若调用旧版 2 参数 `registerHandler(action, handler)`，Core 会保守默认按 `AccessMode.WRITE_OWNER` 保护（拒绝访客），但新扩展一律推荐显式传参。

---

## 4. `SessionQuery` 与永久严格多人隔离 (`canAccessNetwork`)

`v2.6.0` 全站永久执行**严格多人隔离原则**：
> 非 OP 玩家（`OWNER`）与访客（`GUEST`）**绝不可读取或修改**其他玩家或队伍的网络、机器、存储、任务、标记、计划、监视器、蓝图、抽屉、反应堆或载具；**未分配归属（owner 为空）的资源默认仅 OP 可见/可操作**。

### 4.1 识别当前会话身份 (`SessionQuery`)
```java
SessionQuery sq = ctx.sessions();
String username   = sq.getUsername(sid);    // OWNER 为玩家名；GUEST 为规范身份 "guest:<owner>:<alias>"
boolean isOp      = sq.isOp(sid);           // 实时校验服务器 OP 状态
boolean isGuest   = sq.isGuest(sid);        // 是否为只读访客
String role       = sq.getRole(sid);        // "OP" | "OWNER" | "GUEST"
String guestOwner = sq.getGuestOwner(sid);  // GUEST 令牌的签发主人（非可伪造）
```
> ⚠️ 永远不要仅凭客户端传参判断操作者身份，也不要仅靠用户名字符串前缀猜测是否为访客——统一通过 `SessionQuery` 获取 Core 认证后的权威身份。

### 4.2 校验逻辑网络与资源归属 (`canAccessNetwork`)
```java
// 校验当前会话是否可读取/写入指定逻辑网络（OP 放行；无主默认仅 OP；OWNER 仅限本人；GUEST 仅限 guestOwner 或规范白名单且强制只读）
if (!ctx.canAccessNetwork(sid, networkId, /* writeAccess = */ true)) {
    throw new SecurityException("Access denied for network: " + networkId);
}

// 批量列表过滤：获取当前会话可读的全部逻辑网络 ID
Set<String> readable = ctx.listAccessibleNetworkIds(sid);

// 若在异步契约回调中没有 WebSocket sessionId，可使用基于操作者的校验：
boolean ok = ctx.canAccessNetworkByActor(username, isOp, role, guestOwner, networkId, false);
```
对于扩展自有资源（如 GT 机器、抽屉、蓝图、计划、标记等），在返回列表或执行修改前必须同样核验资源 `owner`：
- `isOp` → 放行；
- `owner` 为空 → **拒绝非 OP 访问**；
- `isGuest` → 仅允许 `READ_ONLY` 且 `owner.equalsIgnoreCase(guestOwner)`；
- `OWNER` → 仅允许 `owner.equalsIgnoreCase(username)`（或同一 BetterQuesting/模组队伍成员）。

---

## 5. 可选模组门控 (`requiredMods()`) 与反射桥健康上报

若扩展依赖社区可选模组，通过 `requiredMods()` 声明依赖即可获得**纯原版 GTNH 零开销自动休眠**：

```java
@Override
public Set<String> requiredMods() {
    return Collections.singleton("my_target_mod");
}

// 多模组 OR 激活示例：
// @Override
// public boolean matchAnyRequiredMod() { return true; }
```
- 目标模组缺失时，`ExtensionHost` 将扩展保持在 `WAITING_DEP`，不执行 `onEnable`，零反射、零 Tick、前端自动隐藏。
- 目标模组存在时，在 `onEnable` 完成反射探测后，务必调用 `ctx.reportBridgeHealth(...)` 上报健康状态，以便服主通过 `/gd ext list` 与「管理控制台 → 状态」排查版本变动：
  ```java
  // status 取值："ACTIVE" | "FALLBACK" | "FAILED" | "SKIPPED"
  ctx.reportBridgeHealth("my_target_mod", "ACTIVE", detectedVersion, "6/6 classes resolved");
  ```

---

## 6. 零订阅休眠与定时调度

**严禁扩展自行 `new Thread(...)` 或自建线程池！** 一律使用 Core 提供的受控调度与订阅活动回调，实现**零网页观看者时零 CPU 开销**：

```java
private static final String TOPIC_LIVE = "live";
private static final String TASK_POLL = "poll";

ctx.onTopicActivity(TOPIC_LIVE, new TopicActivityListener() {
    @Override
    public void onTopicActivityChanged(String subTopic, int subscriberCount, boolean active) {
        if (active) {
            long periodMs = Math.max(1000L, ctx.scanCadenceMs());
            ctx.scheduleAsync(TASK_POLL, () -> {
                if (ctx.isScanningPaused()) {
                    return;
                }
                // 读取或汇总快照并推送给订阅者
                ctx.publishText(TOPIC_LIVE, "ext.my_factory.live", snapshot);
            }, periodMs);
        } else {
            // 最后一个订阅者断开（1 -> 0）：立刻取消后台轮询
            ctx.cancelTask(TASK_POLL);
        }
    }
});
```
- 若必须接触 Minecraft `World` / `TileEntity` / `Entity`，请使用 `ctx.runOnMainThread(callable)`（受 50ms 慢任务看门狗监控）或 `ctx.scheduleTickSliced(jobId, job)`（受每 tick 预算切片治理）。

---

## 7. 跨扩展契约 (`ContractBus`)

扩展之间**绝对禁止互相 Java `import`**，所有跨扩展协作通过宿主校验的 `ContractBus` 完成：

```java
// 提供契约（自动命名空间为 "<extId>.<name>.v<version>"）
ctx.contracts().provide("telemetry", 1, ExecutionMode.ASYNC, payload -> {
    Map<String, Object> data = buildSummary();
    return CompletableFuture.completedFuture(ContractResult.ok(data));
});

// 消费其他扩展契约（例如读取 AE2 库存或推送告警）
if (ctx.contracts().isAvailable("alerts.emit.v1")) {
    ctx.contracts().call("alerts.emit.v1", alertPayload);
}
```

### 7.1 内置扩展按操作划分的跨扩展契约降级矩阵

全部 20 个内置与社区拓展的 `requires()` 均为空（缺失某扩展不会阻止其余扩展启动），但以下具体业务操作会按需消费弱契约，契约缺失时的保留能力与用户可见反馈如下：

| 消费方扩展 | 涉及操作 | 依赖契约键 | 契约缺失时保留的能力 | 契约缺失时的用户反馈 / 降级行为 |
|---|---|---|---|---|
| `quest` | 任务书一键 AE 扣料提交 / AE 领奖 | `ae.storage.query.v1`, `ae.storage.transfer.v1` | 全部 49 章任务树浏览、进度查看、复选任务与只读状态查询完全可用 | 领奖/提交到 AE 明确拒绝并提示 AE 存储转移契约不可用；任务书列表库存列显示未连接 AE |
| `rts` | 3D 沙盘内查看 AE 库存与就地发起合成 | `ae.storage.query.v1`, `ae.craft.v1` | 3D 地形/机器/管线渲染、坐标锚点、区块租约与标点系统完全可用 | 沙盘内 AE 快捷库存与合成下单入口自动降级提示 AE 扩展未启用 |
| `planner` | 生产计划实时库存对比与缺口核算 | `ae.storage.query_batch.v1`, `ae.storage.query.v1` | 计划创建、编辑、分组、持久化与手动勾选完成完全可用 | 每项材料标为 `stockStatus="unknown"`（前端显示「库存未知」），绝不伪装成已确认 0 库存 |
| `monitor` | 监视器绑定采样 AE 库存与 GT 电力 | `ae.storage.query(_batch).v1`, `gt.power.query.v1`, `ae.power.query.v1` | 绑定管理、历史曲线查看及其他可用数据源采样不受影响 | 缺失契约对应的数据源标记本次采样失败/不可用，不向环形缓冲区写入伪造 0 值 |
| `alerts` | 告警规则评估与聊天频道广播 | `gt.power.query.v1`, `gt.machines.query.v1`, `ae.power.query.v1`, `vehicle.fleet.query.v1`, `social.broadcast.v1` | 规则配置、历史查询、Webhook 推送与其余可用指标监控不受影响 | 缺失数据源的规则跳过评估；缺少 `social.broadcast.v1` 时仅跳过聊天广播，仍落盘历史与推 Webhook |
| `ai` | AI 指挥官 / 副驾驶工具调用与简报汇总 | `gt.*`, `ae.*`, `recipe.search.v1`, `quest.query.v1`, `planner.manage.v1`, `vehicle.fleet.query.v1`（共 10 个） | 对话交互、离线词典问答、基础生命体征与其余可用工具全部正常 | 对应工具从可用工具集隐藏或在调用时返回扩展不可用提示；简报缺失关键遥测时不伪造 100% 健康度 |
| `gt` | 电力面板中展示 AE 电网平均功耗 | `ae.power.query.v1` | 无线 EU、LSC 储电、GT 机器状态与链接扫描器完全可用 | 电力面板中 AE 功耗子卡标为不可用并跳过查询 |
| `gtmb` | 蓝图 BOM 与 AE2 库存缺口核对 | `ae.storage.query_batch.v1`, `ae.storage.query.v1` | 蓝图目录浏览、3D 预览与所需材料清单解析完全可用 | BOM 表跳过 AE 库存比对（`aeStockAvailable=false`），不产生虚假缺料数 |
| `vehicle` | 载具引用 RTS 视野锚点与战术标点 | `rts.anchor.v1`, `rts.marker.v1` | 载具机库列表、实机实体状态与基础控制不受影响 | 跳过 RTS 标点同步，提示 RTS 扩展未启用 |
| `gtnl` / `gtsr` / `tst` / `addons` | 异常事件上报至全局告警中心 | `alerts.emit.v1` | 各拓展模组自身遥测面板与设备详情完全可用 | 静默跳过向告警中心发射事件，不影响主面板遥测 |

---

## 8. 仓内共享工具库 (`com.general000.griddeck.core.util.*`) 与稳定 SPI 边界

> **API 稳定边界区分**：
> - **面向外部独立扩展 JAR 的稳定编译期契约**仅包含 `com.general000.griddeck.core.spi.*`（由 `.\gradlew.bat griddeckApiJar` 导出为 `griddeck-api-<version>.jar`）以及 Minecraft 1.7.10 运行时自带的 `com.google.gson` / `org.apache.logging.log4j`。
> - 下表 `com.general000.griddeck.core.util.*` 为**仓内随宿主同版本构建的内置扩展共享工具**（合法通过 `verifyCoreBoundary`，但不作为跨版本外部稳定 SDK 承诺）。外部独立扩展应保持仅依赖 `griddeck-api`（参见 [`examples/external-spi-sample/`](../examples/external-spi-sample/README.md)）。

| 工具类 | 核心用途 |
|---|---|
| `LoadedChunkTeScanner` | 遍历 `ChunkProviderServer.loadedChunks` -> `chunk.chunkTileEntityMap`（完整覆盖非 Tick `canUpdate() == false` 的 AE2/抽屉 TE），采用跨维度水平衡预算，避免主世界饿死个人维度（如 DIM 180） |
| `AtomicJsonStore` | 崩溃安全持久化：`tmp` + `fsync` + `.bak` + 原子 `Files.move`，读取时自动 `.bak` 兜底恢复 |
| `ExtReflectUtil` | 线程安全有界反射缓存（`findClass` / `findMethod` / `findMethodAny` / `findField` / Mod 版本探测），绝不吞没 `VirtualMachineError` |
| `ExtCommandUtil` | 安全执行 MC 1.7.10 命令并同时检查返回值与红色/`commands.generic.*` 聊天错误组件 |
| `JsonParams` | 类型安全的 Gson 参数提取器（防御恶意 `{}`/`[]` 传入基本类型字段抛异常） |
| `CoreCryptoUtil` | SHA-256 摘要、常量时间比对 `constantTimeEquals`、流式 JSON 最大嵌套深度防御（默认 32 层） |
| `OutboundUrlGuard` | 所有出站 HTTP(S) 的 DNS 解析 SSRF 护栏，配合 `ctx.outboundAllowedHosts()` 与 `ctx.serverPort()` 使用 |

---

## 9. 编译期架构边界 (`verifyCoreBoundary` 桥接笼规则)

`build.gradle.kts` 中的 `verifyCoreBoundary` 任务在每次 `compileJava` 和 `check` 之前自动执行硬性静态检查，任何违规将直接中断构建：

| 包目录 | 禁止导入 | 说明 |
|---|---|---|
| `com.general000.griddeck.core.**` | `appeng.*`, `gregtech.*`, `betterquesting.*`, `com.general000.griddeck.ext.*`, `net.minecraft.client.*`, `org.lwjgl.*` | 微内核必须保持 100% 零业务/零模组/零客户端依赖 |
| `com.general000.griddeck.ext.<A>.**` | `com.general000.griddeck.ext.<B>.*`（`A != B`） | 禁止任何跨扩展 Java 直接引用；必须走 `ContractBus` |
| `com.general000.griddeck.ext.<A>.**`（**不在 `bridge/` 下**） | `appeng.*`, `gregtech.*`, `betterquesting.*`, `net.minecraft.client.*`, `org.lwjgl.*` | **桥接笼（Bridge Cage）硬规则**：所有第三方 Mod 类或客户端渲染导入必须严格隔离在 `ext/<A>/bridge/**` 下，并通过接口注入业务服务层，防止无头专用服加载服务类时抛出 `NoClassDefFoundError` |
| 任意 `ext/<A>/**` | — | 允许引用 `com.general000.griddeck.core.spi.*` 与 `com.general000.griddeck.core.util.*` |

---

## 10. 最小可运行外部扩展骨架（纯 `core.spi` + Java 8 语法）

完整可独立编译运行的工程请直接参考 [`examples/external-spi-sample/`](../examples/external-spi-sample/README.md)，以下为核心骨架：

```java
package com.example.griddeck.sample;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonElement;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TopicActivityListener;

public final class SampleExtension implements GridDeckExtension {

    private GridDeckContext ctx;

    public SampleExtension() {}

    @Override
    public String id() {
        return "sample";
    }

    @Override
    public String displayName() {
        return "Sample Telemetry";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public int minCoreApi() {
        return 4;
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        return Collections.singleton("ext.sample.read");
    }

    @Override
    public void onEnable(final GridDeckContext ctx) {
        this.ctx = ctx;
        ctx.reportBridgeHealth("sample", "ACTIVE", "1.0.0", "initialized");

        ctx.registerHandler("status", AccessMode.READ_ONLY, (String sid, String user, boolean op, JsonElement payload) -> {
            SessionQuery sq = ctx.sessions();
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("actor", sq.getUsername(sid));
            out.put("role", sq.getRole(sid));
            out.put("tps", Double.valueOf(ctx.currentTps()));
            return out;
        });

        ctx.onTopicActivity("live", new TopicActivityListener() {
            @Override
            public void onTopicActivityChanged(String subTopic, int subscriberCount, boolean active) {
                if (active) {
                    ctx.scheduleAsync("live_push", () -> {
                        if (!ctx.isScanningPaused()) {
                            ctx.publishText("live", "ext.sample.tick",
                                Collections.singletonMap("tps", Double.valueOf(ctx.currentTps())));
                        }
                    }, Math.max(1000L, ctx.scanCadenceMs()));
                } else {
                    ctx.cancelTask("live_push");
                }
            }
        });
    }

    @Override
    public void onServerStopping() {
        if (ctx != null) {
            ctx.cancelTask("live_push");
        }
    }

    @Override
    public void onDisable() {
        if (ctx != null) {
            ctx.cancelTask("live_push");
        }
        this.ctx = null;
    }
}
```
