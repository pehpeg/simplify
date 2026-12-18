package com.simplify;

import net.minecraftforge.common.config.Config;

/**
 * Every setting lives in config/simplify.cfg and is editable in-game:
 * pause menu -> "Simplify Settings", the "Open Simplify settings" key, or Mods -> Simplify -> Config.
 * Changes apply immediately, no restart needed.
 */
@Config(modid = Simplify.MODID, name = "simplify")
public final class SimplifyConfig {

    @Config.Comment("Master switch. Also bound to the 'Toggle Simplify' key for A/B testing.")
    public static boolean enabled = true;

    @Config.Name("glStateCache")
    @Config.Comment({"Mods that save and restore the GL state around their drawing (Firm Grip and Visceral's HUD effects) get",
            "the answers from the game's own record instead of asking the graphics driver, which stalls the frame.",
            "Checks itself against the driver and switches itself off if the record turns out to be wrong."})
    public static boolean glStateCache = true;

    @Config.Name("throttleModelAnimation")
    @Config.Comment({"Ice and Fire's dragons (and its other Tabula-model creatures) work out their whole pose every time they're drawn,",
            "several times a frame. The pose is reused within a frame, and re-worked at most 144 times a second up close,",
            "60 beyond 16 blocks and 30 beyond 48."})
    public static boolean throttleModelAnimation = true;

    @Config.Name("entities")
    @Config.Comment("Entity culling, distance LOD and high-density LOD.")
    public static final Entities ENTITIES = new Entities();

    @Config.Name("occlusion")
    @Config.Comment("Asynchronous raycast occlusion culling for entities and block entities.")
    public static final Occlusion OCCLUSION = new Occlusion();

    @Config.Name("tile_entities")
    @Config.Comment("Block entity (TESR) culling.")
    public static final TileEntities TILE_ENTITIES = new TileEntities();

    @Config.Name("particles")
    @Config.Comment("Particle culling, density LOD and spawn limits.")
    public static final Particles PARTICLES = new Particles();

    @Config.Name("gpu")
    @Config.Comment("Compute shader / SSBO particle path.")
    public static final Gpu GPU = new Gpu();

    @Config.Name("debug")
    @Config.Comment("F3 overlay, wireframe mode and cull-box visualisation.")
    public static final Debug DEBUG = new Debug();

    @Config.Name("leaves")
    @Config.Comment("Leaf culling: skip leaf faces hidden inside tree canopies (only matters with fancy leaves).")
    public static final Leaves LEAVES = new Leaves();

    @Config.Name("chunks")
    @Config.Comment("Singleplayer chunk loading (the built-in server). Has no effect on multiplayer servers.")
    public static final Chunks CHUNKS = new Chunks();

    @Config.Name("server")
    @Config.Comment("Singleplayer server lag (the 'ping' lag in singleplayer: slow block breaking, rubber-banding mobs).")
    public static final Server SERVER = new Server();

    @Config.Name("hud")
    @Config.Comment("On-screen FPS counter.")
    public static final Hud HUD = new Hud();

    @Config.Name("menu")
    @Config.Comment("The settings button on the pause (Esc) menu.")
    public static final Menu MENU = new Menu();

    @Config.Name("misc")
    public static final Misc MISC = new Misc();

    // =====================================================================================

    public static final class Entities {
        @Config.Comment("Per-type distance culling (items, XP orbs, item frames/paintings).")
        public boolean distanceCulling = true;

        @Config.Comment("Max render distance for dropped items (blocks). 0 = unlimited.")
        @Config.RangeDouble(min = 0, max = 512)
        public double itemMaxDistance = 48;

        @Config.Comment("Max render distance for XP orbs (blocks). 0 = unlimited.")
        @Config.RangeDouble(min = 0, max = 512)
        public double xpOrbMaxDistance = 32;

        @Config.Comment("Max render distance for item frames and paintings (blocks). 0 = unlimited.")
        @Config.RangeDouble(min = 0, max = 512)
        public double hangingMaxDistance = 64;

        @Config.Comment("Max render distance for every other entity (blocks). 0 = unlimited (use vanilla/Relictium limits).")
        @Config.RangeDouble(min = 0, max = 512)
        public double otherMaxDistance = 0;

        // ---- LOD
        @Config.Comment("Distance-based level of detail.")
        public boolean lodEnabled = true;

        @Config.Comment("Distance (blocks) where LOD1 starts.")
        @Config.RangeDouble(min = 1, max = 512)
        public double lod1Distance = 24;

        @Config.Comment("Distance (blocks) where LOD2 starts.")
        @Config.RangeDouble(min = 1, max = 512)
        public double lod2Distance = 48;

        @Config.Comment("LOD level at which entity shadows are skipped. 0 = never skip.")
        @Config.RangeInt(min = 0, max = 2)
        public int skipShadowsAtLod = 1;

        @Config.Comment("LOD level at which dropped item stacks render as a single model instead of up to 5. 0 = never.")
        @Config.RangeInt(min = 0, max = 2)
        public int singleItemModelAtLod = 1;

        @Config.Comment("LOD level at which render layers (armor, held items, capes, modded layers) are skipped. 0 = never.")
        @Config.RangeInt(min = 0, max = 2)
        public int skipLayersAtLod = 2;

        @Config.Comment("LOD level at which name tags are skipped. 0 = never.")
        @Config.RangeInt(min = 0, max = 2)
        public int skipNameTagsAtLod = 2;

        @Config.Comment("Distance (blocks) where LOD3 starts: living mobs (vanilla and modded) are drawn as an 'impostor', a flat "
                + "picture of the mob captured once per mob type from 8 angles, instead of the full model. 0 = off.")
        @Config.RangeDouble(min = 0, max = 512)
        public double impostorDistance = 64;

        @Config.Comment("Impostor picture size in pixels per angle. Higher = sharper, more VRAM.")
        @Config.RangeInt(min = 16, max = 256)
        public int impostorResolution = 64;

        @Config.Comment("Maximum number of different mob looks that get an impostor (each uses one small texture).")
        @Config.RangeInt(min = 1, max = 4096)
        public int impostorMaxTypes = 256;

        @Config.Comment({"Entities that always render at full detail: no LOD, no impostor, never thinned out of crowds.",
                "Class names; a name also matches every subclass, and * is a wildcard (e.g. *Dragon*).",
                "Tip: look at a mob and press the 'Exempt looked-at mob' key to add or remove its type."})
        public String[] neverLod = new String[]{"com.github.alexthe666.iceandfire.entity.EntityDragonBase"};

        @Config.Comment({"Entities that are never culled at all: not by distance, occlusion or crowd thinning.",
                "Same matching rules as neverLod. Ice and Fire dragons are here by default so they are always visible."})
        public String[] neverCull = new String[]{"com.github.alexthe666.iceandfire.entity.EntityDragonBase"};

        @Config.Comment("Entity class names (or prefixes ending with *) that never use impostors, e.g. mobs with glowing or animated parts.")
        public String[] impostorNever = new String[0];

        @Config.Comment("Adaptive LOD: the more mobs are on screen, the closer each LOD level starts. Only the nearest "
                + "fullDetailBudget mobs keep full detail, the next ones drop to LOD1, LOD2 and finally LOD3 impostors, "
                + "even close to you. The normal LOD distances above still apply as the maximum.")
        public boolean adaptiveLod = true;

        @Config.Comment("Adaptive LOD: how many on-screen mobs may be drawn at full detail (LOD0).")
        @Config.RangeInt(min = 1, max = 4096)
        public int fullDetailBudget = 40;

        @Config.Comment("Adaptive LOD: how many on-screen mobs may be drawn at LOD1 or better.")
        @Config.RangeInt(min = 1, max = 4096)
        public int lod1Budget = 80;

        @Config.Comment("Adaptive LOD: how many on-screen mobs may be drawn at LOD2 or better; the rest become LOD3 impostors.")
        @Config.RangeInt(min = 1, max = 8192)
        public int lod2Budget = 150;

        @Config.Comment("Adaptive LOD never puts mobs closer than this (blocks) at LOD2.")
        @Config.RangeDouble(min = 0, max = 64)
        public double adaptiveLod2MinDistance = 4;

        @Config.Comment("Adaptive LOD never turns mobs closer than this (blocks) into impostors (LOD3).")
        @Config.RangeDouble(min = 0, max = 128)
        public double adaptiveLod3MinDistance = 8;

        @Config.Comment("Apply LOD and density LOD to other players. Off by default so PvP armor/names stay visible.")
        public boolean lodAffectsPlayers = false;

        // ---- density
        @Config.Comment("High-density LOD: thin out crowds (mob farms, item piles).")
        public boolean densityLodEnabled = true;

        @Config.Comment("Grid cell size in blocks for crowd detection.")
        @Config.RangeInt(min = 1, max = 32)
        public int densityCellSize = 3;

        @Config.Comment("Entities allowed per cell before thinning starts.")
        @Config.RangeInt(min = 1, max = 1024)
        public int densityBudgetPerCell = 12;

        @Config.Comment("Crowds closer than this (blocks) are never thinned.")
        @Config.RangeDouble(min = 0, max = 256)
        public double densityMinDistance = 10;

        @Config.Comment("Only entities within this distance are counted for crowd detection.")
        @Config.RangeDouble(min = 16, max = 512)
        public double densityScanRange = 160;

        @Config.Comment("Over-budget entities: SIMPLIFY = draw at LOD2 (or LOD3 impostor if enabled), HIDE = skip entirely (stable selection, no flicker).")
        public DensityMode densityMode = DensityMode.HIDE;

        // ---- exemptions
        @Config.Comment("Never cull glowing entities (spectral arrows, /effect glowing).")
        public boolean exemptGlowing = true;

        @Config.Comment("Never cull bosses (Wither, Ender Dragon, modded bosses that report isNonBoss=false).")
        public boolean exemptBosses = true;

        @Config.Comment("Never cull entities whose name tag is always shown.")
        public boolean exemptAlwaysNamed = true;

        @Config.Comment("Never cull whatever you are riding or what is riding you.")
        public boolean exemptRiding = true;
    }

    public enum DensityMode { SIMPLIFY, HIDE }

    public static final class Occlusion {
        @Config.Comment("Raycast occlusion culling on a background thread. Complements Relictium's chunk culling with block precision.")
        public boolean enabled = true;

        @Config.Comment("Occlusion-cull entities.")
        public boolean cullEntities = true;

        @Config.Comment("Occlusion-cull block entities.")
        public boolean cullTileEntities = true;

        @Config.Comment("Only objects within this many blocks are tested.")
        @Config.RangeInt(min = 8, max = 512)
        public int range = 96;

        @Config.Comment("Objects closer than this are never occlusion-culled.")
        @Config.RangeDouble(min = 0, max = 64)
        public double minDistance = 3;

        @Config.Comment("Milliseconds the thread sleeps between passes. Lower = less pop-in, more CPU.")
        @Config.RangeInt(min = 1, max = 500)
        public int passIntervalMs = 8;

        @Config.Comment("A 'hidden' result older than this (ms) is ignored, so nothing stays hidden if the thread stalls.")
        @Config.RangeInt(min = 50, max = 5000)
        public int resultLifetimeMs = 300;

        @Config.Comment("Boxes larger than this on any axis (multiblocks, giant mobs) are always treated as visible.")
        @Config.RangeDouble(min = 1, max = 256)
        public double maxObjectSize = 24;

        @Config.Comment("Extra padding (blocks) around entity boxes, plus 3 ticks of their motion, to hide result latency.")
        @Config.RangeDouble(min = 0, max = 4)
        public double entityPadding = 0.3;

        @Config.Comment("Also test face centres of objects larger than 1.5 blocks (fewer false culls through windows, a bit more cost).")
        public boolean sampleFaceCenters = true;

        @Config.Comment("Occlusion-cull particles behind walls (tested per small grid cell, see particles.densityCellSize).")
        public boolean cullParticles = true;

        @Config.Comment("Cave/terrain culling: skip drawing Relictium chunk sections (16x16x16) that are fully hidden behind solid "
                + "blocks, e.g. caves under the surface. Works with Relictium, OptiFine or the vanilla renderer. Turn off if you ever see holes in the world.")
        public boolean cullTerrain = true;

        @Config.Comment("Terrain sections further than this (blocks) are never culled by Simplify. 0 = your render distance.")
        @Config.RangeInt(min = 0, max = 1024)
        public int terrainMaxDistance = 0;

        @Config.Comment("Terrain sections closer than this (blocks) are never culled by Simplify.")
        @Config.RangeDouble(min = 0, max = 128)
        public double terrainNearDistance = 2;

        @Config.Comment({"Extra blocks around each section's geometry that the line-of-sight test also treats as part of it.",
                "0 (default) = exact: a section counts as visible only if a line of sight reaches the air right next to its",
                "geometry. 1 = the old, looser test (sections just under the ground surface counted as visible)."})
        @Config.RangeInt(min = 0, max = 2)
        public int sectionMargin = 0;

        @Config.Comment("Milliseconds per pass the culling thread may spend re-testing terrain sections. Sections that need it "
                + "most (never tested, camera moved away from them, nearest first) go first; the rest continue next pass.")
        @Config.RangeInt(min = 2, max = 500)
        public int terrainBudgetMs = 30;

        @Config.Comment({"While moving, terrain is tested from points along your predicted path for this many seconds ahead,",
                "so results stay valid as you travel (mounts, elytra, horses). Hidden = hidden from the whole path."})
        @Config.RangeDouble(min = 0, max = 5)
        public double predictAheadSeconds = 1.0;

        @Config.Comment("Longest predicted path (blocks). 0 = half your render distance (256 blocks at 32 chunks).")
        @Config.RangeInt(min = 0, max = 1024)
        public int predictDistance = 0;

        @Config.Comment({"Buried sections: a section hidden behind at least this many solid blocks on every line of sight",
                "(caves inside the ground or a mountain) stays culled while you move, instead of waiting to be re-tested.",
                "0 = off."})
        @Config.RangeInt(min = 0, max = 16)
        public int buriedDepth = 4;

        @Config.Comment({"How far you may travel before a buried section is re-checked, as a fraction of its distance",
                "(0.2 = 20 blocks for a section 100 blocks away). It is re-tested continuously anyway."})
        @Config.RangeDouble(min = 0, max = 1)
        public double buriedDriftRatio = 0.2;

        @Config.Comment({"Flood fill (recommended): an exact block-by-block check of what can be seen at all from where you are,",
                "out to floodRadius blocks. Stays valid while you move (no re-checks to wait for): inside buildings,",
                "towers and caves nearly everything you can't see is culled at once, even while walking or flying."})
        public boolean floodFill = true;

        @Config.Comment({"Occluder map (recommended): many times a second, draws a small all-around depth map of the terrain around",
                "where you are about to be and hides every section it proves hidden. Its cost doesn't grow with render distance",
                "or with how many sections there are, so culling keeps up while walking, flying or riding."})
        public boolean occluderMap = true;

        @Config.Comment("How far (blocks) terrain is drawn into the occluder map as something that can hide what's behind it.")
        @Config.RangeInt(min = 32, max = 256)
        public int occluderRange = 128;

        @Config.Comment({"Occluder map safety margin (blocks): only blocks at least this deep inside solid terrain hide things in the",
                "map, which is what makes it safe to use for a moment while you move. Higher: stays valid longer, culls a bit less."})
        @Config.RangeInt(min = 1, max = 4)
        public int occluderShrink = 1;

        @Config.Comment({"Strict culling (default): if it can't be seen from where you are, it isn't drawn - even behind a single",
                "block - and moving never brings hidden things back 'just in case'. Hidden things are re-checked continuously and",
                "come back the moment they can be seen (a frame or two late at worst while moving fast).",
                "Off: the older cautious mode that briefly draws more while you move, so nothing can ever pop in late."})
        public boolean strictCulling = true;

        @Config.Comment({"View culling (with strict culling): a section you could only see through a gap that isn't on your screen",
                "(e.g. a window behind you while you face a wall) isn't drawn. Re-checked as you turn."})
        public boolean viewCulling = true;

        @Config.Comment({"Fog culling: underwater, in lava, when blind (or under any mod's thick fog), terrain past the point where",
                "the fog is completely opaque isn't drawn. It's pure fog colour there, so nothing on screen changes."})
        public boolean fogCulling = true;

        @Config.Comment("How far (blocks) the flood fill reaches around you. Further sections use the ray test.")
        @Config.RangeInt(min = 16, max = 128)
        public int floodRadius = 64;

        @Config.Comment({"Parallax margin (blocks). Each hidden section remembers how far you can move before any of its lines of",
                "sight could shift past the block that blocks it by more than this. Something behind a wall right in front",
                "of you: re-checked after a fraction of a block. A cave sealed far away: after many blocks.",
                "Lower = reacts sooner (less pop-in), higher = keeps culling longer while moving."})
        @Config.RangeDouble(min = 0.1, max = 2)
        public double parallaxMargin = 0.5;

        @Config.Comment("Smallest movement (blocks) any hidden section tolerates before it is re-checked.")
        @Config.RangeDouble(min = 0, max = 4)
        public double minHiddenTolerance = 0.25;

        @Config.Comment({"Also treat blocks that render as a full solid cube as see-through-proof even if their mod doesn't",
                "flag them as opaque (some modded rocks, ores and building blocks)."})
        public boolean fullCubesOcclude = true;

        @Config.Comment("Slabs and stairs block lines of sight where they are solid (exact shape), instead of counting as see-through.")
        public boolean partialBlocksOcclude = true;

        @Config.Comment("Threads used for terrain culling. 0 = automatic (half your CPU threads, at most 6).")
        @Config.RangeInt(min = 0, max = 16)
        public int terrainThreads = 0;

        @Config.Comment("Particle and terrain results are ignored once the camera has moved this far (blocks) from where they were "
                + "computed, until the next pass catches up. Prevents holes while moving. For terrain this grows with "
                + "distance (x1 up to 32 blocks away, x2 at 64, x4 at 128...).")
        @Config.RangeDouble(min = 0.1, max = 16)
        public double maxCameraDrift = 1.0;

        /** Render distance in blocks. */
        public static double renderBlocks() {
            try {
                return net.minecraft.client.Minecraft.getMinecraft().gameSettings.renderDistanceChunks * 16.0;
            } catch (Throwable t) {
                return 192;
            }
        }

        public double terrainRangeBlocks() {
            return terrainMaxDistance > 0 ? terrainMaxDistance : renderBlocks() + 16;
        }

        public double predictBlocks() {
            return predictDistance > 0 ? predictDistance : Math.max(24, renderBlocks() / 2);
        }
    }

    public static final class TileEntities {
        @Config.Comment("Distance culling for block entities.")
        public boolean distanceCulling = true;

        @Config.Comment("Multiplier on each block entity's own max render distance. 1.0 = vanilla.")
        @Config.RangeDouble(min = 0.05, max = 1.0)
        public double distanceMultiplier = 0.85;

        @Config.Comment("Block entity class names (or prefixes ending with *) never culled by Simplify.")
        public String[] neverCull = new String[]{"net.minecraft.tileentity.TileEntityBeacon", "net.minecraft.tileentity.TileEntityEndGateway"};
    }

    public static final class Particles {
        @Config.Comment("Particles further than this (blocks) are not rendered. 0 = unlimited.")
        @Config.RangeDouble(min = 0, max = 512)
        public double renderDistance = 64;

        @Config.Comment("Render-time thinning of particles packed into one cell.")
        public boolean densityLodEnabled = true;

        @Config.Comment("Cell size (blocks) for render-time thinning and the spawn cap.")
        @Config.RangeInt(min = 1, max = 32)
        public int densityCellSize = 2;

        @Config.Comment("Particles allowed per cell before render-time thinning starts.")
        @Config.RangeInt(min = 1, max = 16384)
        public int densityBudgetPerCell = 48;

        @Config.Comment("Hard cap on live particles per cell; extra spawns are dropped before they ever tick. 0 = off.")
        @Config.RangeInt(min = 0, max = 16384)
        public int spawnCapPerCell = 160;

        @Config.Comment("Global cap on live particles. 0 = vanilla behaviour (16384 per layer).")
        @Config.RangeInt(min = 0, max = 200000)
        public int globalCap = 8000;

        @Config.Comment("Adaptive particle LOD: when more particles than this would be drawn, the nearest half of the budget "
                + "are always drawn and the rest are thinned out evenly (stable, no flicker) so roughly this many are drawn. 0 = off.")
        @Config.RangeInt(min = 0, max = 100000)
        public int adaptiveBudget = 1500;

        @Config.Comment("Particle class names (or prefixes ending with *) never culled, limited or GPU-batched.")
        public String[] neverTouch = new String[0];
    }

    public static final class Gpu {
        @Config.Comment("EXPERIMENTAL. Expand particles on the GPU with a compute shader + SSBOs. Needs OpenGL 4.3; falls back automatically.")
        public boolean computeParticles = false;

        @Config.Comment("Particles smaller than this many pixels on screen are discarded on the GPU. 0 = off.")
        @Config.RangeDouble(min = 0, max = 16)
        public double minParticlePixels = 0.75;

        @Config.Comment("Use the GPU path only when at least this many particles were drawn last frame (below that the normal path is faster).")
        @Config.RangeInt(min = 0, max = 100000)
        public int minGpuParticles = 2000;
    }

    public static final class Debug {
        @Config.Comment("Show Simplify info on the F3 screen.")
        public boolean f3Overlay = true;

        @Config.Comment("Which side of the F3 screen to use.")
        public Side f3Side = Side.RIGHT;

        @Config.Comment("F3: line with which features are on/off.")
        public boolean f3ShowFeatures = true;

        @Config.Comment("F3: entity statistics.")
        public boolean f3ShowEntities = true;

        @Config.Comment("F3: block entity statistics.")
        public boolean f3ShowTileEntities = true;

        @Config.Comment("F3: occlusion thread statistics.")
        public boolean f3ShowOcclusion = true;

        @Config.Comment("F3: particle statistics.")
        public boolean f3ShowParticles = true;

        @Config.Comment("F3: GPU path and debug mode status.")
        public boolean f3ShowDebugModes = true;

        @Config.Comment("Wireframe mode state (toggled by its key). Saved so it survives restarts only if you want; usually leave false.")
        public boolean wireframe = false;

        @Config.Comment("Line width in wireframe mode.")
        @Config.RangeDouble(min = 0.5, max = 10)
        public double wireframeLineWidth = 1.0;

        @Config.Comment("Also draw the first-person hand in wireframe.")
        public boolean wireframeIncludeHand = false;

        @Config.Comment({"Inspector (shown with cull boxes or wireframe on): also outline the sections that ARE drawn, coloured by why",
                "(green = tested visible, yellow = re-check due, orange = not tested yet). Culled ones are always outlined, and",
                "drawn sections an exact check proves can't be seen get a bright cyan box with a cross."})
        public boolean inspectorShowDrawn = true;

        @Config.Comment("Inspector panel in the top-right corner (colour key, counts, camera, the section under the crosshair) when cull boxes or wireframe are on.")
        public boolean inspectorPanel = true;

        @Config.Comment({"Inspector detail. Off (default): a clean view - green boxes around what's drawn, a cyan box with a cross",
                "for anything drawn that can't be seen (a bug), a white box on what you're looking at, and a 2-3 line panel.",
                "On: every section coloured by its reason, all sight lines, and the full panel (F3 always shows the full panel)."})
        public boolean inspectorDetailed = false;

        @Config.Comment("Frozen culling camera: draw a thin green line from it to the spot where it can see each drawn section (shows HOW it sees it).")
        public boolean inspectorSightLines = true;

        @Config.Comment("Cull-box mode state (toggled by its key): draws boxes through walls around everything Simplify culled this frame. "
                + "Red = occluded, yellow = density, blue = distance.")
        public boolean cullBoxes = false;

        @Config.Comment("Cull-box mode: also outline LOD1 (green), LOD2 (cyan) and LOD3/impostor (purple) entities.")
        public boolean cullBoxesShowLod = true;

        @Config.Comment("Preview: force every LOD-eligible entity to this level regardless of distance (0-3). -1 = normal behaviour.")
        @Config.RangeInt(min = -1, max = 3)
        public int forceLod = -1;

        @Config.Comment("Cull-box mode: maximum boxes drawn per frame.")
        @Config.RangeInt(min = 16, max = 20000)
        public int cullBoxesMax = 2000;

        @Config.Comment("Cull-box line width.")
        @Config.RangeDouble(min = 0.5, max = 10)
        public double cullBoxLineWidth = 2.0;
    }

    public enum Side { LEFT, RIGHT }

    public static final class Menu {
        @Config.Comment("Add a Simplify settings button to the pause (Esc) menu.")
        public boolean pauseMenuButton = true;

        @Config.Comment("Also add a 'Move FPS Counter' button under it.")
        public boolean fpsEditButton = true;

        @Config.Comment("Where the button goes. BELOW_MENU = centred under the vanilla buttons.")
        public ButtonPosition buttonPosition = ButtonPosition.BELOW_MENU;

        @Config.Comment("Button text.")
        public String buttonText = "Simplify Settings";

        @Config.Comment("Button width in GUI pixels.")
        @Config.RangeInt(min = 40, max = 400)
        public int buttonWidth = 200;

        @Config.Comment("Extra vertical offset in GUI pixels (positive = down).")
        @Config.RangeInt(min = -500, max = 500)
        public int buttonOffsetY = 0;
    }

    public static final class Leaves {
        @Config.Comment("OFF = vanilla. SMART = hide a leaf face when the leaf it touches is covered by another leaf or solid block "
                + "behind it (canopies look the same from outside, far fewer faces). HOLLOW = hide every face between two leaves "
                + "(fastest, trees look hollow from inside). INTERIOR = leaf blocks completely surrounded by leaves (or solid blocks) "
                + "get no geometry at all, and the outer layer stops drawing its faces into them; the outer layer is drawn as "
                + "usual. Works for modded leaves that extend vanilla's leaves class.")
        public LeafMode mode = LeafMode.INTERIOR;
    }

    public enum LeafMode { OFF, SMART, HOLLOW, INTERIOR }

    public static final class Server {
        @Config.Comment({"Keep the built-in server's ticks under targetTickMs: world generation only gets the time the rest of",
                "the tick leaves over (chunks right around you are always generated). Terrain still arrives, spread out",
                "instead of freezing the server for 100-200 ms per tick."})
        public boolean adaptiveGeneration = true;

        @Config.Comment("Tick time (ms) to aim for. 50 ms = 20 TPS.")
        @Config.RangeInt(min = 20, max = 50)
        public int targetTickMs = 45;

        @Config.Comment("World generation always gets at least this much per tick (ms, on average), even when the server is busy.")
        @Config.RangeInt(min = 1, max = 50)
        public int minGenerationMs = 4;

        @Config.Comment("Chunks within this many chunks of you are always generated at once, whatever the budget.")
        @Config.RangeInt(min = 0, max = 8)
        public int alwaysGenerateRadius = 3;

        @Config.Comment({"Generate NEW chunks only within this many chunks of you (already generated chunks still load and show",
                "out to your full render distance). Generating Dregora terrain 32 chunks out is the biggest source of",
                "singleplayer lag. 0 = up to your render distance (vanilla)."})
        @Config.RangeInt(min = 0, max = 64)
        public int generationDistance = 16;

        @Config.Comment({"Mobs far from you (and not fighting, ridden, tamed, a boss or in alwaysTick) only run their AI every",
                "distantMobTickInterval ticks. Inspired by Spigot's 'entity activation range'."})
        public boolean throttleDistantMobs = true;

        @Config.Comment("Blocks from the nearest player beyond which mobs count as distant.")
        @Config.RangeInt(min = 16, max = 256)
        public int mobActiveRange = 40;

        @Config.Comment("Distant mobs tick once every this many ticks.")
        @Config.RangeInt(min = 2, max = 20)
        public int distantMobTickInterval = 4;

        @Config.Comment({"Full-speed distance (chunks). In singleplayer the server simulates every loaded chunk out to your render",
                "distance (32 chunks = ~4200 chunks of mobs and machines). Beyond this distance mobs tick every",
                "farMobTickInterval ticks and block entities every farBlockEntityTickInterval ticks. Vanilla already",
                "stops random block updates (crops, leaves) beyond 8 chunks. 0 = off."})
        @Config.RangeInt(min = 0, max = 64)
        public int fullSpeedDistance = 8;

        @Config.Comment("Mobs beyond fullSpeedDistance tick once every this many ticks (20 = once a second).")
        @Config.RangeInt(min = 1, max = 100)
        public int farMobTickInterval = 20;

        @Config.Comment("Block entities (furnaces, machines, spawners...) beyond fullSpeedDistance tick once every this many ticks. 1 = always.")
        @Config.RangeInt(min = 1, max = 100)
        public int farBlockEntityTickInterval = 4;

        @Config.Comment("Mob classes that always tick at full rate (same matching rules as entities.neverLod).")
        public String[] alwaysTick = new String[]{"com.github.alexthe666.iceandfire.entity.EntityDragonBase"};

        @Config.Comment({"Autosave (every 45 s) writes chunks a few milliseconds per tick instead of all at once (over a second",
                "with thousands of chunks loaded). Saving when you quit is unchanged."})
        public boolean spreadAutosave = true;

        @Config.Comment("Milliseconds per tick the spread autosave may use.")
        @Config.RangeInt(min = 1, max = 50)
        public int autosaveMsPerTick = 4;

        @Config.Comment("F3: show where the server's tick time goes.")
        public boolean f3ServerBreakdown = true;
    }

    public static final class Chunks {
        @Config.Comment("Generate and send chunks in front of you (movement direction when moving fast, otherwise where you look) "
                + "before chunks behind you. New terrain appears sooner where you're heading.")
        public boolean prioritizeAhead = true;

        @Config.Comment("How strongly chunks behind you are pushed back in the queue: a chunk directly behind counts as (1 + this) "
                + "times further away. 0 = plain distance like vanilla.")
        @Config.RangeDouble(min = 0, max = 10)
        public double aheadWeight = 2.0;

        @Config.Comment("Milliseconds per server tick the built-in server may spend generating/loading chunks. Vanilla: 50. "
                + "Higher = terrain arrives faster, but mobs/machines lag more while new terrain is being generated.")
        @Config.RangeInt(min = 5, max = 500)
        public int generationBudgetMs = 50;

        @Config.Comment("Maximum new chunks generated/loaded per server tick. Vanilla: 49.")
        @Config.RangeInt(min = 1, max = 1000)
        public int maxChunksPerTick = 49;
    }

    public static final class Hud {
        @Config.Comment("Show a large FPS counter on screen.")
        public boolean fpsCounter = true;

        @Config.Comment("Where the counter sits. CUSTOM uses fpsX/fpsY, set by dragging it in the 'Move FPS Counter' screen "
                + "(pause menu button or its key).")
        public Corner fpsPosition = Corner.TOP_LEFT;

        @Config.Comment("CUSTOM position: left edge as a fraction of the screen width (0 = left, 1 = right).")
        @Config.RangeDouble(min = 0, max = 1)
        public double fpsX = 0.01;

        @Config.Comment("CUSTOM position: top edge as a fraction of the screen height (0 = top, 1 = bottom).")
        @Config.RangeDouble(min = 0, max = 1)
        public double fpsY = 0.01;

        @Config.Comment("Text size multiplier.")
        @Config.RangeDouble(min = 0.5, max = 6)
        public double fpsScale = 2.0;

        @Config.Comment("Also show the frame time in milliseconds.")
        public boolean fpsShowFrameTime = true;

        @Config.Comment("Also show the 1% low (the FPS of the slowest 1% of frames over the last few seconds; shows stutter).")
        public boolean fpsShowOnePercentLow = true;

        @Config.Comment("DYNAMIC = green at 60+, yellow at 30-59, red below 30. FIXED = always fpsColor.")
        public FpsColorMode fpsColorMode = FpsColorMode.DYNAMIC;

        @Config.Comment("Text colour for FIXED mode, as hex RRGGBB.")
        public String fpsColor = "FFFFFF";

        @Config.Comment("Draw a dark background behind the counter.")
        public boolean fpsBackground = true;

        @Config.Comment("Hide the counter while the F3 screen is open.")
        public boolean fpsHideWithF3 = true;

        @Config.Comment("Offset from the corner in GUI pixels.")
        @Config.RangeInt(min = 0, max = 500)
        public int fpsMargin = 4;
    }

    public enum Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, CUSTOM }

    public enum FpsColorMode { DYNAMIC, FIXED }

    public enum ButtonPosition { BELOW_MENU, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    public static final class Misc {
        @Config.Comment("Frame cap while the window is not focused. 0 = off.")
        @Config.RangeInt(min = 0, max = 260)
        public int unfocusedFps = 30;

        @Config.Comment("Frame cap while the window is minimized. 0 = off.")
        @Config.RangeInt(min = 0, max = 260)
        public int minimizedFps = 5;
    }

    private SimplifyConfig() {
    }
}
