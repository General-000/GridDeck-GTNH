# GridDeck-GTNH Engineering Rules & Session Handoff (`v2.6.0+`)

This repository contains **GridDeck（网格中枢）**, a microkernel Web + 3D RTS command platform for **GT New Horizons 2.9.0** (`MC 1.7.10` · Forge `10.13.4.1614` · `lwjgl3ify` · zero Mixin · MIT License).

Any new agent or developer session MUST follow these invariants so upgrades never regress architecture, save safety, or multiplayer security.

---

## 1. Environment & Toolchain

- **JDK**: JDK 25 (`C:\Program Files\Java\jdk-25.0.4.1+1` on local dev Windows) compiling **Java 8 bytecode via Jabel**.
  - **NEVER** use Java 9+ stdlib APIs (`List.of`, `Map.of`, `Set.of`, `String.isBlank`, `Path.of`, `Files.readString`, `var`, `Stream.toList`). Always write Java 8 compatible code.
- **Node / Frontend**: Node 22 + Vite 5 + Preact + Three.js + Vitest under `web/`.
  - `web/tsconfig.json` has `"strict": true` — **ZERO** `: any`, `as any`, or `<any>`.
  - Single version source: `build.gradle.kts` (`project.extra["modVersion"]`) and `web/package.json` (`version`) MUST match; Vite injects `__APP_VERSION__` via `GRIDDECK_VERSION`.
- **Gradle Verification Gate**:
  ```powershell
  $env:JAVA_HOME = "C:\Program Files\Java\jdk-25.0.4.1+1"
  $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
  cd web && npm run typecheck && npm test && cd ..
  .\gradlew.bat verifyCoreBoundary test build -x spotlessCheck --no-daemon
  .\gradlew.bat verifyCoreBoundary -PenableFaultTest --no-daemon
  ```
  - `buildWebSpa` runs automatically before `processResources` unless `-PskipWebBuild` is passed; `processResources` enforces `assets/griddeck/web/index.html` existence & freshness plus `META-INF/LICENSE` and `META-INF/THIRD-PARTY-NOTICES.txt`.

---

## 2. Hard Architecture Invariants

1. **Microkernel Boundary (`verifyCoreBoundary`)**:
   - `core/**` MUST NOT import `appeng.`, `gregtech.`, `betterquesting.`, `com.general000.griddeck.ext.`, `net.minecraft.client.`, or `org.lwjgl.`.
   - `ext/<A>/**` MUST NOT import `ext/<B>/**`. Cross-extension calls MUST go through `ContractBus` (`ctx.contracts()`).
   - Third-party mod and client-only imports (`appeng.`, `gregtech.`, `betterquesting.`, `net.minecraft.client.`, `org.lwjgl.`) MUST live strictly inside `ext/<id>/bridge/**`.
   - Shared pure-Java / MC-server utilities live in `com.general000.griddeck.core.util.*` (`AtomicJsonStore`, `CoreCryptoUtil`, `JsonParams`, `OutboundUrlGuard`, `ExtReflectUtil`, `ExtCommandUtil`, `LoadedChunkTeScanner`).
2. **Save-Safe Block Registration (`BlockPlaceholderGuard`, V6)**:
   - When `compat.serverOnlyMode = false`, blocks belonging to disabled extensions (such as `griddeck:example_beacon` with `setCreativeTab(null)`) MUST stay registered in `onRegister` so existing worlds upgrade without Forge missing-block prompts (`/fml confirm`).
   - When `compat.serverOnlyMode = true`, skip ALL custom block/item/entity registrations so vanilla clients can join.
3. **Permanent Strict Multiplayer Isolation (No Shared-Read Override)**:
   - Non-OP players (`OWNER`) and guests (`GUEST`) MUST NOT read or mutate another player's/team's networks, storage, machines, quests, markers, plans, monitors, blueprints, drawers, reactors, or vehicles.
   - Unowned resources default strictly to **OP-only** until an OP assigns an owner.
   - Guest usernames are strictly namespaced `guest:<owner>:<alias>`. NEVER use username heuristics; always use `ctx.sessions().isGuest(sid)`, `getRole(sid)`, `getGuestOwner(sid)`, and `ctx.canAccessNetwork(...)` / `canAccessNetworkByActor(...)`.
   - Every RPC / binary handler MUST register an explicit `AccessMode` (`READ_ONLY`, `WRITE_OWNER`, `ADMIN_OP`).
4. **AI Option A & Offline Strict CSP**:
   - Keep `HttpStaticHandler.HTML_CSP_POLICY` strictly offline (`connect-src 'self' ws: wss:;`).
   - Personal AI keys are session-only (memory / opt-in `sessionStorage`, NEVER `localStorage`, cleared on logout) and routed through `ext.ai.chat` (`mode="personal_proxy"`) / `ext.ai.personal.test` without writing keys to disk, vault, logs, or audit.
   - All outbound HTTP(S) URLs (LLM, webhooks, personal proxy) MUST pass `OutboundUrlGuard` (DNS resolution + private/loopback/metadata blocking; local services like Ollama require explicit `core.network.outboundAllowedHosts`).
5. **Threading, Persistence & Anti-Dupe**:
   - Never block Netty's 2-thread EventLoop (`MessageRouter` offloads RPCs/PBKDF2 to `GridDeck-RpcWorker`).
   - Never touch live MC `World` / `Entity` / `TileEntity` / `ItemStack` / `ChunkProviderServer.loadedChunkHashMap` off the Minecraft server main thread.
   - Never hold extension locks while blocking on `ContractBus.call(...).get(...)` (avoids AB-BA main-thread deadlocks).
   - All JSON/config writes MUST go through `AtomicJsonStore`; `SecretVault` MUST fail closed if an existing master key is unreadable.
   - Multi-tick inventory/AE/quest transfers MUST use atomic main-thread execution or `AtomicInteger` (`PENDING/STARTED/TIMED_OUT`) guards so timeouts can never duplicate or void items.

---

## 3. Verified MC 1.7.10 / GTNH 2.9.0 Gotchas

- **Non-Ticking TileEntities (`canUpdate() == false`)**: AE2 `TileCableBus` (`IPartHost`), `AEBaseTile`, and passive drawers are NOT in `World.loadedTileEntityList`. Always use `LoadedChunkTeScanner` (`ChunkProviderServer.loadedChunks -> chunk.chunkTileEntityMap` with fair per-dimension budget so Personal Dimension `DIM 180` never starves).
- **Command Exit Status**: MC 1.7.10 `CommandHandler.executeCommand` catches `CommandException` and returns `0` with red chat text. Always use `ExtCommandUtil.execute(...)` (`resultCount > 0` + red/generic error inspection).
- **AE2 GTNH Fork**: Derive `modId` from `regName` before calling `IAEStack.getModId()` (`AEItemDef.uniqueID` throws `NoSuchFieldError`).
- **Headless JUnit**: Forge `new Configuration(file)` throws NPE (`FMLInjectionData.data()[6]` is null) in headless JUnit — use `CoreConfig.setConfigDirForTest(tempDir)` in tests so tests never touch Forge config or pollute repo root `./griddeck/`.
- **Web Frontend**: Use `web/src/core/usePolling.ts` (pauses on `document.hidden`, gates on `socket.isOpen`, stops on `enabled=false`), `socket.subscribeTopic(...)` (reference-counted + auto-resubscribe), `web/src/core/parse.ts`, `web/src/core/format.ts`, and semantic CSS variables (`var(--slot-bg)` / `var(--panel-alt)`) — never hardcode dark hex backgrounds.

---

## 4. Local Test Server & Release Flow

- **Local GTNH 2.9.0 Test Server**: `C:\0-Minecraft\服务端\GTNH-2.9.0-Test`
  - OP player in `ops.json`: `Starshards456`
  - Startup command (PowerShell):
    ```powershell
    cd "C:\0-Minecraft\服务端\GTNH-2.9.0-Test"
    & "C:\Program Files\Java\jdk-25.0.4.1+1\bin\java.exe" -Xms6G -Xmx6G "-Dfml.readTimeout=180" "@java9args.txt" -jar lwjgl3ify-forgePatches.jar nogui
    ```
  - Always stop the test server cleanly (`stop`) when finished to free 6 GB RAM.
- **GitHub Releases**:
  - Update `CHANGELOG.md` under `## [<version>]` BEFORE tagging `v<version>`.
  - `.github/workflows/release.yml` automatically extracts `## [<version>]` from `CHANGELOG.md`, builds & tests Node + Gradle, verifies JAR contents & `SHA256SUMS.txt`, and publishes the GitHub Release.
  - Non-interactive GitHub push uses `GITHUB_USER` / `GITHUB_TOKEN` from parent workspace `.env` via `git -c http.https://github.com/.extraheader=...` (never print tokens or commit `.env`).
