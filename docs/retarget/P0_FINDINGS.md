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

Also noted: `terrain.fsh` does nearest-with-RGSS supersampled texel sampling
and imports `chunksection.glsl` - the shading model magma imitates in P7 is
richer than a plain texelFetch; read these three shaders when re-deriving
`shade.c`.

## Pending (require decompile or runClient)

| # | SPIKE | Blocked on |
|---|-------|-----------|
| P-1 | `Mth` sin table unchanged | genSources decompile (running) |
| P-2 | `fogColor1` CPU-side analogue in `FogRenderer`; tape header field fate | decompile |
| P-3 | 1.21.6 `RenderPipeline`/`GpuDevice` rewrite - where the frame-capture mixin hooks | decompile + one capture mixin on runClient |
| P-4 | `NoiseChunk` cell-visit order / cache-op semantics | decompile (early P4 golden) |
| P-5 | Decompiled file count for the bootstrap assertion | genSources output |
| P-6 | Exact 1.21.11 light-engine class set | decompile |
| P-7 | Two-run bit-identical screenshots on llvmpipe (the stop/reassess gate) | runClient under Xvfb with flicker pin |
| P-8 | `ExplosionDamageCalculator` / block-interaction mode | decompile |
| P-9 | Parchment build for 1.21.11 | check maven.parchmentmc.org; oracle currently builds mojmap-only, parchment is a P1 nicety |

## Toolchain facts

- Gradle 9.5.0 + fabric-loom 1.17.17 + loader 0.19.3, mojmap via
  `loom.officialMojangMappings()`, JDK 21 toolchain (foojay auto-provision).
  Project scaffold: `java/oracle/`.
- Reports command pinned for `docs/BOOTSTRAP.md`:
  `java -DbundlerMainClass=net.minecraft.data.Main -jar server-1.21.11.jar --reports --output build/reports`
