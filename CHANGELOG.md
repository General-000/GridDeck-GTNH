# Changelog

All notable changes to **GridDeck（网格中枢）** are documented in this file.

## [1.0.0-alpha.5] - 2026-12-12 (AE-3 Web 3×3 Crafting Terminal, Web Pattern Terminal & Physical Terminal Gating)

### Added
- **`ext.ae` AE-3 Interactive Web Terminals** with **zero lines modified in `core/`**:
  - **Physical Terminal Gating (`AeTerminalAccess` & `AeSettingsStore`)**:
    - Upgraded `Ae2_9x_Bridge` and `Ae2_9x_WorkbenchBridge` to probe online (`isActive && meetsChannelRequirements`) physical terminals via strong AE2 interfaces (`ICraftingTerminal`, `IPatternTerminal`, `IPatternTerminalEx`, `IInterfaceTerminal`, plus `ae2fc` Fluid Pattern Terminals).
    - Persists `requirePhysicalTerminal` (default `true`) to `config/griddeck/ext/ae/settings.json`; OP can toggle override from Web UI (`ext.ae.settings.set`).
  - **Web 3×3 Crafting Terminal (`AeCraftingTermPanel` + `AeWorkbenchTransaction`)**:
    - Model A (read-only preview never locks items; atomic SIMULATE + MODULATE on craft, single-batch cap `1..64`).
    - Explicit **MODULATE mid-flight failure rollback** returning already-deducted ingredients to ME, multi-slot duplicate-ingredient merging, full-storage SIMULATE guard, and Forge `hasContainerItem`/`getContainerItem` handling (empty buckets + GT tool durability).
    - Built-in crafting recipe search (`CraftingManager`) with Web NEI `+` one-click 3×3 autofill prioritizing highest-stock ME OreDict matches.
  - **Web Pattern Terminal (`AePatternTermPanel` + `Ae2_9x_WorkbenchBridge`)**:
    - Supports both **Crafting Pattern (`encodedPattern`)** and **Multi-slot Item + Fluid Processing Pattern (`encodedUltimatePattern` via `IAEStack.toNBTGeneric()`)**, self-validated via `ICraftingPatternItem.getPatternForItem` before deducting 1 Blank Pattern from ME.
    - Dual-source picker (**ME stock** + **server-safe global Item/Fluid catalog** with 10m TTL cache and OP `ext.ae.catalog.reload`).
    - One-click direct insertion into ME Interface / Pattern Bus empty slots via stable `interfaceId` (`dim:x:y:z:side`, resolving multi-side `PartInterface` on the same cable), plus ME Interface pattern load-to-editor, remove-to-ME, and clear-to-blank-pattern actions.
  - **Verification**:
    - Added `AeWorkbenchUnitTest` covering mid-MODULATE rollback, multi-slot merge, full-ME rejection, container vs GT tool return semantics, physical terminal gating & OP override, and batch bounds.

## [1.0.0-alpha.4] - 2026-12-12 (AE-2 Crafting, CPU Control, ME Interfaces, Craft Tree & `ae.craft.v1`)

### Added
- **`ext.ae` AE-2 Complete Crafting & Interface Suite** with **zero lines modified in `core/`**:
  - **Strict `ext/ae/bridge/` Cage (`AeCraftBridge` / `Ae2_9x_CraftBridge` / `FallbackAeCraftBridge` / upgraded `AeApiProbe`)**:
    - Exclusively uses GTNH 2.9.x & 2.10 non-deprecated modern APIs (`ICraftingGrid.beginCraftingJob(..., IAEStack<?>, ICraftingCallback)`, `submitJob`, `getCpus`, `getCraftingMultiPatterns`, `ICraftingCPU.getFinalMultiOutput`, `ICraftingPatternDetails.getCondensedAEInputs/Outputs`, `IInterfaceViewable`).
    - Runtime probes GTNH 2.9.0 `CraftingGridCache` (`CraftingMode.IGNORE_MISSING` & `liteMode`) and `CraftingCPUCluster` (`cancel()` / `setSuspended()`), degrading smoothly if absent.
    - Resolves `AeInterfaceGroup` target machine names via `IInterfaceViewable.getName()` + `getDisplayRep()` localization + adjacent machine fallback (`ME 接口 → 目标机器`).
  - **Pure-Java Coordination & Persistence (`ext/ae/service/`)**:
    - `AeCraftCoordinator`: bounded 64-entry LRU simulation cache (60s TTL, single-use consumption anti-double-submit), 15s internal async timeout cancelling underlying AE2 `Future` (Scheme A), zero-subscriber hibernating CPU live push (`network:<bridgeId>:cpus`), and public `ae.craft.v1` (`ExecutionMode.ASYNC`) cross-extension contract with `maxBytes` guard.
    - `AeOrderHistoryStore`: JSON persistence to `config/griddeck/ext/ae/order-history.json` (up to 200 records).
    - `AeCraftTreeBuilder`: recursive dependency tree with cycle detection (`A → B → A`) and hard depth cap (`maxDepth = 8`).
  - **Lazy-Loaded Frontend UI (`AeTerminalPanel` chunk — 12.1 KB gzipped, main shell unchanged at 13.7 KB)**:
    - Sub-tabs: **存储终端** | **ME 接口与样板** | **合成 CPU** | **下单历史**.
    - `AeCraftModal`: middle-click / right-click quick order, quantity presets (`1..10K`), `IGNORE_MISSING` & `LiteMode` switches, real-time plan breakdown (stored/toCraft/missing), and CPU selector.
    - `AeCpuPanel`: real-time progress cards with two-click anti-misclick Pause/Resume & Cancel controls and auto-unsubscribe hibernation.
    - `AeInterfacePanel`: machine-grouped pattern explorer with Chinese/Pinyin search and middle-click direct ordering.
    - `AeCraftTreeModal` & `AeOrderHistoryPanel` with one-click reorder.
  - **Verification**:
    - Added `AeCraftUnitTest` (65-entry LRU eviction, single-use consumption, timeout cancellation, order history reload, cycle & depth truncation, `ae.craft.v1` contract).
    - Added `ext.example.test_ae_craft` C8 verification caller in `ExampleExtension` (zero `ext.ae` imports).

## [1.0.0-alpha.3] - 2026-12-11 (Dedicated Server Chinese Localization & Pinyin Search Fix)

### Fixed & Added
- **Client → Server Localized Display Name Sync (`config/griddeck-names.json`)**:
  - Solved Minecraft 1.7.10 Dedicated Server `en_US`-only localization limitation where all item/fluid names were English and broke Chinese / Pinyin search on dedicated servers.
  - Added additive `default` methods `getLocalizedName` / `requestLocalizedName` on `AssetRegistry` + lightweight non-GL client sync packets (`PacketRequestNames` / `PacketUploadNames`, up to 64 names/batch) resolved on the client thread.
  - `AeStackEntry` now carries both localized `displayName` (Chinese) and `enName` (English) plus fallback `modId` derived from `regName`; frontend search simultaneously matches Chinese, Pinyin initials, English, Mod ID, and registry ID, with IME `onCompositionEnd` support.

## [1.0.0-alpha.2] - 2026-12-11 (AE-1 Read-Only Terminal Extension)

### Added
- **`ext.ae` — GridDeck AE Terminal (Read-Only)** with **zero modifications to `core/`**:
  - Strictly isolated AE2 bridge cage (`ext/ae/bridge/` enforced by Gradle `verifyCoreBoundary`) using non-deprecated GTNH 2.9.x & 2.10 forward-compatible APIs (`AEStackTypeRegistry.getSortedTypes()`, `IStorageMonitorable.getMEMonitor(type)`, `IMEMonitor.getStorageList()`, `IEnergyGrid`).
  - `BlockAeBridge` + `TileAeBridge` registered via Core `RegistrationContext` (safely retained in world saves when `ext.ae` is disabled or tripped).
  - `AeApiProbe` + `FallbackAeBridge` soft-dependency guard when AE2 is absent or incompatible.
  - Pure-Java services: `AeScaleProfiler` (`MEGA -> LARGE -> MEDIUM -> SMALL`), `AeDeltaEngine`, `AeQueryService` (L1/MEGA server pagination), `AeFlowRateTracker` (20s sliding window), `AeMetricsHistory` (30m rolling power/entry chart), and `AeNetworkManager` (zero-subscriber hibernation).
  - 4 orthogonal tier parameters (`deltaMs`, `pageSize`, `flowRate`, `iconPreload`) + conflict-free single `syncMode` (`paged` for `L1`/`MEGA`, `delta` otherwise).
  - Public read-only cross-extension contract `ae.storage.query.v1` (`MAIN_THREAD`).
  - Lazy-loaded frontend chunk `AeTerminalPanel` (6.4 KB gzipped): 64×64 compact AE2 slot grid + list view, real 32×32 PNG icons, Chinese pinyin initials search, attached terminals bar, 30m SVG sparkline, pin `★`, and right-click context menu.
- Unit tests (`AeServicesTest`) verifying scale order, delta diff, server pagination, flow rates, and `ae.storage.query.v1` E8 assertions.

## [1.0.0-alpha.1] - 2026-12-11 (P0 Core Platform)

### Added
- **GridDeck Core Microkernel (`com.general000.griddeck.core`)**:
  - Single-port Netty `4.0.10.Final` HTTP/1.1 + WebSocket (`/ws`) server with daemon threads and synchronous graceful shutdown.
  - Pre-compressed `.gz` static asset serving with `ETag` and `/api/assets/icons` 32×32 PNG cache.
  - 12-byte big-endian binary WebSocket frame codec (`Ver | Op | Channel | Seq | Flags`) with manual `Deflater` compression and per-session `ChannelAllocator` (`1..N`, recycled on disconnect).
  - `AuthLayer` (PBKDF2-HMAC-SHA256, `/gd code`, IP rate limiting, `HttpOnly Cookie`, dedicated-server default `allowLocalNoAuth=false`) and `OpResolver` (case-insensitive `ops.json` matching + `opSource` reporting, `/api/health` redaction for non-OP).
  - `ExtensionHost` with `ServiceLoader` discovery, `minCoreApi` check, `preInit` block-retaining `RegistrationContext`, `WAITING_DEP` auto-recovery on `provide()`, circular dependency guard, `CircuitBreaker` (10 faults/60s → `TRIPPED` + cooldown retry), `ExtensionQuota`, and 50ms watchdog + 2ms/tick cooperative `CoreScheduler`.
  - `ContractBus` cross-extension RPC (`CompletableFuture` async-first with hard timeout, `MAIN_THREAD / ASYNC` execution modes, and `inMainSyncCall` nested-call guard).
  - `TierGovernor` dynamic tier framework (`L1 / L2 / L3 / Custom`), supporting `INT | FLOAT | BOOL | STRING | ENUM | MULTI_SELECT` descriptors, `serverLimits` clamping, and `scale.report`.
  - `/gd` platform management commands (`code`, `passwd`, `ext list|enable|disable|reset|reload`).
- **GridDeck Web Shell (`web/`)**:
  - Vite + Preact + TypeScript SPA (< 15 KB gzipped, zero external CDN), `GridDeckSocket`, `PanelErrorBoundary`, dynamic `CustomTierDrawer`, OP-only `PlatformStatusPanel`, and `ExamplePanel`.
- **Verification & Build**:
  - Gradle `verifyCoreBoundary` task enforcing core isolation, cross-extension isolation, and `bridge/` cages.
  - Conditional `-PenableFaultTest` source set (`FaultTestExtension`, `WaitingDepTestExtension`, `BadApiTestExtension`) excluded from release JARs.
  - 6 JUnit 4 unit & SPI contract test suites; live verified on GTNH 2.9.0 dedicated test server (`V1`–`V10`).

---

## [0.3.0] - 2026-12-10 (Legacy Prototype — archived on `legacy/v0.3`)

- Monolithic WebAE prototype for GTNH 2.9.0: AE2 terminal slot grid, middle-click crafting (`ICraftingCallback` bypassing `CraftingJobV2.get()` bug), SSE real-time push, real 32×32 FBO icons, terminal detector, interface/pattern explorer, pinyin search, topology diagnostics, and order history.
- Preserved intact on branch `legacy/v0.3` and tag `v0.3.0`.
