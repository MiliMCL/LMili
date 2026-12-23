<div align="center">

  <img src="public/image/Mili/1787378660721.jpg" alt="LMili Logo" width="420">

  # LMili

  **A Minecraft 26.2 server core built on the Folia region-threading model** — one scheduling authority, verifiable plugin identity, and an observable, steerable runtime.

  [English](README_EN.md) · [中文](README.md)

  <img src="https://img.shields.io/badge/Minecraft-26.2-4CAF50?style=flat-square" alt="Minecraft 26.2">
  <img src="https://img.shields.io/badge/JDK-25+-FF9800?style=flat-square" alt="JDK 25+">
  <img src="https://img.shields.io/badge/Folia--Ref-57f643f-9C27B0?style=flat-square" alt="foliaRef">
  <img src="https://img.shields.io/badge/License-GPL--3.0-2196F3?style=flat-square" alt="GPL-3.0">
  <img src="https://img.shields.io/badge/API-lmili--api-LGPL--3.0-00BCD4?style=flat-square" alt="lmili-api LGPL-3.0">

</div>

---

## The problem it solves

Folia parallelizes world ticking by region and, in doing so, removes the notion of a "main thread":
`CraftScheduler` throws `UnsupportedOperationException`, so every legacy `runTask*` call breaks. The official
region/entity schedulers use a dual-callback style where forgetting the entity-retired branch is easy. And if a
plugin is allowed to spawn its own pools or bypass the scheduler entirely, task volume, quotas and ownership
become unaccountable.

LMili answers with four layers, all converging on one goal: **make region threading writable, observable and
steerable again.**

| | Layer | What it does |
| --- | --- | --- |
| **01** | **One scheduling authority** | Plugin tasks may only be submitted through `Mili.scheduler()` / `UnifiedSchedulerAPI`. Sync tasks run on the global tick thread (the only global serial point under LMili/Folia), async tasks go to the shared workers, location/entity tasks are routed into their region. There is no second scheduler. |
| **02** | **Plugin identity** | Every plugin must ship `lmili.json` at the JAR root declaring a canonical ID, type and scheduler delegation policy. A plugin without it is **disabled** at enable time with the reason logged. Scheduling domain, resource quota and permission context only exist after identity registration. |
| **03** | **Bukkit compatibility bridge** | `Bukkit.getScheduler().runTask*` still works: sync calls are redirected to the global tick thread, async calls to the shared workers, and both gain handles plus cleanup on plugin unload. A migration path, not the recommended style. |
| **04** | **Central coordinator** | TPS sampling, IO feedback loops, adaptive slicing and policy broadcast are assembled in dependency order and exposed to operators through `/control`; plugins reach them through a restricted `Coordinator` interface. |

> **Upstream chain**: Minecraft → Paper → Folia → **LMili**
> **Package** `fun.bm.mili` ｜ **Repository** [MiliMCL/LMili](https://github.com/MiliMCL/LMili) (`ver/26.2`) ｜ **Coordinates** `io.github.xucy10:lmili-api`

### Two switchable product identities

Selected by the single key `experiment.region_tick_pool.chunk-parallel-mode`. Behavioral contract:
[Fidelity Matrix](docs/FIDELITY_MATRIX.md) · methodology: [Benchmark Methodology](docs/BENCHMARK_METHODOLOGY.md).

| Mode | Identity | Best for |
| --- | --- | --- |
| `serial` | A leaner Folia: per-region tick semantics match stock Folia | Redstone / technical servers, plugins that depend on cross-chunk timing |
| `parallel` (default) | A new core with per-region chunk-parallel ticking | Large survival servers with dense overworlds |

### Naming

| Level | Name | Notes |
| --- | --- | --- |
| Brand / product | Mili | The short name users see |
| Repository | `MiliMCL/LMili` | Where the code lives |
| Server artifact | `lmili-paperclip-<version>.jar` | Runnable jar |
| Maven coordinates | `io.github.xucy10:lmili-api` | For plugin authors |
| Gradle modules | `lmili-api` / `lmili-server` | See `settings.gradle.kts` |
| Public API package | `fun.bm.mili.api` | What plugins import |
| Internal implementation | `fun.bm.mili.lmili.*` | Server internals |
| Configuration | `lmili_config.toml` | Main config file |

> **History**: LMili's predecessor carried the Luminol brand. After the rebrand the internal package moved from
> `me.earthme.luminol.*` to `fun.bm.mili.lmili.*`.

---

## Core features

### Scheduler: a single authority

Every task path converges on **one authoritative scheduler** — `MiliScheduler` (sole implementation
`MiliSchedulerImpl`, sole holder `MiliSchedulerHolder`). Folia region tick entries, DAG node routing, plugin tasks
and cross-region forwarding all traverse the same chain:

- **Single work-stealing coordinator**: per-region queues plus a three-factor `ExecutionToken` ownership check;
  a region runs exclusively.
- **Single worker pool**: `MiliTickThread`s in tick mode, with ownership verified before every execution.
- **Blocking isolation**: a dedicated platform-thread pool with semaphore throttling to avoid carrier pinning.
- **Isolated slice execution surface**: intra-region chunk slices live in `UnifiedRuntime` — **not a second
  scheduler**. It is a separate pool to prevent the "region tick waits for slice, slice waits for token" deadlock;
  scheduling decisions remain entirely with the authoritative scheduler.
- **Upstream delegation shell**: Folia's `TickRegionScheduler` is hollowed out into a pure delegate with no
  private workers.

> To investigate scheduler behaviour, read `fun.bm.mili.lmili.thread.scheduler.SchedulingArchitecture` — the single
> authoritative description of the scheduling architecture; `describe()` prints the live assembly snapshot
> (who is running, thread-name prefixes, responsibility boundaries).

### RegionTickPool

Replaces Folia's original "one exclusive thread per region" EDF scheduler with a shared worker pool plus work
stealing; whether ticks within a region run in parallel is switched by `chunk-parallel-mode`.

- **Virtual Thread backend**: built on JDK 25 virtual threads, letting asynchronous logic stay written in a
  synchronous style.
- **DAG-parallel scheduling**: non-blocking callback driven; a sparse conflict graph replaces the O(n²) matrix;
  `CompiledDag` is an immutable post-compilation DAG.
- **Object pooling**: `ExecutionContext` plus ThreadLocal pools, zero allocation on hot paths.
- **Adaptive execution modes**: small regions run single-threaded with no dispatch overhead; virtual-thread mode
  splits chunks into parallel slices; platform mode runs through the `UnifiedRuntime` work-stealing pool.

> Enabling RegionTickPool disables RegionBalancer automatically — the two cannot coexist.

### Parallel simulation runtime (P0–P4)

Evolved from the Folia parallel-tick optimization core, assembled by `RegionTickBootstrap`, controlled by
`experiment.region_tick_pool.use-unified-runtime` (on by default).

| Phase | Status | Contents |
| --- | --- | --- |
| **P0** Tick-generation lifecycle | Wired up | State machine CREATED → RUNNING → DEADLINE_EXCEEDED → DRAINING → COMPLETED/CANCELLED; monotonic generations; late completions are quarantined and never affect the new generation |
| **P1** Unified slice runtime | Wired up | Single `RuntimeTask` abstraction (`RegionSliceTask`); work stealing (LIFO local + FIFO steal); deadline drift prevention; EWMA cost prediction drives adaptive slicing (~2–4 ms/slice target) |
| **P2** Dependency-aware tick DAG | Wired up | Region ownership system; `RegionMailboxManager` cross-region mailboxes (overflow routes to a mailbox instead of being dropped, flushed at tick boundaries); conflict detectors fed with real signals |
| **P3** Entity parallel simulation | Partially wired | Vehicle → passenger topological ordering (same-thread order shuffle) is wired; cross-thread phase parallelism needs Folia thread registration and NMS patches, so it is not claimed yet |
| **P4** Full runtime metrics | Wired up | TPS/MSPT/P50-P95-P99, queue depth, worker utilisation, steal and late counters; `RealTpsSampler` driven by the real tick stream; long-tail diagnostics soft=50 ms / hard=250 ms; exports feed the control-plane panel and JMX (`fun.bm.mili:type=SchedulerMetrics`) |

### Stability, fixes and optimizations

- **Folia stability fixes**: sliding-window region load, real-TPS-driven control plane, typed cross-region event
  queues, a global UUID task registry, per-region aggregated entity counters, and `catch(Throwable)` hardening so
  scheduler threads cannot die silently.
- **Targeted bug fixes**: player respawn positions, entity teleport races (cross-region / ender pearls /
  dimension changes), out-of-region pathfinding / leash / targeting guards, POI update latency, chunk reload
  detection, and a region-safe `/save-all`.
- **General performance work**: optimizations ported from Gale / Lithium / Pufferfish / SparklyPaper / Kaiiju /
  Petal / Krypton / Leaves, covering noise generation, AI attribute collections, entity movement skipping, chunk
  loading reduction, network protocol layers, villager lobotomize, async pathfinding, dynamic view distance, CPU
  affinity and SIMD.

### API extensions

| API | Description |
| --- | --- |
| **Unified scheduling** | Region/location-aware scheduling (`Mili`, `Scheduler`, `EntityScheduler`, `UnifiedSchedulerAPI`) plus plugin delay/periodic tasks (`Threading.scheduler`), with safety gates and thread monitoring |
| **Tick Regions API** | Query and manipulate tick regions (`ThreadedRegionizer`, `ThreadedRegion`, `TickRegionData`, `RegionStats`) |
| **Observability** | Plugin scheduling capture (`PluginSchedulerCapture`), metric registry, long-tail events, JMX, spark bridge |
| **ReplayMod photographer** | `Photographer` / `PhotographerManager` |
| **Bytebuf API** | Plugin-facing custom packet reading/writing (Netty-style, independent of NMS) |
| **Packet events** | `PacketInEvent` / `PacketOutEvent` (cancellable) |
| **Entity teleport / portal events** | `EntityTeleportAsyncEvent`, `PreEntityPortalEvent`, `PostEntityPortalEvent`, `PortalLocateEvent`, `EndPlatformCreateEvent` |
| **Player events** | `PostPlayerRespawnEvent`, `PlayerOperationLimitEvent` |
| **Waypoint API** | Entity waypoint tracking and recovery |
| **Plugin identity system** | `PluginId` / `PluginIdentity` / lifecycle bus / i18n SPI |

---

## Quick start

JDK 25 

```bash
# First build: apply paperweight patches (pulls the Folia baseline, see foliaRef in gradle.properties)
./gradlew applyAllPatches --no-configuration-cache --no-build-cache

# Build the paperclip artifact (finalizedBy embedServerInPaperclip)
./gradlew :lmili-server:createPaperclipJar

# Run locally
./gradlew :lmili-server:runPaperclip

# Tests
./gradlew :lmili-server:test
./gradlew :lmili-api:test
```

The artifact is named like `lmili-paperclip-26.2-R0.1.jar`. Builds use paperweight (forked as `hyacinthusweight`)
and paperclip (`hyacinthusclip`).

**Plugin coordinates** (see the [development guide](docs/LMili核心插件开发指南.md) for the latest APIs):

```kotlin
repositories { mavenCentral() }
dependencies { compileOnly("io.github.xucy10:lmili-api:26.2-R0.2") }
```

> On low-spec machines add `--offline --no-daemon -Dorg.gradle.jvmargs="-Xmx1400m -XX:+UseG1GC"`.
> `:lmili-server:compileTestJava` has pre-existing failures unrelated to current changes; do not judge patches by it.

---

## Writing a plugin

### Hard gate: `lmili.json`

Every plugin JAR must contain `lmili.json` at its root (next to `plugin.yml`). Missing file, incomplete required
fields or an invalid ID disable the plugin during enable; historical `schedulerDelegation` values are all mapped
to `LMILI_REQUIRED`.

```json
{
  "id": "xucy.mili.test",
  "name": "LMili Test Plugin",
  "version": "1.0.0",
  "publisher": "xucy",
  "type": "plugin",
  "dependencies": [],
  "schedulerDelegation": "LMILI_REQUIRED"
}
```

| Field | Required | Notes |
| --- | --- | --- |
| `id` | yes | Canonical ID, rules below |
| `name` | yes | plugin name |
| `version` | yes | SemVer recommended |
| `publisher` | yes | Publisher ID (metadata only today) |
| `type` | no | `plugin` (default) or `addon` |
| `parent` | for addon | A valid two-segment ID; the loader does not enforce equality with `id.parentId()` |
| `dependencies` | no | Free-form list of addon IDs this plugin needs |
| `trust` | no | Declared trust level; runtime always starts at `UNKNOWN` and never auto-promotes |
| `schedulerDelegation` | no | **Only `LMILI_REQUIRED`** (historical values map to it) |
| `resourcePack` | no | `true` opens a dedicated per-plugin resource-pack thread channel, default `false` |

**ID rules**: `publisher.plugin` (further `.addon` segments allowed), each segment matching
`[a-z0-9][a-z0-9._-]*`, at least two segments, UTF-8 length ≤ 255 bytes, **strictly lowercase**. `parse()` never
silently rewrites; `normalize()` / `tryNormalize()` exist only for legacy name mapping and as a fallback when the
scheduler API cannot resolve a PluginId — they are **not an admission path**.

`mili-supported: true` in `plugin.yml` is an **informational marker**; it does not affect loading or access to
`Mili.scheduler()`. See [lmili-api-dev/example/LMiliTestPlugin](lmili-api-dev/example/LMiliTestPlugin).

### Scheduler API at a glance

```java
// Capability check: the scheduler is a no-op early in boot — probe with this
if (Mili.isSupported()) { ... }

// Global async / delayed
Mili.scheduler().runAsync(() -> { /* IO, blocking work */ });
CancellableTask handle = Mili.scheduler().runDelayedCancellable(() -> doWork(), 5, TimeUnit.SECONDS);
handle.cancel();

// Location / entity (suspend-style; looks like synchronous code on a virtual thread)
Mili.scheduler().forEntity(entity).run(ctx -> {
    Entity e = ctx.getEntity();          // throws EntityOrphanedException when gone
    Player p = ctx.withEntity(ent -> (Player) ent);
});
Mili.scheduler().runAt(location, ctx -> { /* runs in that location's region */ });

// Suspend across regions
String s = ctx.awaitCrossRegion(otherLoc, c -> ((Player) c.getEntity()).getName());

// Plugin-scoped scheduler (quota + metrics)
PluginScheduler ps = UnifiedSchedulerAPI.forCurrentPlugin();
SyncTaskResult<T> r = ps.runSync(() -> cache.get(key), SyncTaskConstraints.LENIENT);

// Periodic / fixed-rate (Threading family)
PluginScheduler sched = Threading.scheduler(Threading.spec(pluginId, "worker"));
sched.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
```

Notes:

- `EntityOrphanedException` is **checked**, while `forEntity(...).run(consumer)`'s `Consumer` does not declare
  it — call `ctx.getEntity()` / `checkAlive()` inside the callback so the catch compiles.
- Sync tasks default to a 5 ms timeout (`SyncTaskConstraints.DEFAULT`); nesting is forbidden; timeouts/failures
  return `SyncTaskResult.Failure` instead of blocking the caller.
- Plugins must not spawn threads; when truly needed, `SafeThread.create(owner, target, purpose)` registers with
  monitoring and is interrupted on plugin unload.

Full guides: [Plugin Development Guide](docs/LMili核心插件开发指南.md) ·
[Unified Scheduler API](docs/UNIFIED_SCHEDULER_API.md).

---

## Commands

Registered as Leaves-style trees at the dispatcher root (`/pld` aliases `/pluginid`):

| Command | Purpose |
| --- | --- |
| `/pluginid list\|info\|conflicts\|observe\|enable\|disable\|tasks\|status <id>` | Identity inspection and status transitions |
| `/bar tps\|memory\|region` | TPS / memory / region bars |
| `/control status\|components\|schedulermode\|ioworkers\|parallel\|throttle\|degrade\|restore\|rollback\|audit` | Runtime control tree (read `lmili.control.read`, write `lmili.control.write`) |
| `/lmiliconfig reload\|set\|reset\|open-gui\|submit\|clean\|reset-comments` | Configuration management (command name = module name + `config`) |
| `/tpsstability status\|enable\|disable\|reset` | TPS stabilizer state |
| `/miperf`, `/heatmap`, `/portal` | Perf sampler / activity heatmap / portal pairing |
| `/nexusdiag` | Nexus channel diagnostics |

---

## Configuration

A single TOML file, `lmili_config.toml`; module sources live in
`lmili-server/src/main/java/fun/bm/mili/config/modules/` — seven categories, **80 modules**:
`experiment`, `fixes`, `function`, `misc`, `nexus`, `optimizations`, `unsupported`.

- `@ConfigInfo(name=..., comments=..., range={min,max}, choices={...})` declares constraints; out-of-range values fall back to defaults with one WARN; diagnostics are capped at 50 entries.
- `@HotReloadUnsupported` fields are corrected on disk during hot reload but keep their live value until restart.
- First boot exports `lmili_global_config.example.toml` with every key, its default and comments — only written when absent.

| Key | Default | Notes |
| --- | --- | --- |
| `experiment.region_tick_pool.chunk-parallel-mode` | `parallel` | `serial` preserves Folia ordering |
| `experiment.region_tick_pool.worker-count` | `0` = CPU cores − 1 (min 2) | Total worker threads |
| `experiment.region_tick_pool.use-unified-runtime` | `true` | Disabling falls back to the old greedy dispatch path and disconnects the metrics chain |

See [Configuration Format](docs/CONFIG_FORMAT.md).

---

## Nexus · server ↔ client channel

An optional pluggable channel: the MC 26.2 Fabric client mod lives in [`nexus-client/`](nexus-client/) (standalone
Gradle project), protocol major 2 / minor 2, channel `lmili:nexus`. Server-side services cover compute, chunk
intelligence, media, events, notifications, resource packs and passthrough; deny-by-default with bidirectional
capability declaration. Minor versions add frame layouts; a mismatched major version is rejected outright
(Exact Protocol Lock). Plugin entry points: `Nexus.get()` / `NexusApi`.

Full documentation: [docs/nexus/](docs/nexus/README.md)

---

## Patch system

`paper-server/`, `folia-server/` and `paper-api/` are paperweight-generated independent git repositories ignored
by `.gitignore`; changes must be exported as patches to be version-controlled:

| Location | Contents |
| --- | --- |
| `lmili-server/minecraft-patches/merged-v3/` | 32 merged patches |
| `lmili-server/minecraft-patches/sources/` | 5 file patches |
| `lmili-server/paper-patches/merged-v3/` | 7 top-level + 6 in `features/` |
| `lmili-server/folia-patches/` | currently empty |
| `lmili-api/paper-patches/` | 4 in `merged-v3/` used by the build; 11 archived in `features-original/` |

**Workflow**: edit the generated tree → `git commit` in that sub-repository →
`./gradlew :lmili-server:rebuildPaperServerFeaturePatches`
(`rebuildMinecraftFeaturePatches` for the Minecraft side, `rebuildAllServerPatches` for everything) → commit the
generated `.patch`. Own changes are wrapped in `// Mili start` / `// Mili end`. See the
[Patch Maintenance Guide](docs/PATCH_MAINTENANCE_GUIDE.md).

---

## Layout

```
LMili/
├── lmili-api/            # compile-time plugin API (includes generated paper-api/folia-api source sets), published to Central
├── lmili-server/         # server core
│   ├── src/main/java/fun/bm/mili/          # core implementation (scheduling, identity, config, commands, nexus…)
│   ├── src/minecraft/java/                 # NMS overlay (paperweight-generated, not tracked; rebuilt from minecraft-patches/)
│   └── minecraft-patches|paper-patches|folia-patches/
├── lmili-api-dev/        # API examples (example/LMiliTestPlugin is a standalone Gradle subproject)
├── nexus-client/         # Fabric 26.2 client mod (deliberately kept out of the root settings)
├── docs/                 # documentation
├── scripts/              # patch merging, structure checks, CI environment
├── paper-server/ folia-server/ paper-api/   # paperweight-generated, gitignored
└── gradle.properties     # version, mcVersion, foliaRef, weightVersion, clipVersion
```

---

## Compatibility boundaries

- With `chunk-parallel-mode = parallel`, chunk tick ordering inside a region is **not strictly identical** to
  stock Folia; gameplay depending on cross-chunk timing (notably cross-chunk redstone sync) may drift. Technical /
  redstone servers should use `serial`.
- The public scheduler registers in `RegionizedServer.init()` (just before POSTWORLD plugins are enabled). Before
  that point `Mili.scheduler()` yields the no-op. Do not use `load: STARTUP`.
- The Folia `folia-supported` flag check was removed; admission is owned by `lmili.json`.
- The two `chunk-parallel-mode` positions are a server-level trade-off, not a bug-fix switch.

---

## Documentation

| Document | Contents |
| --- | --- |
| [Project Introduction](docs/LMili项目介绍.md) | Positioning, modules, version and build coordinates |
| [Architecture Cheat-sheet](docs/WIKI.md) | Five-card architecture, boot timeline, common pitfalls |
| [Plugin Development Guide](docs/LMili核心插件开发指南.md) | Build a native LMili plugin from scratch |
| [Unified Scheduler API](docs/UNIFIED_SCHEDULER_API.md) | Signatures, constraints, Threading family, bridge |
| [Plugin Identity System](docs/Plugin-Identity-System-zh.md) | States, validation, conflicts, `/pluginid` |
| [Configuration Format](docs/CONFIG_FORMAT.md) | TOML, constraint annotations, self-healing |
| [Patch Maintenance Guide](docs/PATCH_MAINTENANCE_GUIDE.md) | Export workflow and upstream upgrades |
| [Positioning & Status](docs/PROJECT_SUMMARY_AND_POSITIONING.md) | What is wired up and known gaps |
| [Nexus Docs](docs/nexus/README.md) | Channel protocol and subsystems |
| [CHANGELOG](CHANGELOG.md) | Changelog |

---

## Licensing

Core code follows the upstream licenses: GPL-3.0 (inherited from Folia/Paper, see
[licenses/GPL.md](licenses/GPL.md)); contributors may choose MIT ([licenses/MIT.md](licenses/MIT.md)). The Maven
Central `lmili-api` POM declares LGPL-3.0 — plugins consuming that module are covered by LGPL terms. Contributions
from PaperMC, Folia, Leaves and Luminol belong to their respective projects; changes in this repository are marked
with `// Mili start/end`.
