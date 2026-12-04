# Simplify — render optimizations for Minecraft 1.12.2 + Relictium

Client-side Forge mod. Built to sit **on top of** Relictium (Sodium/Vintagium fork): it hooks the same
per-object checkpoints Relictium already calls, so the two stack instead of fighting.

## Requirements
- Minecraft 1.12.2, Forge 14.23.5.2847+
- MixinBooter (Relictium needs it too)
- Relictium (optional but intended; mod id `vintagium`)
- Client only. Servers don't need it.

## Features

| Feature | What it does | Hook |
|---|---|---|
| **Entity culling** | Per-type distance limits for items, XP orbs, item frames/paintings | `RenderManager.shouldRender` (called by Relictium's entity loop) |
| **Occlusion culling** | Background thread casts voxel rays (DDA) from the camera to sample points on each entity/block entity box; anything fully behind opaque blocks is skipped. Block precision, unlike Relictium's 16³ section graph | async thread → volatile flag |
| **Cave/terrain culling** | Relictium hides terrain in whole 16×16×16 sections. Simplify raycast-tests each section Relictium is about to draw and skips ones fully hidden behind solid blocks (caves under you, rooms behind walls). Relictium is told to rebuild when a result changes, so dug-open caves appear right away | `ChunkRenderManager.addChunkToRenderLists` (Relictium) |
| **Particle occlusion** | Particles behind walls are skipped, tested per small grid cell | occlusion thread |
| **Block entity culling** | Same occlusion test plus a distance multiplier for TESRs (chests, signs, banners, modded machines) | `TileEntityRendererDispatcher.render(TE, float, int)` |
| **Particle culling** | Render-distance cutoff, chained with Relictium's frustum check | `@WrapWithCondition` (MixinExtras chains both) |
| **Entity LOD** | LOD1 (>24 blocks): no shadow, item stacks render as one model. LOD2 (>48): no armor/held-item/extra layers, no name tags | `Render`, `RenderLivingBase`, `RenderEntityItem` |
| **LOD3 impostors** | Past 64 blocks, living mobs (vanilla and modded) are drawn as a flat picture of themselves captured once per mob look from 8 angles, using the mob's own renderer. Lit by the world like the real mob. Preview any level with `debug.forceLod` | `renderEntityStatic` |
| **Leaf culling** | With fancy leaves, hides leaf faces buried inside canopies (SMART) or all leaf-to-leaf faces (HOLLOW). Works for modded leaves | `BlockLeaves.shouldSideBeRendered` |
| **Adaptive LOD** | The more mobs/particles on screen, the closer each LOD level starts: only the nearest 40 mobs keep full detail, the next ones drop to LOD1/LOD2/impostors even close to you; particles beyond a budget of 1500 are thinned evenly. Cutoffs shown live on F3 | per-frame distance histogram |
| **High-density entity LOD** | 3D grid finds crowds (mob farms, item piles); over-budget entities are hidden or simplified. Selection is stable (hash-based, power-of-two factors) so it doesn't flicker | per-frame density grid |
| **High-density particle LOD** | Render-time thinning per cell, plus a **spawn cap** per cell and a global cap so floods are dropped before they ever tick | `ParticleManager.addEffect` / `updateEffects` |
| **Compute shaders + SSBOs** | *Experimental, off by default.* Standard particles write one 48-byte record into an SSBO; a GL 4.3 compute shader builds the exact vanilla billboard, drops sub-pixel particles, and writes triangles into a second SSBO drawn as a vertex buffer. Fog, lightmap and blending stay fixed-function, so it looks the same | `Particle.renderParticle` + batch flush |
| **Faster singleplayer chunk loading** | The built-in server generates and sends chunks ahead of you first (movement/view direction), and its per-tick generation budget is configurable. F3 shows chunks received per second, server tick time and the generation queue | `PlayerChunkMap.tick` |
| **FPS counter** | Large on-screen FPS with 1% low and frame time. Drag it anywhere and resize it (scroll or -/+) in the Move FPS Counter screen (pause menu button or key); colour and contents in `hud` | overlay |
| **Background FPS cap** | 30 fps unfocused, 5 fps minimized | `Minecraft.getLimitFramerate` |

Exempt from culling: you, anything you ride, glowing entities, bosses, entities with always-on name tags, and anything in `entities.neverCull`. Ice and Fire dragons are in `entities.neverLod` and `entities.neverCull` by default. Entries match subclasses and accept `*` wildcards.
Other players are excluded from LOD by default (`lodAffectsPlayers`).

## Keybinds
All rebindable in Options → Controls → Simplify.

| Key | Default | Does |
|---|---|---|
| Toggle Simplify | unbound | Master on/off, for A/B FPS comparison |
| Wireframe mode | F9 | Draws the whole world pass as lines (terrain, entities, particles, sky) so you can see exactly what geometry is submitted. GUI/HUD unaffected |
| Show culled boxes | F6 | Outlines, through walls, everything Simplify skipped this frame: red = occluded, yellow = density, blue = distance, green/cyan = LOD1/LOD2, magenta = hidden cave section, orange = hidden particle cell |
| Exempt looked-at mob | unbound | Adds/removes the type of the mob under your crosshair (up to 64 blocks) to `entities.neverLod` + `entities.neverCull` |
| Freeze culling camera | F7 | Freezes the viewpoint culling is computed from (white marker). Fly around, ideally in wireframe, to see exactly what was culled from that spot |
| Open Simplify settings | unbound | Opens the settings screen |

## F3 screen
With F3 open, Simplify adds its own section (left or right side, configurable):
- master switch and whether Relictium was detected
- which features are on
- entities: checked / drawn / culled by occlusion, density, distance, and LOD1/LOD2 counts
- block entities: checked / drawn / culled by occlusion and distance
- occlusion thread: ms per pass, number of targets, interval, range
- particles: live / checked / drawn / culled, spawns dropped per second, GPU-drawn count
- GPU path status, wireframe and cull-box state with a colour legend

Each line can be switched off under `debug`.

## Settings
Open them from the **Simplify Settings** button on the pause (Esc) menu, the settings key, Mods → Simplify → Config,
or edit `config/simplify.cfg`. Changes apply live. Every threshold is configurable, including:
- per-type entity distances, LOD distances, and at which LOD shadows / item stacks / layers / name tags drop
- crowd cell size, budget, scan range, min distance, hide-vs-simplify, and which entities are exempt
- occlusion range, pass interval, result lifetime, max object size, padding, face-centre sampling
- particle distance, density cell/budget, spawn cap, global cap, class blacklist
- GPU path and its pixel threshold
- F3 side and lines, wireframe line width and hand, cull-box colours/limit/line width
- pause-menu button on/off, position (below menu or any corner), text, width, offset
- background FPS caps

Tips:
- The GPU path is off by default: `gpu.computeParticles = true`. It falls back on its own if GL 4.3 isn't available (e.g. macOS caps at 4.1).
- If a modded particle or block entity misbehaves, add its class name to `particles.neverTouch` or
  `tile_entities.neverCull` (prefix match with a trailing `*`, e.g. `thaumcraft.client.fx.*`).
- Keep Relictium's own entity and particle culling **on**. They're cheap coarse checks and Simplify runs after them.

## Download
Latest jar: https://github.com/pehpeg/simplify/releases/tag/latest (rebuilt automatically on every push to `dev`).
Use `simplify-1.0.0.jar`.

## Building
JDK 8 toolchain is provisioned automatically by Gradle.
```
./gradlew build          # -> build/libs/simplify-1.0.0.jar
./gradlew runClient      # dev client
```
Drop the jar into `mods/` next to Relictium and MixinBooter.

## Not included (and why)
- **Terrain LOD** (Distant-Horizons-style far chunks): Relictium owns chunk meshing and rendering. Doing this means
  changing Relictium's chunk renderer itself, and a second mod rewriting that pipeline would conflict with it.
- **GPU occlusion (Hi-Z) for chunks**: same reason. Relictium's chunk visibility graph already does this job on the CPU.
