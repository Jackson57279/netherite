# P0 findings - 1.21.11 reconnaissance

Resolves the `SPIKE` tags in `docs/MIGRATION.md` by observation against the
real 1.21.11 artifacts. Every resolved item cites what was actually inspected.
Status: IN PROGRESS - decompile-dependent and runClient-dependent items are
marked PENDING.

Environment note: this pass ran on a Fedora box (Linux 7.1.5-200.fc44), not
anvil. Only JDK 25 (25.0.3) is installed locally; the plan pins JDK 21 and the
oracle build enforces a 21 toolchain (`java/oracle/build.gradle.kts`) - Mojang's
own `javaVersion` for 1.21.11 is `majorVersion: 21` (version json
`59a02cca...`). Mesa here is 26.1.5; llvmpipe advertises **GL 4.6 core**
(`LIBGL_ALWAYS_SOFTWARE=1 glxinfo -B`), comfortably past the 3.2 requirement.

## Resolved

| # | SPIKE | Answer | Evidence |
|---|-------|--------|----------|
| 1 | 1.21.11 exists / obtainable | YES, release 2025-12-09; server jar sha1 `64bb6d76...`, client `ba2df812...` | piston-meta version_manifest_v2, package json `59a02cca...` |
| 2 | Blockstate count fits u16 | YES: **1,166 blocks, 29,671 states** (< 65,536, 2.2x headroom) | `--reports` output `reports/blocks.json`, counted |
| 3 | Data reports command works | YES: `java -DbundlerMainClass=net.minecraft.data.Main -jar server-1.21.11.jar --reports --output <dir>` emits `blocks.json`, `registries.json` (95 registries; 1,505 items, 157 entity types), `items.json` (full per-item default component map), `commands.json`, `packets.json`, `datapack.json`, and a `biome_parameters/minecraft/` dump (climate parameter lists - feeds the P2 generator directly) | ran it, ~2 s |
| 4 | Fabric loader availability for 1.21.11 | YES: stable intermediary published; loader 0.19.3 current (251 loader entries) | meta.fabricmc.net `/v2/versions/{loader,intermediary}/1.21.11` |
| 5 | fabric-loom current | 1.17.17 (Gradle 9.5 compatible) | maven.fabricmc.net listing |
| 6 | Recipe json schema (1.21.2+ rework) | CONFIRMED reworked: ingredients are plain strings with `#` tag refs (`"#minecraft:oak_logs"`), `result` is `{id, count}` (components would ride alongside), dirs are singular `data/minecraft/recipe/` | `recipe/oak_planks.json`, `recipe/crafting_table.json` in server jar |
| 7 | Loot location + schema | `data/minecraft/loot_table/` (singular); `random_sequence` per table (e.g. `minecraft:blocks/stone`), number providers (`minecraft:uniform`), condition/predicate trees | `loot_table/blocks/stone.json`, `chests/simple_dungeon.json` |
| 8 | Item components | CONFIRMED: `minecraft:tool` is `{rules}`; `max_damage` per item (wooden pick 59); shield uses **`minecraft:blocks_attacks`**; per-item defaults all enumerable from the `items.json` report | `reports/items.json` |
| 9 | Atlas sprite sources | CONFIRMED: `assets/minecraft/atlases/*.json` - 16 atlases incl. `blocks.json` (type `directory` prefix `block/` + `single` entries), `items.json`, plus a new `celestials.json` (sun/moon are atlas sprites now - affects `build_sky_atlas.py`) | client jar |
| 10 | Item model definitions (1.21.4+) | CONFIRMED: `assets/minecraft/items/*.json`, 1,505 files, `{"model": {"type": "minecraft:model", ...}}` dispatch schema | client jar, `items/wooden_pickaxe.json` |
| 11 | GUI sprites | CONFIRMED: `textures/gui/sprites/**`, 487 files, `.png.mcmeta` present (9-slice/tiling) | client jar listing |
| 12 | Fonts | `assets/minecraft/font/default.json` present as expected | client jar |
| 13 | Fog model | `fogColor1`-style smoother is GONE from the shader side: fog is a **std140 uniform block** (`FogColor`, environmental start/end, render-distance start/end, sky/clouds end) with linear spherical+cylindrical mix in `include/fog.glsl`; `apply_fog` is a plain lerp. Whether a CPU-side color smoother survives in `FogRenderer` is PENDING (decompile), but the in-shader curve is now trivially readable for `magma/core/shade.c` | client jar `shaders/include/fog.glsl`, `shaders/core/terrain.fsh` |
| 14 | Worldgen data layout | CONFIRMED: `data/minecraft/worldgen/{density_function (35 files), noise, noise_settings, biome, configured_feature, placed_feature, structure, structure_set, template_pool, multi_noise_biome_source_parameter_list, ...}`; `noise_settings/overworld.json` has the full `noise_router` (15 slots incl. `final_density`, aquifer/vein slots), `surface_rule`, `legacy_random_source: false` (=> xoroshiro), `aquifers_enabled`, `ore_veins_enabled` | server jar |
| 15 | Dimension heights | Overworld `min_y: -64, height: 384` from `dimension_type/overworld.json`, data-driven as planned | server jar |
| 16 | Overworld biome scheme | six-parameter climate; full parameter list dumped by `--reports` into `biome_parameters/` - the P2 generator does not need to parse `multi_noise_biome_source_parameter_list` by hand | reports output |
| 17 | Parchment for 1.21.11 | YES: `org.parchmentmc.data:parchment-1.21.11`, release `2025.12.20` (add in P1; oracle builds mojmap-only for now) | maven.parchmentmc.org metadata |

Also noted: `terrain.fsh` does nearest-with-RGSS supersampled texel sampling
and imports `chunksection.glsl` - the shading model magma imitates in P7 is
richer than a plain texelFetch; read these three shaders when re-deriving
`shade.c`.

## Resolved from the decompile (genSources, 3m19s, BUILD SUCCESSFUL)

Sources jar: loom-cache `minecraft-merged-3cd55d26b7-1.21.11-...-sources.jar`,
extracted locally to `java/oracle-src-1.21/` (gitignored, Mojang-derived).

| # | SPIKE | Answer | Evidence |
|---|-------|--------|----------|
| 18 | Decompiled file count | **6,622** .java files (`net/minecraft/**` + `com/mojang/**`) - bootstrap assertion becomes `>=6600` | genSources output + find count |
| 19 | `Mth` sin table | Same 65,536-entry table, same scale `10430.378350470453` - BUT `sin`/`cos` now take **double** and index via `(long)(d * SCALE) & 65535L` (1.11 was float mul + int cast). `MixinMathHelper`'s successor must pin the new signature; C `mc_math.h` sin path needs the double-input audit | `util/Mth.java:30-51` |
| 20 | `fogColor1` analogue | **GONE.** `client/renderer/fog/` is `FogRenderer` (181 lines, pure per-frame lerps) + stateless per-environment classes (`AtmosphericFogEnvironment`, `WaterFogEnvironment`, ...); no temporal smoother, no persisted color state anywhere in the package. The t=0 fog-seed hack, `MAGMA_FOG_C1_INIT`, and the tape `fog_color1` header field all die with schema 2 | `client/renderer/fog/**` grep for smooth/previous/lastUpdate: zero hits |
| 21 | 1.21.6 render rewrite present | YES: `com/mojang/blaze3d/{buffers,opengl,framegraph,pipeline}` - `GpuDevice`/`RenderPipeline` world. Frame capture stays easy: `client/Screenshot.grab(File, RenderTarget, ...)` -> `NativeImage` readback survives as the hook point | `blaze3d/` tree, `client/Screenshot.java:27-32` |
| 22 | `NoiseChunk` shape | As planned: `interpolators` list, `FlatCache`/`Cache2D`/`CacheOnce`/`CellCache` inner classes, `cellWidth`/`cellHeight` from noise settings, `interpolationCounter` sequencing cell visits. The P4 golden targets exactly this class; `overworld.json` has `legacy_random_source: false` => xoroshiro for overworld noise | `levelgen/NoiseChunk.java` |
| 23 | Light engine class set | `world/level/lighting/`: `LevelLightEngine` over `LightEngine`/`BlockLightEngine`/`SkyLightEngine`, `LayerLightSectionStorage` + `DataLayer` maps, `ChunkSkyLightSources`, `DynamicGraphMinFixedPoint`, `LeveledPriorityQueue` - matches the plan's queue-based increase/decrease model | dir listing |
| 24 | Explosion API | `ExplosionDamageCalculator` + `ServerExplosion` (server-side explosion split) confirmed; constants for `combat_math.h`/`explosion.h` re-derive from these | `world/level/` listing |

| 25 | Torch-flicker pin target | Survives: `client/renderer/LightTexture.java:79` accumulates `(rand.nextFloat()-rand.nextFloat())*rand.nextFloat()*rand.nextFloat()*0.1` per tick - but from an instance `RandomSource` field (line 54), not `Math.random()`. `MixinPinTorchFlicker`'s successor pins the field or the tick method; strictly easier than 1.11 | `LightTexture.java:54,79` |

## runClient smoke test - PASSED (partial P-7)

`gradle runClient` with `LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe` and
**no GL version override** boots 1.21.11 + Fabric Loader 0.19.3 to the title
screen on this box (DISPLAY :0, Mesa 26.1.5 llvmpipe): all 16 atlases created,
sound engine started, `[netherite-oracle] loaded` printed from the Bootstrap
entrypoint, mixin subsystem at JAVA_21. Killed deliberately after boot (the
gradle "BUILD FAILED" in the log is the kill, not a launch failure).

## Pending (the remaining P0 accept item)

| # | SPIKE | Blocked on |
|---|-------|-----------|
| P-7b | Two-run bit-identical screenshots at tick 100 in a generated world (the stop/reassess gate) | needs the flicker pin ported (item 25 - `LightTexture`), scripted world creation, and Xvfb (not installed on this box; use anvil's `:1` stack or install Xvfb). The context-creation half of the risk is retired by the smoke test above |

## Toolchain facts

- Gradle 9.5.0 + fabric-loom 1.17.17 + loader 0.19.3, mojmap via
  `loom.officialMojangMappings()`, JDK 21 toolchain (foojay auto-provision).
  Project scaffold: `java/oracle/`.
- Reports command pinned for `docs/BOOTSTRAP.md`:
  `java -DbundlerMainClass=net.minecraft.data.Main -jar server-1.21.11.jar --reports --output build/reports`
