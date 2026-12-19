# Litematica Printer 4th

[简体中文](README_zh.md)

[![GitHub release](https://img.shields.io/github/v/release/water2004/litematica-printer?include_prereleases)](https://github.com/water2004/litematica-printer/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-26.2-blue)](#download)
[![License](https://img.shields.io/badge/license-AGPL--3.0-green)](LICENSE.md)

> [!IMPORTANT]
> This is the fourth-revision fork of [BiliXWhite/litematica-printer](https://github.com/BiliXWhite/litematica-printer). This repository has its own releases, compatibility range, issue tracker, and documentation. Download this fork only from the [water2004/litematica-printer Releases page](https://github.com/water2004/litematica-printer/releases).

> [!NOTE]
> This source package is an improved build for Minecraft **26.2** (version `1.2.0-improved.1`): on top of upstream 1.2.0 it adds the **material table and material-grouped printing**, and it brings back the third-revision **mining mode** with the ghost-block bug fixed. Only the 26.2 adapter is included; see the top entry of [CHANGELOG.md](CHANGELOG.md).

Litematica Printer 4th is a client-side Fabric extension for [Litematica](https://modrinth.com/mod/litematica). It continuously discovers unfinished schematic positions and processes them through a bounded, multithreaded producer-consumer scheduler. Printing, mining, filling, spawn proofing, fluid removal, and bedrock breaking are independent modes.

## Star History

<a href="https://www.star-history.com/?repos=water2004%2Flitematica-printer&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=water2004/litematica-printer&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=water2004/litematica-printer&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=water2004/litematica-printer&type=date&legend=top-left" />
 </picture>
</a>

## Download

Download upstream releases matching your Minecraft version from [GitHub Releases](https://github.com/water2004/litematica-printer/releases). This improved build targets Minecraft **26.2** only: `dist/` in this package contains `litematica-printer-1.2.0-improved.1+26.2.jar` built from the same sources, and the jar can be rebuilt as described below.

The upstream project and this fork use the same mod id, `litematica-printer`, so do not install both at the same time.

Back up important worlds and inventories before using automated placement or breaking features.

## Requirements

Install these client-side dependencies for the same Minecraft version:

- [Fabric Loader](https://fabricmc.net/use/installer/)
- [Fabric API](https://modrinth.com/mod/fabric-api)
- [MaLiLib](https://modrinth.com/mod/malilib)
- [Litematica](https://modrinth.com/mod/litematica)

The tested baseline is MaLiLib `0.29.2` with Litematica `0.28.3` on Minecraft 26.2. Compatible newer Litematica releases may also work.

## Optional integrations

The base placement, filling, and fluid-removal features do not require the integrations below.

| Integration | What it enables |
| --- | --- |
| [ChainVeinFabric](https://github.com/water2004/ChainVeinFabric) | Break wrong or extra blocks and perform ice-to-water jobs. A client installation is enough for basic breaking; server-only ChainVein features require server support. |
| [Quick Shulker](https://github.com/water2004/quickshulker) | Retrieve required materials from carried shulker boxes. The direct screen-independent protocol is used when supported; the legacy screen path remains isolated for compatible older releases. Use matching Quick Shulker client and server versions. |
| AxShulkers or TakeItOut | Alternative server-backed shulker material sources selectable in the printer settings. |
| [Servux](https://modrinth.com/mod/servux) | Litematica Easy Place protocol support and optional server-authoritative held-item confirmation. |
| [Fabric-Bedrock-Miner](https://modrinth.com/mod/fabric-bedrock-miner) (`bedrock-miner`), [Bedrock Miner](https://modrinth.com/mod/next-fabric-bedrock-miner) by bunnyi116 (`bedrockminer`), or [BlockMiner](https://github.com/z7087/blockminer) (`blockminer`) | Executes jobs produced by the bedrock-breaking mode. Use a build matching your Minecraft version; this improved build does not change these integrations. |

All integrations are capability-detected. Features that depend on a missing integration stay disabled or are skipped; normal printing remains available.

## What changed in the fourth revision

### Material table and material-grouped printing (improved build)

A print run often carries only a few of the block types in the schematic, while the work range (for example 32 blocks with an extended interaction reach) also covers many positions whose material is not carried. The old consumer queued those positions and only moved on after checking each one as unavailable, so printing stalled for seconds and the missing-material HUD changed every few seconds. The improved build:

- Has every search round, on the client worker threads, tally all pending positions within the interaction reach by block type, compare the result with the **inventory and shulker box contents**, and produce two tables: carried and missing.
- Shows the tables in the HUD as "Missing / Carried" sections with icons, names and counts, most demanded first.
- With **Print carried materials only** enabled, positions whose material is not carried never enter the job pool. Jobs are bucketed by block type, and the consumer drains one block type completely before starting the next.
- Rebuilds the tables on an interval chosen from the **effective interaction distance** (not the configured work range; with a work range of `0` that is the server-granted reach): every 6 ticks (0.3 s) below 10 blocks, every 20 ticks (1 s) at 10 blocks or more. A round starts immediately when the previous jobs are consumed or the carried item types change, so the table keeps up while walking with the printer on.
- Does not give up on unprinted positions: once the material is carried, the next round includes them again. Disabling **Print carried materials only** restores the old per-position behaviour.
- The table is drawn by Litematica's info HUD (position follows Litematica's HUD alignment setting) and needs Litematica's rendering toggle to be on. The upstream bug that removed the missing-material HUD after leaving a world is fixed: the renderer is registered again on every world load.

### Mining mode (restored in the improved build)

The general mining mode of the third revision was removed from the fourth revision. It is reimplemented here on the fourth-revision scheduler, and the third revision's ghost blocks (client shows the block mined while the server still has it) are fixed:

- **Scope and filters:** non-fluid blocks within the interaction reach inside the active Litematica area selection. A whitelist / blacklist (pinyin matching supported) restricts blocks; unbreakable blocks such as bedrock are skipped by default.
- **Batched mining:** jobs are bucketed by the tool they need (pickaxe / axe / shovel / hoe / hand); blocks needing the same tool are mined back to back. With **Fastest tool** enabled the printer switches to the carried tool with the highest destroy speed for the block.
- **No ghost blocks:** every break runs inside vanilla's block state prediction, so a break the server did not confirm is restored by the client within one network round trip. No right-click refresh or re-entering the world is needed.
- **Back-off on rejection:** when the server repeatedly rejects the same block (reach, spawn protection, anti-cheat), the retry cooldown escalates instead of retrying every tick.
- **Settings:** mining toggle (hotkey), selection scope, blocks per tick, interval, retry cooldown, fastest tool, instant break, progress threshold, skip unbreakable blocks, whitelist / blacklist.

### Continuous producer-consumer scheduling

- A producer continuously scans immutable world and schematic snapshots instead of alternating between a full search and a print pass.
- Search work is divided into small tasks and processed by a configurable worker pool without reading the live world from worker threads.
- A bounded job pool groups placement, state-adjustment, use, and breaking jobs by transaction kind.
- The consumer traverses job buckets fairly and batches compatible jobs, reducing item switching and preventing one skipped position from blocking unrelated work.
- Processed, failed, skipped, stale, and unavailable-material jobs are all consumed. If a position still needs work, a later producer scan discovers it again.
- Consumer actions validate the live world before execution, so an old snapshot cannot force an obsolete action.

### Lower scanning overhead

- Work-range shapes and schematic/selection workspaces are compiled into reusable spatial masks.
- GUI statistics and printer discovery reuse compatible search plans and shared snapshot pages.
- Search cursors read packed page data directly and create `BlockPos` objects only for positions that become jobs.
- The HUD publishes completed statistics rather than displaying a producer's partial in-flight pass.

In a fresh Minecraft 26.2 A/B benchmark using the same 531,441-position fixture, four search threads, two warm-up rounds, and seven measured rounds, median complete GUI + printer scan time fell from `457.45 ms` in 1.0.0 to `45.59 ms` in 1.1.0—about `10.0x` faster on the development system. See the [1.1.0 release notes](https://github.com/water2004/litematica-printer/releases/tag/v1.1.0) for methodology, correctness checks, and caveats.

### Predictable item and action handling

- Every inventory or hotbar item change waits for its configured confirmation path before printing continues.
- Remote shulker retrieval has explicit waiting states instead of allowing the consumer to race ahead of material arrival.
- Same-kind jobs can be processed in one tick up to the configured placement or breaking limits.
- Disabling the global work switch pauses work without clearing producer or consumer state.
- Cycling modes changes the selected mode but never turns on the global work switch automatically.

## Features

### Work modes

- **Print:** place missing blocks, adjust supported block states, and optionally break wrong or extra blocks.
- **Mine:** break reachable blocks inside the active Litematica area selection, with whitelist / blacklist filters, automatic fastest-tool selection, and batching by required tool (see "Mining mode" above).
- **Fill:** fill the active Litematica selection using configurable block and direction filters.
- **Spawn proofing:** use Filling's material-list / held-item selection to cover full top faces of supports inside the area selection. Covering blocks may extend one block above it. No schematic is needed; solid blocks and fluids are skipped, while replaceable vegetation can be replaced. Choose a spawn-proof material such as bottom slabs or rails.
- **Fluid removal:** remove configured still or flowing fluids inside the active Litematica area selection.
- **Bedrock breaking:** discover bedrock jobs and submit them to a supported bedrock-mining mod.

Fill, spawn proofing, and fluid removal use an area-selection scope control, separate from schematic printing: the entire selection, below the player, or above the player. Work radius and Litematica's global render-layer range always apply; none of these modes requires a loaded schematic.

The built-in remote warehouse was removed. The general mining mode is restored in this improved build; see [Mining mode](#mining-mode-restored-in-the-improved-build).

### Special print actions

Existing block-operation behavior remains available, including:

- place a log and then strip it when stripped logs are required;
- place ice and break it to produce water;
- direct water placement and waterlogged-block handling;
- directional and state-sensitive placement for observers, pistons, stairs, doors, trapdoors, signs, heads, banners, redstone components, and other supported blocks;
- note-block tuning, safe observer placement, coral replacement, crop bonemealing, and composter filling;
- configurable skip and replace lists;
- normal interaction placement and the alternate packet placement path.

### Feedback and controls

Safe observer placement uses construction dependencies: observed inputs (including observer
chains and falling-block supports) precede observers, and observers pointing their outputs
directly at a piston precede that piston. Connections caused by the candidate itself are
not prerequisites. The consumer checks live blocks; rejected jobs are consumed and can be
rediscovered later, without holding up other work. Cycles, unavailable dependency data and
over-budget checks are skipped, never force-placed after a timeout. The debug consumer panel
shows the reason and dependency position. This is conservative construction ordering, not
a simulation or a guarantee of safety for arbitrary redstone machines.

- Stable completion progress and the material table HUD ("Missing / Carried" sections).
- Current consumer activity, wait reason, job position, and job-pool length.
- Producer scan progress for the current round.
- Configurable placement highlights for place, adjust, break, and failed actions.
- Work-range shape, traversal order, axis direction, search-thread count, and per-tick action limits.
- Litematica visible-layer filtering is respected by both discovery and execution.

## Getting started

1. Install the correct printer jar and required dependencies.
2. Load and place a schematic with Litematica.
3. Press `Z`, then `Y` by default to open the printer settings.
4. Enable the **Print** module, or another work mode you want to use.
5. Move within interaction range of the target blocks.
6. Press `Caps Lock` to enable the global **Work Switch**.

Both the global Work Switch and a specific work-mode switch must be enabled. The default work range of `0` automatically uses the available interaction distance.

Mining needs no schematic: make a Litematica area selection, enable the **Mine** module, then turn on the global Work Switch. Use the whitelist / blacklist to control which blocks are mined.

## Important settings

- **Blocks per tick / work interval:** controls throughput. Servers with rate limits or anti-cheat may require lower values or a longer interval.
- **Print carried materials only:** prints only blocks whose material is in the inventory or in shulker boxes, one block type at a time; enabled by default. Positions without material are listed as missing and included automatically once the material is carried.
- **Material table interval (near / far):** the "near" interval applies below an effective interaction distance of 10 blocks, the "far" interval otherwise; 6 and 20 ticks by default. `0` removes throttling (a new round starts whenever the previous one is consumed) at a higher CPU cost.
- **Place in air:** allows placement without an existing adjacent support block where the server accepts it.
- **Packet placement:** uses the alternate packet-sending placement path. It does not override server validation or network loss.
- **Servux held-item confirmation:** waits for the server-authoritative main-hand item after a switch. If enabled without a compatible Servux server, the printer intentionally pauses and reports that wait state.
- **Break wrong/extra blocks:** requires ChainVeinFabric. Without it, destructive print jobs are not enabled.
- **Quick Shulker source:** select Quick Shulker, AxShulkers, or TakeItOut to match the environment actually installed.

## Troubleshooting

### The printer is not doing anything

Check that:

- the jar matches the exact Minecraft version;
- Fabric API, MaLiLib, and Litematica are loaded;
- a schematic is placed and its relevant layer is visible;
- both the chosen mode and the global Work Switch are enabled;
- the player is within the configured work range;
- the required item is available and the HUD is not reporting a hand or shulker wait;
- server anti-cheat or placement limits are not rejecting the configured speed.

### A material I carry is listed as missing

The table counts the inventory plus the contents of shulker boxes reached through the enabled shulker source; enable **Quick Shulker** usage and select an available source to have box contents counted. The table is rebuilt once per interval and updates in the round after an inventory change.

### Mined blocks come back, or never break

The server did not confirm the break (interaction reach, spawn protection, anti-cheat, or permissions). The improved build leaves no ghost block: the client restores the block by itself and the printer retries after a cooldown that escalates. Check the interaction reach and the server rules.

### Breaking jobs never run

Wrong-block, extra-block, and ice-breaking jobs require ChainVeinFabric. Bedrock jobs additionally require one of the supported bedrock-mining mods.

### The HUD says it is waiting for Servux

Server-authoritative held-item confirmation was enabled, but the current server did not expose a compatible Servux channel. Install/configure Servux on the server or disable that confirmation option.

### Quick Shulker retrieval is waiting or unavailable

Confirm that the selected shulker source matches the installed integration. For the direct Quick Shulker protocol, keep the client and server on the same compatible release. The HUD wait state identifies whether the printer is waiting for a container operation or an item switch.

For reproducible bugs, open an issue in [this repository](https://github.com/water2004/litematica-printer/issues) and attach both client and server logs, Minecraft/mod versions, relevant settings, and a minimal schematic when possible.

## Building from source

The project requires JDK 25 and includes the Gradle wrapper.

This source package already contains only the 26.2 adapter and needs JDK 25 and Gradle 9.8.2 (see `gradle/wrapper/gradle-wrapper.properties`):

```bash
gradle build
```

The jar is written to `versions/26.2/build/libs/litematica-printer-1.2.0-improved.1+26.2.jar`. The first build downloads Minecraft, the dependency mods and Loom; `libs/` already contains the ChainVeinFabric and Quick Shulker jars needed to compile, so a failed download does not block the build.

Minecraft-independent scheduling code lives in `core/`; `versions/26.2/` is the Minecraft 26.2 adapter. Adapters for other game versions are not part of this package.

## Code organization

The architecture remains a Minecraft-independent core plus explicit adapters per game version; there is no generated common source or mapping wrapper.

| Location within each version's Java sources | Responsibility |
| --- | --- |
| `handler/search/` | Scan geometry, immutable snapshot pages, worker rounds, and opt-in scan profiling. |
| `handler/Module` and `ModuleDiagnostics` | Consumer scheduling and separate HUD reporting state. |
| `handler/handlers/` | Work modes. Fill and SpawnProofing share material execution through `MaterialPlacementModule`, not inheritance from one mode to another. |
| `printer/placement/` | Classify blocks and build missing-block, state-adjustment, or replacement actions. Safety checks stay separate. |
| `printer/inventory/` | Material acquisition and hand-confirmation policy; `utils/InventoryUtils` retains low-level inventory operations. |
| `interfaces/compat/` | Optional-mod boundaries, including encapsulated direct/legacy shulker paths. |

Workers read captured snapshots, never live Minecraft worlds. Consumers revalidate jobs against the current world before acting. Skipped or stale jobs are consumed; later scans rediscover unfinished work. HUD state does not drive scheduling.

Run `./gradlew :core:test` for pure-core tests. Client GameTests are opt-in, for example:

```bash
gradle :26.2:runClientGameTest -PprinterGameTest=true -PprinterGameTestChainVein=false
```

Use `direct` or `legacy` instead of `none` to exercise shulker integration with the release dependencies in that version's `gradle.properties`. The GameTest READMEs document opt-in stress diagnostics and known failure observations; these are not automatically promoted to passing regression expectations.

## License

This project is distributed under the [GNU Affero General Public License v3.0](LICENSE.md).
