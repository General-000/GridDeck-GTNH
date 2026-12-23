# GridDeck Core · P0 平台实施任务书

> **基线文档**：`GridDeck-需求与技术方案-v1.4.md`（已定稿）  
> **目标版本**：`griddeck-1.0.0-alpha.1`（GTNH 2.9.0 · Forge `10.13.4.1614` · Java 25 / Jabel 输出 Java 8 字节码 · Netty `4.0.10.Final`）  
> **交付边界**：**纯平台主体（GridDeck Core）+ 前端壳（GridDeck Web）+ 示例/故障注入测试扩展**；不包含 `ext.ae`、`ext.rts`、`ext.vehicle` 等业务扩展  
> **验收环境**：本地独立测试服 `C:\0-Minecraft\服务端\GTNH-2.9.0-Test`（已验证启动/停机正常）+ 本地单人客户端 + GitHub Actions CI  
> **旧版留档**：原原型 `v0.3.0` 已完整归档至 `legacy/v0.3` 分支与 `v0.3.0` 标签（本地 `dist/griddeck-0.3.0.jar` 保留）

---

## 1. 开工前已锁定决策

| 编号 | 决策项 | 锁定结论 | 对 P0 实现的影响 |
|---|---|---|---|
| **D-P0-1** | **扩展打包策略** | **单主 JAR（方案 A）**：P0–P4 官方扩展与主体打入同一 JAR，第三方 Mod 依赖一律 `compileOnly` + `Loader.isModLoaded` 软隔离 | 主仓库单 Gradle 项目即可；增加 `verifyCoreBoundary` 编译期校验严禁 `core/` 引用任何扩展或第三方包 |
| **D-P0-2** | **测试期免密边界** | **测试阶段暂不做复杂 `trustedProxies` 反代白名单**；仅保留简单底线：**单人内置服本地回环可免密，独立服务器默认 `allowLocalNoAuth = false`** | 登录逻辑简洁清晰；完整 `trustedProxies` CIDR 白名单与反代校验移入附录，上公网/配反代前必须补齐 |
| **D-P0-3** | **跨扩展契约线程模型与超时** | **异步优先 + 双执行模式**：主接口 `call(...)` 返回 `CompletableFuture<ContractResult>` 并由 Core 定时器强制超时；提供方注册时声明 `MAIN_THREAD` 或 `ASYNC`；仅对 `MAIN_THREAD` 提供可选同步快捷方法 `callOnMainSync(...)` | 彻底规避主线程无法自中断超时与未来 `ae.craft.v1` 异步 `ICraftingCallback` 死锁风险 |
| **D-P0-4** | **项目名与版本线** | 沿用 **`GridDeck`（`modid = griddeck`）**，旧版留存 `legacy/v0.3` + `v0.3.0` 标签，新平台从 `1.0.0-alpha.1` 起步 | 复用 `General-000/GridDeck-GTNH` 仓库与 CI 流水线 |

---

## 2. 包结构与编译期边界

### 2.1 Java 后端目录树（`src/main/java/com/general000/griddeck/`）

```text
com/general000/griddeck/
├── GridDeckMod.java                 # @Mod 入口，按 preInit/init/serverStarting/serverStopped 驱动 Core
├── CommonProxy.java                 # 服务端代理
├── ClientProxy.java                 # @SideOnly(CLIENT) 代理
├── core/                            # ★ 严格零业务依赖（verifyCoreBoundary 强制拦截）
│   ├── GridDeckCore.java            # 主体组装根、API_VERSION = 1、PROTOCOL_VERSION = "1.2"
│   ├── spi/                         # 扩展唯一可见的公开契约包
│   │   ├── GridDeckExtension.java
│   │   ├── GridDeckContext.java
│   │   ├── RegistrationContext.java
│   │   ├── ExtensionState.java
│   │   ├── ExtensionMessageHandler.java
│   │   ├── BinaryMessageHandler.java
│   │   ├── ContractRegistry.java
│   │   ├── ContractHandler.java
│   │   ├── ContractResult.java
│   │   ├── ExecutionMode.java       # MAIN_THREAD | ASYNC
│   │   ├── TierRegistry.java
│   │   ├── ParamDescriptor.java
│   │   ├── TierLevel.java           # L1 | L2 | L3 | CUSTOM
│   │   ├── ScaleLevel.java          # SMALL | MEDIUM | LARGE | MEGA
│   │   └── TickSliceJob.java
│   ├── host/                        # 扩展装载与稳定保障
│   │   ├── ExtensionHost.java       # ServiceLoader 发现、依赖检查、生命周期状态机
│   │   ├── ExtensionContainer.java  # 单扩展运行时壳（隔离封装、配额账本、熔断器）
│   │   ├── CircuitBreaker.java      # 60s 内 10 次异常熔断、冷却 5min、自动重试上限 3 次
│   │   ├── ExtensionQuota.java      # 单扩展 tick/带宽/任务/订阅配额
│   │   ├── BlockPlaceholderGuard.java # 关闭/熔断扩展保留已注册方块占位
│   │   └── ScopedContextImpl.java   # 带命名空间强制校验的 GridDeckContext 实现
│   ├── net/                         # Netty 4.0.10 单端口 HTTP + WS
│   │   ├── WebServerLayer.java      # Daemon 线程工厂 + FMLServerStoppedEvent 同步优雅停机
│   │   ├── HttpStaticHandler.java   # 静态 SPA（支持预压缩 .gz）、/api/health、/api/auth/*、/api/assets/icons
│   │   ├── WsFrameHandler.java      # Text JSON + Binary 12B 帧头编解码
│   │   ├── BinaryFrameCodec.java    # 12B 大端头 + java.util.zip.Deflater 工具
│   │   └── ChannelAllocator.java    # 每会话独立 1..N Channel 分配与断连回收
│   ├── auth/
│   │   ├── AuthLayer.java           # 复用 v0.3.0 PBKDF2 + 一次性登录码 + IP 限流 + HttpOnly Cookie
│   │   └── OpResolver.java          # 通过 MinecraftServer UserListOps 判定 OP（兼容离线服未在线玩家）
│   ├── session/
│   │   ├── SessionManager.java      # 会话生命周期、订阅表、背压丢旧帧、零订阅休眠回调
│   │   └── ClientSession.java
│   ├── router/
│   │   ├── MessageRouter.java       # 核心控制消息 + ext.<id>.* 文本转发 + Channel 二进制转发
│   │   └── ErrorCodes.java          # 12 个标准错误码常量
│   ├── contract/
│   │   └── ContractBus.java         # 跨扩展契约注册表、线程投递、ScheduledFuture 超时执行器
│   ├── tier/
│   │   ├── TierGovernor.java        # 档位管理、服主硬上限钳制、扩展参数注册表、规模上报转发
│   │   └── ServerLimits.java
│   ├── scheduler/
│   │   ├── CoreScheduler.java       # 全局 2.0ms/tick 分片预算 + 单扩展配额 + 看门狗 (>50ms 告警)
│   │   └── MainThreadQueue.java     # 有界主线程队列
│   ├── asset/
│   │   └── AssetCacheService.java   # 复用 v0.3.0 32×32 PNG 磁盘缓存 + ETag 头
│   ├── config/
│   │   └── CoreConfig.java          # config/griddeck.cfg（含 [core]、[serverLimits]、[ext.<id>]）
│   └── cmd/
│       └── CommandGridDeck.java     # /gd code | passwd | ext list|enable|disable|reset|reload
├── client/                          # @SideOnly(CLIENT)
│   └── icon/
│       ├── ClientIconRenderer.java  # 复用 v0.3.0 每帧 ≤ 2 个 Vanilla FBO
│       └── IconSyncPacket.java      # SimpleNetworkWrapper 同步
└── ext/                             # P0 仅包含测试验证用扩展
    ├── example/                     # ExampleExtension（注册 2+ 档位参数、reportScale、echo 契约、测试方块）
    └── faulttest/                   # FaultTestExtension（仅 debug/测试启用：按指令触发异常/超时/超配额）
```

### 2.2 前端目录树（`web/`）

```text
web/
├── package.json                     # Vite + Preact/React 18 + TypeScript（零外部 CDN）
├── vite.config.ts                   # 构建输出到 ../src/main/resources/assets/griddeck/web/ 并预生成 .gz
└── src/
    ├── main.tsx
    ├── core/
    │   ├── GridDeckSocket.ts        # 唯一 WS 客户端（重连、心跳、Text reqId Promise、Binary 12B 解包）
    │   ├── panelRegistry.ts         # 面板注册表 + React/Preact ErrorBoundary 隔离
    │   ├── protocol.ts              # 协议类型定义与主版本校验
    │   └── tierStore.ts             # 动态 Custom 表单模型（完全由 hello.extensions[].tierParams 驱动）
    ├── shell/
    │   ├── LoginView.tsx
    │   ├── TopBar.tsx               # 档位切换、规模徽章、带宽/耗时、OP 管理入口
    │   ├── CustomTierDrawer.tsx     # 根据扩展注册的参数自动渲染控件，按 serverLimits 锁范围
    │   └── PlatformStatusPanel.tsx  # 主体内置面板（仅 OP 可见）：扩展状态、配额、错误与熔断重置
    └── panels/
        └── example/
            └── ExamplePanel.tsx     # 验证文本/二进制帧往返、规模展示、契约调用
```

### 2.3 编译期包边界硬校验（Gradle 任务 `verifyCoreBoundary`）

在 `build.gradle.kts` 新增 `verifyCoreBoundary` 任务并挂入 `check` 与 `compileJava` 前置：
- 扫描 `src/main/java/com/general000/griddeck/core/**/*.java`：
  - 禁止出现 `import appeng.`、`import gregtech.`、`import com.general000.griddeck.ext.`、`import net.minecraft.client.`、`import org.lwjgl.opengl.`、`import org.lwjgl.input.`、`import org.lwjgl.openal.`；
- 扫描 `src/main/java/com/general000/griddeck/ext/**/*.java`：
  - 禁止扩展 A 的包导入扩展 B 的包（`ext/<idA>/` 不可 `import com.general000.griddeck.ext.<idB>.`）；
  - 禁止扩展中 `bridge/` 目录之外的代码直接 `import appeng.` 或 `import gregtech.`（从 P0 起就以 CI 锁死隔离笼）。

---

## 3. Gradle 依赖与构建流水线

沿用已在 `v0.3.0` 跑通的 GTNH Blowdryer 构建体系（`gradle.properties` 已核验）：

- **基础底座**：`gtnh.settings.blowdryerTag = 0.2.2`、`minecraftVersion = 1.7.10`、`forgeVersion = 10.13.4.1614`、`enableModernJavaSyntax = jabel`、`usesMixins = false`。
- **P0 依赖**：`dependencies.gradle` 在 P0 阶段**不引入任何第三方业务 Mod 依赖**（测试依赖引入 `junit:junit:4.13.2` 或 JUnit 5 用于 SPI 契约测试与 `BinaryFrameCodec`/`CircuitBreaker`/`TierGovernor` 单元测试）。
- **未来扩展依赖规范**（P1+ 生效）：AE2 / GT5U 等全部采用 `compileOnly(...) { transitive = false }` + `Loader.isModLoaded(...)` 软隔离。
- **静态资源预压缩**：Vite 构建完成后，由脚本对 `.js` / `.css` / `.html` / `.svg` 生成同名 `.gz` 文件打入 JAR；`HttpStaticHandler` 检测请求头 `Accept-Encoding: gzip` 时直接发送 `.gz` 并附带 `Content-Encoding: gzip` 与 `ETag`。
- **GitHub Actions CI 顺序**：
  1. `cd web && npm ci && npm run build`（生成 SPA + `.gz` 到 `src/main/resources/assets/griddeck/web/`）
  2. `./gradlew verifyCoreBoundary test build`（边界校验 → SPI 契约测试与单元测试 → 产出单包 `griddeck-1.0.0-alpha.1.jar`）
  3. 上传构建产物 Artifact。

---

## 4. 核心 SPI 精确接口签名

### 4.1 `GridDeckExtension`

```java
public interface GridDeckExtension {
    /** 全局唯一短 ID（正则 ^[a-z][a-z0-9_]{1,23}$），用于前缀 ext.<id>.* 与配置段 [ext.<id>] */
    String id();

    String displayName();

    String version();

    /** 声明所需的最低 Core API 整数版本；若 Core.API_VERSION < minCoreApi() 则直接 REJECTED */
    default int minCoreApi() { return 1; }

    /** 硬依赖的跨扩展契约（格式 "<extId>.<name>.v<N>"）；启动时若未就绪则进入 WAITING_DEP */
    default Set<String> requires() { return Collections.emptySet(); }

    /** 软依赖的跨扩展契约；缺失不影响启用，扩展内部自行降级 */
    default Set<String> optional() { return Collections.emptySet(); }

    /**
     * 仅在 Forge FMLPreInitializationEvent 阶段调用。
     * 凡是需要注册方块/物品/实体的扩展必须在此注册；即使配置 disabled，主体仍会调用本方法以保证存档方块不丢失。
     */
    default void onRegister(RegistrationContext reg) {}

    /** 扩展启用入口：注册消息处理器、二进制通道回调、档位参数、契约与调度任务 */
    void onEnable(GridDeckContext ctx);

    /** 扩展停用/熔断/关服入口：释放扩展内部资源（主体会自动清理该扩展全部订阅、调度任务与契约） */
    void onDisable();

    Set<String> providedPanels();

    /** 运行时动态可用能力集，变更后可调用 ctx.notifyCapabilitiesChanged() 推送前端 */
    Set<String> capabilities();
}
```

### 4.2 `GridDeckContext`（后续升级严格只增 `default` 方法）

```java
public interface GridDeckContext {
    int coreApiVersion();
    String extensionId();
    Logger logger();
    File dataDir(); // config/griddeck/ext/<id>/

    /** 注册 ext.<id>.<action> 文本消息处理器（主体强制校验前缀归属并包裹异常舱壁） */
    void registerHandler(String action, ExtensionMessageHandler handler);

    /** 注册二进制上行帧处理器（仅接收归属于本扩展已分配 Channel 的帧） */
    void registerBinaryHandler(BinaryMessageHandler handler);

    /** 向订阅了 ext.<id>:<subTopic> 的会话发送 JSON 文本事件 */
    void publishText(String subTopic, String eventAction, Object payload);

    /** 向订阅了 ext.<id>:<subTopic> 的会话发送二进制帧（主体按会话自动填入各自 Channel 与 Seq） */
    void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk);

    /** 监听某主题的订阅人数从 0->1 与 1->0 变化（用于零订阅休眠） */
    void onTopicActivity(String subTopicPrefix, TopicActivityListener listener);

    /** 跨扩展契约总线（见 4.3） */
    ContractRegistry contracts();

    /** 分级参数注册与当前生效值查询（见 4.4） */
    TierRegistry tiers();

    /** 上报本扩展某目标的规模评级与指标；主体负责限频转发前端 */
    void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics);

    /** 通知主体本扩展的 capabilities 集合发生变化 */
    void notifyCapabilitiesChanged();

    /** 统一线程与分片调度（禁止扩展自行 new Thread） */
    <T> CompletableFuture<T> runOnMainThread(Callable<T> task);
    void scheduleTickSliced(String jobId, TickSliceJob job);
    void scheduleAsync(String taskId, Runnable task, long periodMs);
    void cancelTask(String taskId);

    /** 只读会话查询与图标资产缓存 */
    SessionQuery sessions();
    AssetRegistry assets();
}
```

### 4.3 `ContractRegistry`（跨扩展契约线程模型精确契约）

```java
public enum ExecutionMode {
    /** 由 Core 投递到 Minecraft 服务端主线程执行；适用于快速世界/状态读取。超过 50ms 触发看门狗记录。 */
    MAIN_THREAD,
    /** 由 Core 异步线程池执行；适用于跨 tick 耗时操作（如未来 AE2 ICraftingCallback）。 */
    ASYNC
}

public interface ContractRegistry {
    /**
     * 注册契约 "<extId>.<name>.v<version>"。
     * 注意：若 mode == MAIN_THREAD，handler 严禁阻塞或 sleep；若 mode == ASYNC，handler 可返回异步完成的 CompletableFuture。
     */
    void provide(String name, int version, ExecutionMode mode, ContractHandler handler);

    /** 检查某契约当前是否处于可用状态（提供方为 ENABLED/DEGRADED 且已注册） */
    boolean isAvailable(String contractKey);

    /**
     * 统一异步调用入口（推荐默认使用）。
     * - 任意线程均可调用，绝不阻塞主线程；
     * - 由 Core 定时器强制保证在 timeoutMs 内完成，超时返回 ContractResult.error("timeout", ...)；
     * - 提供方不存在或已熔断时立即返回 ContractResult.error("extension_unavailable", ...)。
     */
    CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs);

    /**
     * 仅限已在服务端主线程上的快速只读调用快捷方式。
     * - 仅允许调用声明为 ExecutionMode.MAIN_THREAD 的契约；
     * - 若调用方不在主线程，或目标契约是 ExecutionMode.ASYNC，直接抛出 IllegalStateException 防止死锁；
     * - 维护线程本地标记 inMainSyncCall，禁止在 MAIN_THREAD 契约 handler 内嵌套调用 callOnMainSync（立即抛 IllegalStateException("nested callOnMainSync is not allowed")）。
     */
    ContractResult callOnMainSync(String contractKey, Object payload);
}
```

### 4.4 `TierRegistry` 与 `ParamDescriptor`

```java
public interface TierRegistry {
    /** 扩展在 onEnable 注册自己的可调档位参数表；前端 Custom 面板完全据此动态生成 */
    void registerParams(List<ParamDescriptor> descriptors);

    /** 读取指定会话在当前档位（经服主 serverLimits 钳制后）下某参数的生效值 */
    <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type);

    /** 当某会话切换档位或修改 Custom 覆盖时触发回调 */
    void onSessionTierChanged(BiConsumer<String, Map<String, Object>> listener);
}
```

`ParamDescriptor` 字段：`key`、`label`（中文名）、`type`（`INT | FLOAT | BOOL | STRING | ENUM | MULTI_SELECT`）、`l1Value`、`l2Value`、`l3Value`、`min`、`max`、`step`（`FLOAT` 可选）、`options`（`ENUM / MULTI_SELECT`）、`maxLength`（`STRING` 可选）。

---

## 5. 扩展生命周期状态机与稳定保障细则

### 5.1 修正后的状态机（适配 Forge 1.7.10 `preInit` 注册约束）

```mermaid
stateDiagram-v2
    [*] --> DISCOVERED: ServiceLoader 发现
    DISCOVERED --> REJECTED: minCoreApi 不满足 / id 冲突（终态，需重启或升级）
    DISCOVERED --> REGISTERED: preInit 执行 onRegister（方块/实体已安全注册）
    REGISTERED --> DISABLED: 配置 enabled=false
    REGISTERED --> WAITING_DEP: requires 契约当前未就绪
    REGISTERED --> ENABLED: onEnable 成功
    WAITING_DEP --> ENABLED: 依赖就绪或 /gd ext reload
    DISABLED --> ENABLED: /gd ext enable（内存生效，加 persist 写配置）
    DISABLED --> WAITING_DEP: 启用但依赖仍缺失
    ENABLED --> DEGRADED: 能力降级 / 持续超时间片配额
    DEGRADED --> ENABLED: 恢复正常
    ENABLED --> TRIPPED: 60s 内连续异常 >= 10 次
    DEGRADED --> TRIPPED: 熔断
    TRIPPED --> ENABLED: 冷却 5 分钟自动重试（<= 3 次）或 /gd ext reset
    TRIPPED --> DISABLED: 自动重试 3 次均失败
    ENABLED --> DISABLED: /gd ext disable
```

> **为什么拆出 `WAITING_DEP` 而非 `REJECTED → REGISTERED`**：Forge 1.7.10 严格规定方块与实体只能在启动期 `FMLPreInitializationEvent` 注册。让缺运行时依赖的扩展正常完成 `onRegister()` 后停在 `WAITING_DEP`，既保证了**存档方块绝不丢失**，又支持运行期依赖就绪后热启用。  
> **`WAITING_DEP` 自动恢复机制（M3 必须实现）**：任意扩展通过 `ContractBus.provide()` 成功注册契约后，Core 主动扫描所有处于 `WAITING_DEP` 的扩展，若其 `requires` 集合已全部满足则**自动转入 `ENABLED`**（无需手动 `/gd ext reload`），同时内置循环依赖检测防死循环。

### 5.2 稳定保障与运维命令落细

- **异常舱壁 & 熔断器（`CircuitBreaker`）**：每个扩展的 `onEnable`、消息处理器、二进制处理器、契约处理器、定时/分片任务全部包裹 `try/catch (Throwable)`（仅放行 `OutOfMemoryError` 等 JVM 致命错误）。60 秒滑动窗口内异常 ≥ 10 次触发 `TRIPPED`，自动取消该扩展所有任务与契约，推送 `extension.state` 通知前端；冷却 5 分钟后自动重试一次，连续 3 次自动重试失败转 `DISABLED`。
- **资源配额与看门狗**：
  - 全局每 tick 预算默认 `2.0 ms`，单扩展默认上限 `1.0 ms/tick`（超额暂停该扩展本 tick 后续切片，连续 20 tick 超额标为 `DEGRADED`）；
  - 主线程同步任务或 `MAIN_THREAD` 契约单次耗时 > `50 ms` 触发看门狗警告日志并计入扩展健康指标；
  - 单扩展最多注册 `32` 个异步/分片任务；单会话最多订阅 `64` 个主题。
- **方块注册保留（`BlockPlaceholderGuard`）**：扩展被关闭或熔断时，已注册方块继续留在 Forge 注册表，玩家交互时仅提示「对应 GridDeck 扩展当前未启用」，绝不破坏存档。
- **命令语义（`/gd`）**：
  - `/gd code`：生成 5 分钟一次性 6 位登录码（所有玩家可用）；
  - `/gd passwd <密码>`：设置/修改长期密码（所有玩家可用）；
  - `/gd ext list`：列出所有扩展、版本、状态、是否被运行时命令覆盖（OP）；
  - `/gd ext enable <id> [persist]` / `/gd ext disable <id> [persist]`：默认仅改内存，带 `persist` 才写回 `config/griddeck.cfg`（OP）；
  - `/gd ext reset <id>`：清除熔断计数并重新尝试启用（OP）；
  - `/gd ext reload`：重新检查所有 `WAITING_DEP` 扩展的依赖并尝试激活（OP）。

---

## 6. 核心协议 Schema、双帧规则与权限细则（落实二档全部 5 条）

### 6.1 版本演进规则
- **`protocolVersion`（字符串 `"主.次"`，P0 初始 `"1.2"`）**：管理 JSON 消息协议兼容；新增可选字段升次版本，前端仅强校验主版本号一致。
- **`coreApiVersion`（整数，P0 初始 `1`）**：管理 Java SPI 兼容；`GridDeckContext` 新增 `default` 方法时递增整数，旧扩展（`minCoreApi <= coreApiVersion`）零改动继续工作。

### 6.2 二进制帧与 Channel 生命周期
- **帧头固定 12 字节大端**：`Ver(1B=0x01) | Op(1B 扩展私有, 0x00 核心保留) | Channel(2B uint16) | Seq(4B uint32) | Flags(4B: bit0=Deflate, bit1=LastChunk)`。
- **Channel 分配规则**：
  - **每会话独立分配**，从 `1` 开始递增（`0` 保留给核心控制）；
  - 同一主题被多个会话订阅时，各会话拥有各自独立的 Channel 号，绝不跨会话串流；
  - 退订或会话断开时立即回收；单会话受 `maxSubscriptionsPerSession`（默认 64）约束，永不耗尽 `uint16`。

### 6.3 权限模型与 `/api/health` 脱敏
- **OP 来源**：独立服按玩家名（忽略大小写）直接查 `UserListOps`（`ops.json`），**不依赖离线服无稳定映射的 `GameProfile` UUID**，保证玩家从未登录过游戏客户端、仅在网页端登录时也能准确判定（在 `ops.json` 则 `op = true`，否则 `false`）；单人内置服额外识别房主 `server.getServerOwner()`。`hello.user` 附带 `"opSource": "ops.json" | "singleplayer_owner" | "none"` 便于排查。
- **权限边界**：平台状态页、扩展启停/熔断重置、修改全局上限等管理操作**仅 OP 可见且服务端二次校验**；非 OP 调用管理动作返回 `forbidden`。
- **`/api/health` 脱敏**：
  - 未登录或非 OP 请求：仅返回 `{"status":"ok","protocolVersion":"1.2","modVersion":"1.0.0-alpha.1"}`；
  - 已登录 OP 请求：返回完整诊断（各扩展状态、版本、配额使用、最近 5 条错误摘要、当前活跃会话与订阅数）。

### 6.4 核心 JSON 消息契约（P0 全集）

```json
// 1. S -> C: 建连握手（已补全 maxSubscriptionsPerSession）
{
  "type": "hello",
  "protocolVersion": "1.2",
  "coreApiVersion": 1,
  "modVersion": "1.0.0-alpha.1",
  "gtnhCompat": "2.9.x",
  "user": { "name": "Starshards456", "op": true, "opSource": "ops.json" },
  "serverLimits": {
    "maxTier": "L3",
    "maxBytesPerSecPerSession": 524288,
    "maxTickBudgetMs": 2.0,
    "maxSubscriptionsPerSession": 64
  },
  "extensions": [
    {
      "id": "example", "name": "Example Extension", "version": "1.0.0", "state": "ENABLED",
      "panels": ["example.demo"],
      "tierParams": [
        { "key": "pushMs", "label": "示例推送周期(ms)", "type": "INT", "l1Value": 4000, "l2Value": 1500, "l3Value": 500, "min": 500, "max": 10000 },
        { "key": "showDetail", "label": "显示详细负载", "type": "BOOL", "l1Value": false, "l2Value": true, "l3Value": true }
      ]
    }
  ],
  "capabilities": ["ext.example.echo", "ext.example.binary"]
}

// 2. C -> S / S -> C: 订阅与取消订阅
{ "type": "subscribe", "reqId": "r1", "topic": "ext.example:stream:demo", "wantBinary": true }
{ "type": "subscribe.ok", "reqId": "r1", "topic": "ext.example:stream:demo", "binaryChannel": 1 }
{ "type": "unsubscribe", "reqId": "r2", "topic": "ext.example:stream:demo" }

// 3. C -> S / S -> C: 档位切换与钳制后回显
{ "type": "tier.set", "reqId": "r3", "preset": "custom", "extOverrides": { "example": { "pushMs": 2000, "showDetail": true } } }
{ "type": "tier.applied", "reqId": "r3", "effectivePreset": "custom", "clamped": false, "effectiveParams": { "example": { "pushMs": 2000, "showDetail": true } } }

// 4. S -> C: 规模上报、扩展状态变更、错误
{ "type": "scale.report", "ext": "example", "target": "demo-node", "level": "medium", "recommendedTier": "L2", "metrics": { "items": 2000 } }
{ "type": "extension.state", "id": "faulttest", "state": "TRIPPED", "reason": "60s 内异常达到 10 次，已熔断" }
{ "type": "error", "reqId": "r4", "code": "timeout", "message": "契约调用超时 (100ms)" }
```

**标准错误码（12 个）**：`unauthorized`、`forbidden`、`not_found`、`invalid_payload`、`capability_disabled`、`extension_unavailable`、`out_of_bounds`、`rate_limited`、`quota_exceeded`、`busy`、`timeout`、`internal_error`。

---

## 7. P0 分步实施计划与验收清单

### 7.1 实施步骤（6 个子里程碑）

| 里程碑 | 内容 | 产出物 |
|---|---|---|
| **M1 工程骨架与边界门禁** | 重构包结构、编写 `verifyCoreBoundary` Gradle 任务、搭建 `core/spi/` 全部接口与 Javadoc、迁移 `legacy/v0.3` 复用类（Auth/Icon） | CI 通过边界检查与空壳编译 |
| **M2 Netty 4.0.10 通信与认证** | `WebServerLayer`、预压缩 `.gz` 静态托管、`HttpOnly Cookie` 认证、`OpResolver`、`WsFrameHandler`、`BinaryFrameCodec`、`ChannelAllocator`、`SessionManager` + **M2 停机验证脚本**（启动→WS 建连→`stop`→查无残留 `nioEventLoopGroup`→重启无端口占用） | 单端口 HTTP+WS 文本/二进制帧通畅，且当场验证关服零残留线程 |
| **M3 扩展宿主与稳定保障** | `ExtensionHost`（含 `WAITING_DEP` 自动恢复与循环依赖保护）、`CircuitBreaker`、`ExtensionQuota`、`CoreScheduler`（2ms 预算 + 看门狗）、`BlockPlaceholderGuard` | 扩展全生命周期、依赖自动唤醒与熔断隔离可运行 |
| **M4 契约总线、分级框架与运维** | `ContractBus`（`MAIN_THREAD / ASYNC` + 超时 + `inMainSyncCall` 嵌套检测）、`TierGovernor`（动态参数注册/钳制/透传 + `reportScale`）、`/gd` 全套命令、`/api/health` 脱敏 | 后端 P0 能力全部闭环 |
| **M5 前端壳与动态面板** | Vite + Preact/React + TS、`GridDeckSocket`（Text+Binary）、`panelRegistry` + ErrorBoundary、登录页、顶栏、动态 `CustomTierDrawer`（支持 `INT/FLOAT/BOOL/STRING/ENUM/MULTI_SELECT`）、`PlatformStatusPanel`、`ExamplePanel` | 前端自动打包进 JAR，零外部 CDN |
| **M6 自动化测试与测试服验收** | `ExampleExtension`、`FaultTestExtension`（通过 Gradle `-PenableFaultTest` 条件编译，默认发布 JAR 不包含）、SPI 契约单元测试（含模拟旧 API 扩展）、`GTNH-2.9.0-Test` 独立服 + 单人双端实测 | 勾选通过下方全部 10 条验收项 |

### 7.2 P0 验收 Checklist（全部通过方可进入 AE-1）

- [ ] **V1. 通信与认证**：在 `GTNH-2.9.0-Test` 独立服上，通过 `/gd code` 和 `/gd passwd` 均能登录网页；独立服默认不允许免密；WS 心跳、断线重连稳定；Text JSON 帧与 Binary 12B 压缩/非压缩帧均正常收发且 Channel 按会话独立分配与回收。
- [ ] **V2. 动态分级与规模上报**：`ExampleExtension` 注册 ≥ 2 个档位参数并主动调用 `reportScale`；网页 Custom 面板自动渲染对应控件；修改服主 `maxTier = L2` 后玩家选 `L3` 被自动钳制为 `L2`；禁用 `ExampleExtension` 后系统无报错并按默认 `L2` 运行。
- [ ] **V3. 跨扩展契约线程与超时**：`ExampleExtension` 注册 `example.echo.v1`（`MAIN_THREAD`）与 `example.slow.v1`（`ASYNC`）；在主线程与异步线程分别调用均正确返回；`slow` 延迟 200ms 且调用方设 `timeoutMs = 100` 时准确返回 `timeout` 且不卡主线程；在主线程用 `callOnMainSync` 调 `ASYNC` 契约或在 `MAIN_THREAD` handler 内部嵌套调用 `callOnMainSync` 均立即抛 `IllegalStateException`。
- [ ] **V4. 故障注入与舱壁熔断**（使用 `-PenableFaultTest` 构建）：触发 `FaultTestExtension` 连续抛出 10 次异常 → 自动转 `TRIPPED` 并在网页收到 `extension.state`，同时 Core、`ExampleExtension` 与其他面板毫发无损；执行 `/gd ext reset faulttest` 可恢复；默认 `./gradlew build` 产物确认不含 `FaultTestExtension`。
- [ ] **V5. 配额与看门狗**：触发 `FaultTestExtension` 超时间片预算或单次主线程耗时 >50ms → 看门狗记录日志、持续超额进入 `DEGRADED`；前端模拟面板抛 JS 异常 → 被 ErrorBoundary 隔离不白屏。
- [ ] **V6. 方块注册保留与依赖自动恢复**：世界放置 `ExampleExtension` 的测试方块 → `/gd ext disable example persist` 重启测试服 → 进档方块仍存在且右键提示未启用、无世界损坏；依赖缺失的测试扩展停留在 `WAITING_DEP`，待提供方注册契约后**自动恢复为 `ENABLED`**（`/gd ext reload` 亦可手动重检）；`minCoreApi = 999` 的测试扩展直接 `REJECTED` 并在健康页说明原因。
- [ ] **V7. 命令持久化语义**：`/gd ext disable example` 仅内存生效（重启恢复启用），`/gd ext disable example persist` 写回配置；`/gd ext list` 清晰标出运行时覆盖。
- [ ] **V8. OP 权限与 `/api/health` 脱敏**：非 OP 玩家登录网页看不到平台状态管理页，调管理接口返回 `forbidden`；未登录与非 OP 访问 `/api/health` 仅返回基础存活状态，OP 访问返回完整诊断。
- [ ] **V9. 编译边界与契约测试**：CI 中 `verifyCoreBoundary` 与全部 SPI 单元测试、旧版 API 兼容测试扩展全部绿灯通过。
- [ ] **V10. 双环境优雅停机**：在本地单人存档退档、以及 `GTNH-2.9.0-Test` 独立服输入 `stop` 停服时，均无 Netty/异步池残留线程，端口立即释放且无 `BindException` 复启问题。

---

## 8. 附录：实现注意事项与后续核查清单

### 8.1 `bridge/` 与 `compat/` 目录语义（P1+ 扩展遵守）
- `ext/<id>/bridge/`：该扩展的**主隔离层**，全库唯一允许直接 `import` 对应第三方 Mod（如 `appeng.*`）的目录。
- `ext/<id>/bridge/compat/`：`bridge/` 内部的**软依赖适配与降级子层**，专门放「目标 Mod 存在用 A、不存在或 API 探测失败用 Fallback B」的实现。

### 8.2 AE-1 开工前待核实项
- **GTNH 2.10 `Applied-Energistics-2-NH` 签名核对**：由于 `AE2-NH` 仍处于高频开发期，在开工 `ext.ae`（AE-1）前，需对照当时最新 `Applied-Energistics-2-NH` 源码逐方法核对 `IAEStack`、`IAEStackType`、`IInterfaceViewable`、`ICraftingGrid` 签名，避免假设偏差。

### 8.3 上公网 / 翼龙反代前安全补全清单（测试期后执行）
在将 GridDeck 正式部署到翼龙公网或挂接 Nginx / Caddy / FRP 反代之前，必须补全以下 3 项：
1. 在 `config/griddeck.cfg` 增加 `trustedProxies`（CIDR 白名单，默认空）；
2. 解析真实客户端 IP 时，仅对来自 `trustedProxies` 的连接读取 `X-Forwarded-For` / `X-Real-IP`，且只要存在任何代理头一律禁止触发 `allowLocalNoAuth`；
3. 补测反代模拟用例（来源 `127.0.0.1` + 外部 `X-Forwarded-For`，验证公网请求被拒绝免密）。

### 8.4 本地独立测试服基线参数（已实测复现）
- **目录**：`C:\0-Minecraft\服务端\GTNH-2.9.0-Test`
- **启动命令**（`start.bat`）：`cd /d "%~dp0"` + JDK `25.0.4.1+1` `-Xms6G -Xmx6G -Dfml.readTimeout=180 @java9args.txt -jar lwjgl3ify-forgePatches.jar nogui`
- **环境与存档**：GTNH 2.9.0 252 个 Mod（`lwjgl3ify-3.0.42` 与客户端一致）+ `griddeck` 测试包；`level-type=FLAT`、`gamemode=1`、`online-mode=false`、`view-distance=6`、`server-port=25565`；`ops.json` 预设 `Starshards456`（Level 4）。

### 8.5 `legacy/v0.3` 直接复用资产清单
以下模块在 `legacy/v0.3` 分支中已于 GTNH 2.9.0 实测稳定，P0 可直接迁入并按新包结构整理：
- `AuthManager`（PBKDF2 65536 轮 + 一次性登录码 + IP 滑动窗口限流）→ `core/auth/AuthLayer`
- `IconCache` + `ClientIconRenderer` + `GridDeckNetwork` → `core/asset/AssetCacheService` + `client/icon/`
