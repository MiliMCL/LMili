<div align="center">

<img src="public/image/Mili/1787378660721.jpg" alt="LMili Logo" width="420">

# LMili

**A Minecraft server core built on the Folia region-threading model**
Unified scheduling · Plugin identity · Intra-region parallelism

[中文](README.md) · [English](README_EN.md)

<img src="https://img.shields.io/badge/Minecraft-26.3-4CAF50?style=flat-square" alt="Minecraft 26.3">
<img src="https://img.shields.io/badge/JDK-25+-FF9800?style=flat-square" alt="JDK 25+">
<img src="https://img.shields.io/badge/License-GPL--3.0-2196F3?style=flat-square" alt="GPL-3.0">
<img src="https://img.shields.io/badge/API-lmili--api-LGPL--3.0-00BCD4?style=flat-square" alt="lmili-api LGPL-3.0">

</div>

---

LMili does three things on top of Folia's region-threading model: it converges plugin tasks into one unified scheduler, gives every plugin a verifiable identity, and parallelizes chunk / entity / natural-spawn ticking inside each region. The goal is to make the region-threading model writable, observable, and steerable again.

> Upstream chain: Minecraft → Paper → Folia → **LMili**
> Package `fun.bm.mili` ｜ Repository [MiliMCL/LMili](https://github.com/MiliMCL/LMili) ｜ API coordinates `io.github.xucy10:lmili-api`

## Design highlights

| | |
| --- | --- |
| **Unified scheduling** | All plugin tasks go through `Mili.scheduler()` / `UnifiedSchedulerAPI`: sync tasks land on the global tick thread, async tasks on shared workers, location / entity tasks are routed into their region. Plugins must not create their own threads, so task volume, quotas, and ownership stay accountable. The scheduler is registered before any plugin is loaded, so both `load: STARTUP` and `load: POSTWORLD` plugins can submit tasks directly from `onEnable`. |
| **Plugin identity** | Every plugin JAR must ship `lmili.json` at its root (canonical ID, type, scheduler delegation). Missing or invalid files disable the plugin at enable time with the reason logged; scheduling domains and resource quotas only exist after identity registration. |
| **Bukkit compatibility bridge** | Existing `Bukkit.getScheduler().runTask*` calls keep working: sync calls are redirected to the global tick thread, async calls to the shared workers, with handles cleaned up on plugin unload. A compatibility path, not the recommended style. |
| **Intra-region parallelism** | Chunk slices, entities, and natural-spawn checks inside a region always tick in parallel; there is no mode switch. Cross-chunk tick ordering is no longer strictly identical to stock Folia, so gameplay depending on cross-chunk timing (notably cross-chunk redstone sync) should be measured first. |
| **Central coordinator** | TPS sampling, IO feedback, adaptive slicing, and policy broadcast are assembled in dependency order and exposed to operators through `/control`. |

Behavioral contract: [Fidelity Matrix](docs/FIDELITY_MATRIX.md) · methodology: [Benchmark Methodology](docs/BENCHMARK_METHODOLOGY.md).

## Performance data

Same machine, same world (flat, fixed seed, view / simulation distance 8), 50 zombies per point, bots spaced 1024 blocks apart, single region, 5 minutes:

| bots | TPS | spark |
| ---: | ---: | --- |
| 20 | 19.95 | [AZtgIF6iRi](https://spark.lucko.me/AZtgIF6iRi) |
| 50 | ~12.7 | [x9m42uIZEz](https://spark.lucko.me/x9m42uIZEz) |
| 100 | ~5.4 | [0BdKtSulAk](https://spark.lucko.me/0BdKtSulAk) |

Notes: these are single-run numbers, not medians of three runs; all bots land in one region, so this measures intra-region parallelism and Folia's multi-region parallelism is not exercised by this method; at 100 bots entities accumulated to ~11.9k (nominal 10k). Results vary with machine, world, and plugin mix — measure your own setup.

## Quick start

Requires JDK 25. Download the paperclip jar from [Releases](https://github.com/MiliMCL/LMili/releases) and run it:

```bash
java -Xms2G -Xmx6G -jar lmili-26.3-paperclip.jar nogui
```

First boot generates `lmili_config/lmili_config.toml`. Put plugins in `plugins/`; every plugin needs `lmili.json` (see below).

Build from source:

```bash
# Apply paperweight patches (pulls the Folia baseline; commit in gradle.properties foliaRef)
./gradlew applyAllPatches --no-configuration-cache --no-build-cache

# Build the paperclip artifact
./gradlew :lmili-server:createPaperclipJar

# Run locally
./gradlew :lmili-server:runPaperclip
```

## Writing a plugin

### `lmili.json` (hard gate)

Place it at the plugin JAR root, next to `plugin.yml`. Missing file, incomplete required fields, or an invalid ID disable the plugin during enable.

```json
{
  "id": "publisher.plugin",
  "name": "My Plugin",
  "version": "1.0.0",
  "publisher": "publisher",
  "schedulerDelegation": "LMILI_REQUIRED"
}
```

| Field | Required | Notes |
| --- | --- | --- |
| `id` | yes | `publisher.plugin` two-segment form (further `.addon` segments allowed), strictly lowercase, each segment `[a-z0-9][a-z0-9._-]*`, UTF-8 length ≤ 255 bytes |
| `name` / `version` / `publisher` | yes | Name, version (SemVer recommended), publisher ID |
| `type` | no | `plugin` (default) or `addon`; addons also need `parent` |
| `dependencies` | no | List of addon IDs this plugin needs |
| `schedulerDelegation` | no | Only legal value `LMILI_REQUIRED`; historical values all map to it |

Allowing unadapted plugins: set `misc.disable-check.disable-mili-compatibility-check = true` to skip the `lmili.json` admission check with a warning only (conflict detection still applies, at your own risk).

Example project: [lmili-api-dev/example/LMiliTestPlugin](lmili-api-dev/example/LMiliTestPlugin)

### Scheduler API

```java
// Capability check (the scheduler may be a Noop on non-standard boot paths; probe with this)
if (Mili.isSupported()) { /* ... */ }

// Global async / delayed
Mili.scheduler().runAsync(() -> { /* IO, blocking work */ });
CancellableTask handle = Mili.scheduler().runDelayedCancellable(this::doWork, 5, TimeUnit.SECONDS);
handle.cancel();

// Location / entity tasks, routed into their region
Mili.scheduler().runAt(location, ctx -> { /* runs in that location's region */ });
Mili.scheduler().forEntity(entity).run(ctx -> {
    Entity e = ctx.getEntity(); // throws EntityOrphanedException when the entity is gone
});

// Plugin-scoped scheduler (quota + metrics)
PluginScheduler ps = UnifiedSchedulerAPI.forCurrentPlugin();
```

Notes: plugins must not create their own threads; sync tasks default to a 5 ms timeout with nesting forbidden, and timeouts return `SyncTaskResult.Failure` instead of blocking the caller. The public scheduler is registered before any plugin is loaded, so both `load: STARTUP` and `load: POSTWORLD` plugins can submit tasks directly from `onEnable`.

Full guides: [Plugin Development Guide](docs/LMili核心插件开发指南.md) · [Unified Scheduler API](docs/UNIFIED_SCHEDULER_API.md) · [Plugin Identity System](docs/Plugin-Identity-System-zh.md)

## Configuration

A single TOML file, `lmili_config/lmili_config.toml`; module sources live in `lmili-server/src/main/java/fun/bm/mili/config/modules/` (seven categories: experiment / fixes / function / misc / nexus / optimizations / unsupported).

- The default configuration is the benchmark configuration: all modules and optimizations are enabled by default, except the region format defaults to `MCA` (`o_linear` is off by default; change `misc.region_format.format` to use it).
- `@ConfigInfo` declares value constraints; out-of-range values fall back to defaults with a WARN. `@HotReloadUnsupported` fields only change on disk during hot reload, not at runtime.
- First boot exports the full template `lmili_global_config.example.toml` with every key, its default, and comments.

| Key | Default | Notes |
| --- | --- | --- |
| `experiment.region_tick_pool.worker-count` | `0` = CPU cores − 1 (min 2, explicit values clamped the same way) | Parallel worker threads |
| `misc.region_format.format` | `MCA` | Region file format; `O_LINEAR` is the optional format |
| `misc.disable-check.disable-mili-compatibility-check` | `false` | When `true`, skips the `lmili.json` admission check with a warning only |

See [Configuration Format](docs/CONFIG_FORMAT.md).

## Commands

| Command | Purpose |
| --- | --- |
| `/pluginid list\|info\|conflicts\|observe\|enable\|disable\|tasks\|status <id>` | Plugin identity inspection and status transitions (alias `/pld`) |
| `/bar tps\|memory\|region` | TPS / memory / region bars |
| `/control status\|components\|throttle\|degrade\|restore\|rollback\|audit` | Runtime control (read `lmili.control.read`, write `lmili.control.write`) |
| `/lmiliconfig reload\|set\|reset\|open-gui\|submit\|clean` | Configuration management |
| `/tpsstability status\|enable\|disable\|reset` | TPS stabilizer |
| `/miperf`, `/portal`, `/nexusdiag` | Perf sampler / portal pairing / Nexus diagnostics |

## Nexus (optional)

Server–client channel: the Fabric client mod lives in [`nexus-client/`](nexus-client/), channel `lmili:nexus`, deny-by-default with bidirectional capability declaration. Plugin entry points: `Nexus.get()` / `NexusApi`. Docs: [docs/nexus/](docs/nexus/README.md)

## Layout

```
LMili/
├── lmili-api/          # Compile-time plugin API, published to Maven Central
├── lmili-server/       # Server core
│   ├── src/main/java/fun/bm/mili/   # Scheduling, identity, config, commands, nexus
│   └── minecraft-patches/ paper-patches/   # paperweight patches (generated tree not tracked)
├── lmili-api-dev/      # API examples
├── nexus-client/       # Fabric client mod (standalone Gradle project)
├── docs/               # Project documentation
└── gradle.properties   # Version, mcVersion, foliaRef
```

After editing generated-tree code, export patches with `./gradlew :lmili-server:rebuildAllServerPatches` before committing; wrap own changes in `// Mili start` / `// Mili end`. See the [Patch Maintenance Guide](docs/PATCH_MAINTENANCE_GUIDE.md).

## Documentation

| Document | Contents |
| --- | --- |
| [Project Introduction](docs/LMili项目介绍.md) | Positioning, module responsibilities, build coordinates |
| [Architecture Cheat-sheet WIKI](docs/WIKI.md) | Architecture cards, boot order, common pitfalls |
| [Plugin Development Guide](docs/LMili核心插件开发指南.md) | Build a native LMili plugin from scratch |
| [Unified Scheduler API](docs/UNIFIED_SCHEDULER_API.md) | Signatures, constraints, compatibility bridge |
| [Plugin Identity System](docs/Plugin-Identity-System-zh.md) | State machine, validation, conflicts |
| [Configuration Format](docs/CONFIG_FORMAT.md) | TOML, constraint annotations, self-healing |
| [Patch Maintenance Guide](docs/PATCH_MAINTENANCE_GUIDE.md) | Export workflow and upstream upgrades |
| [CHANGELOG](CHANGELOG.md) | Changelog |

## Licensing and attribution

Core code is GPL-3.0 (inherited from Folia / Paper, see [licenses/GPL.md](licenses/GPL.md)); contributors may choose MIT ([licenses/MIT.md](licenses/MIT.md)). The `lmili-api` published to Maven Central is LGPL-3.0. Contributions from upstream authors and communities (PaperMC, Folia, Leaves, Luminol) belong to their respective projects.
