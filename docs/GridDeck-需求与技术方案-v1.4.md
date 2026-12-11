# GridDeck（网格中枢）需求与技术方案

> **版本**：v1.4（基于 v1.3 + DeepSeek 评审意见 + 用户定位确认）  
> **一句话定位**：**主体只是平台，功能全部是扩展。主体负责让所有扩展兼容、稳定地跑起来。**  
> **目标版本**：主攻 GTNH 2.9.0 / 2.9.2，前向兼容 GTNH 2.10（`Applied-Energistics-2-NH`），2.8.x 暂不适配  
> **运行底座**：Minecraft 1.7.10 · Forge 10.13.4.1614 · Java 25 / lwjgl3ify（Jabel 输出 Java 8 字节码）· Netty 4.0.10.Final  
> **部署形态**：轻量双端 Mod（单包 JAR，服务端与客户端安装同一文件）  
> **文档结构**：第一部分「平台主体」→ 第二部分「扩展」→ 第三部分「路线图、决策与核实」

---

## 0. 本版核心变化（v1.3 → v1.4）

1. **按用户定位重新划界**：文档拆成「平台主体」与「扩展」两部分。主体不包含任何具体功能；AE 终端、RTS 沙盘、载具全部是扩展。
2. **主体新增“兼容与稳定保障”专章**（第 4 节）：生命周期状态机、熔断降级、资源配额、命名空间隔离、版本协商、契约测试、弃用策略等，这是主体最重要的职责。
3. **载具从 RTS 中拆出**，成为独立扩展 `ext.vehicle`，通过跨扩展契约与 `ext.rts` 协作。
4. **路线图拆分**：主体只有一个交付阶段 P0（平台）；每个扩展有自己独立的版本节奏，互不阻塞。
5. **采纳 DeepSeek 评审**：P0 收敛；二进制帧按 Channel 路由、操作码归扩展私有；Custom 参数由扩展注册；外置 JAR 加载器延后；取消 WebSocket 层压缩。
6. **修正事实错误**：Netty 4.0.10 不支持 `permessage-deflate`；GT5U `hasStructureErrors()` 为 `protected`，改用公开字段与方法。

---

## 0.1 命名与术语

| 项 | 规范称呼 | 说明 |
|---|---|---|
| 项目 / 模组名 | **GridDeck（网格中枢）** | 仓库 `General-000/GridDeck-GTNH`，modid `griddeck` |
| Java 根包名 | `com.general000.griddeck` | `core/`（主体）· `ext/<id>/`（扩展）· `client/` |
| 平台主体 | **GridDeck Core** | 通信、认证、会话、路由、扩展宿主、兼容与稳定保障、分级框架、资产缓存 |
| 前端壳 | **GridDeck Web** | 登录、布局容器、面板注册表、档位控制栏、唯一 WS 客户端 |
| 扩展 | `ext.<id>` | 所有功能的唯一承载形式，如 `ext.ae`、`ext.rts`、`ext.vehicle` |
| 扩展接口 | `GridDeckExtension` / `GridDeckContext` | 扩展唯一接入契约 / 主体向扩展提供的受控能力 |
| 跨扩展契约 | `<extId>.<name>.v<N>` | 扩展对外公开、带版本号的能力，如 `rts.anchor.v1` |

---

# 第一部分 · 平台主体（GridDeck Core）

## 1. 主体的定位与边界

> **主体 = 平台。** 它只回答三个问题：**扩展怎么接进来？扩展之间怎么协作？扩展出问题时怎么不连累别人？**

| 主体负责 | 主体不负责 |
|---|---|
| HTTP + WebSocket 单端口通信 | 任何 AE、GT、RTS、载具业务逻辑 |
| 登录认证、会话、订阅管理 | 定义任何扩展的具体数据格式或参数名 |
| 消息与二进制帧路由 | 理解扩展 payload 的含义 |
| 扩展发现、装载、生命周期管理 | 替扩展决定采样频率或显示内容 |
| **扩展的兼容性与稳定性保障** | 扩展内部的第三方 Mod 适配 |
| 线程与分片调度、资源配额 | |
| 分级（`L1/L2/L3/Custom`）框架 | |
| 图标资产缓存、前端壳 | |

**铁律**：`core/` 包内不允许出现 `appeng.*`、`gregtech.*` 或任何 `ext.*` 的引用，由 Gradle / Checkstyle 在编译期强制拦截。新增功能永远是新增扩展，不改主体。

### 双端职责

| 端 | 职责 | 约束 |
|---|---|---|
| **服务端（含单人内置服）** | 运行主体与全部扩展逻辑、世界采样、指令校验、配置持久化 | 重任务必须走主体的分片调度，不阻塞主线程 |
| **客户端** | 注册扩展提供的方块/实体模型；限速渲染物品图标；后续游戏内大屏 | `@SideOnly(Side.CLIENT)` 隔离；零 Mixin |

---

## 2. 通信层（单端口 · HTTP + 单条 WebSocket）

### 2.1 通道分工

| 通道 | 承载内容 | 不用于 |
|---|---|---|
| **HTTP/1.1** | 网页静态文件（`/`、`/assets/*`）、32×32 PNG 图标（`/api/assets/icons`，带 `ETag`）、登录登出（`HttpOnly Cookie`）、健康检查（`/api/health`） | 实时业务数据 |
| **WebSocket `/ws` 文本帧（JSON）** | 握手、订阅、档位设置、所有扩展的请求与响应、增量推送 | 大块体素、高频坐标 |
| **WebSocket `/ws` 二进制帧** | 扩展自定义的大块或高频数据（如 RTS 体素、实体坐标） | 普通控制消息 |

不引入 SSE、gRPC-Web、WebRTC 等第三种传输方式。

### 2.2 压缩策略（v1.4 修正）

- **已核实**：Forge 1.7.10 自带的 `netty-all-4.0.10.Final.jar` **没有** `WebSocketServerCompressionHandler`，**不支持** WebSocket 层的 `permessage-deflate`。
- 因此：
  1. **二进制帧**：扩展需要压缩时，用 `java.util.zip.Deflater` 自行压缩 payload，并在帧头 `Flags` 标记；主体提供 `ctx.binary().deflate()` 工具方法。
  2. **文本帧**：不压缩。大快照应由扩展改用二进制帧或分页。
  3. **网页静态文件**：构建时预先生成 `.gz`，HTTP 层按 `Accept-Encoding` 直接返回，无需运行时压缩。

### 2.3 二进制帧头（v1.4 修订：按 Channel 路由）

```text
+--------+--------+------------+------------+------------+----------------------+
| Ver 1B | Op 1B  | Channel 2B |   Seq 4B   |  Flags 4B  |   Payload (N bytes)  |
+--------+--------+------------+------------+------------+----------------------+
  Ver     = 0x01
  Channel = 订阅成功时由主体分配的 uint16 通道号；主体据此知道属于哪个扩展、哪个主题
  Op      = 扩展私有操作码，含义由扩展自己定义；主体只保留 Op=0x00 作为核心控制
  Seq     = 该通道内单调递增序号，用于丢帧检测
  Flags   = bit0 payload 已 Deflate；bit1 分片末帧；其余保留
```

- **主体只看 Channel，不解释 Op。** 这样主体不需要知道 “0x01 是 RTS 体素” 这种业务含义，也不存在内置扩展与未来外置扩展争抢操作码的问题。
- 通道归属强制校验：扩展只能向自己名下的 Channel 写数据。

### 2.4 网络与停机

- 仅使用 Netty 4.0.10 公共 API；`EventLoopGroup` 使用守护线程；`FMLServerStoppedEvent` 同步 `shutdownGracefully()`，防止退档或关服卡死。
- 支持 `backendWebsocketEndpoint` 配置（留空则跟随页面 Host 与协议），方便反向代理与翼龙端口映射（预留 `50321–50331`）。

---

## 3. 主体基础服务

### 3.1 认证与会话

- **登录方式**：游戏内 `/gd code` 生成 5 分钟一次性登录码；`/gd passwd <密码>` 设置长期密码（`PBKDF2WithHmacSHA256`，65536 轮 + 16 字节随机盐）；单人回环地址可选免密。
- **安全**：按 IP 限流（5 分钟最多 10 次失败）；WS 优先 `HttpOnly Cookie` 鉴权；URL 中禁止携带密码或长期 Token。兼容离线服（按玩家名识别）。
- **会话管理**：每个连接维护身份、订阅表、档位设置、出站队列水位；慢客户端自动合并或丢弃可替代的旧增量，不撑爆服务端内存；断开时自动清理全部订阅。

### 3.2 消息路由

- 文本帧只解析外层 `type` / `reqId` / `topic`：
  - 核心消息：`auth`、`hello`、`ping/pong`、`subscribe`、`unsubscribe`、`tier.set`、`capabilities`、`error`
  - 扩展消息：`ext.<id>.*` 原样交给对应扩展
- 二进制帧按 Channel 转发（见 2.3）。

### 3.3 线程与分片调度

- `runOnServerThread(task, timeout)`：主线程同步读取，有界队列。
- `scheduleTickSliced(job)`：重任务按 **全局每 tick 预算（默认 ≤ 2.0 ms）** 切片，并按扩展配额分配（见 4.4）。
- `scheduleAsync(task, period)`：主体统一的守护线程池，用于序列化、压缩、持久化。
- **扩展禁止自行 `new Thread()`**。

### 3.4 分级框架（`L1 / L2 / L3 / Custom`）（v1.4 修订：主体只给框架）

主体只提供分级的**机制**，不定义任何具体参数：

1. **档位预设**：`L1 极简省流`、`L2 标准均衡（默认）`、`L3 全量实时`、`Custom 自定义`，这四个名字由主体定义。
2. **扩展注册参数表**：扩展在 `onEnable` 中调用 `ctx.tiers().register(ParamDescriptor[])`，声明自己的参数（键名、类型、L1/L2/L3 默认值、可调范围、中文说明）。
3. **前端自动生成 Custom 面板**：前端根据扩展注册的参数表渲染开关和滑块，不写死任何字段。
4. **主体只做透传与钳制**：玩家的 `tier.set` 由主体按服主硬上限钳制后，交给对应扩展生效，并把最终值回显给前端。
5. **规模上报接口**：扩展通过 `ctx.reportScale(level, metrics)` 上报自己的规模评级与指标（评级标准由扩展自己定），主体负责展示与给出推荐档位。没有扩展上报时，统一按 `L2` 运行。

`tier.set` 消息格式：

```json
{ "type": "tier.set", "reqId": "r0", "preset": "custom",
  "extOverrides": { "ae": { "deltaMs": 2000 }, "rts": { "entityHz": 4 } } }
```

**主体自有的通用硬上限**（`config/griddeck.cfg → serverLimits`）：`maxTier`、`maxBytesPerSecPerSession`、`maxTickBudgetMs`、`maxSubscriptionsPerSession`。扩展的业务上限（如 RTS 最大半径）放在扩展自己的配置段。

### 3.5 资产缓存与前端壳

- **图标缓存**：客户端每帧最多渲染 2 个 32×32 图标回传，服务端磁盘缓存于 `config/griddeck-icons/`，HTTP 带 `ETag`。
- **前端壳**：Vite + Preact/React + TypeScript；扩展面板按需懒加载；零外部 CDN；CI 打包进 JAR。顶栏含节点切换、规模徽章、档位切换、带宽与耗时指示。

---

## 4. 扩展兼容与稳定保障（主体核心职责）

这是主体存在的意义：**扩展再多、再新，平台都要稳。**

### 4.1 扩展接入契约

```java
public interface GridDeckExtension {
    String id();                              // 全局唯一，如 "ae" / "rts" / "vehicle"
    String displayName();
    String version();                         // 扩展自身版本
    default int minCoreApi() { return 1; }     // 需要的最低主体 API 版本
    default Set<String> requires() { return Collections.emptySet(); } // 硬依赖的契约，如 "rts.anchor.v1"
    default Set<String> optional() { return Collections.emptySet(); } // 软依赖的契约
    default void onRegister(RegistrationContext reg) {} // Forge preInit：注册方块/物品/实体
    void onEnable(GridDeckContext ctx);       // 注册消息、调度、档位参数、契约
    void onDisable();
    Set<String> providedPanels();
    Set<String> capabilities();               // 运行时动态上报
}
```

### 4.2 扩展生命周期状态机

```mermaid
stateDiagram-v2
    [*] --> DISCOVERED: ServiceLoader 发现
    DISCOVERED --> REJECTED: minCoreApi 不满足 / 硬依赖缺失 / id 冲突
    DISCOVERED --> REGISTERED: onRegister 完成（方块/实体已注册）
    REGISTERED --> DISABLED: 配置关闭
    REGISTERED --> ENABLED: onEnable 成功
    ENABLED --> DEGRADED: 能力探测失败 / 连续超预算
    DEGRADED --> ENABLED: 恢复
    ENABLED --> TRIPPED: 熔断（连续异常）
    DEGRADED --> TRIPPED: 熔断
    TRIPPED --> ENABLED: 冷却后自动重试 / 管理员手动恢复
    TRIPPED --> DISABLED: 重试失败超过上限
    DISABLED --> ENABLED: 管理员 /gd ext enable
```

| 状态 | 含义 | 对玩家的表现 |
|---|---|---|
| `ENABLED` | 正常运行 | 面板正常 |
| `DEGRADED` | 部分能力不可用 | 对应按钮灰化，有提示 |
| `TRIPPED` | 熔断，暂停全部任务与推送 | 面板显示“扩展暂时不可用” |
| `DISABLED` | 已关闭 | 面板隐藏 |
| `REJECTED` | 无法加载 | 健康页与日志说明原因 |

### 4.3 十项兼容与稳定机制

| # | 机制 | 做法 | 保证什么 |
|---|---|---|---|
| 1 | **版本协商** | 主体 `CORE_API_VERSION` 整数递增；扩展声明 `minCoreApi()`；不满足则 `REJECTED` 并给出提示 | 旧主体遇到新扩展不会崩 |
| 2 | **接口只增不删** | `GridDeckContext` 新方法必须有 `default` 实现；JSON 只追加可选字段，不改已有字段含义 | 主体升级后旧扩展零改动可用 |
| 3 | **弃用策略** | 需要淘汰的接口先标 `@Deprecated` 并在日志警告，至少保留 2 个主体小版本才删除 | 给扩展留出迁移时间 |
| 4 | **异常舱壁隔离** | 扩展的每个入口（生命周期、消息处理、调度任务、事件回调）都由主体包裹 `try/catch`；连续失败触发熔断 | 一个扩展崩溃不影响主体和其他扩展 |
| 5 | **资源配额** | 每个扩展独立配额：每 tick 时间片、出站带宽占比、调度任务数、订阅主题数、队列长度；超额先降级后熔断 | 一个扩展跑满不会拖垮服务器 |
| 6 | **慢任务看门狗** | 主线程任务超出单次上限时记录并计入该扩展的违规次数 | 定位是哪个扩展在卡 TPS |
| 7 | **命名空间隔离** | 消息前缀 `ext.<id>.*`、主题前缀 `ext.<id>:`、二进制 Channel、配置段 `[ext.<id>]`、数据目录 `config/griddeck/ext/<id>/` 全部按扩展隔离，主体强制校验归属 | 扩展之间不会互相覆盖或冒充 |
| 8 | **跨扩展契约** | 扩展之间禁止直接引用 Java 类；协作只通过主体总线：提供方 `ctx.contracts().provide("rts.anchor", 1, handler)`，调用方 `ctx.contracts().call(...)`；对方不存在时返回 `extension_unavailable`，调用方必须能优雅处理 | 任何扩展都可以单独卸载或替换 |
| 9 | **方块注册保留** | 扩展在配置中被关闭或熔断时，**已注册的方块/物品/实体仍保留注册**，只是变为“无功能”状态 | 关掉扩展不会导致存档里的方块丢失或世界损坏 |
| 10 | **前端错误边界** | 每个扩展面板包在独立错误边界中；面板报错只影响该面板，前端壳和其他面板照常工作 | 网页不会因为一个扩展白屏 |

### 4.4 资源配额默认值（可在 `[ext.<id>]` 中调整，受服主上限约束）

| 配额项 | 默认值 | 超额处理 |
|---|---|---|
| 每 tick 时间片 | 全局预算 2.0 ms 中，单扩展最多 1.0 ms | 推迟到下一 tick，持续超额进入 `DEGRADED` |
| 出站带宽 | 单会话带宽上限的 60% | 合并或丢弃旧增量 |
| 调度任务数 | 32 个 | 拒绝新注册并报错 |
| 订阅主题数 | 单会话 64 个 | 返回 `rate_limited` |
| 连续异常熔断 | 60 秒内 10 次 | 进入 `TRIPPED`，冷却 5 分钟后自动重试，最多 3 次 |

### 4.5 可观测与运维

- **`/api/health`**：主体版本、协议版本、每个扩展的状态、版本、配额使用、最近错误。
- **游戏内命令**：`/gd ext list`、`/gd ext enable <id>`、`/gd ext disable <id>`、`/gd ext reset <id>`（清除熔断）。
- **网页“平台状态”页**：主体内置面板，展示上述信息，供服主排查。

### 4.6 契约测试（保证“只增不删”真正落实）

- 仓库内置 `ExampleExtension` 与一套 **SPI 契约测试**，覆盖所有 `GridDeckContext` 方法和核心消息格式。
- CI 每次构建都跑契约测试；同时保留一份**按旧版 API 编译的测试扩展**，确认主体升级后它仍能加载运行。

### 4.7 双端一致性

- 带方块或实体的扩展要求服务端与客户端都安装同一 JAR；利用 FML 的版本校验在进服时提示不一致，避免方块错乱。
- 只改网页或服务端逻辑的小版本，保持方块 ID 与网络包向后兼容。

### 4.8 外置扩展（P5+ 预留）

- P0 只实现**同 JAR 内置扩展**（`ServiceLoader`）。
- 第 4 节所有机制（版本协商、契约、命名空间、Channel 路由）在设计上已兼容未来外置 `griddeck-ext-*.jar`，但外置加载器、外置前端资源映射（`/ext-assets/<id>/*`）放到 P5+ 再实现。

---

## 5. 统一协议（v1.2）

```json
// 握手：主体信息、服主上限、扩展清单与状态、能力集
{
  "type": "hello",
  "protocolVersion": "1.2",
  "coreApiVersion": 1,
  "gtnhCompat": "2.9.x",
  "user": { "name": "Starshards456", "op": true },
  "serverLimits": { "maxTier": "L3", "maxBytesPerSecPerSession": 524288, "maxTickBudgetMs": 2.0 },
  "extensions": [
    { "id": "ae", "version": "1.0.0", "state": "ENABLED", "panels": ["ae.terminal"],
      "tierParams": [ { "key": "deltaMs", "type": "int", "L1": 4000, "L2": 1500, "L3": 500, "min": 500, "max": 10000, "label": "存储推送周期(ms)" } ] }
  ],
  "capabilities": ["ext.ae.storage.read", "ext.ae.craft.submit"]
}

// 扩展状态变化
{ "type": "extension.state", "id": "rts", "state": "DEGRADED", "reason": "GT 适配器探测失败，机器状态不可用" }

// 规模上报（评级由扩展给出，主体只转发）
{ "type": "scale.report", "ext": "ae", "target": "network:bridge-01", "level": "large", "recommendedTier": "L2", "metrics": { "entries": 6840 } }

// 订阅（需要二进制流时返回 Channel）
{ "type": "subscribe", "reqId": "r1", "topic": "ext.rts:node:base-main:world" }
{ "type": "subscribe.ok", "reqId": "r1", "topic": "ext.rts:node:base-main:world", "binaryChannel": 102 }

// 错误
{ "type": "error", "reqId": "r2", "code": "extension_unavailable", "message": "ext.rts 当前已熔断" }
```

**错误码**：`unauthorized`、`forbidden`、`not_found`、`invalid_payload`、`capability_disabled`、`extension_unavailable`、`out_of_bounds`、`rate_limited`、`quota_exceeded`、`busy`、`timeout`、`internal_error`。

---

## 6. P0 平台交付范围与验收

P0 只交付平台本身，不包含任何业务扩展。

| 模块 | 交付内容 |
|---|---|
| 通信 | Netty 4.0.10 单端口 HTTP + WS；文本帧完整可用；二进制帧按 Channel 收发 |
| 认证与会话 | 登录码、密码、限流、Cookie；订阅、背压、零订阅休眠骨架 |
| 路由 | 文本前缀路由 + 二进制 Channel 路由 |
| 扩展宿主 | 内置 `ServiceLoader` 发现；生命周期状态机；版本协商；依赖检查 |
| 兼容与稳定 | 舱壁隔离、熔断、资源配额、看门狗、命名空间校验、跨扩展契约总线、方块注册保留 |
| 分级框架 | 档位预设、扩展参数注册、`tier.set` 钳制透传、`reportScale` 接口 |
| 运维 | `/api/health`、`/gd ext` 命令、网页平台状态页 |
| 资产与前端 | 图标缓存；前端壳（面板注册、错误边界、动态 Custom 面板） |
| 测试 | `ExampleExtension` + SPI 契约测试 + 故障注入测试扩展 |

**P0 验收标准**

1. 浏览器可登录；WS 心跳与断线重连稳定；文本帧与二进制帧都能往返。
2. `ExampleExtension` 能注册档位参数，前端自动生成对应 Custom 控件；服主上限能钳制玩家设置；无扩展上报规模时按 `L2` 正常运行。
3. **故障注入**：测试扩展主动抛异常、超时、超配额，主体能隔离、降级、熔断、自动恢复，其他扩展和网页不受影响。
4. 关闭一个注册了方块的测试扩展后进入存档，方块仍存在、不报错。
5. 声明 `minCoreApi` 过高或依赖缺失的扩展被拒绝加载，并在健康页说明原因。
6. 单人退档、独立服关服均无残留线程、端口立即释放。

---

# 第二部分 · 扩展

> 每个扩展独立开发、独立版本、独立开关。下列扩展都只依赖主体提供的能力和其他扩展公开的契约。

## 7. 扩展开发规范

| 项 | 要求 |
|---|---|
| 入口 | 实现 `GridDeckExtension`，声明 `minCoreApi`、`requires`、`optional` |
| 第三方 Mod 适配 | 全部放在 `ext/<id>/bridge/` 或 `ext/<id>/compat/`，用 `Loader.isModLoaded` 软隔离并提供探测与降级 |
| 档位 | 注册自己的参数表，响应档位变化；有规模概念的扩展实现 `reportScale` |
| 前端 | 只通过 `GridDeckSocket` 收发；面板注册到 `panelRegistry` |
| 协作 | 只通过跨扩展契约，不直接引用其他扩展的类；对方不在时要能降级 |
| 资源 | 不自建线程；遵守配额；关闭时释放订阅、区块票据与任务 |

---

## 8. `ext.ae` — AE 终端

**定位**：第一个参考扩展，用来验证平台全链路。

- **隔离**：`ext/ae/bridge/` 是全仓库唯一允许 `import appeng.*` 的位置；统一使用现代 `IAEStack` / `IAEStackType` 读取物品、流体、源质，远离 2.10 中被标 `@Deprecated` 的旧接口。
- **合成**：强制使用 `ICraftingCallback` 异步回调（已核实 `CraftingJobV2.get(timeout, unit)` 存在单位换算 Bug）。
- **规模与档位**：AE 自己定义规模评级（存储种类、样板数、节点数）和档位参数（推送周期、分页阈值、进出速率开关、图标预加载）。
- **功能**：终端方格、真实图标、鼠标中键下单、拼音搜索、已装终端检测、ME 接口样板页、递归材料树、CPU 暂停/取消、下单历史、拓扑扫描。
- **对外契约**：`ae.craft.v1`（供 RTS 等扩展发起补货下单）、`ae.storage.query.v1`。

| 版本 | 内容 |
|---|---|
| **AE-1** | 只读：终端探测、存储快照与增量、紧凑方格 UI、规模评级与档位参数 |
| **AE-2** | 合成与接口：模拟/下单、中键下单、材料树、CPU 操控、接口样板、下单历史；公开 `ae.craft.v1` |

---

## 9. `ext.rts` — RTS 基地指挥

**定位**：以实体节点为边界的网页 3D 基地沙盘与工厂调度。

- **锚点体系**：定义并公开契约 `rts.anchor.v1`。自己提供**固定锚点**——可升级 RTS 指挥节点方块（升级卡：T1 16 格 / T2 32 格 / T3 64 格，受扩展配置 `maxRadius` 钳制）；其他扩展（如载具）可以通过该契约注册**移动锚点**。
- **区块加载**：默认有人观察时才申请 `ForgeChunkManager` 票据，离开即释放；区块加载升级卡可选常驻。
- **扫描**：分片表面体素扫描；GT 机器通过 `compat/gt/` 读取 `getMetaTileID()` 区分外观；区域动态字符串调色板（兼容 EndlessIDs 超过 4096 的方块 ID）；用二进制帧下发，操作码由本扩展自定义。
- **GT 状态读取（v1.4 修正）**：`hasStructureErrors()` 为 `protected` 不可外部调用，改用公开的 `mMachine`、`getErrorDisplayID()`、`getRepairStatus()` / `getIdealStatus()`、`getCheckRecipeResult()`、`mProgresstime` / `mMaxProgresstime`、`mEUt`；启停通过 `IMachineProgress.enableWorking()` / `disableWorking()`（等同软锤）。
- **越界铁律**：锚点范围外的数据不下发，范围外指令一律返回 `out_of_bounds`。

| 版本 | 内容 |
|---|---|
| **RTS-1** | 只读沙盘：可升级节点、按需区块票据、表面体素、GT 机器识别、Three.js 渲染、图层与档位；公开 `rts.anchor.v1` |
| **RTS-2** | 工厂调度：框选机器批量查看与启停、定位故障；可选调用 `ae.craft.v1` 一键补货（AE 不在时按钮隐藏） |

---

## 10. `ext.vehicle` — 载具（v1.4 从 RTS 拆出）

**定位**：独立扩展，提供可在世界中自由移动的载具实体。

- **与 RTS 的关系**：可选依赖 `rts.anchor.v1`。
  - 装了 `ext.rts`：每台载具注册为一个**移动锚点**（小半径，约 12–16 格），在沙盘中显示、可框选编队、可切换跟随视角。
  - 没装 `ext.rts`：载具仍可通过本扩展自己的面板查看与操控。
- **实现顺序**：先做飞行/悬停无人机（避开 1.7.10 原版地面寻路在管道线缆密集区卡死的问题），再做陆地载具（路径点、开阔地形、网页方向直控）。
- **校验**：归属权、电量/燃料、目标位置合法性全部服务端校验。

| 版本 | 内容 |
|---|---|
| **VEH-1** | 飞行无人机原型：实体与模型、移动与悬停、注册移动锚点、框选/编队/移动/跟随视角 |
| **VEH-2** | 陆地载具：路径点导航、开阔地形移动、方向直控 |

---

## 11. 后续扩展（规划）

| 扩展 | 内容 |
|---|---|
| `ext.gt` | 无线 EU 电网（`WirelessNetworkManager.getUserEU(UUID)`）、收支趋势、全基地停机/维护/跳电总览 |
| `ext.screen` | 游戏内光影友好高清拼接大屏，订阅其他扩展的公开契约数据，兼容 Angelica |
| `ext.alerts` | 阈值规则：库存过低、合成完成或卡死、停电，推送浏览器通知或 Webhook |
| `ext.tools` | 坐标书签等独立便利工具 |

---

# 第三部分 · 路线图、版本策略、决策与核实

## 12. 路线图

主体只有一个交付阶段；扩展各自独立推进。

```mermaid
flowchart LR
    P0["P0 平台主体"] --> AE1["AE-1 只读终端"]
    AE1 --> AE2["AE-2 合成与接口"]
    AE1 --> RTS1["RTS-1 只读沙盘"]
    RTS1 --> RTS2["RTS-2 工厂调度"]
    AE2 -.可选联动.-> RTS2
    RTS1 --> VEH1["VEH-1 飞行无人机"]
    VEH1 --> VEH2["VEH-2 陆地载具"]
    P0 --> FUT["ext.gt / ext.screen / ext.alerts ..."]
    P0 -.P5+.-> EXTJAR["主体：外置 JAR 加载器"]
```

- AE-1 之后，AE-2 与 RTS-1 可以并行。
- VEH-1 只需要 RTS-1 公开的 `rts.anchor.v1`，不依赖 RTS-2。
- 主体后续只做兼容性增强（如外置 JAR 加载器），不增加业务功能。

## 13. GTNH 版本策略

| 版本线 | 实况 | 策略 |
|---|---|---|
| **2.9.0 / 2.9.2**（主攻） | AE2 `rv3-beta-1095/1104-GTNH`（有 `IAEStackType`）、GT5U `5.09.54.265/277`、EndlessIDs `1.7.4`、Angelica `2.2.43+`、Java 25 + lwjgl3ify | 完整支持；编译锁定 2.9.0 依赖，运行期探测兼容 2.9.x |
| **2.10**（前向就绪） | 换为 `Applied-Energistics-2-NH`，旧 `IAEItemStack` 接口标记弃用，现代 `IAEStack` 契约基本一致 | 扩展内只用非弃用 API；届时在 `ext/ae/bridge/impl/` 增加新实现 |
| **2.8.x**（暂缓） | 无 `IAEStackType`、无 EndlessIDs | 不适配，只保留实现槽位 |

## 14. 事实核实结果（2026-12-11 本地实测）

| 待核实事项 | 核实方式 | 结果 | 对方案的影响 |
|---|---|---|---|
| Netty 4.0.10 支持 `permessage-deflate` | 解包 `netty-all-4.0.10.Final.jar` | ❌ 不支持（无 `WebSocketServerCompressionHandler`） | 已改为手动压缩二进制 payload + 静态文件预压缩（2.2 节） |
| `CraftingJobV2.get()` 单位换算 Bug | `javap -c` 反编译 | ✅ 属实（`unit.convert(timeout, MILLISECONDS)`） | 维持强制 `ICraftingCallback` |
| 2.9.0 包含 EndlessIDs | 本地 `mods/` | ✅ `endlessids-1.7.4` + `chunkapi-0.8.4` | 维持动态调色板 |
| GT5U `getMetaTileID()` / `getUserEU(UUID)` | `javap` | ✅ 签名一致 | 维持 |
| GT5U `hasStructureErrors()` 可调用 | `javap` | ❌ 为 `protected` | 已改用公开字段与方法（9 节） |
| GT5U 启停接口 | `javap` | ✅ `IMachineProgress.enableWorking()/disableWorking()/isAllowedToWork()` | 维持 |
| 2.9.2 已发布、2.10 换 AE2-NH | 官方 `DreamAssemblerXXL` 清单 | ✅ 属实 | 维持版本策略 |

## 15. 决策记录

| # | 决策 | 结论 | 来源 |
|---|---|---|---|
| D1 | 主体定位 | **主体只是平台，所有功能通过扩展实现；主体负责扩展的兼容与稳定** | 用户确认 |
| D2 | 载具归属 | **载具是扩展功能，不属于主体**；拆为独立 `ext.vehicle` | 用户确认 |
| D3 | P0 范围 | 收敛为纯平台（第 6 节），并加强兼容与稳定机制 | 由 D1 推出 |
| D4 | 档位参数归属 | 扩展注册，主体只做框架、钳制与透传 | 由 D1 推出 |
| D5 | 二进制帧路由 | 主体按 Channel 路由，操作码归扩展私有 | 采纳评审并简化 |
| D6 | 外置 JAR | 接口设计兼容，加载器延后到 P5+ | 采纳评审（可随时调整） |
| D7 | WS 压缩 | 取消 WS 层压缩，改为手动压缩 + 静态预压缩 | 实测核实 |
| D8 | GTNH 版本 | 主攻 2.9.x，前向就绪 2.10，2.8 暂缓 | 沿用 v1.3 |

## 16. 风险与缓解

| 风险 | 缓解 |
|---|---|
| Netty 4.0.10 API 老旧 | P0 封装 Netty 适配层；守护线程；单人与独立服双测停机 |
| 某扩展拖垮 TPS 或带宽 | 资源配额 + 看门狗 + 熔断（第 4 节） |
| 关闭扩展导致存档方块丢失 | 方块注册保留机制（4.3 第 9 项） |
| 主体升级导致旧扩展失效 | 只增不删 + 弃用策略 + 契约测试 + 旧版测试扩展 |
| 扩展间依赖混乱 | 只允许通过版本化契约协作；依赖缺失时拒绝加载或降级 |
| 超大基地数据过载 | 分级框架 + 扩展自定规模评级 + 零订阅休眠 + 慢客户端丢旧帧 |
| GTNH 2.10 AE2 重写 | AE 适配全部隔离在 `ext/ae/bridge/`，只用非弃用 API |
| 双端版本不一致 | FML 版本校验提示；CI 单包同时分发 |

## 17. 现有 v0.3.0 资产复用

| 已验证模块 | 迁入位置 |
|---|---|
| `AuthManager`（PBKDF2 + 登录码 + 限流） | 主体 `core/auth/` |
| `IconCache` + `ClientIconRenderer` + `GridDeckNetwork` | 主体 `core/asset/` + `client/icon/` |
| `AeCraftingService`、`AeTerminalDetector`、`AeInterfaceService`、`AeTopologyService`、`AeCraftTreeService` | `ext/ae/bridge/impl/` |
| `FlowRateTracker`、`MetricsHistoryStore`、`OrderHistoryStore` | `ext/ae/service/` |
| `pinyin.js`、紧凑方格、中键下单 | `web/src/panels/ae/` |
