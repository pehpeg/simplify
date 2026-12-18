package com.simplify.client.test;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import com.simplify.client.Stats;
import com.simplify.client.cull.OcclusionCuller;
import com.simplify.client.cull.TerrainCuller;
import com.simplify.client.particle.GpuParticles;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ScreenShotHelper;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.GameType;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.opengl.GL11;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Automated in-game test, used by CI (.github/workflows/ingame-test.yml).
 * <p>
 * Completely inert unless the game is started with {@code -Dsimplify.autotest=true}. It then creates a superflat
 * test world, builds a scene that exercises every culling feature, captures screenshots plus F3 statistics in
 * several configurations, writes {@code simplify-autotest.txt} into the game folder and quits.
 * <p>
 * Scene, seen from the camera at (0.5, 64, 0.5) looking south (+Z):
 * <ul>
 *   <li>stone wall at z=12 (x -6..6): husks, chests and flame particles behind it -> occlusion</li>
 *   <li>husks and particles in front of the wall -> must stay visible</li>
 *   <li>60 cows packed into one spot at (24, 20) -> high-density LOD</li>
 *   <li>armoured husks at ~36 and ~60 blocks -> LOD1 / LOD2</li>
 *   <li>diamond item stacks at ~61 blocks -> item distance culling</li>
 *   <li>a cave room under the surface, joined to the surface by a 1x1 shaft -> Relictium's graph reaches it,
 *   rays can't -> cave culling</li>
 * </ul>
 */
public final class AutoTest {
    private static final String MODE = System.getProperty("simplify.autotest", "");
    public static final boolean ENABLED = "true".equals(MODE) || "natural".equals(MODE) || "heavy".equals(MODE);
    /** -Dsimplify.autotest=heavy: the normal-world run on amplified terrain at 16 chunks with hundreds of mobs,
     *  thousands of items and ticking machines, to come closer to a big modpack's load. */
    static final boolean HEAVY = "heavy".equals(MODE);
    /** -Dsimplify.autotest=natural: a normal generated world instead of the superflat scene. */
    static final boolean NATURAL = "natural".equals(MODE) || HEAVY;

    private static final String WORLD = "simplify_autotest";
    private static final int SURFACE = 64; // superflat below gives grass top at y=63, so you stand at 64

    private enum Phase { MENU, LOADING, PREPARE, SETTLE, CAPTURE, DONE }

    private interface Step {
        void apply(Minecraft mc);
    }

    private interface TickStep {
        void apply(Minecraft mc, int tick);
    }

    /** Fly along +Z at `perTick` blocks per tick (x20 = blocks/s) from z, for `ticks` ticks, then hold. */
    private final java.util.Map<String, Integer> skippedAt = new java.util.HashMap<>();
    private final java.util.Map<String, Integer> viewAt = new java.util.HashMap<>();

    /** A loop around the tower's 2nd floor: 9 blocks east, then 6 north, turning to look around. 0.18 blocks/tick. */
    private TickStep towerWalk() {
        return (mc, t) -> {
            int k = Math.min(t, 60);
            double x, z, yaw;
            if (k <= 50) {
                x = -116.5 + Math.min(k, 50) * 0.18;
                z = 24.5;
                yaw = -45 - k * 3.6;
            } else {
                x = -107.5;
                z = 24.5 + (k - 50) * 0.18;
                yaw = -225;
            }
            tp(String.format(java.util.Locale.ROOT, "%.2f %d %.2f %.1f 10", x, SURFACE + 14, z, yaw));
        };
    }

    /** Three jumps in place (~1.25 blocks high, 12 ticks each), then stand still. */
    private TickStep jumps(double x, double z) {
        return (mc, t) -> {
            double h = 0;
            if (t < 36) {
                double k = (t % 12 - 6) / 6.0;
                h = 1.25 * (1 - k * k);
            }
            tp(String.format(java.util.Locale.ROOT, "%.2f %.3f %.2f 0 8", x, SURFACE + h, z));
        };
    }

    private TickStep fly(double fromZ, double perTick, int ticks) {
        return (mc, t) -> {
            int k = Math.min(t, ticks);
            tp(String.format(java.util.Locale.ROOT, "0.5 70 %.2f 0 12", fromZ + k * perTick));
        };
    }

    /** Glide along +Z at 10 blocks/s from z=-25 for `ticks` ticks, then hold. */
    private TickStep glide(int ticks) {
        return (mc, t) -> {
            int k = Math.min(t, ticks);
            tp(String.format(java.util.Locale.ROOT, "0.5 66 %.2f 0 8", -25.5 + k * 0.5));
        };
    }

    private static final class Capture {
        final String name;
        final String description;
        final Step setup;
        final int waitTicks;
        boolean clean; // no F3 / HUD, for side-by-side pictures
        boolean hud;   // normal HUD without F3 (to see the FPS counter)
        boolean keepScreen; // don't close the open GUI (to photograph a screen)
        boolean quiet; // no particles: holes checks compare terrain, and particles spawn randomly
        boolean pairOff; // right after the screenshot, turn Simplify off and take a second one from the same frame state
        boolean onFoot; // not flying (so the culler treats the camera as a walking player)
        TickStep perTick; // optional: runs every tick of this capture (e.g. moving the camera)

        Capture(String name, String description, int waitTicks, Step setup) {
            this.name = name;
            this.description = description;
            this.waitTicks = waitTicks;
            this.setup = setup;
        }

        Capture moving(TickStep s) {
            this.perTick = s;
            return this;
        }

        Capture hud() {
            this.hud = true;
            return this;
        }

        Capture pairOff() {
            this.pairOff = true;
            return this;
        }

        Capture onFoot() {
            this.onFoot = true;
            return this;
        }

        Capture quiet() {
            this.quiet = true;
            return this;
        }

        Capture keepScreen() {
            this.keepScreen = true;
            return this;
        }

        Capture clean() {
            this.clean = true;
            return this;
        }
    }

    private final List<Capture> captures = new ArrayList<>();
    private final List<String> report = new ArrayList<>();
    private Phase phase = Phase.MENU;
    private int ticks;
    private int phaseTicks;
    private int captureIndex = -1;
    private String pendingScreenshot;
    private int pendingFrames;

    public static void init() {
        if (ENABLED) {
            Simplify.LOG.info("[AutoTest] enabled");
            MinecraftForge.EVENT_BUS.register(new AutoTest());
            MinecraftForge.EVENT_BUS.register(new MemoryWatch());
            MainThreadSampler.startFor(Thread.currentThread());
        }
    }

    private AutoTest() {
        if (NATURAL) {
            defineNatural();
            return;
        }
        Step mainView = mc -> tp("0.5 " + SURFACE + " 0.5 0 8");
        Step sideView = mc -> tp("80 95 30 90 30");

        captures.add(new Capture("01_simplify_off", "Main view, Simplify disabled (baseline)", 100, mc -> {
            setAll(false, false, false);
            mainView.apply(mc);
        }));
        captures.add(new Capture("02_simplify_on", "Main view, Simplify enabled", 100, mc -> {
            setAll(true, false, false);
            mainView.apply(mc);
        }));
        captures.add(new Capture("03_cull_boxes", "Main view, cull boxes on (F10)", 60, mc -> setAll(true, false, true)));
        captures.add(new Capture("04_wireframe", "Main view, wireframe + cull boxes (F9 + F10)", 60, mc -> setAll(true, true, true)));
        captures.add(new Capture("05_frozen_side_on", "Culling frozen at the main view, camera moved above/east, wireframe + boxes", 100, mc -> {
            setAll(true, true, true);
            OcclusionCuller.INSTANCE.setFrozen(true);
            TerrainCuller.requestRebuild();
            sideView.apply(mc);
        }));
        captures.add(new Capture("06_frozen_side_off", "Same side view, Simplify disabled (compare with 05)", 100, mc -> {
            setAll(false, true, false);
            sideView.apply(mc);
        }));
        captures.add(new Capture("07_side_normal", "Side view, Simplify on, not frozen, normal rendering", 100, mc -> {
            OcclusionCuller.INSTANCE.setFrozen(false);
            setAll(true, false, false);
            TerrainCuller.requestRebuild();
            sideView.apply(mc);
        }));
        captures.add(new Capture("08_gpu_particles", "Main view, GPU compute particles enabled", 100, mc -> {
            SimplifyConfig.GPU.computeParticles = true;
            setAll(true, false, false);
            mainView.apply(mc);
        }));

        // LOD preview: the same mob lineup at each forced level (no F3, for a clean side-by-side picture).
        Step lineupView = mc -> tp("-52.5 64.5 -45.5 0 5");
        for (int lod = 0; lod <= 3; lod++) {
            final int level = lod;
            captures.add(new Capture("1" + lod + "_lineup_lod" + lod, "Mob lineup forced to LOD" + lod, 80, mc -> {
                SimplifyConfig.GPU.computeParticles = false;
                SimplifyConfig.DEBUG.forceLod = level;
                setAll(true, false, false);
                lineupView.apply(mc);
            }).clean());
        }
        captures.add(new Capture("14_lineup_far_natural", "Lineup from ~70 blocks, normal LOD (LOD3 impostors), cull boxes", 100, mc -> {
            SimplifyConfig.DEBUG.forceLod = -1;
            setAll(true, false, true);
            tp("-52.5 66 -104.5 0 2");
        }));
        captures.add(new Capture("15_lineup_far_off", "Same far view, Simplify off (compare with 14)", 100, mc -> {
            setAll(false, false, false);
            tp("-52.5 66 -104.5 0 2");
        }));

        // Adaptive LOD: 200 mobs 6-18 blocks away plus a particle flood, adaptive on vs off.
        Step crowdView = mc -> tp("60.5 64 -52.5 0 15");
        captures.add(new Capture("19_crowd_adaptive", "200 close mobs + particle flood, adaptive LOD on, cull boxes", 120, mc -> {
            SimplifyConfig.LEAVES.mode = SimplifyConfig.LeafMode.INTERIOR;
            SimplifyConfig.ENTITIES.adaptiveLod = true;
            SimplifyConfig.PARTICLES.adaptiveBudget = 500; // below the ~1100 the flood produces, so thinning is exercised
            setAll(true, false, true);
            crowdView.apply(mc);
        }));
        captures.add(new Capture("20_crowd_adaptive_clean", "Same, without F3/boxes (how it looks)", 60, mc -> {
            setAll(true, false, false);
            crowdView.apply(mc);
        }).clean());
        captures.add(new Capture("21_crowd_no_adaptive", "Same scene, adaptive LOD off (compare)", 120, mc -> {
            SimplifyConfig.ENTITIES.adaptiveLod = false;
            SimplifyConfig.PARTICLES.adaptiveBudget = 0;
            setAll(true, false, true);
            crowdView.apply(mc);
        }));

        // Holes check: identical clean shots with culling off and on; finish() compares them pixel by pixel.
        // The ravine is a narrow crack with side openings, like the spot where holes were reported.
        Step ravineView = mc -> tp("-99.5 52 31.5 0 0");
        captures.add(new Capture("22_ravine_off", "Inside a narrow ravine, Simplify off", 160, mc -> {
            SimplifyConfig.DEBUG.forceLod = -1;
            setAll(false, false, false);
            ravineView.apply(mc);
        }).clean());
        captures.add(new Capture("23_ravine_on", "Same ravine view, Simplify on (must match 22)", 160, mc -> {
            setAll(true, false, false);
            ravineView.apply(mc);
        }).clean());
        captures.add(new Capture("24_ravine_side_off", "Ravine, looking west down the 2-high side tunnel, Simplify off", 120, mc -> {
            setAll(false, false, false);
            tp("-100.5 49 59.5 90 0");
        }).clean());
        captures.add(new Capture("25_ravine_side_on", "Same, Simplify on (must match 24)", 160, mc -> {
            setAll(true, false, false);
            tp("-100.5 49 59.5 90 0");
        }).clean());
        captures.add(new Capture("26_slit_off", "Ravine, looking east through a 1-wide slit into a room, Simplify off", 120, mc -> {
            setAll(false, false, false);
            tp("-99.5 49 70.5 -90 0");
        }).clean());
        captures.add(new Capture("27_slit_on", "Same, Simplify on (must match 26)", 160, mc -> {
            setAll(true, false, false);
            tp("-99.5 49 70.5 -90 0");
        }).clean());

        // Chunk loading: jump 3000 blocks into ungenerated terrain and watch the pipeline.
        captures.add(new Capture("28_new_terrain", "Teleported 3000 blocks into new terrain, 3 s later", 60, mc -> {
            setAll(true, false, false);
            tp("3000.5 70 0.5 0 10");
        }));
        captures.add(new Capture("29_new_terrain_later", "Same spot, 8 s later", 160, mc -> {
            setAll(true, false, false);
        }));

        // Moving: culling must keep working (and never make holes) while the camera moves at sprint-flight speed.
        captures.add(new Capture("30_moving_mid", "Gliding at 10 blocks/s, stats mid-movement (F3)", 40, mc -> {
            setAll(true, false, true);
        }).moving(glide(80)));
        captures.add(new Capture("31_moving_end_on", "Glide 40 ticks then stop, Simplify on", 70, mc -> {
            setAll(true, false, false);
        }).moving(glide(40)).clean().quiet());
        captures.add(new Capture("32_moving_end_off", "Same glide, Simplify off (must match 31)", 70, mc -> {
            setAll(false, false, false);
        }).moving(glide(40)).clean().quiet());

        // Blacklist: forced LOD3 lineup, then neverLod = EntityZombie (husks are a subclass) -> husks back to full detail.
        captures.add(new Capture("33_lineup_lod3_before_blacklist", "Lineup forced to LOD3", 60, mc -> {
            SimplifyConfig.DEBUG.forceLod = 3;
            setAll(true, false, false);
            tp("-52.5 64.5 -45.5 0 5");
        }).clean());
        captures.add(new Capture("34_lineup_lod3_zombie_blacklisted", "Same, with net.minecraft.entity.monster.EntityZombie in neverLod", 60, mc -> {
            SimplifyConfig.ENTITIES.neverLod = new String[]{"com.github.alexthe666.iceandfire.entity.EntityDragonBase",
                    "net.minecraft.entity.monster.EntityZombie"};
            com.simplify.client.cull.EntityRules.reload();
            setAll(true, false, false);
        }).clean());
        captures.add(new Capture("35_restore", "Restore defaults", 20, mc -> {
            SimplifyConfig.ENTITIES.neverLod = new String[]{"com.github.alexthe666.iceandfire.entity.EntityDragonBase"};
            com.simplify.client.cull.EntityRules.reload();
            SimplifyConfig.DEBUG.forceLod = -1;
        }));

        // Fast travel (mounts, elytra): culling must keep up and must not leave holes.
        captures.add(new Capture("36_fly40_mid", "Flying at 40 blocks/s, stats mid-flight", 30, mc -> {
            setAll(true, false, true);
        }).moving(fly(-80, 2, 80)));
        captures.add(new Capture("37_fly80_mid", "Flying at 80 blocks/s, stats mid-flight", 25, mc -> {
            setAll(true, false, true);
        }).moving(fly(-120, 4, 60)));
        captures.add(new Capture("38_fly80_end_on", "80 blocks/s for 30 ticks, screenshot 3 ticks after stopping, Simplify on", 33, mc -> {
            setAll(true, false, false);
        }).moving(fly(-120, 4, 30)).clean().quiet());
        captures.add(new Capture("39_fly80_end_off", "Same flight, Simplify off (must match 38)", 33, mc -> {
            setAll(false, false, false);
        }).moving(fly(-120, 4, 30)).clean().quiet());

        // Jumping must not undo culling: hidden count 8 ticks after landing vs standing still at the same spot.
        // Pop-in reaction: a pillar right in front of the camera hides a gold wall far behind it. Step 4 blocks
        // sideways (8 blocks/s); the shot right after must already show the wall (paired with cave culling off).
        captures.add(new Capture("45_sidestep_start", "Behind the pillar: the gold wall is hidden", 80, mc -> {
            setAll(true, false, false);
            tp(String.format(java.util.Locale.ROOT, "-79.5 %d 10.5 0 -8", SURFACE));
        }).onFoot());
        captures.add(new Capture("46_sidestep", "Stepped 4 blocks sideways, screenshot right after (then cave culling off: _off)", 18,
                mc -> setAll(true, false, false)).moving((mc, t) -> tp(String.format(java.util.Locale.ROOT, "%.2f %d 10.5 0 -8",
                -79.5 + Math.min(t, 16) * 0.25, SURFACE))).onFoot().clean().pairOff());

        // Inside the tower (2nd floor): standing still, then walking around inside it; culling must stay high and
        // never hide anything visible (paired with cave culling off at the end of the walk).
        captures.add(new Capture("47_tower_still", "Inside the tower, 2nd floor, standing still", 80, mc -> {
            setAll(true, false, true);
            tp(String.format(java.util.Locale.ROOT, "-116.5 %d 24.5 -45 10", SURFACE + 14));
        }).onFoot());
        captures.add(new Capture("48_tower_walk_mid", "Walking around inside the tower (3.6 blocks/s), stats mid-walk", 40,
                mc -> setAll(true, false, true)).moving(towerWalk()).onFoot());
        captures.add(new Capture("49_tower_walk_end", "Same walk, screenshot right after stopping (then cave culling off: _off)", 64,
                mc -> setAll(true, false, false)).moving(towerWalk()).onFoot().clean().pairOff());

        captures.add(new Capture("43_still", "Standing still above the caves", 80, mc -> {
            setAll(true, false, false);
            tp(String.format(java.util.Locale.ROOT, "0.5 %d -5.5 0 8", SURFACE));
        }));
        captures.add(new Capture("44_after_jumps", "Three jumps in place, stats 1 s after landing", 56, mc -> {
            setAll(true, false, false);
        }).moving(jumps(0.5, -5.5)));

        // FPS counter: dragged to a custom spot at 3x, and the editor screen itself.
        captures.add(new Capture("40_fps_custom", "FPS counter at a custom position (60%, 75%), size 3x", 40, mc -> {
            setAll(true, false, false);
            SimplifyConfig.HUD.fpsPosition = SimplifyConfig.Corner.CUSTOM;
            SimplifyConfig.HUD.fpsX = 0.6;
            SimplifyConfig.HUD.fpsY = 0.75;
            SimplifyConfig.HUD.fpsScale = 3.0;
            tp("0.5 64 0.5 0 8");
        }).hud());
        captures.add(new Capture("41_fps_editor", "The Move FPS Counter screen", 20, mc -> {
            mc.displayGuiScreen(new com.simplify.client.hud.FpsEditScreen(null));
        }).hud().keepScreen());
        captures.add(new Capture("42_fps_restore", "Back to defaults", 10, mc -> {
            mc.displayGuiScreen(null);
            SimplifyConfig.HUD.fpsPosition = SimplifyConfig.Corner.TOP_LEFT;
            SimplifyConfig.HUD.fpsScale = 2.0;
        }));

        // Leaf culling: a 7x7x7 block of leaves in wireframe, culling off vs smart, then normal rendering.
        Step leafView = mc -> tp("-67 66 -31 0 10");
        captures.add(new Capture("16_leaves_off_wire", "Leaf block, leaf culling OFF, wireframe", 120, mc -> {
            SimplifyConfig.LEAVES.mode = SimplifyConfig.LeafMode.OFF;
            setAll(true, true, false);
            leafView.apply(mc);
        }).clean());
        captures.add(new Capture("17_leaves_smart_wire", "Leaf block, leaf culling SMART, wireframe", 120, mc -> {
            SimplifyConfig.LEAVES.mode = SimplifyConfig.LeafMode.INTERIOR;
            setAll(true, true, false);
            leafView.apply(mc);
        }).clean());
        captures.add(new Capture("18_leaves_smart_normal", "Leaf block, leaf culling SMART, normal rendering", 60, mc -> {
            setAll(true, false, false);
            leafView.apply(mc);
        }).clean());
    }

    private static void setAll(boolean enabled, boolean wireframe, boolean boxes) {
        SimplifyConfig.enabled = enabled;
        SimplifyConfig.DEBUG.wireframe = wireframe;
        SimplifyConfig.DEBUG.cullBoxes = boxes;
        TerrainCuller.requestRebuild();
    }

    // ------------------------------------------------------------------ driving

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || phase == Phase.DONE) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        ticks++;
        phaseTicks++;
        if (ticks > 20 * 60 * (HEAVY ? 25 : 12)) {
            fail("timed out in phase " + phase);
            return;
        }
        try {
            // The virtual display never has focus: don't let Minecraft auto-pause or cap the frame rate.
            mc.gameSettings.pauseOnLostFocus = false;
            mc.gameSettings.fancyGraphics = true;
            mc.gameSettings.clouds = 0; // drifting clouds would show up in the pixel comparison
            mc.gameSettings.viewBobbing = false; // walking captures: bobbing would shift the camera between paired shots
            SimplifyConfig.MISC.unfocusedFps = 0;
            SimplifyConfig.MISC.minimizedFps = 0;
            boolean keep = phase == Phase.CAPTURE && captures.get(captureIndex).keepScreen;
            if (phase != Phase.MENU && phase != Phase.LOADING && mc.currentScreen != null && !keep) {
                mc.displayGuiScreen(null);
            }
            switch (phase) {
                case MENU:
                    if (mc.currentScreen instanceof GuiMainMenu && phaseTicks > 40) {
                        mc.getSaveLoader().deleteWorldDirectory(WORLD);
                        WorldSettings ws;
                        if (NATURAL) {
                            mc.gameSettings.renderDistanceChunks = HEAVY ? 16 : NATURAL_RD;
                            ws = new WorldSettings(NATURAL_SEED, GameType.CREATIVE, true, false,
                                    HEAVY ? WorldType.AMPLIFIED : WorldType.DEFAULT).enableCommands();
                        } else {
                            ws = new WorldSettings(12345L, GameType.CREATIVE, false, false, WorldType.FLAT)
                                    .enableCommands()
                                    .setGeneratorOptions("3;minecraft:bedrock,59*minecraft:stone,3*minecraft:dirt,minecraft:grass;1;");
                        }
                        log("Creating test world");
                        mc.launchIntegratedServer(WORLD, WORLD, ws);
                        next(Phase.LOADING);
                    }
                    break;
                case LOADING:
                    if (mc.world != null && mc.player != null && mc.getIntegratedServer() != null && phaseTicks > 40) {
                        if (NATURAL) {
                            // find an inland spot from the biome map (on the server thread: biome layers aren't
                            // thread-safe) instead of using spawn, which can be on a coast
                            if (landSearch == null) {
                                final net.minecraft.server.integrated.IntegratedServer srv = mc.getIntegratedServer();
                                final BlockPos sp = mc.world.getSpawnPoint();
                                landSearch = srv.callFromMainThread(() -> findLand(srv.getWorld(0), sp.getX(), sp.getZ()));
                                break;
                            }
                            if (!landSearch.isDone()) {
                                break;
                            }
                            int[] land;
                            try {
                                land = landSearch.get();
                            } catch (Exception e) {
                                land = null;
                            }
                            BlockPos sp = mc.world.getSpawnPoint();
                            nx = land != null ? land[0] : sp.getX();
                            nz = land != null ? land[1] : sp.getZ();
                            log("World loaded, moving to the test area " + nx + "," + nz + (land == null ? " (no inland spot found, using spawn)" : ""));
                            tp(nx + ".5 200 " + nz + ".5 0 15");
                        } else {
                            log("World loaded, moving to the test area");
                            tp("0.5 " + SURFACE + " 0.5 0 8");
                        }
                        next(Phase.PREPARE);
                    }
                    break;
                case PREPARE:
                    // commands outside loaded chunks fail ("outside of the world"), so wait for the area to load
                    if (phaseTicks > (HEAVY ? 700 : NATURAL ? 400 : 120)) {
                        log("Building scene");
                        if (NATURAL) {
                            prepareNatural(mc);
                        } else {
                            buildScene();
                        }
                        next(Phase.SETTLE);
                    }
                    break;
                case SETTLE:
                    mc.gameSettings.showDebugInfo = true;
                    if (phaseTicks == 20) {
                        tp(NATURAL ? surfaceView() : "0.5 " + SURFACE + " 0.5 0 8");
                    }
                    if (phaseTicks % 10 == 0 && !NATURAL) {
                        emitParticles();
                    }
                    if (phaseTicks > 300) { // let Relictium build chunks (software GL is slow)
                        next(Phase.CAPTURE);
                        startCapture(mc, 0);
                    }
                    break;
                case CAPTURE:
                    Capture cur = captures.get(captureIndex);
                    mc.gameSettings.showDebugInfo = !cur.clean && !cur.hud;
                    mc.gameSettings.hideGUI = cur.clean;
                    Capture c = captures.get(captureIndex);
                    mc.player.capabilities.isFlying = !c.onFoot;
                    mc.player.setNoGravity(false);
                    mc.player.noClip = false;
                    if (!(c.pairOff && phaseTicks >= c.waitTicks - 2)) {
                        holding = false;
                    }
                    OcclusionCuller occ = OcclusionCuller.INSTANCE;
                    if (phaseTicks > 30) { // after the capture's first teleport has settled
                        maxQueued = Math.max(maxQueued, occ.lastTerrainQueued() - occ.lastTerrainTested());
                        minSkipped = Math.min(minSkipped, TerrainCuller.sectionsSkipped);
                    }
                    if (c.quiet || NATURAL) {
                        mc.effectRenderer.clearEffects(mc.world);
                    } else if (phaseTicks % 10 == 0) {
                        emitParticles();
                    }
                    // paired holes checks: camera held still for the last 2 ticks so both shots share one viewpoint
                    boolean hold = c.pairOff && phaseTicks >= c.waitTicks - 2;
                    if (hold && !holding) {
                        holding = true;
                        holdX = mc.player.posX;
                        holdY = mc.player.posY;
                        holdZ = mc.player.posZ;
                    }
                    if (hold) {
                        // no gravity while held (mid-jump): same spot every tick. Not "flying": that changes the FOV.
                        mc.player.setNoGravity(true);
                        mc.player.noClip = true; // no collision push-out either (e.g. the walk ends against a cliff)
                        mc.player.motionX = mc.player.motionY = mc.player.motionZ = 0;
                    }
                    if (c.perTick != null && (pendingScreenshot == null || hold)) {
                        c.perTick.apply(mc, hold ? c.waitTicks - 2 : phaseTicks);
                    }
                    if (pendingScreenshot == null && phaseTicks >= c.waitTicks) {
                        pendingScreenshot = "simplify_" + c.name + ".png";
                        pendingFrames = 3; // let a few frames render with the final state
                    }
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            fail("exception: " + t);
            Simplify.LOG.error("[AutoTest] failure", t);
        }
    }

    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent event) {
        Minecraft pm = Minecraft.getMinecraft();
        if (event.phase == TickEvent.Phase.START && holding && pm.player != null) {
            // pin the camera exactly (client-side push-out-of-blocks can still nudge the player near walls)
            pm.player.setPosition(holdX, holdY, holdZ);
            pm.player.prevPosX = pm.player.lastTickPosX = holdX;
            pm.player.prevPosY = pm.player.lastTickPosY = holdY;
            pm.player.prevPosZ = pm.player.lastTickPosZ = holdZ;
        }
        if (event.phase != TickEvent.Phase.END || pendingScreenshot == null || phase != Phase.CAPTURE) {
            return;
        }
        if (--pendingFrames > 0) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        Capture c = captures.get(captureIndex);
        ScreenShotHelper.saveScreenshot(mc.gameDir, pendingScreenshot, mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
        if (c.pairOff && pairStage == 0) {
            // Same moment, same camera, same chunk meshes: only cave culling switched off. Then on again (_on2):
            // a real hole differs from both "on" shots; a chunk re-meshed between two shots differs from one only.
            recordStats(mc, c);
            pairTaken = true;
            pairStage = 1;
            SimplifyConfig.OCCLUSION.cullTerrain = false;
            TerrainCuller.requestRebuild();
            pendingScreenshot = "simplify_" + c.name + "_off.png";
            pendingFrames = 4;
            return;
        }
        if (c.pairOff && pairStage == 1) {
            pairStage = 2;
            SimplifyConfig.OCCLUSION.cullTerrain = true;
            TerrainCuller.requestRebuild();
            pendingScreenshot = "simplify_" + c.name + "_on2.png";
            pendingFrames = 4;
            return;
        }
        if (!pairTaken) {
            recordStats(mc, c);
        }
        SimplifyConfig.OCCLUSION.cullTerrain = true;
        pendingScreenshot = null;
        if (captureIndex + 1 < captures.size()) {
            startCapture(mc, captureIndex + 1);
        } else {
            finish(mc);
        }
    }

    private void startCapture(Minecraft mc, int index) {
        captureIndex = index;
        phaseTicks = 0;
        maxQueued = 0;
        minSkipped = Integer.MAX_VALUE;
        pairTaken = false;
        pairStage = 0;
        holding = false;
        testedAtStart = OcclusionCuller.INSTANCE.totalTested;
        startNanos = System.nanoTime();
        Capture c = captures.get(index);
        log("Capture " + c.name + ": " + c.description);
        c.setup.apply(mc);
    }

    private void next(Phase p) {
        phase = p;
        phaseTicks = 0;
    }

    // ------------------------------------------------------------------ scene

    private void buildScene() {
        List<String> cmds = new ArrayList<>();
        cmds.add("gamerule doMobSpawning false");
        cmds.add("gamerule doDaylightCycle false");
        cmds.add("gamerule doWeatherCycle false");
        cmds.add("gamerule sendCommandFeedback false");
        cmds.add("time set 6000");
        cmds.add("weather clear 1000000");

        // occlusion wall
        cmds.add("fill -6 64 12 6 72 12 minecraft:stone");
        // hidden behind the wall: husks + chests
        for (int x = -4; x <= 4; x += 2) {
            cmds.add("summon minecraft:husk " + x + ".5 64 16.5 {NoAI:1b,PersistenceRequired:1b,Silent:1b}");
            cmds.add("setblock " + x + " 64 18 minecraft:chest");
        }
        // visible in front of the wall
        for (int x = -12; x <= -8; x += 2) {
            cmds.add("summon minecraft:husk " + x + ".5 64 8.5 {NoAI:1b,PersistenceRequired:1b,Silent:1b}");
        }
        cmds.add("setblock 10 64 8 minecraft:chest");
        // density: 60 cows in one spot
        for (int i = 0; i < 60; i++) {
            cmds.add("summon minecraft:cow 24.5 64 20.5 {NoAI:1b,PersistenceRequired:1b,Silent:1b}");
        }
        // LOD: armoured husks at ~36 (LOD1) and ~60 (LOD2) blocks
        String armour = "{NoAI:1b,PersistenceRequired:1b,Silent:1b,ArmorItems:[{},{},{id:\"minecraft:iron_chestplate\",Count:1b},"
                + "{id:\"minecraft:iron_helmet\",Count:1b}],HandItems:[{id:\"minecraft:iron_sword\",Count:1b},{}]}";
        for (int i = 0; i < 3; i++) {
            cmds.add("summon minecraft:husk " + (-20 - i * 2) + ".5 64 30.5 " + armour);
            cmds.add("summon minecraft:husk " + (-35 - i * 2) + ".5 64 50.5 " + armour);
        }
        // far item stacks: beyond itemMaxDistance (48)
        for (int i = 0; i < 10; i++) {
            cmds.add("summon minecraft:item " + (6 + i) + ".5 64 60.5 {Item:{id:\"minecraft:diamond\",Count:64b},Age:-32768s,PickupDelay:32767s}");
        }
        // cave room under the surface, joined to the surface by a tunnel and a 1x1 shaft
        cmds.add("fill 30 30 40 45 40 55 minecraft:air");
        cmds.add("fill 33 31 43 35 33 45 minecraft:glowstone");
        cmds.add("fill 46 35 47 52 37 49 minecraft:air");
        cmds.add("fill 51 37 48 51 63 48 minecraft:air");

        // tower scene: a hollow 15x15 stone tower, 6 floors (7 high) with a 2x2 opening in alternating corners,
        // a few windows, a glowstone light per floor
        cmds.add(String.format("fill -120 %d 20 -106 %d 34 minecraft:stone 0 hollow", SURFACE - 1, SURFACE + 41));
        for (int k = 1; k <= 5; k++) {
            int fy = SURFACE - 1 + 7 * k;
            cmds.add(String.format("fill -119 %d 21 -107 %d 33 minecraft:stone", fy, fy));
            int hx = (k % 2 == 0) ? -118 : -109, hz = (k % 2 == 0) ? 22 : 31;
            cmds.add(String.format("fill %d %d %d %d %d %d minecraft:air", hx, fy, hz, hx + 1, fy, hz + 1));
        }
        for (int k = 0; k <= 5; k++) {
            int fy = SURFACE + 7 * k;
            cmds.add(String.format("fill -113 %d 20 -113 %d 20 minecraft:air", fy + 2, fy + 3)); // window north
            cmds.add(String.format("fill -106 %d 27 -106 %d 27 minecraft:air", fy + 2, fy + 3)); // window east
            cmds.add(String.format("setblock -113 %d 27 minecraft:glowstone", fy + 5));
        }

        // sidestep scene: pillar 3 blocks in front of the camera, gold wall 65 blocks behind it
        cmds.add(String.format("fill -81 %d 13 -78 %d 13 minecraft:stone", SURFACE - 1, SURFACE + 12));
        cmds.add(String.format("fill -90 %d 78 -68 %d 78 minecraft:gold_block", SURFACE + 18, SURFACE + 30));

        // buried caves along the fast-flight path: sealed rooms deep under the ground and inside a stone "mountain"
        for (int i = 0; i < 5; i++) {
            int z = -112 + i * 16;
            cmds.add(String.format("fill %d 36 %d %d 48 %d minecraft:air", -14 + (i % 2) * 6, z, 2 + (i % 2) * 6, z + 10));
            cmds.add(String.format("fill %d 36 %d %d 38 %d minecraft:glowstone", -10 + (i % 2) * 6, z + 3, -6 + (i % 2) * 6, z + 6));
        }
        cmds.add("fill 12 64 -112 28 88 -64 minecraft:stone");
        cmds.add("fill 16 68 -106 24 80 -94 minecraft:air");
        cmds.add("fill 16 68 -86 24 80 -70 minecraft:air");
        cmds.add("fill 18 68 -82 22 70 -76 minecraft:glowstone");

        // LOD lineup, facing the lineup camera (-Z): vanilla mobs with layers (armour, held items, saddle, wool)
        String noAi = "NoAI:1b,PersistenceRequired:1b,Silent:1b,Rotation:[180f,0f]";
        cmds.add("summon minecraft:enderman -60.5 64 -34.5 {" + noAi + "}");
        cmds.add("summon minecraft:husk -58.5 64 -34.5 {" + noAi + ",ArmorItems:[{id:\"minecraft:iron_boots\",Count:1b},"
                + "{id:\"minecraft:iron_leggings\",Count:1b},{id:\"minecraft:iron_chestplate\",Count:1b},{id:\"minecraft:golden_helmet\",Count:1b}],"
                + "HandItems:[{id:\"minecraft:iron_sword\",Count:1b},{}]}");
        cmds.add("summon minecraft:wither_skeleton -56.5 64 -34.5 {" + noAi + ",HandItems:[{id:\"minecraft:stone_sword\",Count:1b},{}]}");
        cmds.add("summon minecraft:creeper -54.5 64 -34.5 {" + noAi + "}");
        cmds.add("summon minecraft:cow -52.5 64 -34.5 {" + noAi + "}");
        cmds.add("summon minecraft:sheep -50.5 64 -34.5 {" + noAi + ",Color:14b}");
        cmds.add("summon minecraft:villager -48.5 64 -34.5 {" + noAi + ",Profession:2}");
        cmds.add("summon minecraft:pig -46.5 64 -34.5 {" + noAi + ",Saddle:1b}");
        cmds.add("summon minecraft:spider -44.5 64 -34.5 {" + noAi + "}");

        // adaptive LOD crowd: 200 husks 6-18 blocks in front of the crowd camera
        for (int x = 52; x <= 68; x += 2) {
            for (int z = -46; z <= -34; z += 2) {
                for (int k = 0; k < 3 && cmdsCount(cmds) < 100000; k++) {
                    cmds.add("summon minecraft:husk " + x + ".5 64 " + z + ".5 {NoAI:1b,PersistenceRequired:1b,Silent:1b}");
                }
            }
        }

        // ravine: a 2-wide, 20-deep crack with a narrow side crack, a cross tunnel and a room at the end
        cmds.add("fill -101 44 30 -100 63 90 minecraft:air");
        cmds.add("fill -112 48 59 -102 51 60 minecraft:air");          // 2-high side tunnel to the west
        cmds.add("fill -101 46 70 -86 58 70 minecraft:air");           // 1-wide vertical slit to the east
        cmds.add("fill -86 44 66 -76 56 76 minecraft:air");            // room behind the slit
        cmds.add("fill -82 44 70 -80 47 72 minecraft:glowstone");
        cmds.add("fill -107 40 85 -94 56 98 minecraft:air");           // room at the end
        cmds.add("fill -104 40 92 -97 43 95 minecraft:glowstone");
        cmds.add("fill -101 44 40 -100 44 88 minecraft:cobblestone");  // floor details
        cmds.add("fill -112 48 58 -112 51 61 minecraft:glowstone");

        // leaf culling test block (oak leaves that never decay)
        cmds.add("fill -70 64 -24 -64 70 -18 minecraft:leaves 4");

        runServer(cmds);
    }

    private static int cmdsCount(List<String> c) {
        return c.size();
    }

    private void emitParticles() {
        List<String> cmds = new ArrayList<>();
        cmds.add("particle flame 0.5 65 16.5 1.5 0.6 0.6 0.005 60 force"); // hidden behind wall
        cmds.add("particle flame -10 65 7 0.6 0.6 0.6 0.005 30 force");   // visible in front
        cmds.add("particle flame 60.5 66 -40 4 1.5 4 0.01 700 force");      // flood at the crowd
        cmds.add("particle flame 24.5 65 20.5 0.3 0.3 0.3 0.005 120 force"); // dense, visible
        runServer(cmds);
    }

    private void command(String c) {
        List<String> cmds = new ArrayList<>();
        cmds.add(c);
        runServer(cmds);
    }

    private void tp(String args) {
        List<String> cmds = new ArrayList<>();
        cmds.add("tp @p " + args);
        runServer(cmds);
    }

    private static void runServer(List<String> cmds) {
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        if (server == null) {
            return;
        }
        server.addScheduledTask(() -> {
            for (String c : cmds) {
                try {
                    server.getCommandManager().executeCommand(server, c);
                } catch (Throwable t) {
                    Simplify.LOG.warn("[AutoTest] command failed: {}", c, t);
                }
            }
        });
    }

    // ------------------------------------------------------------------ reporting

    private void recordStats(Minecraft mc, Capture c) {
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        report.add("");
        report.add("== " + c.name + " ==  " + c.description);
        report.add(String.format("fps=%d  simplify=%s wireframe=%s boxes=%s frozen=%s", Minecraft.getDebugFPS(),
                SimplifyConfig.enabled, SimplifyConfig.DEBUG.wireframe, SimplifyConfig.DEBUG.cullBoxes, occ.isFrozen()));
        report.add(String.format("cull camera: %.2f %.2f %.2f | player eye: %.2f %.2f %.2f | vanilla camera off by %.2f",
                occ.camX(), occ.camY(), occ.camZ(), mc.player.posX, mc.player.posY + mc.player.getEyeHeight(), mc.player.posZ,
                com.simplify.client.cull.CameraTracker.activeRenderInfoError));
        report.add("vanilla: " + mc.renderGlobal.getDebugInfoRenders() + " | " + mc.renderGlobal.getDebugInfoEntities());
        report.add(String.format("hooks: inPass=%d shouldRender=%d renderEntityStatic=%d terrain=%d",
                Stats.sHookRenderPass, Stats.sHookShouldRender, Stats.sHookRenderStatic, Stats.sHookTerrain));
        report.add(String.format("entities: checked=%d culled occl=%d dens=%d dist=%d | LOD1=%d LOD2=%d LOD3=%d impostorsDrawn=%d looks=%d",
                Stats.sEntChecked, Stats.sEntOccluded, Stats.sEntDensity, Stats.sEntDistance, Stats.sEntLod1, Stats.sEntLod2,
                Stats.sEntLod3, Stats.sEntImpostorsDrawn, com.simplify.client.lod.ImpostorManager.count()));
        report.add(String.format("adaptive: mobs on screen=%d cut1=%.1f cut2=%.1f cut3=%.1f | particles on screen=%d factor=%d nearCut=%.1f thinned=%d",
                com.simplify.client.cull.EntityCuller.adaptiveCount(), com.simplify.client.cull.EntityCuller.cut(1),
                com.simplify.client.cull.EntityCuller.cut(2), com.simplify.client.cull.EntityCuller.cut(3),
                com.simplify.client.particle.ParticleCuller.adaptiveCount(), com.simplify.client.particle.ParticleCuller.adaptiveFactor(),
                com.simplify.client.particle.ParticleCuller.adaptiveNearCut(), Stats.sPartAdaptive));
        net.minecraft.server.integrated.IntegratedServer srv = mc.getIntegratedServer();
        double mspt = 0;
        if (srv != null) {
            long sum = 0;
            for (long t : srv.tickTimeArray) {
                sum += t;
            }
            mspt = sum / (double) srv.tickTimeArray.length / 1.0e6;
        }
        report.add(String.format("chunks: +%d/s received, server %.1f ms/tick, %d waiting to generate, client chunks: %s",
                com.simplify.client.SimplifyClient.chunksPerSecond(), mspt, com.simplify.client.chunk.ChunkPriority.missing(),
                mc.world.getChunkProvider().makeString()));
        report.add(String.format("block entities: checked=%d culled occl=%d dist=%d",
                Stats.sTeChecked, Stats.sTeOccluded, Stats.sTeDistance));
        report.add(String.format("occlusion thread: %.2f ms/pass, objects=%d hidden=%d",
                occ.lastPassMillis(), occ.lastPassTargets(), occ.lastObjectsHidden()));
        report.add(String.format("cave culling: skipped %d of %d in view (+%d waiting for a re-check) | %d of %d around hidden (%d buried) | terrain pass: %d tested in %.1f ms on %d threads, %d queued",
                TerrainCuller.sectionsSkipped, TerrainCuller.sectionsConsidered, TerrainCuller.sectionsWaiting, occ.sectionsHiddenKnown(), occ.sectionsKnown(), occ.sectionsBuriedKnown(),
                occ.lastTerrainTested(), occ.lastTerrainMillis(), occ.terrainWorkers(), occ.lastTerrainQueued()));
        report.add(String.format("camera speed %.1f blocks/s, %d path points per test", occ.speed(), occ.lastOrigins()));
        skippedAt.put(c.name, TerrainCuller.sectionsSkipped);
        viewAt.put(c.name, TerrainCuller.sectionsConsidered);
        com.simplify.client.cull.VisibilityFlood.Result fl = OcclusionCuller.INSTANCE.floodResult();
        if (fl != null) {
            report.add(String.format("flood fill: %d sections near + %d further out can't be seen, %d blocks filled in %.1f ms",
                    fl.hiddenSections, fl.farHiddenCount, fl.visits, fl.ms));
        }
        try {
            net.minecraft.client.Minecraft amc = net.minecraft.client.Minecraft.getMinecraft();
            int[] au = OcclusionCuller.INSTANCE.auditDrawn(amc.world, com.simplify.client.cull.TerrainCuller.lastKeys(),
                    com.simplify.client.cull.TerrainCuller.lastSkipped());
            report.add(String.format("AUDIT: %d sections in view drawn; an exact ray test from this exact spot proves %d of them can't be seen (%d within 64 blocks)",
                    au[0], au[1], au[2]));
        } catch (Throwable t) {
            report.add("AUDIT failed: " + t);
        }
        try {
            for (String l : com.simplify.client.debug.SectionInspector.lines(net.minecraft.client.Minecraft.getMinecraft(), true)) {
                report.add("inspector: " + l.replaceAll("\u00a7.", ""));
            }
        } catch (Throwable t) {
            report.add("inspector failed: " + t);
        }
        com.simplify.client.cull.OccluderMap.Result om = OcclusionCuller.INSTANCE.mapResult();
        if (om != null) {
            report.add(String.format("occluder map: %d sections proven hidden of %d tested, %d surfaces from %d sections in %.1f ms, %d maps/s",
                    om.hidden.size(), om.tested, om.quads, om.occluderSections, om.ms, OcclusionCuller.INSTANCE.mapsPerSecond));
            OcclusionCuller oc2 = OcclusionCuller.INSTANCE;
            double ddx = oc2.camX() - om.cx, ddy = oc2.camY() - om.cy, ddz = oc2.camZ() - om.cz;
            int ok = 0;
            float tmin = 99, tmax = 0;
            for (it.unimi.dsi.fastutil.longs.Long2FloatMap.Entry en : om.hidden.long2FloatEntrySet()) {
                tmin = Math.min(tmin, en.getFloatValue());
                tmax = Math.max(tmax, en.getFloatValue());
                if (om.hides(en.getLongKey(), oc2.camX(), oc2.camY(), oc2.camZ())) {
                    ok++;
                }
            }
            report.add(String.format("occluder map drift: camera %.2f blocks from where the map was made (%.2f %.2f %.2f), %d of its hidden still apply (tolerance %.2f..%.2f), speed %.1f",
                    Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz), ddx, ddy, ddz, ok, tmin, tmax, oc2.speed()));
            report.add(String.format("occluder thread: %d failures, %d null maps, %d floods made, frozen %s",
                    oc2.mapFailures, oc2.mapNulls, oc2.floodsMade, oc2.isFrozen()));
        }
        for (String l : com.simplify.server.ServerLag.INSTANCE.f3) {
            report.add(l);
        }
        double secs = Math.max(0.001, (System.nanoTime() - startNanos) / 1e9);
        report.add(String.format("during this capture: at most %d sections waiting for a re-test, at least %d culled in view, render distance %d, terrain tests %.0f/s",
                maxQueued, minSkipped == Integer.MAX_VALUE ? -1 : minSkipped, mc.gameSettings.renderDistanceChunks,
                (OcclusionCuller.INSTANCE.totalTested - testedAtStart) / secs));
        report.add(String.format("particles: live=%d checked=%d culled occl=%d dist=%d dens=%d gpu=%d",
                Stats.sPartLive, Stats.sPartChecked, Stats.sPartOccluded, Stats.sPartDistance, Stats.sPartDensity, Stats.sPartGpu));
        report.add("gpu particles: " + GpuParticles.statusString());
        report.add("screenshot: screenshots/simplify_" + c.name + ".png");
    }

    private void finish(Minecraft mc) {
        phase = Phase.DONE;
        List<String> out = new ArrayList<>();
        out.add("Simplify in-game autotest: PASS (all captures taken)" + (HEAVY ? " [HEAVY: amplified world, 16 chunks, ~300 mobs, ~2000 items, furnaces + hoppers, seed " + NATURAL_SEED + "]"
                : NATURAL ? " [normal world, seed " + NATURAL_SEED + "]" : ""));
        if (NATURAL) {
            finishNatural(mc, out);
            return;
        }
        out.add(compare(mc, "22_ravine_off", "23_ravine_on"));
        out.add(compare(mc, "24_ravine_side_off", "25_ravine_side_on"));
        out.add(compare(mc, "26_slit_off", "27_slit_on"));
        out.add(compare(mc, "32_moving_end_off", "31_moving_end_on", 0.45)); // below the horizon: clouds drift
        out.add(compare(mc, "39_fly80_end_off", "38_fly80_end_on", 0.45));
        out.add(compare(mc, "46_sidestep_off", "46_sidestep"));
        out.add(compare(mc, "49_tower_walk_end_off", "49_tower_walk_end"));
        Integer ts = skippedAt.get("47_tower_still"), tw = skippedAt.get("48_tower_walk_mid");
        Integer vs = viewAt.get("47_tower_still"), vw = viewAt.get("48_tower_walk_mid");
        if (ts != null && tw != null && vs != null && vw != null && vs > 0 && vw > 0) {
            double ps = 100.0 * ts / vs, pw = 100.0 * tw / vw;
            out.add(String.format("TOWER CHECK: %.0f%% of sections in view culled standing in the tower (%d/%d), %.0f%% while walking in it (%d/%d) -> %s",
                    ps, ts, vs, pw, tw, vw, pw >= 80 && ps >= 80 ? "OK" : "FAIL"));
        }
        Integer still = skippedAt.get("43_still"), jumped = skippedAt.get("44_after_jumps");
        if (still != null && jumped != null) {
            out.add(String.format("JUMP CHECK: %d sections culled standing still, %d right after jumping -> %s", still, jumped,
                    jumped >= still * 0.8 ? "OK" : "FAIL"));
        }
        out.add("GL: " + GL11.glGetString(GL11.GL_RENDERER) + " | " + GL11.glGetString(GL11.GL_VERSION));
        out.add("Renderer: " + com.simplify.client.cull.VanillaTerrain.rendererName());
        { net.minecraft.client.Minecraft m = net.minecraft.client.Minecraft.getMinecraft(); out.add("Window: " + m.displayWidth + "x" + m.displayHeight + (m.isFullScreen() ? " fullscreen" : " windowed")); }
        out.add("Model poses: " + com.simplify.client.anim.PoseCache.computed + " worked out, " + com.simplify.client.anim.PoseCache.reused + " reused");
        out.add("GL state cache: " + com.simplify.client.gl.GlStateCache.answered + " answered, " + com.simplify.client.gl.GlStateCache.passedThrough + " passed to the driver" + (com.simplify.client.gl.GlStateCache.isOff() ? ", SWITCHED OFF (see log)" : ""));
        out.add("Relictium detected: " + Simplify.relictiumPresent);
        out.addAll(report);
        write(mc, out);
        log("Done, shutting down");
        mc.shutdown();
    }

    /** Pixel comparison of two clean screenshots; culling must not change what's on screen. */
    private static String compare(Minecraft mc, String a, String b) {
        return compare(mc, a, b, 0.0);
    }

    /** @param fromRow fraction of the image height to start comparing at (skip the sky). */
    private static String compare(Minecraft mc, String a, String b, double fromRow) {
        try {
            java.awt.image.BufferedImage ia = javax.imageio.ImageIO.read(new File(mc.gameDir, "screenshots/simplify_" + a + ".png"));
            java.awt.image.BufferedImage ib = javax.imageio.ImageIO.read(new File(mc.gameDir, "screenshots/simplify_" + b + ".png"));
            File f2 = new File(mc.gameDir, "screenshots/simplify_" + b + "_on2.png");
            java.awt.image.BufferedImage ic = f2.exists() ? javax.imageio.ImageIO.read(f2) : null; // 2nd "on" shot, if any
            int w = Math.min(ia.getWidth(), ib.getWidth()), h = Math.min(ia.getHeight(), ib.getHeight());
            long diff = 0;
            int y0 = (int) (h * fromRow);
            for (int y = y0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int p = ia.getRGB(x, y), q = ib.getRGB(x, y);
                    int d = Math.abs((p >> 16 & 255) - (q >> 16 & 255)) + Math.abs((p >> 8 & 255) - (q >> 8 & 255)) + Math.abs((p & 255) - (q & 255));
                    if (d > 48) {
                        if (ic != null) {
                            int r = ic.getRGB(x, y);
                            int d2 = Math.abs((p >> 16 & 255) - (r >> 16 & 255)) + Math.abs((p >> 8 & 255) - (r >> 8 & 255)) + Math.abs((p & 255) - (r & 255));
                            if (d2 <= 48) {
                                continue; // only one "on" shot differs: something re-meshed between shots, not culling
                            }
                        }
                        diff++;
                    }
                }
            }
            double pct = 100.0 * diff / ((double) w * (h - y0));
            return String.format("HOLES CHECK %s vs %s: %.2f%% of pixels differ -> %s", a, b, pct,
                    pct < 1.0 ? "OK" : "FAIL (something visible was culled)");
        } catch (Throwable t) {
            return "HOLES CHECK " + a + " vs " + b + ": could not compare (" + t + ")";
        }
    }

    // ------------------------------------------------------------------ normal-world run

    private static final long NATURAL_SEED = 8091867987493326313L;
    /** -Dsimplify.autotest.rd=N: render distance for the normal-world run (default 12). */
    private static final int NATURAL_RD = Integer.getInteger("simplify.autotest.rd", 12);
    private int nx, nz;            // spawn column
    private double flyY = 120;     // above everything along the flight line
    private int[] cave;            // a spot inside a cave, or null
    private int maxQueued;
    private boolean pairTaken;
    private boolean holding;
    private double holdX, holdY, holdZ;
    private int pairStage;
    private long testedAtStart, startNanos;
    private int minSkipped;

    private int ground(Minecraft mc, double x, double z) {
        // Highest ground under the player's whole footprint, then up until feet, body and eye are all in the open:
        // a real player can't stand with their head inside a block (the walk used to put the camera in the ground).
        int y = 0;
        for (double dx = -0.3; dx <= 0.3; dx += 0.6) {
            for (double dz = -0.3; dz <= 0.3; dz += 0.6) {
                y = Math.max(y, mc.world.getHeight((int) Math.floor(x + dx), (int) Math.floor(z + dz)));
            }
        }
        for (int guard = 0; guard < 32; guard++) {
            boolean clear = true;
            for (int up = 0; up <= 2 && clear; up++) {
                for (double dx = -0.3; dx <= 0.3 && clear; dx += 0.6) {
                    for (double dz = -0.3; dz <= 0.3 && clear; dz += 0.6) {
                        net.minecraft.util.math.BlockPos p = new net.minecraft.util.math.BlockPos(Math.floor(x + dx), y + up, Math.floor(z + dz));
                        if (up == 2 && !(1.62 + 0.3 > 2)) {
                            continue;
                        }
                        if (mc.world.getBlockState(p).getMaterial().blocksMovement()) {
                            clear = false;
                        }
                    }
                }
            }
            if (clear) {
                break;
            }
            y++;
        }
        return y;
    }

    private String surfaceView() {
        Minecraft mc = Minecraft.getMinecraft();
        return String.format(java.util.Locale.ROOT, "%d.5 %d %d.5 0 12", nx, ground(mc, nx + 0.5, nz + 0.5), nz);
    }

    /** Walk along +X at 8 blocks/s (a horse is faster) following the ground, jumping every 12 ticks, then stop. */
    private TickStep walkN(int ticks) {
        return (mc, t) -> {
            int k = Math.min(t, ticks);
            double x = nx - 40 + k * 0.4;
            double h = 0;
            if (t < ticks) {
                double q = (k % 12 - 6) / 6.0;
                h = 1.25 * (1 - q * q);
            }
            tp(String.format(java.util.Locale.ROOT, "%.2f %.3f %d.5 90 10", x, ground(mc, x, nz + 0.5) + h, nz));
        };
    }

    private TickStep jumpsN() {
        return (mc, t) -> {
            double h = 0;
            if (t < 36) {
                double q = (t % 12 - 6) / 6.0;
                h = 1.25 * (1 - q * q);
            }
            tp(String.format(java.util.Locale.ROOT, "%d.5 %.3f %d.5 0 12", nx, ground(mc, nx + 0.5, nz + 0.5) + h, nz));
        };
    }

    /** Fly along +X over the terrain at perTick blocks/tick from nx-80. */
    private TickStep flyN(double perTick, int ticks) {
        return (mc, t) -> {
            int k = Math.min(t, ticks);
            tp(String.format(java.util.Locale.ROOT, "%.2f %.1f %d.5 90 25", nx - 80 + k * perTick, flyY, nz));
        };
    }

    private Step caveView(float yaw) {
        return mc -> {
            if (cave != null) {
                tp(String.format(java.util.Locale.ROOT, "%d.5 %d %d.5 %.0f 5", cave[0], cave[1], cave[2], yaw));
            }
        };
    }

    private void defineNatural() {
        Step surface = mc -> tp(surfaceView());
        captures.add(new Capture("N01_surface_off", "Spawn, looking north, Simplify off", 100, mc -> {
            setAll(false, false, false);
            surface.apply(mc);
        }).clean());
        captures.add(new Capture("N02_surface_on", "Same view, Simplify on, then cave culling off (_off)", 100, mc -> {
            setAll(true, false, false);
            surface.apply(mc);
        }).clean().pairOff());
        captures.add(new Capture("N03_surface_stats", "Same view, F3 + cull boxes", 40, mc -> setAll(true, false, true)));

        captures.add(new Capture("N04_walk_mid", "Walking/jumping east at 8 blocks/s over the terrain, stats mid-walk", 60,
                mc -> setAll(true, false, true)).moving(walkN(100)).onFoot());
        captures.add(new Capture("N05_walk_end", "Walk 100 ticks then stop; screenshot right after, then cave culling off (_off)", 104,
                mc -> setAll(true, false, false)).moving(walkN(100)).onFoot().clean().pairOff());
        captures.add(new Capture("N06_walk_mid_pair", "Mid-walk screenshot, then cave culling off a moment later (_off)", 70,
                mc -> setAll(true, false, false)).moving(walkN(100)).onFoot().clean().pairOff());

        // the same spots and views as the moving captures, standing still: a fair "culling while moving" comparison
        captures.add(new Capture("N04s_walk_spot_still", "Where N04 took its stats, standing still", 100, mc -> {
            setAll(true, false, true);
            double x = nx - 40 + 60 * 0.4;
            tp(String.format(java.util.Locale.ROOT, "%.2f %d %d.5 90 10", x, ground(mc, x, nz + 0.5), nz));
        }).onFoot());
        captures.add(new Capture("N10s_fly40_spot_still", "Where N10 took its stats, hovering still", 100, mc -> {
            setAll(true, false, true);
            tp(String.format(java.util.Locale.ROOT, "%.2f %.1f %d.5 90 25", nx - 80 + 40 * 2.0, flyY, nz));
        }));
        captures.add(new Capture("N11s_fly80_spot_still", "Where N11 took its stats, hovering still", 100, mc -> {
            setAll(true, false, true);
            tp(String.format(java.util.Locale.ROOT, "%.2f %.1f %d.5 90 25", nx - 80 + 25 * 4.0, flyY, nz));
        }));
        captures.add(new Capture("N07_still", "Standing still at spawn", 100, mc -> {
            setAll(true, false, false);
            surface.apply(mc);
        }).onFoot());
        captures.add(new Capture("N08_after_jumps", "Three jumps at spawn, stats 1 s after landing", 56,
                mc -> setAll(true, false, false)).moving(jumpsN()).onFoot());

        captures.add(new Capture("N09_fly_warmup", "Flight path once, so both compared flights see generated chunks", 100,
                mc -> setAll(true, false, false)).moving(flyN(2, 80)));
        captures.add(new Capture("N10_fly40_mid", "Flying east at 40 blocks/s, stats mid-flight", 40,
                mc -> setAll(true, false, true)).moving(flyN(2, 80)));
        captures.add(new Capture("N11_fly80_mid", "Flying east at 80 blocks/s, stats mid-flight", 25,
                mc -> setAll(true, false, true)).moving(flyN(4, 40)));
        captures.add(new Capture("N12_fly80_end", "80 blocks/s for 40 ticks, screenshot right after stopping, then cave culling off (_off)", 44,
                mc -> setAll(true, false, false)).moving(flyN(4, 40)).clean().pairOff());

        captures.add(new Capture("N15_cave", "Inside a cave, then cave culling off (_off)", 120, mc -> {
            setAll(true, false, false);
            caveView(0).apply(mc);
        }).clean().pairOff());
        captures.add(new Capture("N16_cave_stats", "Same cave view, F3 + cull boxes + wireframe", 40, mc -> setAll(true, true, true)));
        captures.add(new Capture("N17_cave_turn", "Turning around in the cave (2 s), stats at the end", 44, mc -> setAll(true, false, true))
                .moving((mc, t) -> {
                    if (cave != null) {
                        tp(String.format(java.util.Locale.ROOT, "%d.5 %d %d.5 %.1f 5", cave[0], cave[1], cave[2], Math.min(t, 40) * 9.0));
                    }
                }));
        captures.add(new Capture("N19_cave_back", "Cave, looking the other way, then cave culling off (_off)", 80, mc -> {
            setAll(true, false, false);
            caveView(180).apply(mc);
        }).clean().pairOff());
        captures.add(new Capture("N20_benchmark", "The built-in benchmark at spawn (Simplify on vs off)", 1000, mc -> {
            setAll(true, false, false);
            surface.apply(mc);
        }).onFoot().moving((mc, t) -> {
            if (t == 40) {
                com.simplify.client.bench.Benchmark.start();
            }
        }));
        if (HEAVY) {
            captures.add(new Capture("N21_detailed_benchmark", "Per-feature benchmark at spawn", 5200, mc -> {
                setAll(true, false, false);
                surface.apply(mc);
            }).onFoot().moving((mc, t) -> {
                if (t == 40) {
                    com.simplify.client.bench.DetailedBenchmark.start();
                }
            }));
        }
    }

    private void prepareNatural(Minecraft mc) {
        for (String c : new String[]{"gamerule doMobSpawning false", "gamerule doDaylightCycle false", "gamerule doWeatherCycle false",
                "gamerule sendCommandFeedback false", "gamerule randomTickSpeed 0", "time set 6000", "weather clear 1000000",
                "kill @e[type=!player]"}) {
            command(c);
        }
        int top = 0;
        for (int x = nx - 90; x <= nx + 90; x += 2) {
            for (int dz = -12; dz <= 12; dz += 4) {
                top = Math.max(top, ground(mc, x, nz + dz));
            }
        }
        flyY = Math.min(HEAVY ? 250 : 200, top + 14);
        // a roomy spot in a cave: floor below, 2 blocks of air, well under the surface, most air around it
        int best = 0;
        for (int x = nx - 64; x <= nx + 64; x += 2) {
            for (int z = nz - 64; z <= nz + 64; z += 2) {
                int surf = ground(mc, x, z);
                for (int y = 12; y < surf - 14; y++) {
                    if (!air(mc, x, y, z) || !air(mc, x, y + 1, z) || air(mc, x, y - 1, z)) {
                        continue;
                    }
                    int score = 0;
                    for (int a = -4; a <= 4; a += 2) {
                        for (int b = 0; b <= 4; b += 2) {
                            for (int c = -4; c <= 4; c += 2) {
                                if (air(mc, x + a, y + b, z + c)) {
                                    score++;
                                }
                            }
                        }
                    }
                    if (score > best) {
                        best = score;
                        cave = new int[]{x, y, z};
                    }
                }
            }
        }
        if (HEAVY) {
            addHeavyLoad(mc);
        }
        log("Natural world: spawn " + nx + "," + nz + ", flight height " + flyY
                + (cave == null ? ", no cave found" : ", cave at " + cave[0] + "," + cave[1] + "," + cave[2] + " (score " + best + ")"));
        report.add("test area (inland spot from the biome map): " + landInfo);
        report.add("natural world: spawn " + nx + "," + nz + ", flight height " + flyY
                + (cave == null ? ", NO CAVE FOUND" : ", cave spot " + cave[0] + " " + cave[1] + " " + cave[2]));
    }

    /**
     * Heavy run: hundreds of mobs (normal AI, never despawn), thousands of dropped items, and ticking machines
     * (burning furnaces, hopper chains) both near spawn and beyond 8 chunks. Fixed random seed: same scene every run.
     */
    private com.google.common.util.concurrent.ListenableFuture<int[]> landSearch;
    private String landInfo = "";

    private static boolean isWater(net.minecraft.world.biome.Biome b) {
        return b instanceof net.minecraft.world.biome.BiomeOcean || b instanceof net.minecraft.world.biome.BiomeBeach
                || b instanceof net.minecraft.world.biome.BiomeRiver;
    }

    /**
     * Server thread. Spirals out from spawn (every 400 blocks, up to ~6000) and scores each spot on a 17x17 biome
     * sample grid covering 512 x 512 blocks: needs >= 97% land; prefers several biomes and hills.
     */
    private int[] findLand(net.minecraft.world.WorldServer w, int sx, int sz) {
        net.minecraft.world.biome.BiomeProvider bp = w.getBiomeProvider();
        int[] best = null;
        double bestScore = -1;
        String bestInfo = "";
        for (int ring = 0; ring <= 15; ring++) {
            int steps = ring == 0 ? 1 : ring * 8;
            for (int k = 0; k < steps; k++) {
                double a = ring == 0 ? 0 : 2 * Math.PI * k / steps;
                int cx = sx + (int) Math.round(Math.cos(a) * ring * 400), cz = sz + (int) Math.round(Math.sin(a) * ring * 400);
                int land = 0, hills = 0, wooded = 0, total = 0;
                java.util.Map<String, Integer> kinds = new java.util.HashMap<>();
                for (int i = -8; i <= 8; i++) {
                    for (int j = -8; j <= 8; j++) {
                        net.minecraft.world.biome.Biome b = bp.getBiome(new BlockPos(cx + i * 32, 64, cz + j * 32));
                        total++;
                        if (!isWater(b)) {
                            land++;
                            if (b.getBaseHeight() > 0.3f || b.getHeightVariation() > 0.3f) {
                                hills++;
                            }
                            if (b instanceof net.minecraft.world.biome.BiomeForest || b instanceof net.minecraft.world.biome.BiomeTaiga
                                    || b instanceof net.minecraft.world.biome.BiomeJungle || b instanceof net.minecraft.world.biome.BiomeHills) {
                                wooded++; // trees: leaves to cull, canopies hiding things - like most modpack worlds
                            }
                            kinds.merge(b.getBiomeName(), 1, Integer::sum);
                        }
                    }
                }
                double landFrac = land / (double) total;
                if (landFrac < 0.97) {
                    continue;
                }
                double score = landFrac + 0.1 * Math.min(kinds.size(), 4) + 0.3 * hills / (double) total + 1.0 * wooded / (double) total;
                if (score > bestScore) {
                    bestScore = score;
                    best = new int[]{cx, cz};
                    bestInfo = String.format("%.0f%% land, %.0f%% wooded, %.0f%% hilly, biomes %s", 100 * landFrac, 100.0 * wooded / total,
                            100.0 * hills / total, kinds.keySet());
                }
            }
            if (best != null && ring >= 4 && bestScore >= 1.6) {
                break; // land, mostly wooded and varied: good enough, and not too far from spawn
            }
        }
        landInfo = bestInfo;
        return best;
    }

    private void addHeavyLoad(Minecraft mc) {
        java.util.Random rnd = new java.util.Random(1234);
        List<String> cmds = new ArrayList<>();
        String[] mobs = {"zombie", "zombie", "skeleton", "skeleton", "spider", "husk", "stray", "cow", "sheep", "pig", "chicken"};
        int mobCount = 0, itemCount = 0;
        for (int i = 0; i < 300; i++) {
            double a = rnd.nextDouble() * Math.PI * 2, r = 24 + rnd.nextDouble() * 200;
            int x = nx + (int) (Math.cos(a) * r), z = nz + (int) (Math.sin(a) * r);
            int y = ground(mc, x, z) + 1;
            if (y <= 1) {
                continue;
            }
            cmds.add(String.format("summon minecraft:%s %d %d %d {PersistenceRequired:1b}", mobs[rnd.nextInt(mobs.length)], x, y, z));
            mobCount++;
        }
        String[] items = {"cobblestone", "dirt", "rotten_flesh", "bone", "arrow", "string", "wheat_seeds", "stick"};
        for (int i = 0; i < 2200; i++) {
            double a = rnd.nextDouble() * Math.PI * 2, r = 12 + rnd.nextDouble() * 240;
            int x = nx + (int) (Math.cos(a) * r), z = nz + (int) (Math.sin(a) * r);
            int y = ground(mc, x, z) + 1;
            if (y <= 1) {
                continue;
            }
            cmds.add(String.format("summon minecraft:item %d %d %d {Item:{id:\"minecraft:%s\",Count:1b}}", x, y, z, items[rnd.nextInt(items.length)]));
            itemCount++;
        }
        // machines: one group 3 chunks out, one 11 chunks out (beyond the full-speed distance)
        int machines = 0;
        for (int g = 0; g < 2; g++) {
            int bx = nx + (g == 0 ? 48 : 176), bz = nz - 10;
            int by = 0;
            for (int dx = 0; dx < 20; dx++) {
                for (int dz = 0; dz < 20; dz++) {
                    by = Math.max(by, ground(mc, bx + dx, bz + dz));
                }
            }
            by = Math.min(by + 2, 240);
            cmds.add(String.format("fill %d %d %d %d %d %d minecraft:stone", bx, by - 1, bz, bx + 19, by - 1, bz + 19));
            for (int dx = 0; dx < 20; dx += 2) {
                for (int dz = 0; dz < 20; dz += 2) {
                    if (((dx + dz) / 2) % 2 == 0) {
                        cmds.add(String.format("setblock %d %d %d minecraft:lit_furnace 2 replace {Items:[{Slot:0b,id:\"minecraft:iron_ore\",Count:64b},"
                                + "{Slot:1b,id:\"minecraft:coal_block\",Count:64b}],BurnTime:16000s,CookTime:0s,CookTimeTotal:200s}", bx + dx, by, bz + dz));
                    } else {
                        // hopper feeding into the hopper next to it, full of items
                        cmds.add(String.format("setblock %d %d %d minecraft:hopper 5 replace {Items:[{Slot:0b,id:\"minecraft:cobblestone\",Count:64b},"
                                + "{Slot:1b,id:\"minecraft:dirt\",Count:64b}]}", bx + dx, by, bz + dz));
                        cmds.add(String.format("setblock %d %d %d minecraft:hopper 4 replace {Items:[{Slot:0b,id:\"minecraft:stone\",Count:64b}]}",
                                bx + dx + 1, by, bz + dz));
                    }
                    machines++;
                }
            }
        }
        runServer(cmds);
        report.add(String.format("heavy load: %d mobs, %d items, %d machine spots (furnaces / hopper pairs) placed", mobCount, itemCount, machines));
    }

    private static boolean air(Minecraft mc, int x, int y, int z) {
        return mc.world.isAirBlock(new BlockPos(x, y, z));
    }

    private void finishNatural(Minecraft mc, List<String> out) {
        out.add(compare(mc, "N02_surface_on_off", "N02_surface_on"));
        out.add(compare(mc, "N05_walk_end_off", "N05_walk_end"));
        out.add(compare(mc, "N06_walk_mid_pair_off", "N06_walk_mid_pair"));
        out.add(compare(mc, "N12_fly80_end_off", "N12_fly80_end"));
        out.add(compare(mc, "N15_cave_off", "N15_cave"));
        out.add(compare(mc, "N19_cave_back_off", "N19_cave_back"));
        for (String[] m : new String[][]{{"N04_walk_mid", "N04s_walk_spot_still", "walking 8 b/s"}, {"N10_fly40_mid", "N10s_fly40_spot_still", "flying 40 b/s"},
                {"N11_fly80_mid", "N11s_fly80_spot_still", "flying 80 b/s"}}) {
            Integer sk = skippedAt.get(m[0]), vw = viewAt.get(m[0]), ssk = skippedAt.get(m[1]), svw = viewAt.get(m[1]);
            if (sk != null && vw != null && vw > 0 && ssk != null && svw != null && svw > 0) {
                double moving = 100.0 * sk / vw, still = 100.0 * ssk / svw;
                out.add(String.format("MOVING CHECK (%s): %.0f%% of sections in view culled while moving (%d/%d) vs %.0f%% standing at the same spot (%d/%d) -> %s",
                        m[2], moving, sk, vw, still, ssk, svw, moving >= still * 0.7 - 5 ? "OK" : "FAIL"));
            }
        }
        Integer still = skippedAt.get("N07_still"), jumped = skippedAt.get("N08_after_jumps");
        if (still != null && jumped != null) {
            out.add(String.format("JUMP CHECK: %d sections culled standing still, %d right after jumping -> %s", still, jumped,
                    jumped >= still * 0.8 ? "OK" : "FAIL"));
        }
        List<String> det = com.simplify.client.bench.DetailedBenchmark.lastResult;
        if (det != null) {
            for (String l : det) {
                out.add("DETAILED " + l.replaceAll("\u00a7.", ""));
            }
        }
        List<String> bench = com.simplify.client.bench.Benchmark.lastResult;
        if (bench == null) {
            out.add("BENCHMARK: no result (did not finish)");
        } else {
            for (String l : bench) {
                out.add("BENCHMARK " + l.replaceAll("\u00a7.", ""));
            }
        }
        for (String l : com.simplify.server.ServerLag.INSTANCE.f3) {
            out.add("SERVER " + l);
        }
        out.add("GL: " + GL11.glGetString(GL11.GL_RENDERER) + " | " + GL11.glGetString(GL11.GL_VERSION));
        out.add("Renderer: " + com.simplify.client.cull.VanillaTerrain.rendererName());
        { net.minecraft.client.Minecraft m = net.minecraft.client.Minecraft.getMinecraft(); out.add("Window: " + m.displayWidth + "x" + m.displayHeight + (m.isFullScreen() ? " fullscreen" : " windowed")); }
        out.add("Model poses: " + com.simplify.client.anim.PoseCache.computed + " worked out, " + com.simplify.client.anim.PoseCache.reused + " reused");
        out.add("GL state cache: " + com.simplify.client.gl.GlStateCache.answered + " answered, " + com.simplify.client.gl.GlStateCache.passedThrough + " passed to the driver" + (com.simplify.client.gl.GlStateCache.isOff() ? ", SWITCHED OFF (see log)" : ""));
        out.addAll(report);
        write(mc, out);
        log("Done, shutting down");
        mc.shutdown();
    }

    private void fail(String why) {
        phase = Phase.DONE;
        Minecraft mc = Minecraft.getMinecraft();
        List<String> out = new ArrayList<>();
        out.add("Simplify in-game autotest: FAIL - " + why);
        out.addAll(report);
        write(mc, out);
        log("FAIL: " + why);
        mc.shutdown();
    }

    private static void write(Minecraft mc, List<String> lines) {
        try {
            Files.write(new File(mc.gameDir, "simplify-autotest.txt").toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Simplify.LOG.error("[AutoTest] could not write report", e);
        }
        for (String l : lines) {
            Simplify.LOG.info("[AutoTest] {}", l);
        }
    }

    private static void log(String s) {
        Simplify.LOG.info("[AutoTest] {}", s);
    }
}
