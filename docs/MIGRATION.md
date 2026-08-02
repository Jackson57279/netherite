# netherite: retarget 1.11.2 -> 1.21.11

`[decided 2026-08-01]` Full retarget. 1.11.2 support is dropped; no dual-version
abstraction. Oracle becomes vanilla 1.21.11 + Fabric on JDK 21. Fidelity bar is
unchanged: bit-verified sim goldens plus pixel gates.

Written against HEAD `b60f566`. Every claim about "what the codebase encodes"
names the file that encodes it. Items tagged `SPIKE` are asserted from general
1.21.x knowledge and MUST be confirmed against the actual 1.21.11 jar in P0
before code is written against them.

## Context

netherite is a from-scratch C/CUDA reimplementation of Minecraft 1.11.2 (`magma`
= playable tier, `blaze` = reference tick + batched CUDA RL env), bit-verified
against a Forge 13.20.1.2588 + Malmo oracle on JDK 8 (`java/Minecraft`). The
user wants the product to target a current Minecraft, 1.21.11.

This is not a version bump. 1.11.2 predates the flattening (1.13), item
components (1.20.5), noise-router worldgen (1.18), the sectioned light engine
(1.14), the GL 3.2 core profile (1.17), and the sprite-atlas GUI (1.19.3). The
oracle toolchain itself is dead: ForgeGradle 2 does not exist for 1.21, Malmo
was never ported past 1.11, and JDK 8 cannot run the game. Two authoritative
scope files currently declare other versions cut (`docs/SCOPE.md` "Versions
other than 1.11.2", `docs/GATES.md` "Any Minecraft version other than 1.11.2");
both must be amended in the same commit that adopts this plan, per SCOPE.md's
own maintenance rule.

Intended outcome: the same product and the same four ship gates, on 1.21.11.

## 0. Executive shape

Three classes of work with very different costs:

| Class | What it is | Representative files | Cost |
|-------|-----------|---------------------|------|
| A - mechanical rename | Same algorithm, new mojmap names, new constants | `physics_collision_*.h`, `combat_math.h`, `path_finder.h`, `pathfinding12.h`, `explosion.h`, `mc_math.h`, `projectile_motion.h` | low |
| B - representation change | Algorithm survives, data model underneath is different | `mc_blocks.h`, `mc_world.h`, `pal_chunk.h`, `items_core.h`, `inventory_stack_rules.h`, `magma/game/block_registry.h`, all of `magma/world/` | high, touches everything |
| C - subsystem deleted and replaced | The 1.11 subsystem does not exist in 1.21 | `genlayer_biomes.h`, `chunk_provider*.h`, `terrain_shape.h`, `overworld_full*.h`, `structures*.h`, `populate*.h`, `crafting_recipes*.h`, `loot_table.h` | highest |

Class B is the schedule risk, not class C. Class C is bounded rewrites of named
units that each carry their own golden. Class B is the packed
`u16 = (id<<4)|meta` assumption, which is load-bearing in `blaze/core/pal_chunk.h`,
`blaze/core/mc_world.h`, `magma/game/block_registry.h` (`gm_pack_state`), every
`PB_*`/`CB_*` model key table, the mesher, and the RL observation vocabulary
(`blaze/core/obs_camera.h` - and therefore every trained net and every curriculum
snapshot under `blaze/env/`).

Two decisions carry the most leverage:

1. **The block-state model is generated, not hand-written.** `mc_blocks.h`'s
   hand-maintained `BLK_*` enum is the wrong shape for 1.21 (no numeric ids;
   ~28k interned states) and must not be recreated by hand. Generate from the
   server jar's own data reports plus a mod-side registry dump.
2. **Tables become data; interpreters stay hand-ported kernels.** Recipes, loot,
   worldgen, tags, biome effects are json in 1.21. The bitwise-gated C kernel is
   the interpreter; the table is generated and gated by round-trip hash against
   the live game. This keeps the "goldens come from real MC only" rule in
   `AGENTS.md` intact without hand-transcribing thousands of rows.

One thing gets strictly simpler: 1.11's shared-provider `Random` reseed cascade
during nested `provideChunk` - modelled by the `MC_JR_WATCH_*` machinery in
`blaze/core/mc_rng.h` and the open "Nether populate is not seed-derivable" item
in `docs/SCOPE.md` - is deleted by the upgrade. 1.21 decoration RNG is
positional and per-feature.

## 1. Delta inventory by subsystem

### 1.1 Block identity and state (flattening, 1.13)

1.11.2: numeric id 0..255 + 4-bit meta (`Block.getIdFromBlock`). 1.21.11: no
numeric ids; `BlockState` is interned from a per-block property cartesian
product; the palette/network id is the index in `Block.BLOCK_STATE_REGISTRY`,
derived from registry insertion order and property permutation order.

Encoded here: `blaze/core/mc_blocks.h` (enum comment: "ids are reserved by
vanilla numbering - never renumber") - **deleted**; `blaze/core/mc_world.h:18-24`
packed state u16; `blaze/core/pal_chunk.h` ("append-only u8 -> u16 (id<<4|meta)",
`PAL_NSTATES 256` sized from a census of 27 distinct states/chunk - invalid at
1.21 given waterlogging, stairs/slabs/walls facing+shape+waterlogged, leaves
distance+persistent); `magma/game/block_registry.h` `gm_pack_state`;
`blaze/core/block_props_table.h`, `biome_props_full.h` keyed by numeric id.

Replacement: generated `blaze/core/mc_states.h` + `mc_state_props.h` - global
state-id table, per-state property tuples, props row (hardness, light emission,
opacity, flags, collision shape id). u16 still fits (~28k states) `SPIKE`. The
`PB_*`/`CB_*` model-key aliasing problem in `block_registry.h` dissolves: one
global state-id space.

### 1.2 World height and chunk format

1.11.2: y in [0,256), 16 sections, one biome byte per column. 1.21.11: overworld
y in [-64,320) from the `dimension_type` json (data-driven per dimension);
sections are `PalettedContainer` for blocks plus a separate 4x4x4-resolution
`PalettedContainer` for biomes; heightmaps are `Heightmap.Types`.

Encoded here: `blaze/core/mc_world.h:18` `MC_CY 256`, `MC_SEC 16`, the
"y in [0,256)" linear-index contract; `magma/world/world.h`;
`blaze/core/pal_chunk.h` `PAL_NSEC_SLOTS 8` (sized for the Nether's 0-128 fill).

This is a signed-y refactor of every accessor and loop bound in `blaze/core/*`
and `magma/world/*`. Do it once, early, mechanically, with `mc_get`/`mc_set`
signatures unchanged - `blaze/SPEC.md` already promises the layout swaps behind
those accessors.

### 1.3 Items: components replace damage+NBT metadata (1.20.5)

1.11.2: `ItemStack(item, count, metadata)`, damage is metadata, recipe wildcard
meta `32767`. 1.21.11: `ItemStack(Holder<Item>, count, DataComponentPatch)`;
damage is `minecraft:damage`, durability `minecraft:max_damage`, tools are a
rule-based `minecraft:tool` component (not a material enum), attributes are
`minecraft:attribute_modifiers`, enchantments `minecraft:enchantments`.
Metadata variants (wool colours, log types, dyes) are separate items since 1.13.

Encoded here: `blaze/core/crafting_recipes_full.h` (`CRStack {item,count,meta}`,
`CRF_WILDCARD 32767`, `crf_checkMatch` comparing meta); `items_core.h`,
`items_tools_armor.h`, `inventory_stack_rules.h`, `container_click.h`.

Replacement: `CRStack` becomes `{item_id, count, comp_patch_ref}` where the
patch ref indexes a small interned table (product scope only ever needs damage
and count). Recipe ingredients become `{tag_or_item, is_tag}` against a
generated tag table. `blaze/core/enchant_table.h` is **deleted** - enchanting is
already cut in `docs/SCOPE.md`; do not rebuild it as datapack-driven for free.

### 1.4 Recipes, loot, tags: data instead of code

1.11.2: `CraftingManager` registers in Java in a fixed order that
`crafting_recipes_full.h` replicates ("vanilla registration order, 95 recipes").
1.21.11: `data/minecraft/recipe/*.json` loaded by a reloadable server registry;
order is `ResourceLocation` sort; ingredients reference tags. 1.21.2+ reworked
the recipe json (ingredients as item lists, `result` carrying components, a
separate `recipe_display`) `SPIKE`. Loot moved to `data/minecraft/loot_table/`
`SPIKE` with number providers and `random_sequence` seeding.

Encoded here: `crafting_recipes.h`, `crafting_recipes_full.h`,
`smelting_recipes.h`, `loot_table.h`, `stronghold_loot.h` and their goldens.

The matcher (shaped 3x3 with mirror + offset scan) and the loot-pool roller
survive as kernels. The tables are generated (class G3, section 3.4).

### 1.5 Worldgen: GenLayer and ChunkProviderOverworld are gone

The largest deletion in the repo.

1.11.2: `GenLayer` stack -> biome ids; `ChunkProviderOverworld.provideChunk` =
biome-blended heightmap + 3D density + `replaceBiomeBlocks` + `MapGenCaves`/
`MapGenRavine`; `populate()` decorates with a chunk-seeded `java.util.Random`.

1.21.11: `MultiNoiseBiomeSource` over six climate parameters (temperature,
humidity, continentalness, erosion, depth, weirdness) against a
`Climate.ParameterList` RTree; terrain is `NoiseBasedChunkGenerator` running a
`NoiseRouter` of `DensityFunction`s from `data/minecraft/worldgen/density_function/**`
and `noise_settings/overworld.json`; surface is `SurfaceRules` from the same
settings; caves are noise caves (cheese/spaghetti/pillar/noodle) inside the
density graph plus `Aquifer` and `OreVeinifier`; decoration is
`PlacedFeature` + `ConfiguredFeature` json per `GenerationStep.Decoration` with
per-feature MD5-derived RNG.

Deleted: `genlayer_biomes.h` + `blaze/cpu/genlayer_biomes.c` + its golden;
`terrain_shape.h`, `chunk_provider{,_nether,_end}.h`, `overworld_full.h`,
`overworld_full_live.h`, `overworld_region.h`; all seven `populate*.h` and
`magma/world/populate_mc.c`; the `MC_JR_WATCH_*` cascade machinery in
`mc_rng.h`; `structures.h`, `structures_placement.h`, `map_gen_fortress.h`,
`map_gen_mineshaft.h`, `map_gen_stronghold.h`, `wg_fossils_data.h`.

Replacement: `blaze/core/density_fn.h` (DAG interpreter for the density-function
op set: noise, shifted_noise, spline, clamp, y_clamped_gradient, blend_*,
min/max/mul/add, cache ops), `noise_chunk.h`, `surface_rules.h`,
`placed_feature.h`, `structure_set.h`, plus generated `wg_*_data.h`.

Design note that decides P4: the cache ops (`cache_2d`, `cache_once`,
`flat_cache`, `interpolated`, `cell_cache`) are **not** semantically neutral -
`interpolated` is the cell-corner interpolation that defines the terrain, so the
interpreter must model `NoiseChunk`'s cell-visit order exactly or nothing
matches bitwise. Hardest kernel in the retarget; it gets its own phase.

### 1.6 RNG

1.11.2: `java.util.Random` everywhere; `blaze/core/mc_rng.h` is an exact port and
`blaze/SPEC.md` rule 2 makes worldgen the one seed-faithful subsystem.

1.21.11: `RandomSource` with `LegacyRandomSource` (the old LCG) and
`XoroshiroRandomSource` (xoroshiro128++ with `RandomSupport.upgradeSeedTo128bit`).
Positional seeding is `PositionalRandomFactory.at(x,y,z)` and
`fromHashOf(String)` where the string hash is **MD5**. Loot uses
`RandomSequences` (1.19.4+), also MD5-seeded per sequence id.

`JavaRandom` stays. Add xoroshiro128++, the 128-bit seed upgrade, and MD5.
`[decided 2026-08-01]` **MD5 is a build-time seed table, not a device kernel** -
it is only needed at feature-setup granularity, and CPU==CUDA must see identical
values. Generate the derived-seed table from a Java golden and ship it as a
header.

### 1.7 Light

1.11.2: `World.checkLightFor` / `Chunk.generateSkylightMap`. 1.21.11:
`LevelLightEngine` over sky+block `LayerLightEngine`, sectioned `DataLayer`
nibbles, queue-based increase/decrease propagation. Vanilla's engine was
reworked more than once between 1.14 and 1.21 - confirm the exact 1.21.11 class
set `SPIKE`.

Encoded here: `blaze/core/light_propagation.h` (already INTERNAL CPU==CUDA with
"propagation TIMING differs from vanilla"), `tick_light_ca.h`,
`populate_light_{live,shim}.h`, `magma/world/light.c`, render kernels 16/17.

Because light is already a fixpoint CA under an internal-consistency contract,
this is a **values** change (new opacity table from the generated state table,
new height range, new sky occlusion rule), not an architecture change. Cheapest
subsystem in the retarget. Keep the CA; re-derive the tables; re-gate against a
live-world light dump from the mod rather than a Golden.java.

### 1.8 Fluids and waterlogging

1.11.2: water/lava are blocks 8..11 with a level meta; `fluid_flow.h` ports that
FSM. 1.21.11: `FluidState` is orthogonal to `BlockState`, `FlowingFluid` ticks on
its own schedule, `waterlogged=true` carries water, `getFlow` uses a different
slope pass.

`[decided 2026-08-01]` **Waterlogging rides in the blockstate; no parallel fluid
array** - `waterlogged` is a blockstate property, so `pal_chunk.h` needs nothing
extra. But `fluid_height`/`fluid_quad_gen` (render kernels 19/20) must read the
fluid *from* the state, and `pal_fluid_parity.c`'s volume hash must include it.

### 1.9 Entities, AI, combat, attributes

1.11.2: `EntityAITasks` priority list; UUID-keyed attribute modifiers; 1.9
combat cooldown + sweeping. 1.21.11: `GoalSelector`/`Goal` for hostile mobs (a
rename of the 1.11 model - good news); `Brain`/`Behavior` for villagers,
piglins, warden, allay, breeze (stays out of scope); attributes are
`Holder<Attribute>` with **ResourceLocation-keyed** modifiers (1.21.2 dropped
UUIDs) plus new attributes (scale, step_height, gravity, jump_strength,
block_interaction_range); mace/wind charge/heavy core; shields via a
`blocks_attacks` component `SPIKE`. Pathfinding is still A* over a `BinaryHeap`
but the node-type/malus table changed. 1.18 changed hostile spawn rules to
block-light == 0.

Encoded here: `pathfinding12.h` ("the verbatim 1.11.2 PathFinder port", 17
hand-built grid cases - reusable as a harness, only expected outputs and the
malus table change), `path_finder.h`, `path_node_processor.h`, `path_navigate.h`,
`mob_ai_zombie_astar.h`, `entity_hostile_spine.h`, `living_base.h`,
`combat_math.h`, `mob_spawning_world.h`, `ender_dragon*.h`.

### 1.10 Renderer, atlas, models, GUI

- **GL**: 1.17+ requires a 3.2 core profile. `MESA_GL_VERSION_OVERRIDE=2.1` in
  `java/mc_cli.py:197`, `java/start_vnc_client.sh:13`,
  `verify/ui_hud/capture_ui_hud.sh:31`, `verify/ui_entities/capture_ui_entities.sh:24`
  will make the game refuse to start. See section 4.
- **Texture paths**: `textures/blocks/` -> `textures/block/`, `items/` -> `item/`
  (1.13). `magma/assets/build_atlas.py:23` hardcodes the old path.
- **Atlas**: 1.19.3+ builds atlases from `assets/minecraft/atlases/*.json` sprite
  sources (`directory`, `single`, `filter`, `unstitch`, `paletted_permutations`)
  `SPIKE`, so a glob-the-textures-dir stitch will not reproduce vanilla's sprite
  set or layout.
- **Models**: `models/block/*.json` + `blockstates/*.json` keep their schema;
  item models moved to `assets/minecraft/items/*.json` model *definitions* in
  1.21.4 `SPIKE` (conditional/select/range_dispatch replacing `overrides`).
- **GUI**: `gui/widgets.png` and `gui/icons.png` were split into
  `textures/gui/sprites/**` with `.mcmeta` 9-slice/tiling metadata.
  `build_hud_atlas.py`, `build_gui_atlas.py`, `build_inventory_ui_atlas.py` slice
  fixed rects out of the monoliths; all three become sprite-directory readers
  (easier), plus a 9-slice renderer in `magma/game/hud.c` / `screen.c`.
- **Fonts**: driven by `font/default.json` providers with per-glyph advances;
  magma's FontRenderer metrics need re-deriving.
- **Entity models**: `ModelBase`/`ModelRenderer` -> `EntityModel`/`ModelPart`
  from `LayerDefinition`/`MeshDefinition`; 1.21.2 split rendering into
  `EntityRenderState` snapshots. `MixinModelRendererNoLists` becomes unnecessary
  (no display lists in 1.21). Render kernels 37/38 change shape.
- **Terrain meshing**: `RenderChunk`/`RenderGlobal` -> `SectionRenderDispatcher`/
  `LevelRenderer`; `DefaultVertexFormat.BLOCK` now carries a normal and no
  packed-AO-in-colour. Render kernels 23/24/26/27/28 and
  `magma/renderkernels/rk_28_vertex_pack.c` change.
- **Sky/fog**: `EntityRenderer.fogColor1` (the smoother that costs every tape its
  first 40 ticks, per `AGENTS.md`) no longer exists in that form; 1.21 fog is
  `FogRenderer` + dimension `FogType` + biome `fog` effects `SPIKE`. The t=0
  fog-seed hack (`MAGMA_FOG_C1_INIT`) and its OPEN_DIVERGENCES item may simply
  die. Confirm in P0 - it changes the tape header schema.

### 1.11 What is version-neutral (do not rewrite by accident)

The CPU==CUDA discipline and the five determinism rules; the fp-contract rules;
the double-buffer/journal tick model; `pal_chunk.h`'s *shape* (only sizing
constants change); all of `magma/core/` (raster, transform, shade),
`magma/present/`, `magma/cuda/`, `magma/metal/`; `verify/trace/pxdiff.py`,
`grind.py`, `pixel_gate.py` and the whole cause taxonomy; `netherite_sweep.sh`'s
structure; the RL trainer stack in `blaze/rl/`. The rasterizer never knew what
version it was drawing.

## 2. File disposition

`Survives` = compiles after mechanical renames and table regeneration.
`Rewritten` = same path, new contents. `Deleted` = removed, with its golden.

### 2.1 blaze/core

| Path | Disposition | Note |
|------|-------------|------|
| `mc.h`, `mc_math.h` | Survives | `MathHelper` -> `Mth`; sin table unchanged `SPIKE` |
| `mc_rng.h` | Rewritten | keep `JavaRandom`; add xoroshiro128++, 128-bit seed upgrade, MD5-seed table hook; delete `MC_JR_WATCH_*` |
| `mc_world.h` | Rewritten | signed y, `MC_CY` from dimension data, global state ids |
| `mc_blocks.h` | Deleted | -> generated `mc_states.h` + `mc_state_props.h` |
| `block_props_table.h`, `biome_props_full.h` | Rewritten | generated from `blocks.json` + registry dump + biome jsons |
| `pal_chunk.h` | Survives, resized | re-run the `MAGMA_STATE_PROF` census; `PAL_NSTATES`, `PAL_NSEC_SLOTS` change |
| `genlayer_biomes.h`, `terrain_shape.h`, `chunk_provider{,_nether,_end}.h`, `overworld_full{,_live}.h`, `overworld_region.h` | Deleted | -> `density_fn.h` + `noise_chunk.h` + `surface_rules.h` + generated data |
| `populate*.h` (7) | Deleted | -> `placed_feature.h` |
| `structures.h`, `structures_placement.h`, `map_gen_{fortress,mineshaft,stronghold}.h`, `wg_fossils_data.h` | Deleted | -> `structure_set.h` + jigsaw |
| `mc_noise.h` | Rewritten | perlin/simplex survive; add `NormalNoise` (1.18 amplitude list) and blended noise |
| `light_propagation.h`, `tick_light_ca.h` | Survives, retabled | CA stays; opacity table + height range + sky rule change |
| `fluid_flow.h`, `tick_fluid_ca.h`, `pal_fluid_parity.h` | Rewritten | fluid-from-state, waterlogging |
| `crafting_recipes{,_full}.h`, `smelting_recipes.h`, `loot_table.h`, `stronghold_loot.h` | Rewritten | interpreter survives; tables generated |
| `enchant_table.h` | Deleted | enchanting already cut in `docs/SCOPE.md` |
| `items_core.h`, `items_tools_armor.h`, `inventory_stack_rules.h`, `container_click.h`, `item_block_place.h` | Rewritten | components replace meta; `Container.slotClick` -> `AbstractContainerMenu.doClick` |
| `combat_math.h`, `player_*.h`, `physics_collision_*.h`, `projectile_motion.h`, `explosion.h` | Survives, constants | new `ExplosionDamageCalculator` + block-interaction mode `SPIKE`; player physics gains step_height/gravity/scale attributes |
| `path_finder.h`, `path_node_processor.h`, `path_navigate.h`, `pathfinding12.h`, `mob_ai_zombie_astar.h` | Survives, retabled | keep the 17-case battery |
| `entity_base.h`, `entity_hostile_spine.h`, `living_base.h`, `tick_entities.h`, `tick_spawn.h`, `mob_spawning_world.h` | Rewritten | 1.18 spawn rules, new attribute system |
| `ender_dragon*.h`, `end_portal.h` | Survives, constants | `EnderDragonFight`, same phase shape |
| `obs_camera.h`, `region_tensor.h`, `render_opt_obs_hook.h` | Rewritten | obs vocabulary is block ids - invalidates every trained net and snapshot (6.3) |
| `world_tick_vanilla.h`, `tick_compose*.h`, `tick_world_*.h`, `scheduled_ticks.h` | Survives, reordered | re-derive `ServerLevel.tick` order from the decompile |
| `cuda_batch_tick.h`, `py_gym_*` | Survives | |

### 2.2 magma

| Path | Disposition |
|------|-------------|
| `core/*`, `cpu/`, `cuda/`, `present/`, `metal/` | Survives untouched |
| `world/blocks.*`, `world/world.*`, `world/light.c`, `world/mesh*.c` | Rewritten (state model, height range, vertex format) |
| `world/populate_mc.c`, `world/gen_prefetch.c` | Rewritten against new worldgen |
| `game/block_registry.h` | Rewritten - `gm_pack_state` dies, PB/CB aliasing dissolves |
| `game/hud.c`, `screen.c`, `overlay.c`, `item_render.c`, `player_preview.c` | Rewritten (sprite atlas, 9-slice, item model definitions) |
| `game/*_live.c` (fluid, mob, dragon, portal, chest, furnace, container, particles, structures) | Rewritten in step with their blaze kernels |
| `game/Golden.java` | Rewritten for mojmap |
| `assets/build_atlas.py` | Rewritten - `atlases/*.json` sprite sources, `block/` path |
| `assets/build_{hud,gui,inventory_ui}_atlas.py` | Rewritten - `gui/sprites/**` + `.mcmeta` |
| `assets/build_{item,mob,sky,hand}_atlas.py`, `build_colormap.py`, `build_water_frames.py`, `build_portal.py`, `build_loading_bg.py`, `build_underwater.py` | Rewritten (paths; item models for the item atlas) |
| `assets/mc_jar.py` | Rewritten - jar from the Loom cache; version `1.21.11` |
| `game/test_*.{c,sh}` (40+) | Survive as harnesses, expectations regenerated |
| `renderkernels/rk_28_vertex_pack.c`, rk_12/13 (AO), rk_18 (biome blend), rk_19/20 (fluid), rk_21 (side render) | Rewritten |

### 2.3 java and scripts

| Path | Disposition |
|------|-------------|
| `java/Minecraft/build.gradle`, `java/Schemas` | Deleted - ForgeGradle 2 does not exist for 1.21 |
| `java/Minecraft/src/main/java/com/microsoft/Malmo/**` | **Deleted.** `[decided 2026-08-01]` Malmo is dropped entirely, not ported. Only `qrl` needs to exist; the mission-XML/JAXB stack goes with it |
| `.../Malmo/Mixins/**` (29) | Rewritten as `net/netherite/oracle/mixin/**`; ~8 die (`MixinModelRendererNoLists` - no display lists, `MixinFramebufferStatusTolerant`, `MixinLargeInventory*`, `MixinPlayerChunkMapCMEFix`, and the three Forge-stats mixins); the determinism pins (`MixinPinTextureAnimations`, `MixinPinTorchFlicker`, `MixinRandomSkinTexture`, `MixinStripScreens`, `MixinStripBossBar`, `MixinNoSound`, `MixinEntityRandom`, `MixinMathHelper`) survive as concepts with new targets |
| `.../qrl/{Recorder,QLaunch,SemanticCamera,HumanStream,WorldGenProbe,CoverageLog,QAOHook,QBiomeNative,QLightmapNative,QSinNative}.java` | Rewritten. `QAOHook` depends on Malmo's `OverclockingClassTransformer` - re-express as a plain mixin |
| `java/render-opt/kernels/00..39` | 22 survive as pure math (00-09, 27, 31-34, 36, 39); 16/17, 18, 19/20, 21-26, 28, 35, 37/38 need re-goldening or redesign |
| `java/{mc_cli.py,qrl_client.py,tape_record.py,mcwindow*.py,start_vnc_client.sh,sunshine_launch_mc.sh}` | Rewritten (Fabric launch, JDK 21, GL override change, window title `Minecraft 1.21.11`) |
| `java/{fast,vanilla}.yaml` | Survives as schema; keys re-derived against a live 1.21.11 `options.txt` |
| `scripts/bootstrap_oracle.sh` | Rewritten (Loom `genSources`, JDK 21) |
| `scripts/fetch_mc_assets.py` | Deleted - exists only to work around FG2's dead http asset path; Loom fetches over https |
| `java/render-opt/dropin/**`, `wholeframe/stripcheck/**` | Stale absolute paths `/home/infatoshi/dev/minecraft/mc-1.11.2-env/...` in ~30 files - delete or repoint while here |

## 3. Oracle harness design

### 3.1 Loader: Fabric

`[decided 2026-08-01]` **Fabric**, not NeoForge:

1. **Mixin is the entire integration surface.** All 29 hook points are
   SpongePowered Mixins and every one is an escape-hatch hook (pin the torch
   flicker RNG, freeze animated sprites, force `partialTicks=1.0` before a grab).
   Fabric Loader's mixin support is first-class and unmediated; NeoForge prefers
   its event bus and treats mixins as the escape hatch.
2. **Loom gives mojmap + Parchment + Vineflower decompile in one task**
   (`./gradlew genSources`) - the direct replacement for `setupDecompWorkspace`
   -> `java/oracle-src`. NeoForge's ModDevGradle output is entangled with
   NeoForge patches; this repo wants *vanilla* source as the behavioural spec
   (`blaze/SPEC.md`). Forge patches in the oracle source were always noise here.
3. **Fabric ships for a point release in days**, NeoForge in weeks. Pinning the
   loader to an exact MC build matters when the golden is bit-exact.
4. No registry/event-bus abstraction to fight - the mod registers no content.
5. Access wideners (`.accesswidener`) replace `malmomod_at.cfg` and are checked
   at build time.

Cost: no Forge event API, so three or four former Forge hooks become mixins.
Accept it.

### 3.2 Mod layout

```
java/oracle/                          # replaces java/Minecraft entirely
  build.gradle.kts                    # fabric-loom, mojmap + parchment, JDK 21
  gradle.properties                   # minecraft_version=1.21.11, loader/loom pins
  src/main/resources/{fabric.mod.json,netherite.accesswidener,netherite.mixins.json}
  src/main/java/net/netherite/oracle/
    Bootstrap.java        # ClientModInitializer; reads launch profile (was QLaunch)
    Control.java          # port 25575 command channel (was the Malmo socket path)
    Recorder.java         # per-tick tape rows + framebuffer grabs
    SemanticCamera.java   # RL obs camera, bit-matching blaze obs_camera.h
    WorldDump.java        # world digest + region dumps for sim goldens
    RegistryDump.java     # NEW: state-id / registry / recipe / loot / worldgen dumps
    GoldenHarness.java    # NEW: runs a classpath golden against the live game
    mixin/*.java          # the ~21 surviving pins and record hooks
```

```kotlin
plugins { id("fabric-loom") version "1.x" }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
dependencies {
    minecraft("com.mojang:minecraft:1.21.11")
    mappings(loom.layered {
        officialMojangMappings()
        parchment("org.parchmentmc.data:parchment-1.21.x:<build>@zip")
    })
    modImplementation("net.fabricmc:fabric-loader:<pin>")
}
loom { accessWidenerPath = file("src/main/resources/netherite.accesswidener") }
```

### 3.3 Decompiled reference tree

`scripts/bootstrap_oracle.sh` becomes:

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
cd java/oracle && ./gradlew -g run/gradle genSources
unzip -q "$(ls run/gradle/caches/fabric-loom/**/minecraft-*-sources.jar | head -1)" \
     'net/minecraft/*' -d "$REPO/java/oracle-src"
```

`blaze/ref/mc-src` keeps pointing at `java/oracle-src`. The file-count assertion
changes from `>=2600` to the 1.21.11 count (order 6000 `SPIKE`). Decompile
determinism is now pinned by (mappings build, Vineflower version) instead of the
MCP snapshot - pin both in `gradle.properties` and assert a manifest hash,
because `docs/BOOTSTRAP.md` promises byte-identical regeneration and that
promise must keep holding.

### 3.4 Goldens against 1.21.11 - three classes where 1.11.2 had one

**G1 - eval-pure code goldens (unchanged philosophy).** Paste verbatim
mojmap-decompiled methods into `blaze/oracle/goldens/<name>/Golden.java`, inline
tiny helpers, print raw-bits hex. Covers noise, density-function primitives,
splines, physics, combat math, pathfinding, explosion, both RNGs.
`blaze/tools/new_kernel.py` needs only its `--ref` doc string and `--release 21`.

**G2 - classpath goldens (new).** Units that cannot be made eval-pure without
dragging in the registry graph (`SurfaceRules`, `NoiseChunk`, `PlacedFeature`,
`AbstractContainerMenu.doClick`). The golden is a class inside the mod, run
against a real `MinecraftServer` bootstrap, driven by `GoldenHarness.java` over
the control socket, printing the same raw-bits hex stream. `blaze/oracle/runner.py`
grows `mode: classpath` in a per-golden `golden.json`; instead of
`javac Golden.java && java Golden` it starts or reuses a headless server and
issues `golden <name> <args>`. This is what keeps the "goldens from real MC only"
rule in `AGENTS.md` intact - the alternative is hand-transcription, which is
exactly what that rule forbids.

**G3 - generated data tables (new).** Recipes, loot, tags, density functions,
noise settings, biome climate parameters, structure sets, block states.
Extracted by `blaze/tools/gen_*.py` from the vanilla data reports and the jar's
`data/minecraft/**`. Their gate is a **round-trip**: `RegistryDump.java` dumps
the registry as the running game loaded it, the generator dumps the same table
from the jsons, and the two hash-compare. That catches both "the generator
misread the json" and "the json is not what the game loads" (tags, overrides,
feature ordering) in one shot.

```bash
java -DbundlerMainClass=net.minecraft.data.Main -jar server-1.21.11.jar \
     --reports --output build/reports
# -> reports/blocks.json (every block, property, state, default flags)
#    reports/registries.json, reports/items.json, reports/commands.json
```

Pin this command in `docs/BOOTSTRAP.md`.

### 3.5 Tape recording and the control channel

The tape format (`verify/trace/tape.py`: JSONL + parquet twin + `.meta.json`
sidecar + `<name>_world/` recstart snapshot) is version-neutral; preserve it
verbatim where possible. What changes:

- **Schema bump.** Add `"tape_schema": 2`, `"mc_version": "1.21.11"`, and the
  Mesa version to the header. `replay_tape.py` **hard-rejects** a v1 tape rather
  than silently mis-replaying - the `AGENTS.md` "0 frames checked is a harness
  failure" lesson applies exactly here.
- **Fields that die**: the `fog_color1` seed (if `FogRenderer` has no analogue -
  P0 answers this), `ent_ticks0` reconstruction (record `tickCount` directly
  this time).
- **Fields added**: entity render-state snapshot id, per-tick `RandomSequences`
  cursor, the waterlogged/fluid flag in world snapshots, signed y in every block
  coordinate, and dimension `min_y`/`height` in the header.
- **World snapshot**: `snapshot_patch.py` needs a new region-NBT reader for
  `sections[].block_states.{palette,data}` with variable bits-per-entry and no
  entries spanning longs - a modern reader is simpler than the 1.11 one. Keep
  its caching behaviour, its `.snapshot_patch.jsonl` staleness key, and the
  parallel-replay hazard noted in `AGENTS.md`.
- **Control channel**: keep TCP 25575 and the line-protocol shape so
  `java/qrl_client.py` and `blaze/env/` drivers change minimally. `Control.java`
  is ~200 lines: a `ServerSocket` on a daemon thread, commands queued onto the
  client thread via `Minecraft.execute`, one client owns the port (the existing
  single-owner rule in `AGENTS.md` stands). Preserve verbatim: `obs`, `act`,
  `look`, `craft:N`, `interact`, `quit`, recorder `start`/`stop`. Username
  pinning moves from Malmo mission XML into the Fabric launch args.
- **hideGUI**: Malmo forced it mission-wide, which is why `capture.hide_gui` is
  recorded as the *measured* value. With Malmo gone it is set by the launch
  profile - but **keep the measured field**, because `AGENTS.md` records that
  trusting the requested value cost real debugging time.

### 3.6 JDK 21 implications

- `JAVA_HOME` moves to java-21 in `scripts/bootstrap_oracle.sh`,
  `scripts/setup_and_verify.sh`, the `AGENTS.md` command block,
  `docs/BOOTSTRAP.md`, `docs/RUNBOOK.md`. JDK 8 leaves the platform table.
- Goldens compile `--release 21`; drop `-source 1.8` from
  `blaze/oracle/runner.py`.
- **Strictfp is free** (JEP 306, Java 17): where a golden is bitwise-compared,
  JDK 21 removes a class of platform variance JDK 8 had. Write it down in
  `blaze/SPEC.md`.
- Audit `Math.fma` / new `StrictMath` intrinsics on any `Mth` method a golden
  calls - `-ffp-contract=off` protects the C side, the Java side needs a read.
- Launcher JVM flags: `-Xmx2G` is too small for 1.21 at rd8; budget 4G. Set
  `-XX:+UseG1GC` explicitly so GC timing does not leak into the tick pacing the
  recorder measures. Keep the macOS `-XstartOnFirstThread` branch (LWJGL3).

## 4. Renderer and pixel gates

`MESA_GL_VERSION_OVERRIDE=2.1` is a hard blocker: 1.17+ requests a 3.2 core
profile at context creation and refuses to launch without it.

`[decided 2026-08-01]` The oracle render path becomes **llvmpipe with no version
override**. Modern llvmpipe advertises GL 4.5 core, which satisfies 1.21
natively:

```bash
export LIBGL_ALWAYS_SOFTWARE=1        # keep off the shared NVIDIA GPU - unchanged rationale
unset MESA_GL_VERSION_OVERRIDE        # llvmpipe already exposes >= 3.2 core
export MESA_LOADER_DRIVER_OVERRIDE=llvmpipe
export GALLIUM_DRIVER=llvmpipe
```

Consequences:

- **Reference-pixel determinism.** llvmpipe is deterministic run-to-run on the
  same Mesa build. But 1.21 renders through real GLSL (`assets/minecraft/shaders/core/*`)
  where 1.11 used fixed-function, so golden pixels now depend on the Mesa
  *version* far more than before. Pin Mesa in `docs/BOOTSTRAP.md`, record it in
  every `.meta.json`, and make a Mesa upgrade invalidate baselines the same way
  a config change does (fold it into the `cfg8` hash in the tape name).
- **The 1.21.5/1.21.6 render-system rewrite** `SPIKE` replaced immediate GL calls
  with a `RenderPipeline`/`GpuDevice` abstraction and uniform buffers. This moves
  *where* mixins hook for frame capture and may change how the sprite-freeze pin
  lands. Spike it on day one.
- **Frame capture**: `ScreenShotHelper` becomes `RenderTarget` -> `NativeImage`
  readback. The recorder's `partialTicks=1.0` re-render before the grab (the
  `"tb":1` marker) must be reproduced - 1.21.2's explicit render-state snapshot
  makes this easier, not harder.
- **Video profile**: re-derive `java/fast.yaml` against a live 1.21.11
  `options.txt` (`graphicsMode`, boolean `ambientOcclusion`, `particles`,
  `entityShadows`). `biomeBlendRadius` did not exist in 1.11 and **MUST** be
  pinned to 0 or the biome-blend kernel-18 gate is meaningless.
- **magma's side**: nothing in `magma/cpu/raster_cpu.c` or `magma/core/shade.c`
  changes because of GL. What changes is the shading model magma imitates: 1.21
  applies fog in-shader with a different curve and the lightmap as a texture
  from `LightTexture`. `magma/core/shade.c`'s fog lerp and
  `magma/world/lightmap.h` must be re-derived from the 1.21 shaders; render
  kernel 11 (`lightmap`) needs a new golden.
- **Pixel-gate tooling is untouched.** Do not modify `pxdiff.py`, `grind.py`,
  `pixel_gate.py`, or the cause taxonomy. Run `pxdiff.py selftest` first, always.

## 5. Phases

Nine phases, each independently verifiable, each ending with an `Accept:`/`Status:`
pair in `docs/GATES.md` style. Effort is one-engineer-equivalent with agent
fan-out, in weeks.

Invariant across all phases: **the repo is never in an unverifiable state.**
Enforced by keeping `master` on 1.11.2 until P4 lands, doing P0-P3 on a
`retarget/1.21` branch, and by the artifact ordering in section 7.

### P0 - Reconnaissance spike (1 week)

Zero production code. Answer every `SPIKE` tag by observation, not memory.

```bash
cd java/oracle && ./gradlew runClient    # Xvfb :1, LIBGL_ALWAYS_SOFTWARE=1, no GL override
./gradlew genSources && find . -name 'minecraft-*-sources.jar'
java -DbundlerMainClass=net.minecraft.data.Main -jar server.jar --reports --output /tmp/rep
python -c "import json;d=json.load(open('/tmp/rep/reports/blocks.json'));print(len(d),sum(len(v['states']) for v in d.values()))"
```

Deliverable: `docs/retarget/P0_FINDINGS.md` resolving every `SPIKE` in this plan
with a `file:line` citation into `java/oracle-src` - blockstate count, whether
`fogColor1` has an analogue, whether the 1.21.6 rewrite moved the capture hook,
the working Mesa version, the decompiled file count for the bootstrap assertion,
the 1.21.11 recipe/loot json schema, the atlas sprite-source set.

- `Accept:` `runClient` reaches a generated singleplayer world headless on
  llvmpipe under Xvfb `:1`; two consecutive runs with the flicker pin produce
  bit-identical screenshots at tick 100; state count recorded; every `SPIKE`
  resolved yes/no with a citation.
- `Status:` NOT STARTED.

**Stop/reassess gate.** If the oracle will not render deterministically on
llvmpipe at 1.21.11, the pixel half of the fidelity bar is unreachable and the
plan must be rewritten around a different capture backend (zink on NVIDIA, or a
fixed GPU with a pinned driver) before any C is touched. Do not proceed without
this answer.

### P1 - Oracle harness (2-3 weeks)

Build `java/oracle` as a Fabric mod (section 3.2). Delete `java/Minecraft` and
`java/Schemas`. Port the ~21 surviving mixins. Build `Control.java`,
`Recorder.java`, `RegistryDump.java`, `GoldenHarness.java`. Rewrite
`scripts/bootstrap_oracle.sh` and `docs/BOOTSTRAP.md` for JDK 21 + Loom. Rewrite
`java/{fast,vanilla}.yaml` against a live `options.txt`.

- `Accept:` `bash scripts/bootstrap_oracle.sh` on a clean box produces
  `java/oracle-src` at the recorded file count; the mod builds;
  `java/qrl_client.py obs` round-trips over 25575; `verify/trace/tape.py`
  records a >=1000-tick tape with frames every 20 ticks and a valid `.meta.json`
  carrying `mc_version`, `tape_schema: 2`, and the Mesa version; two recordings
  of the same scripted input stream are byte-identical in the physics columns.
- `Status:` NOT STARTED.

### P2 - Generated data spine (2 weeks)

`blaze/tools/gen_{states,registries,tags,recipes,loot,worldgen}.py` producing
`blaze/core/mc_states.h`, `mc_state_props.h`, `mc_tags.h`, `wg_*_data.h`. Each
gated by round-trip hash against `RegistryDump.java` (class G3). Nothing in C
consumes these yet - this phase proves only that the data is correct and
reproducible.

- `Accept:` every generator's output hash equals the live-game registry dump
  hash for blocks, block states, items, item/block tags, recipes, loot tables,
  noise settings, density functions, biome climate parameters, and structure
  sets; `bash scripts/bootstrap_assets.sh` regenerates all of them
  byte-identically twice in a row; no generated header is hand-edited (enforced
  by a banner plus a sweep check).
- `Status:` NOT STARTED.

### P3 - Representation refactor (3-4 weeks) - the schedule risk

Signed y, global state ids, component item stacks. ~60 files. Strategy: land the
height range and the state-id indirection **on 1.11.2 semantics first**, so the
existing 1.11.2 goldens still pass and prove the refactor changed nothing. That
is not possible for components; take those on unit tests.

- `Accept:` `mc_get`/`mc_set` signatures unchanged; a synthetic world spanning
  y=-64..319 round-trips through `pal_chunk` with a re-run `MAGMA_STATE_PROF`
  census recorded in `blaze/SPEC.md` (new `PAL_NSTATES`/`PAL_NSEC_SLOTS`
  justified by measurement, not guess); every surviving 1.11.2 golden not
  dependent on worldgen still PASSes bitwise through the new representation;
  `make -C blaze` and `make -C magma game` build clean.
- `Status:` NOT STARTED.

**Stop/reassess gate.** If the state-id refactor cannot keep the pre-existing
goldens green, the representation change carries unintended semantics. Stop and
find them; do not enter worldgen on an unproven substrate.

### P4 - Worldgen: terrain (4-6 weeks) - the hardest kernel

`density_fn.h` DAG interpreter + `noise_chunk.h` (cell-visit order and the cache
ops) + `NormalNoise`/blended noise in `mc_noise.h` + xoroshiro128++ and the
128-bit seed upgrade in `mc_rng.h` + `MultiNoiseBiomeSource` climate lookup +
`surface_rules.h`. Consumes the P2 generated worldgen data.

Order within the phase, each with its own golden before the next starts:
xoroshiro -> `NormalNoise` -> spline -> density-function primitives ->
`NoiseChunk` cell interpolation -> aquifer + ore veins -> climate/biome lookup
-> surface rules.

- `Accept:` for 8 fixed seeds, a full 16x16-chunk region generated by blaze CPU
  is **bitwise identical** to the oracle's own chunk dump (`WorldDump.java`)
  across every block state, before decoration; CUDA is bitwise == CPU on the
  same regions; per-kernel G1/G2 goldens green for every unit above.
- `Status:` NOT STARTED.

**Stop/reassess gate.** If `NoiseChunk` cell interpolation cannot be made
bitwise after two weeks of the phase, escalate: the fallback is to relax
worldgen from bit-exact to structurally-equivalent (seed-faithful biome and
surface, tolerant terrain) - a fidelity-bar change that requires the user's
decision, not the implementer's.

### P5 - Worldgen: decoration and structures (3-4 weeks)

`placed_feature.h` (`PlacedFeature`/`ConfiguredFeature` interpreter, per-decoration-step
ordering, positional + MD5-derived per-feature RNG from the build-time seed
table), `structure_set.h` (`RandomSpreadStructurePlacement`,
`ConcentricRingsPlacement` for strongholds), jigsaw and legacy-piece generators
for the structures the product path needs (mineshaft, stronghold, fortress).

- `Accept:` the 8 P4 seeds now match the oracle chunk dump bitwise **after**
  decoration, including ore placement, trees, and lakes; stronghold/fortress/
  mineshaft placements match the oracle for those seeds; CUDA bitwise == CPU;
  `docs/SCOPE.md`'s "Nether populate is not seed-derivable" item is closed as
  deleted-by-upgrade.
- `Status:` NOT STARTED.

### P6 - Sim tick, items, entities, light, fluids (4-5 weeks)

Class A/B work across `world_tick_vanilla.h` (re-derived `ServerLevel.tick`
order), the component item stack, `AbstractContainerMenu.doClick`, the recipe
and loot interpreters against P2 tables, retabled light and pathfinding, 1.18
spawn rules, fluid-from-state and waterlogging, the new attribute system.

- `Accept:` `make -C blaze verify-<kernel>` green for every surviving kernel;
  `verify_cpu.py` byte-exact vs the real env on the gated obs fields over a
  fresh >=2000-action tape; `verify_cuda.py` default/--chain/--mixed bitwise ==
  CPU; `test_vec_env.py` bit-exact vs the per-env loop; a canonical physics tape
  replays end-to-end with no divergence at tol 1e-9.
- `Status:` NOT STARTED.

### P7 - Renderer, assets, product surface (4-5 weeks)

Rewritten `magma/assets/build_*.py` against `atlases/*.json` sprite sources,
`gui/sprites/**` + `.mcmeta`, `font/default.json`, item model definitions;
9-slice renderer in `hud.c`/`screen.c`; new vertex format and mesher; re-derived
`shade.c` fog curve and `lightmap.h`; new entity model rig; re-recorded pixel
baselines.

- `Accept:` `bash scripts/bootstrap_assets.sh` regenerates every atlas
  byte-identically twice; the ui_hud and ui_entities captures match the oracle
  within the existing per-channel baselines; a >=3000-tick tape replays with
  day-frames bit-exact and no unexplained diff clusters (`pxdiff.py` taxonomy
  clean); `magma/OPEN_DIVERGENCES.md` re-seeded with whatever remains.
- `Status:` NOT STARTED.

### P8 - RL retrain and gate restoration (3-4 weeks)

Rebuild the observation vocabulary (`obs_camera.h`) over the new state ids,
rebuild the curriculum snapshots, retrain the spawn-to-torch chain from scratch,
re-measure the perf pins, restore all four ship gates.

- `Accept:` gate 1 replays clean; gate 2 spawn-to-torch learned with zero
  scripted stages and transfers to the JVM oracle at parity with the 1.11.2
  net-of-record (>=11/13 sampled seeds); gate 3 throughput pin re-measured on
  1.21.11 content (the fps pin is re-baselined, not assumed - 1.21 terrain has
  more geometry); gate 4 `netherite_sweep.sh --full` green.
- `Status:` NOT STARTED.

Total: roughly 26-38 weeks of one-engineer-equivalent, front-loaded with two
hard stop gates (P0 rendering, P4 interpolation).

## 6. Risks and unknowns

| Risk | Resolve by | When |
|------|-----------|------|
| llvmpipe cannot render 1.21.11 deterministically | P0 spike 4 - two runs, bit-compare screenshots | P0, blocking |
| `NoiseChunk` cell-visit order not reproducible bitwise | G2 classpath golden on `NoiseChunk` alone, before any C | early P4 |
| 1.21.6 render-system rewrite moved the capture hook | P0 - land one frame-capture mixin | P0 |
| Mesa version drift silently invalidates pixel baselines | record Mesa in `.meta.json`, fold into the `cfg8` hash | P1 |
| Decompile not byte-reproducible (Vineflower/mappings drift) | pin both in `gradle.properties`, assert a manifest hash in bootstrap | P1 |
| Blockstate count blows past u16 or `PAL_NSTATES` | measure in P0, re-census in P3 | P0/P3 |
| MD5 positional seeding needed inside a CUDA kernel | build-time seed table `[decided 2026-08-01]`; if a hot path needs it live, escalate | P4 |
| RL transfer degrades on richer 1.21 terrain | P8 is budgeted for a full retrain, not a fine-tune | P8 |
| Fabric 1.21.11 loader/API availability | verify in P0 before committing to the loader choice | P0 |

## 7. Artifact regeneration order

Never leave the repo unverifiable. Regenerate in this order, and do not delete a
1.11.2 artifact until its 1.21.11 replacement passes:

1. **Discard immediately** (no replacement possible): nothing. Everything gets a
   replacement or an explicit cut.
2. **P1**: new tapes recorded alongside the old. Old tapes stay on disk, marked
   `tape_schema: 1`, rejected by the new `replay_tape.py`. Delete only after P7
   has recorded replacements for each canonical tape in `magma/VERIFY.md`.
3. **P2**: generated headers land before any consumer; the old hand-written
   tables stay until P3 flips the consumers.
4. **P3**: 1.11.2 goldens are the *proof* of this phase - do not touch them.
5. **P4/P5**: worldgen goldens are deleted only as their replacements pass.
   `blaze/oracle/goldens/genlayer_biomes/` is the last 1.11.2 worldgen artifact
   to go.
6. **P7**: `verify/trace/baselines/*.gate.json` re-recorded from the new oracle;
   `verify/mc_capture/*.json` likewise; `scripts/regression_pins.txt` reset.
7. **P8**: `blaze/env/` curriculum snapshots and `rl/out/*.pt` regenerated;
   the 1.11.2 net-of-record is archived, not deleted, since it is a paper result.
8. **Docs, last**: `docs/census/{blocks,items,entities,mechanics}.md` are 1.11.2
   registry dumps - regenerate from the P2 generators, not by hand. `docs/CENSUS.md`
   totals follow.

## 8. Docs to amend (same commit as adoption)

- `docs/SCOPE.md` - "Versions other than 1.11.2" becomes "Versions other than
  1.21.11"; add a `[decided 2026-08-01]` retarget note; delete the "Nether
  populate is not seed-derivable" item when P5 closes it.
- `docs/GATES.md` - same version line under "Out of scope"; add per-phase
  `Accept:`/`Status:` rows from section 5.
- `AGENTS.md` - platform table (JDK 21, no JDK 8), "What this repo is" version,
  the commands block, a "Where to read" row for the new migration doc.
- `CLAUDE.md`, `docs/README.md` - Topic/File rows for the migration doc.
- `blaze/SPEC.md`, `magma/SPEC.md`, `magma/PRODUCT.md`, `magma/VERIFY.md`,
  `java/render-opt/SPEC.md`, `README.md`, `NAMES.md`, `docs/BOOTSTRAP.md`,
  `docs/RUNBOOK.md`, `docs/CENSUS.md` - version prose.
- `paper/main.tex` - "Single version ... only 1.11.2 is targeted" and the
  `java-1.11.2` environment string in `paper/tools/pair_sim2real.py` (which
  raises on mismatch) plus its tests.
- New: `docs/MIGRATION.md` (this plan, adapted) and `docs/retarget/P0_FINDINGS.md`.

## 9. Verification

The migration is verified by the existing pyramid, restored bottom-up. At every
phase boundary:

```bash
bash netherite_sweep.sh --quick            # builds + unit batteries + blaze CPU gate + vec-env
bash netherite_sweep.sh --full             # + CUDA oracle, env CUDA gate, tape replay, raster parity, RL smoke
make -C blaze verify-<kernel>              # per-kernel CPU==CUDA
python verify/trace/pxdiff.py selftest     # ALWAYS first, before trusting any pixel number
python verify/trace/replay_tape.py <tape>  # bit-exact physics + pixel gate
```

Phase-specific:

- P0: `./gradlew runClient` under Xvfb `:1`; two-run screenshot bit-compare.
- P1: `java/qrl_client.py obs` round-trip; a >=1000-tick tape with a valid
  `.meta.json`; two scripted recordings byte-identical in physics columns.
- P2: generator-vs-`RegistryDump` hash equality; double-run byte-identical
  regeneration.
- P3: the pre-existing 1.11.2 goldens, unmodified, still green.
- P4/P5: blaze-generated region vs `WorldDump.java` oracle chunk dump, bitwise,
  8 seeds, before and after decoration.
- P6: `verify_cpu.py --chain`, `verify_cuda.py default/--chain/--mixed`,
  `test_vec_env.py`, canonical physics tape at tol 1e-9.
- P7: `bootstrap_assets.sh` double-run byte-identical; ui_hud/ui_entities
  captures within baseline; a >=3000-tick tape with day-frames bit-exact.
- P8: all four ship gates in `docs/GATES.md`.
