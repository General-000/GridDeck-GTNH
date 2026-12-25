<div align="center">

# GridDeck

**Full-Stack Microkernel Web Console & 3D RTS Base Command Platform for GT New Horizons 2.9.0**

[简体中文](README.md) · [English](README.en.md)

[![Release](https://img.shields.io/github/v/release/General-000/GridDeck-GTNH?style=flat-square&color=0891b2&label=Release)](https://github.com/General-000/GridDeck-GTNH/releases/latest)
[![CI Build](https://img.shields.io/github/actions/workflow/status/General-000/GridDeck-GTNH/build.yml?branch=main&style=flat-square&label=CI%20Build)](https://github.com/General-000/GridDeck-GTNH/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)
[![GTNH](https://img.shields.io/badge/GTNH-2.9.0%20Verified-10b981?style=flat-square)](#verified-compatibility-matrix)
[![MC](https://img.shields.io/badge/MC%201.7.10-Forge%20%C2%B7%20Java%2025-6366f1?style=flat-square)](#verified-compatibility-matrix)
[![Zero Mixin](https://img.shields.io/badge/Zero%20Mixin-Dual--Side%20%2F%20Server--Only-f59e0b?style=flat-square)](#-core-architecture)

> **Core Philosophy**: A rock-solid, zero-mod-dependency microkernel hosting hot-pluggable, bulkhead-isolated extensions.  
> **Pure Vanilla GTNH 2.9.0 + Optional Addon Auto-Discovery (`WAITING_DEP` Zero-Overhead Hibernation)** · Zero Mixin · Zero External CDN · Embedded Pre-Compressed PWA · Single-Port HTTP + WebSocket · **`v2.8.0` Single-JAR Release + Isolated External Extension Foundation & UI Style Studio (6 Studio Packs + 10 Preserved Classic Themes + 3 Nav Layouts + Bento Cockpit + AI Copilot)** · Permanent Strict Multiplayer Isolation

[Quick Start](#-quick-start) · [Built-In Extensions](#-12-built-in-extensions-feature-matrix) · [Optional Community Addons](#-optional-community-addon-ecosystem) · [Strict Isolation & Security](#-permanent-strict-isolation--security-model) · [Commands](#-in-game-commands) · [Reverse Proxy Guide](docs/DEPLOYMENT_REVERSE_PROXY.md) · [Troubleshooting](docs/TROUBLESHOOTING.md) · [Extension SPI](docs/EXTENSION_SPI.md) · [Docs](docs/README.md) · [Changelog](CHANGELOG.md)

</div>

---

## 🖼 Live Interface Preview

| 3D RTS Command Sandbox & Live WASD Vehicle Drive | Multi-Model AI Industrial Commander (Confirmed Tool Flows) |
| :---: | :---: |
| ![3D RTS Sandbox](docs/images/rts-sandbox.png) | ![AI Commander](docs/images/ai-commander.png) |
| **Interactive BetterQuesting Tree (49 Chapters + AE Escrow)** | **Real-Time Multi-Channel Alerts (6 Metrics + Encrypted Webhooks)** |
| ![BetterQuesting](docs/images/questbook.png) | ![Alerts Center](docs/images/alerts-center.png) |

---

## 🚀 Quick Start

### Verified Compatibility Matrix

`v2.8.0` (Core API `v4` · Protocol `1.3`) is bytecode- and runtime-verified against **GT New Horizons 2.9.0**:

| Component | Verified Version / Notes |
|---|---|
| Modpack / Minecraft / Forge | GT New Horizons **2.9.0** · MC `1.7.10` · Forge `10.13.4.1614` · `lwjgl3ify` |
| Runtime JDK | **Java 25** (compiled to Java 8 bytecode via Jabel; JDK 25 across CI & local builds) |
| Applied Energistics 2 | `rv3-beta-1095-GTNH` (modern `IAEStack` API) |
| GregTech 5 Unofficial | `5.09.54.265` (GT5U + `RecipeMap.ALL_RECIPE_MAPS`) |
| BetterQuesting | `3.8.92-GTNH` (UUID Base64-URL localization keys) |
| 14 Optional Community Addons | All 20 reflection bridges verified **`20/20 ACTIVE` (0 FALLBACK / 0 FAILED)** — see [v2.6.0 Compatibility Matrix](docs/COMPATIBILITY_v2.6.md) |
| Known Limits | Server-only mode omits 32×32 client item icons, client `zh_CN` lang uploads, and experimental 3D vehicle entities; GTNH 2.8.x is untested |

### Deployment Modes (Dual-Side Full Mode vs. Server-Only Mode)

1. **Dual-Side Full Mode (default, `compat.serverOnlyMode = false`)**:
   - Place `griddeck-2.8.0.jar` into both server and client `mods/` folders for the full feature set (32×32 item/block icons, client lang sync, physical `ae_bridge` / `rts_node` blocks, and optional experimental vehicles).
2. **Server-Only Mode (vanilla GTNH clients connect without installing GridDeck)**:
   - Place the JAR only in the server `mods/` folder, set `compat.serverOnlyMode = true` in `config/griddeck.cfg`, and restart.
   - GridDeck skips all custom block/item/entity registrations, accepts vanilla clients via `@NetworkCheckHandler`, and silently skips client sync packets for non-mod players.
   - **Full Blockless Operation**:
     - **AE2 Suite**: Automatically discovers loaded ME grids via dimension-balanced `LoadedChunkTeScanner` (deduplicated per `IGrid`, prioritizing ME Controllers) with zero `ae_bridge` blocks required. Under `v2.6.0` strict isolation, newly discovered unowned networks default to OP-only until an OP assigns an owner in **Admin Console → Player Networks** (see [Troubleshooting](docs/TROUBLESHOOTING.md)).
     - **3D RTS Sandbox**: Automatically creates a persistent Overworld spawn virtual anchor and supports creating/renaming/deleting virtual coordinate anchors directly from the web UI (backed by on-demand chunk leases released 5 seconds after closing).
   - ⚠️ Enable `serverOnlyMode = true` only on worlds that have **never** placed GridDeck custom blocks or vehicle entities.

### 3-Step Setup
1. Download `griddeck-2.8.0.jar` (and verify against `SHA256SUMS.txt`) from [**Releases**](https://github.com/General-000/GridDeck-GTNH/releases/latest).
2. Drop it into `mods/` and start the server. By default GridDeck binds only to loopback `http://127.0.0.1:8090`. For LAN or reverse-proxy access, configure `core.network.publicHosts` and `core.network.trustedProxyIps` in `config/griddeck.cfg` and apply live with `/gd config reload` — see the [Reverse Proxy Deployment Guide](docs/DEPLOYMENT_REVERSE_PROXY.md).
3. Run `/gd code [player]` in-game or from the server console to get a 6-digit single-use login code, then open **`http://127.0.0.1:8090`**. You can also set a long-term password via `/gd passwd <password>` (or change it securely inside the Web UI) or issue API tokens via `/gd token`.

> 💡 **Disabled-by-Default Safety Switches**: Fresh installations disable `ext.vehicle` (experimental 3D entities), `ext.example` (developer reference demo), and `core.ops.serverConsoleEnabled` (remote web server console) by default. Enable them intentionally in `config/griddeck.cfg` or via `/gd ext enable <id> persist`.

---

## 🧩 12 Built-In Extensions Feature Matrix

GridDeck 2.7 provides **22 permanent + 4 on-demand optional sidebar entries (26 total)** plus a dynamic 10th Admin Console tab for Distant Horizons, complete with full English & Chinese (`en-US` / `zh-CN`) i18n, **UI Style Studio (6 modern reference packs + all 10 preserved classic themes + custom palette)**, **3 switchable navigation layouts (Classic Sidebar / TopNav / Floating Pill Dock)**, **Spatial Glass surface**, **pure-SVG Bento Cockpit ↔ Classic Cards toggle**, **collapsible Right AI Copilot Drawer**, global `rem` font scaling, read-only browse mode, and offline PWA support:

| Category | Extension ID | Capabilities |
|---|---|---|
| **3D Spatial & Vehicles** | `ext.rts` | Upgradeable 3D vision nodes (T1 16 / T2 32 / T3 64 + chunk-load card), Three.js 3D base sandbox (true block textures ↔ tactical schematic, fog-of-war minimap, marquee selection, GT5U batch control & AE restock) |
| | `ext.vehicle` | *(Disabled by default)* Quadcopter drones (Mk.I/II hover & patrol) + tracked ground rovers (Mk.I/II 16-waypoint patrol + live WASD/steering drive with 650ms dead-man brake), feeding mobile vision anchors into 3D RTS |
| **AE2 Logistics Suite** | `ext.ae` | Modern `IAEStack` item/fluid/essentia terminals, pinned fluid trend charts, Thaumcraft true-RGB Aspect essentia view, 14-day CPU utilization & P50/P95 capacity planner, 3-pane pattern workbench (in-place overwrite without consuming blank patterns / cross-interface swap / 54-slot physical buffer), dedicated crafting order center, **4-view network topology** (P2P CSV export & 2D world overlay) |
| **GregTech Industrial** | `ext.gt` | GT5U Wireless EU + Lapotronic Supercapacitor (LSC) trends, loaded-chunk GT machine telemetry / 6-tool maintenance diagnostics / remote start-stop, zero-crash `griddeck:link_scanner` item, one-click `🎯 3D Focus` across views |
| **Recipes / Quests / Planning** | `ext.recipe` | Reflection scan of GT5U `RecipeMap.ALL_RECIPE_MAPS` (337 categories) + vanilla crafting/furnace, 400-entry disk chunks + browser IndexedDB instant fuzzy search (`R` recipe / `U` usage), 1-click export into the 9×3 / 3×3 pattern workbench |
| | `ext.quest` | Reflection adapter for vanilla BetterQuesting: interactive zoomable SVG prerequisite graph, live AE stock comparison, **atomic Virtual Escrow AE submission/refund**, and `simulate_inject` overflow-safe reward claiming |
| | `ext.planner` | Persistent production-line plan groups with live AE stock shortage bars and 1-click crafting orders |
| | `ext.monitor` | Zero-block web telemetry monitor bindings: 240-point ring history + 6 live SVG visualizations (value/progress/line/bar/pie/table) |
| **Social, Alerts & AI** | `ext.social` | Bidirectional web ↔ Forge `ServerChatEvent` chat, online player directory (`🎯 3D Focus`), authenticated screenshot lightbox (PNG/JPEG/WEBP magic-byte validation, 30-item FIFO cap) |
| | `ext.alerts` | 6-metric cross-extension rule engine (TPS, MSPT, LSC, machine issues, AE power, vehicle battery), 500-entry persistent history, live toast + browser notifications + in-game relay + AES-256-GCM encrypted webhooks (Generic / Discord / Feishu / DingTalk) |
| | `ext.ai` | **Multi-Model AI Industrial Commander**: OpenAI-compatible / Gemini / Anthropic protocols; OP shared multi-profile failover (AES-256-GCM encrypted), **ephemeral zero-disk server-side personal API key passthrough proxy** (fully compliant with strict offline CSP & SSRF guard), and zero-key offline dictionary fallback; read-only base briefing + mandatory 5-minute 2-step confirmation for all write tools |
| **Microkernel & Ops** | `core` (+ `ext.example` off by default) | 9+1 tab OP Admin Console: phased TPS/MSPT breakdown, built-in zero-dependency JVM hotspot profiler with diffing & AI bottleneck analysis, opt-in 2-step server console, Owner/Guest token management, multi-network ownership & ACL, asset cache, L1/L2/L3 bandwidth governor, QQ Bot SPI slot, and dynamic DH ops tab |

---

## 🔌 Optional Community Addon Ecosystem

GridDeck bundles **8 zero-compile-dependency, reflection-driven optional extensions** covering 14 popular GTNH community mods. On pure vanilla GTNH 2.9.0 they remain silently hibernated in `WAITING_DEP` (zero ticks, zero reflection, zero UI clutter, zero custom blocks/items/entities):

| Extension ID | Auto-Detected Mod (`modid`) | Web UI Surface | Capabilities |
|---|---|---|---|
| `ext.gtswn` | `gtswn` (GT Simple Wireless Network) | Dedicated sidebar panel + Power summary card | Wireless grid storage/throughput graphs, multi-profile telemetry, device power list, quantum controller topology, OP safety toggle |
| `ext.gtnl` | `sciencenotleisure` (GTNotLeisure) | Embedded in Power & AE Topology | Infinite steam storage/rate, wireless energy monitors, wireless ME node batch pause/resume, star upgrade progress |
| `ext.tst` | `TwistSpaceTechnology` | Embedded in Power | **7-galaxy Dyson Sphere** solar sails/nodes/power & over-capacity meltdown alerts, wireless computation network & stellar arrays |
| `ext.gtmb` | `gtmb` (GT-Miao-Blueprint) | Dedicated sidebar panel | Three.js 3D voxel + 2D layer preview, live BOM vs. AE stock shortage diff, job progress, OP crash-recovery & quota controls |
| `ext.storage_plus` | `functionalstorage` / `ae2patterngen` / `aeinfinitycell` / `ae2thing` / `wtct` (OR) | Dedicated sidebar panel + Workbench/Topology cards | FunctionalStorage drawer monitoring & remote lock, AE2PatternGen batch virtual pattern generation, infinity cell orphan audit, wireless terminal maps |
| `ext.gtsr` | `gtsr` (GT Steam Reborn) | Dedicated sidebar panel | Steam/Water hub array controls (rename/mode/flow/threshold), Singularity Drilling Hub toggle, logistics clusters & TCDS setpoints |
| `ext.dh` | `distanthorizons` (Distant Horizons) | Dynamic 10th Admin Console tab | **6-thread-pool real-time monitor**, player sync bandwidth, 59-dimension read-only SQLite size & beacon stats, OP pregen & live tuning |
| `ext.addons` | `programmablehatches` / `MessTech` / `123technology` (OR) | Embedded in Power / GT Machines / AE Topology | MessTech nuclear reactor temperature & 2-step emergency SCRAM banner, ProgrammableHatches diagnostics, OTH entanglement energy telemetry |

See **[docs/COMPATIBILITY_v2.6.md](docs/COMPATIBILITY_v2.6.md)** for exact verified mod versions and all 20 reflection bridge checks.

---

## 🔐 Permanent Strict Isolation & Security Model

Starting in **`v2.6.0`**, GridDeck enforces **permanent strict multiplayer isolation** across Core and all extensions:

| Role | How Acquired | Allowed Scope | Strict Isolation Guarantees |
|---|---|---|---|
| **`OP`** | Live-verified server operator | Full platform administration: Admin Console, `/gd ext`, `/gd config reload`, `/gd sync`, network ownership assignment, shared AI configs, `ext.dh`, and opt-in web console | Verified live against server OP list; **unowned resources default to OP-only** until explicitly assigned |
| **`OWNER`** | `/gd code`, `/gd passwd <pw>` (or Web UI password change), or `/gd token` | Read/write access strictly scoped to **their own / their team's** AE networks, GT machines, quests, RTS views/markers, plans, monitors, blueprints, drawers, reactors, vehicles, and AI sessions | **Cannot read or mutate another player's/team's resources or unowned resources**; blocked from Admin Console & OP actions; all mutations logged to `audit.jsonl` |
| **`GUEST`** | Issued by an owner via `/gd token guest <alias>` | Read-only access strictly scoped to networks/resources owned by their issuing `guestOwner` or explicitly granted via canonical allowlist | **Non-spoofable canonical identity** `guest:<owner>:<alias>`; bare aliases never match across owners; all mutations blocked at both `MessageRouter` and extension service layers |

### Defense-in-Depth Highlights (`v2.6.0`)
- **Declarative `AccessMode` Routing**: Every text and binary extension handler declares `READ_ONLY`, `WRITE_OWNER`, or `ADMIN_OP` (defaulting safely to `WRITE_OWNER`), enforced centrally by Core's `MessageRouter` before dispatch.
- **Ephemeral Server-Side Personal AI Key Proxy**: HTML responses enforce a strict offline CSP (`connect-src 'self' ws: wss:`). Personal LLM API keys are proxied per-request through the authenticated backend without ever being persisted to disk or logged, and all outbound requests pass through `OutboundUrlGuard`'s DNS-resolved SSRF filter (local Ollama/LAN endpoints require explicit `core.network.outboundAllowedHosts`, e.g., `127.0.0.1:11434`).
- **Hardened HTTP/WebSocket & Reverse-Proxy Layer**: `HostOriginValidator` checks exact `host:port` authority and DNS-free IPv6 canonicalization; `WebServerLayer` enforces global/per-IP connection caps, idle timeouts, and honors `X-Forwarded-*` **only** from `core.network.trustedProxyIps`.
- **Fail-Closed `SecretVault` & Crash-Safe Storage**: `SecretVault` prioritizes the `GRIDDECK_MASTER_KEY` environment variable, enforces owner-only file permissions, and locks fail-closed without ever overwriting a corrupted `secrets.master.key`. Core and extensions persist JSON atomically via `AtomicJsonStore` (`tmp` + `fsync` + `.bak` + atomic move).
- **Zero-Restart Config Reload**: `/gd config reload` live-reloads `publicHosts`, `trustedProxyIps`, `outboundAllowedHosts`, `secureCookie`, `serverConsoleEnabled`, `scanCadence`, and tick budgets without restarting the server.

---

## 💻 In-Game Commands

Command: `/gd` (alias: `/griddeck`)

| Command | Permission | Description |
|---|---|---|
| `/gd code [player]` | Any player / Console | Generates a 6-digit single-use login code (5 min TTL, 5-attempt lockout) |
| `/gd passwd <password>` | Any player | Sets a long-term PBKDF2-HMAC-SHA256 web password (min 6 chars; recommends changing via Web UI to avoid server logs) |
| `/gd token [guest <name>] [hours]` | Any player | Issues an `OWNER` (`gdo_`) or read-only `GUEST` (`gdg_`) token (`list` / `revoke <id>` immediately terminates sessions) |
| `/gd sync` | OP / Console | Triggers `zh_CN` lang & 32×32 icon sync from online clients (60s server cooldown) |
| `/gd config reload` | OP / Console | Live-reloads non-binding settings from `config/griddeck.cfg` (`bindHost`/`port`/`serverOnlyMode` require restart) |
| `/gd ext list` | OP / Console | Lists all 20 built-in & optional extensions plus reflection bridge health checks |
| `/gd ext enable\|disable <id> [persist]` | OP / Console | Dynamically toggles an extension (retaining world blocks; add `persist` to save) |
| `/gd ext reset\|reload [id]` | OP / Console | Resets circuit breaker state or re-evaluates `WAITING_DEP` mod dependencies |

---

## 🏛 Core Architecture

- **Compile-Time Package Isolation (`verifyCoreBoundary`)**: `core/` cannot import any third-party mod, extension, or client/LWJGL package; extensions have zero cross-extension Java imports (communicating exclusively via Core's `ContractBus`); and only `ext/<id>/bridge/` may import `appeng.`, `gregtech.`, `betterquesting.`, `net.minecraft.client.`, or `org.lwjgl.`, eliminating headless server `NoClassDefFoundError`.
- **Core API `v4` Shared Utilities (`core.util.*`)**: Reusable pure-Java/MC-server building blocks (`LoadedChunkTeScanner`, `AtomicJsonStore`, `ExtReflectUtil`, `ExtCommandUtil`, `JsonParams`, `CoreCryptoUtil`, `OutboundUrlGuard`).
- **Predictable Performance Governance**: Per-extension bulkhead isolation, circuit breakers, default **1.0ms global / 0.5ms per-extension** tick budget, 50ms slow-task watchdog, per-extension MSPT billing, zero-subscriber hibernation, and `L1/L2/L3/Custom` bandwidth tiers.

---

## 🛠 Building from Source

Requires **Node.js 22+** and **JDK 25** (Jabel compiles Java sources to Java 8 bytecode for MC 1.7.10).

```bash
# Option A: Single-command full build (Gradle automatically runs buildWebSpa: npm ci / typecheck / build)
./gradlew verifyCoreBoundary test build -x spotlessCheck

# Option B: Explicit frontend tests + Gradle build (matches CI)
cd web && npm ci && npm run typecheck && npm test && npm run build && cd ..
./gradlew verifyCoreBoundary test build -PskipWebBuild -x spotlessCheck
```

The release JAR is generated at `build/libs/griddeck-2.6.0.jar` and bundles the pre-compressed Web SPA (`assets/griddeck/web/`), `META-INF/LICENSE`, and `META-INF/THIRD-PARTY-NOTICES.txt`. `processResources` enforces a hard gate ensuring built Web SPA assets exist and are not stale.

---

## 📚 Documentation & License

- 🇨🇳 **[简体中文 README](README.md)**
- 📖 **[Documentation Index](docs/README.md)**
- 🔧 **[Reverse Proxy & Public Deployment Guide](docs/DEPLOYMENT_REVERSE_PROXY.md)** — Nginx, Caddy, Cloudflare Tunnel & production checklist
- 🩺 **[Troubleshooting Guide](docs/TROUBLESHOOTING.md)** — 403 Host/Origin, unowned `serverOnlyMode` AE networks, proxy cookies/IPs, CSP & AI proxy, `SecretVault` fail-closed recovery, Ollama SSRF allowlisting
- 🧩 **[Extension SPI Developer Guide](docs/EXTENSION_SPI.md)** — `GridDeckExtension`, `AccessMode`, `SessionQuery`, `core.util.*`, and `verifyCoreBoundary` rules
- 📋 **[v2.6.0 Compatibility Matrix](docs/COMPATIBILITY_v2.6.md)**
- 📝 **[Full Changelog](CHANGELOG.md)**
- 📄 **License**: MIT License ([LICENSE](LICENSE)); bundled frontend notices in [THIRD-PARTY-NOTICES.txt](src/main/resources/META-INF/THIRD-PARTY-NOTICES.txt).
