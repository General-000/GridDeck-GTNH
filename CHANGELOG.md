# Changelog

All notable changes to **GridDeck（网格中枢）** are documented in this file.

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
