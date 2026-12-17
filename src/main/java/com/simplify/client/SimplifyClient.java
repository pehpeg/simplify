package com.simplify.client;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import com.simplify.client.cull.CameraTracker;
import com.simplify.client.cull.ClassFilter;
import com.simplify.client.cull.EntityCuller;
import com.simplify.client.cull.OcclusionCuller;
import com.simplify.client.cull.TerrainCuller;
import com.simplify.client.debug.DebugRenderer;
import com.simplify.client.gui.SimplifyGuiFactory;
import com.simplify.client.lod.ImpostorManager;
import com.simplify.client.particle.GpuParticles;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.Entity;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.config.Config;
import net.minecraftforge.common.config.ConfigManager;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.client.event.ConfigChangedEvent;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.input.Keyboard;

import java.util.List;

public final class SimplifyClient {
    private static final int MENU_BUTTON_ID = 0x51A7;
    private static final int FPS_BUTTON_ID = 0x51A8;

    private static KeyBinding toggleKey;
    private static KeyBinding benchKey;
    private static KeyBinding wireframeKey;
    private static KeyBinding cullBoxesKey;
    private static KeyBinding freezeKey;
    private static KeyBinding exemptKey;
    private static KeyBinding fpsEditKey;
    /** The leaf mode the current chunk meshes were built with (what the leaf culling mixin applies). */
    public static volatile SimplifyConfig.LeafMode meshedLeaves;
    private static int chunksThisSecond, chunksPerSecond;
    private static long chunkSecond;
    private static KeyBinding settingsKey;

    public static void init() {
        String cat = "key.categories.simplify";
        toggleKey = new KeyBinding("key.simplify.toggle", Keyboard.KEY_NONE, cat);
        wireframeKey = new KeyBinding("key.simplify.wireframe", Keyboard.KEY_F9, cat);
        // F6, not F10: F10 is a Windows system key and is often taken by other mods (1.12 gives a key to one binding only)
        cullBoxesKey = new KeyBinding("key.simplify.cullboxes", Keyboard.KEY_F6, cat);
        freezeKey = new KeyBinding("key.simplify.freeze", Keyboard.KEY_F7, cat);
        exemptKey = new KeyBinding("key.simplify.exempt", Keyboard.KEY_NONE, cat);
        fpsEditKey = new KeyBinding("key.simplify.fpsedit", Keyboard.KEY_NONE, cat);
        settingsKey = new KeyBinding("key.simplify.settings", Keyboard.KEY_NONE, cat);
        benchKey = new KeyBinding("key.simplify.bench", Keyboard.KEY_NONE, cat);
        ClientRegistry.registerKeyBinding(benchKey);
        net.minecraftforge.client.ClientCommandHandler.instance.registerCommand(new com.simplify.client.bench.BenchCommand());
        ClientRegistry.registerKeyBinding(toggleKey);
        ClientRegistry.registerKeyBinding(wireframeKey);
        ClientRegistry.registerKeyBinding(cullBoxesKey);
        ClientRegistry.registerKeyBinding(freezeKey);
        ClientRegistry.registerKeyBinding(exemptKey);
        ClientRegistry.registerKeyBinding(fpsEditKey);
        ClientRegistry.registerKeyBinding(settingsKey);
        MinecraftForge.EVENT_BUS.register(new SimplifyClient());
        MinecraftForge.EVENT_BUS.register(com.simplify.server.ServerLag.INSTANCE);
        ClassFilter.reload();
        com.simplify.client.cull.EntityRules.reload();
        com.simplify.client.test.AutoTest.init(); // no-op unless -Dsimplify.autotest=true
    }

    public static void openSettings(GuiScreen parent) {
        Minecraft.getMinecraft().displayGuiScreen(new SimplifyGuiFactory().createConfigGui(parent));
    }

    private static void saveConfig() {
        ConfigManager.sync(Simplify.MODID, Config.Type.INSTANCE);
    }

    // ------------------------------------------------------------------ config

    @SubscribeEvent
    public void onConfigChanged(ConfigChangedEvent.OnConfigChangedEvent event) {
        if (Simplify.MODID.equals(event.getModID())) {
            saveConfig();
            ClassFilter.reload();
            com.simplify.client.cull.EntityRules.reload();
        }
    }

    // ------------------------------------------------------------------ keys + ticking

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        long st = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.OTHER);
        try {
            onClientTickImpl();
        } finally {
            com.simplify.client.bench.SelfTime.stop(st);
        }
    }

    private void onClientTickImpl() {
        {
        Minecraft mc = Minecraft.getMinecraft();

        while (benchKey.isPressed()) {
            com.simplify.client.bench.Benchmark.start();
        }
        com.simplify.client.bench.Benchmark.onClientTick();
        com.simplify.client.bench.DetailedBenchmark.onClientTick();
        while (toggleKey.isPressed()) {
            SimplifyConfig.enabled = !SimplifyConfig.enabled;
            saveConfig();
            status(mc, "Simplify", SimplifyConfig.enabled);
        }
        while (wireframeKey.isPressed()) {
            SimplifyConfig.DEBUG.wireframe = !SimplifyConfig.DEBUG.wireframe;
            saveConfig();
            status(mc, "Wireframe", SimplifyConfig.DEBUG.wireframe);
        }
        while (cullBoxesKey.isPressed()) {
            SimplifyConfig.DEBUG.cullBoxes = !SimplifyConfig.DEBUG.cullBoxes;
            saveConfig();
            status(mc, "Cull boxes", SimplifyConfig.DEBUG.cullBoxes);
        }
        while (freezeKey.isPressed()) {
            OcclusionCuller occ = OcclusionCuller.INSTANCE;
            if (!occ.isFrozen()) {
                // remember where it looks, for the frozen view cone
                float fov = mc.gameSettings.fovSetting;
                if (mc.player != null) {
                    fov *= mc.player.getFovModifier();
                }
                occ.setFrozenView(com.simplify.client.cull.FogTracker.lookX, com.simplify.client.cull.FogTracker.lookY,
                        com.simplify.client.cull.FogTracker.lookZ, fov, mc.displayWidth / (float) Math.max(1, mc.displayHeight));
            }
            occ.setFrozen(!occ.isFrozen());
            TerrainCuller.requestRebuild();
            status(mc, "Culling camera frozen", occ.isFrozen());
        }
        while (fpsEditKey.isPressed()) {
            if (mc.currentScreen == null) {
                mc.displayGuiScreen(new com.simplify.client.hud.FpsEditScreen(null));
            }
        }
        while (exemptKey.isPressed()) {
            toggleExemption(mc);
        }
        while (settingsKey.isPressed()) {
            if (mc.currentScreen == null) {
                openSettings(null);
            }
        }

        // Leaf culling changes block geometry, so chunks must be rebuilt when it is switched. Not during a
        // benchmark: reloading every chunk at each on/off switch would measure the reload, not the mod.
        SimplifyConfig.LeafMode wanted = SimplifyConfig.enabled ? SimplifyConfig.LEAVES.mode : SimplifyConfig.LeafMode.OFF;
        if (wanted != meshedLeaves && !com.simplify.client.bench.Benchmark.isRunning()
                && !com.simplify.client.bench.DetailedBenchmark.isRunning()) {
            boolean first = meshedLeaves == null;
            meshedLeaves = wanted;
            if (!first && mc.renderGlobal != null && mc.world != null) {
                mc.renderGlobal.loadRenderers();
            }
        }

        if (mc.world != null && SimplifyConfig.enabled && SimplifyConfig.OCCLUSION.enabled) {
            OcclusionCuller.INSTANCE.publishSnapshot(mc);
        } else {
            OcclusionCuller.INSTANCE.clear();
        }
        }
    }

    /** The entity under the crosshair, up to 64 blocks away (vanilla's own targeting only reaches a few blocks). */
    public static Entity lookedAtEntity(Minecraft mc) {
        Entity view = mc.getRenderViewEntity();
        if (view == null || mc.world == null) {
            return null;
        }
        net.minecraft.util.math.Vec3d eye = view.getPositionEyes(1f);
        net.minecraft.util.math.Vec3d end = eye.add(view.getLook(1f).scale(64));
        net.minecraft.util.math.RayTraceResult block = mc.world.rayTraceBlocks(eye, end, false, true, false);
        double max = block == null ? 64 : block.hitVec.distanceTo(eye);
        Entity best = null;
        double bestDist = max;
        for (Entity e : mc.world.loadedEntityList) {
            if (e == view || e.isInvisible()) {
                continue;
            }
            net.minecraft.util.math.RayTraceResult hit = e.getEntityBoundingBox().grow(0.3).calculateIntercept(eye, end);
            if (hit != null) {
                double d = hit.hitVec.distanceTo(eye);
                if (d < bestDist) {
                    bestDist = d;
                    best = e;
                }
            }
        }
        return best;
    }

    /** Adds the looked-at mob's class to neverLod + neverCull, or removes the matching entries if already exempt. */
    private static void toggleExemption(Minecraft mc) {
        Entity e = lookedAtEntity(mc);
        if (e == null) {
            if (mc.player != null) {
                mc.player.sendStatusMessage(new TextComponentString("§eSimplify: look at a mob (up to 64 blocks) first"), true);
            }
            return;
        }
        SimplifyConfig.Entities cfg = SimplifyConfig.ENTITIES;
        String lodEntry = com.simplify.client.cull.EntityRules.matchingEntry(e.getClass(), cfg.neverLod);
        String cullEntry = com.simplify.client.cull.EntityRules.matchingEntry(e.getClass(), cfg.neverCull);
        String name = e.getClass().getName();
        String msg;
        if (lodEntry != null || cullEntry != null) {
            cfg.neverLod = without(cfg.neverLod, lodEntry);
            cfg.neverCull = without(cfg.neverCull, cullEntry);
            msg = "§e" + e.getName() + "§r: normal LOD/culling again §7(removed " + (lodEntry != null ? lodEntry : cullEntry) + ")";
        } else {
            cfg.neverLod = with(cfg.neverLod, name);
            cfg.neverCull = with(cfg.neverCull, name);
            msg = "§a" + e.getName() + "§r: always full detail, never culled §7(" + name + ")";
        }
        saveConfig();
        com.simplify.client.cull.EntityRules.reload();
        if (mc.player != null) {
            mc.player.sendStatusMessage(new TextComponentString(msg), true);
        }
    }

    private static String[] with(String[] arr, String entry) {
        String[] out = java.util.Arrays.copyOf(arr, arr.length + 1);
        out[arr.length] = entry;
        return out;
    }

    private static String[] without(String[] arr, String entry) {
        if (entry == null) {
            return arr;
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String s : arr) {
            if (s != null && !s.trim().equals(entry)) {
                out.add(s);
            }
        }
        return out.toArray(new String[0]);
    }

    private static void status(Minecraft mc, String what, boolean on) {
        if (mc.player != null) {
            mc.player.sendStatusMessage(new TextComponentString(what + ": " + (on ? "§aON" : "§cOFF")), true);
        }
    }

    // ------------------------------------------------------------------ frame hooks

    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent event) {
        com.simplify.client.bench.Benchmark.onFrame(event.phase == TickEvent.Phase.START);
        if (event.phase == TickEvent.Phase.START) {
            com.simplify.client.bench.DetailedBenchmark.onFrame();
        }
        long st = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.OTHER);
        try {
            onRenderTickImpl(event);
        } finally {
            com.simplify.client.bench.SelfTime.stop(st);
        }
    }

    private void onRenderTickImpl(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            com.simplify.client.hud.FpsOverlay.onFrameStart();
            EntityCuller.beginFrame();
            ImpostorManager.processQueue();
            com.simplify.client.particle.ParticleCuller.beginFrame();
            DebugRenderer.beginFrame();
            // This frame's camera, before Relictium builds its lists (it used to be last frame's, a frame behind
            // while moving: decisions were made for where the camera had been).
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.getRenderViewEntity() != null && mc.world != null) {
                CameraTracker.update(mc, event.renderTickTime);
                OcclusionCuller.INSTANCE.setCamera(CameraTracker.x, CameraTracker.y, CameraTracker.z);
                net.minecraft.util.math.Vec3d look = mc.getRenderViewEntity().getLook(event.renderTickTime);
                double sgn = mc.gameSettings.thirdPersonView == 2 ? -1 : 1;
                com.simplify.client.cull.FogTracker.lookX = look.x * sgn;
                com.simplify.client.cull.FogTracker.lookY = look.y * sgn;
                com.simplify.client.cull.FogTracker.lookZ = look.z * sgn;
                float vfov = mc.gameSettings.fovSetting * (mc.player != null ? mc.player.getFovModifier() : 1f);
                OcclusionCuller.INSTANCE.setView(look.x * sgn, look.y * sgn, look.z * sgn, vfov,
                        mc.displayWidth / (float) Math.max(1, mc.displayHeight));
            }
            TerrainCuller.beginFrame();
            com.simplify.client.cull.VanillaTerrain.vulkanFrame();
        } else {
            Stats.endFrame();
        }
    }

    @SubscribeEvent
    public void onRenderWorldLast(RenderWorldLastEvent event) {
        long st = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.OTHER);
        try {
            onRenderWorldLastImpl(event);
        } finally {
            com.simplify.client.bench.SelfTime.stop(st);
        }
    }

    private void onRenderWorldLastImpl(RenderWorldLastEvent event) {
        EntityCuller.endWorldPass();
        DebugRenderer.onRenderWorldLast();
        // Camera is fully set up at this point; hand its world position to the occlusion thread.
        // Our own camera position (see CameraTracker for why not ActiveRenderInfo).
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.getRenderViewEntity() != null) {
            if (Math.abs(CameraTracker.x - OcclusionCuller.INSTANCE.camX()) > 1e-9 || CameraTracker.x == 0) {
                CameraTracker.update(mc, event.getPartialTicks()); // (normally already done at the start of the frame)
                OcclusionCuller.INSTANCE.setCamera(CameraTracker.x, CameraTracker.y, CameraTracker.z);
            }
            net.minecraft.client.entity.EntityPlayerSP p = mc.player;
            OcclusionCuller.INSTANCE.setGroundBound(p != null && mc.getRenderViewEntity() == p && !p.capabilities.isFlying
                    && !p.isElytraFlying() && !p.isRiding());
        }
    }

    @SubscribeEvent
    public void onChunkLoad(net.minecraftforge.event.world.ChunkEvent.Load event) {
        if (event.getWorld().isRemote) {
            chunksThisSecond++;
        }
    }

    public static int chunksPerSecond() {
        updateChunkRate();
        return chunksPerSecond;
    }

    private static void updateChunkRate() {
        long now = System.currentTimeMillis();
        if (now - chunkSecond >= 1000) {
            chunksPerSecond = chunksThisSecond;
            chunksThisSecond = 0;
            chunkSecond = now;
        }
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        if (event.getWorld().isRemote) {
            OcclusionCuller.INSTANCE.reset();
            ImpostorManager.clear();
        }
    }

    // ------------------------------------------------------------------ pause menu button

    @SubscribeEvent
    public void onGuiInit(GuiScreenEvent.InitGuiEvent.Post event) {
        GuiScreen gui = event.getGui();
        SimplifyConfig.Menu cfg = SimplifyConfig.MENU;
        if (!(gui instanceof GuiIngameMenu) || !cfg.pauseMenuButton) {
            return;
        }
        int w = Math.min(cfg.buttonWidth, gui.width - 8);
        int h = 20;
        int x, y;
        switch (cfg.buttonPosition) {
            case TOP_LEFT:
                x = 4;
                y = 4;
                break;
            case TOP_RIGHT:
                x = gui.width - w - 4;
                y = 4;
                break;
            case BOTTOM_LEFT:
                x = 4;
                y = gui.height - h - 4;
                break;
            case BOTTOM_RIGHT:
                x = gui.width - w - 4;
                y = gui.height - h - 4;
                break;
            case BELOW_MENU:
            default:
                // Vanilla's last button ("Save and Quit") ends at height/4 + 124.
                x = gui.width / 2 - w / 2;
                y = gui.height / 4 + 128;
                break;
        }
        y += cfg.buttonOffsetY;
        event.getButtonList().add(new GuiButton(MENU_BUTTON_ID, x, y, w, h, cfg.buttonText));
        if (cfg.fpsEditButton) {
            // directly below, or above when the settings button sits at the bottom of the screen
            boolean bottom = cfg.buttonPosition == SimplifyConfig.ButtonPosition.BOTTOM_LEFT
                    || cfg.buttonPosition == SimplifyConfig.ButtonPosition.BOTTOM_RIGHT;
            event.getButtonList().add(new GuiButton(FPS_BUTTON_ID, x, bottom ? y - h - 4 : y + h + 4, w, h, "Move FPS Counter"));
        }
    }

    @SubscribeEvent
    public void onGuiAction(GuiScreenEvent.ActionPerformedEvent.Pre event) {
        if (event.getGui() instanceof GuiIngameMenu && event.getButton().id == MENU_BUTTON_ID) {
            openSettings(event.getGui());
            event.setCanceled(true);
        } else if (event.getGui() instanceof GuiIngameMenu && event.getButton().id == FPS_BUTTON_ID) {
            Minecraft.getMinecraft().displayGuiScreen(new com.simplify.client.hud.FpsEditScreen(event.getGui()));
            event.setCanceled(true);
        }
    }

    // ------------------------------------------------------------------ HUD

    @SubscribeEvent
    public void onOverlay(RenderGameOverlayEvent.Post event) {
        if (event.getType() == RenderGameOverlayEvent.ElementType.ALL) {
            com.simplify.client.hud.FpsOverlay.render();
            com.simplify.client.debug.SectionInspector.renderPanel();
        }
    }

    // ------------------------------------------------------------------ F3

    @SubscribeEvent
    public void onDebugText(RenderGameOverlayEvent.Text event) {
        Minecraft mc = Minecraft.getMinecraft();
        SimplifyConfig.Debug d = SimplifyConfig.DEBUG;
        if (!mc.gameSettings.showDebugInfo || !d.f3Overlay) {
            return;
        }
        List<String> out = d.f3Side == SimplifyConfig.Side.LEFT ? event.getLeft() : event.getRight();
        // Built at most 5 times a second: the numbers don't change faster than you can read them, and building them
        // every frame cost ~2% of the frame (on top of F3's own slow text drawing).
        long now = System.nanoTime();
        if (now - f3BuiltAt > 200_000_000L || f3Cache == null) {
            f3BuiltAt = now;
            List<String> lines = new java.util.ArrayList<>();
            lines.add("");
            lines.addAll(simplifyF3Lines());
            if (com.simplify.client.debug.SectionInspector.active()) {
                lines.add("");
                lines.addAll(com.simplify.client.debug.SectionInspector.lines(mc, d.inspectorDetailed));
            }
            f3Cache = lines;
        }
        out.addAll(f3Cache);
    }

    private static List<String> f3Cache;
    private static long f3BuiltAt;

    /** Simplify's F3 lines (also written into debug dumps). */
    public static List<String> simplifyF3Lines() {
        Minecraft mc = Minecraft.getMinecraft();
        SimplifyConfig.Debug d = SimplifyConfig.DEBUG;
        List<String> out = new java.util.ArrayList<>();
        out.add("§6[Simplify]§r " + onOff(SimplifyConfig.enabled)
                + "  Renderer: §a" + com.simplify.client.cull.VanillaTerrain.rendererName() + "§r");
        if (!SimplifyConfig.enabled) {
            return out;
        }

        if (d.f3ShowFeatures) {
            SimplifyConfig.Entities e = SimplifyConfig.ENTITIES;
            SimplifyConfig.Occlusion o = SimplifyConfig.OCCLUSION;
            SimplifyConfig.Particles p = SimplifyConfig.PARTICLES;
            out.add("Occl " + flag(o.enabled) + " EntDist " + flag(e.distanceCulling)
                    + " LOD " + flag(e.lodEnabled) + " EntDens " + flag(e.densityLodEnabled)
                    + (e.densityLodEnabled ? "§7(" + e.densityMode.name().toLowerCase() + ")§r" : ""));
            out.add("TEDist " + flag(SimplifyConfig.TILE_ENTITIES.distanceCulling)
                    + " PartDist " + flag(p.renderDistance > 0) + " PartDens " + flag(p.densityLodEnabled)
                    + " SpawnCap " + flag(p.spawnCapPerCell > 0) + " GPU " + flag(SimplifyConfig.GPU.computeParticles)
                    + " Leaves §b" + SimplifyConfig.LEAVES.mode.name().toLowerCase() + "§r");
        }

        if (d.f3ShowEntities) {
            out.add(String.format("Entities: %d checked, %d drawn §7|§r culled §c%d occl§r §e%d dens§r §9%d dist",
                    Stats.sEntChecked, Stats.sEntChecked - Stats.entCulled(),
                    Stats.sEntOccluded, Stats.sEntDensity, Stats.sEntDistance));
            out.add(String.format("Entity hooks: inPass %d, shouldRender %d, renderEntityStatic %d%s",
                    Stats.sHookRenderPass, Stats.sHookShouldRender, Stats.sHookRenderStatic,
                    Stats.sHookRenderPass == 0 && Stats.sHookShouldRender == 0 && Stats.sHookRenderStatic == 0
                            ? "  \u00a7c(no entity hook reached!)\u00a7r" : ""));
            SimplifyConfig.Entities ec = SimplifyConfig.ENTITIES;
            out.add(String.format("Entity LOD: §a%d LOD1§r  §b%d LOD2§r  §5%d LOD3§r (%.0f / %.0f / %.0f blocks)%s",
                    Stats.sEntLod1, Stats.sEntLod2, Stats.sEntLod3, ec.lod1Distance, ec.lod2Distance, ec.impostorDistance,
                    SimplifyConfig.DEBUG.forceLod >= 0 ? "  §e[forced LOD " + SimplifyConfig.DEBUG.forceLod + "]§r" : ""));
            out.add(String.format("Impostors: %d drawn this frame, %d mob looks captured", Stats.sEntImpostorsDrawn, ImpostorManager.count()));
            if (ec.adaptiveLod) {
                out.add(String.format("Adaptive LOD: %d mobs on screen -> LOD1 beyond %s, LOD2 beyond %s, LOD3 beyond %s blocks",
                        EntityCuller.adaptiveCount(),
                        com.simplify.client.lod.AdaptiveBudget.fmt(Math.min((float) ec.lod1Distance, EntityCuller.cut(1))),
                        com.simplify.client.lod.AdaptiveBudget.fmt(Math.min((float) ec.lod2Distance,
                                Math.max((float) ec.adaptiveLod2MinDistance, EntityCuller.cut(2)))),
                        ec.impostorDistance <= 0 ? "off" : com.simplify.client.lod.AdaptiveBudget.fmt(Math.min((float) ec.impostorDistance,
                                Math.max((float) ec.adaptiveLod3MinDistance, EntityCuller.cut(3))))));
            }
        }

        if (d.f3ShowTileEntities) {
            out.add(String.format("Block entities: %d checked, %d drawn §7|§r culled §c%d occl§r §9%d dist",
                    Stats.sTeChecked, Stats.sTeChecked - Stats.teCulled(), Stats.sTeOccluded, Stats.sTeDistance));
        }

        updateChunkRate();
        net.minecraft.server.integrated.IntegratedServer server = mc.getIntegratedServer();
        if (server != null) {
            long sum = 0;
            for (long t : server.tickTimeArray) {
                sum += t;
            }
            double mspt = sum / (double) server.tickTimeArray.length / 1.0e6;
            int missing = com.simplify.client.chunk.ChunkPriority.missing();
            String hint = missing > 0 && mspt > 45 ? "  §c(world generation is the bottleneck, not rendering)§r"
                    : missing > 0 ? "  §e(generating)§r" : "";
            out.add(String.format("Chunks: +%d/s received | server %.1f ms/tick (%.1f TPS) | %d waiting to generate%s",
                    chunksPerSecond, mspt, Math.min(20.0, 1000.0 / Math.max(mspt, 1e-3)), missing, hint));
            if (SimplifyConfig.SERVER.f3ServerBreakdown) {
                java.util.Collections.addAll(out, com.simplify.server.ServerLag.INSTANCE.f3);
            }
        } else {
            out.add(String.format("Chunks: +%d/s received (multiplayer: generation speed is up to the server)", chunksPerSecond));
        }

        if (d.f3ShowOcclusion && SimplifyConfig.OCCLUSION.enabled) {
            OcclusionCuller occ = OcclusionCuller.INSTANCE;
            out.add(String.format("Occlusion thread: %.2f ms/pass, %d objects (%d hidden), every %d ms",
                    occ.lastPassMillis(), occ.lastPassTargets(), occ.lastObjectsHidden(),
                    SimplifyConfig.OCCLUSION.passIntervalMs));
            if (!SimplifyConfig.OCCLUSION.cullTerrain) {
                out.add("Cave culling: \u00a7coff\u00a7r");
            } else if (TerrainCuller.sectionsConsidered == 0 && (!Simplify.relictiumPresent || Stats.sHookTerrain == 0)) {
                out.add("Cave culling: \u00a77waiting for the chunk renderer\u00a7r");
            } else {
                out.add(String.format("Cave culling: %d/%d sections in view hidden, %d waiting for a re-check \u00a77(%d of %d around you, %d buried)\u00a7r",
                        TerrainCuller.sectionsSkipped, TerrainCuller.sectionsConsidered, TerrainCuller.sectionsWaiting,
                        occ.sectionsHiddenKnown(), occ.sectionsKnown(), occ.sectionsBuriedKnown()));
                com.simplify.client.cull.VisibilityFlood.Result fl = occ.floodResult();
                if (fl != null) {
                    out.add(String.format("Flood fill: %d sections near you + %d further out can't be seen at all \u00a77(%d blocks filled in %.1f ms, box %dx%dx%d)\u00a7r",
                            fl.hiddenSections, fl.farHiddenCount, fl.visits, fl.ms, fl.bx1 - fl.bx0 + 1, fl.by1 - fl.by0 + 1, fl.bz1 - fl.bz0 + 1));
                }
                if (com.simplify.client.cull.FogTracker.active()) {
                    out.add(String.format("Fog culling: nothing drawn beyond %.0f blocks (completely fogged)", com.simplify.client.cull.FogTracker.terrainCutoff));
                }
                com.simplify.client.cull.OccluderMap.Result om = occ.mapResult();
                if (om != null) {
                    out.add(String.format("Occluder map: %d sections proven hidden \u00a77(of %d tested; %d surfaces from %d sections in %.1f ms, %d maps/s)\u00a7r",
                            om.hidden.size(), om.tested, om.quads, om.occluderSections, om.ms, occ.mapsPerSecond));
                }
                out.add(String.format("Terrain thread: %d re-tested in %.1f ms on %d thread%s, %d still queued | %.1f blocks/s, %d path points",
                        occ.lastTerrainTested(), occ.lastTerrainMillis(), occ.terrainWorkers(),
                        occ.terrainWorkers() == 1 ? "" : "s", Math.max(0, occ.lastTerrainQueued() - occ.lastTerrainTested()),
                        occ.speed(), occ.lastOrigins()));
            }
            out.add(String.format("Cull camera: %.1f %.1f %.1f  §7(vanilla camera value off by %.1f blocks%s)§r",
                    occ.camX(), occ.camY(), occ.camZ(), CameraTracker.activeRenderInfoError,
                    CameraTracker.activeRenderInfoError > 1.0 ? " §c- another mod moved it§7" : ""));
            if (occ.isFrozen()) {
                out.add(String.format("\u00a7b\u00a7lCULLING FROZEN\u00a7r at %.1f %.1f %.1f (press freeze key to resume)",
                        occ.camX(), occ.camY(), occ.camZ()));
            }
        }

        if (d.f3ShowParticles) {
            out.add(String.format("Particles: %d live, %d checked, %d drawn §7|§r culled §c%d occl§r §9%d dist§r §e%d dens",
                    Stats.sPartLive, Stats.sPartChecked, Stats.sPartChecked - Stats.partCulled(),
                    Stats.sPartOccluded, Stats.sPartDistance, Stats.sPartDensity));
            out.add(String.format("Particle spawns dropped: %d/s  GPU-drawn: %d", Stats.sPartSpawnDroppedPerSec, Stats.sPartGpu));
            if (SimplifyConfig.PARTICLES.adaptiveBudget > 0) {
                int f = com.simplify.client.particle.ParticleCuller.adaptiveFactor();
                out.add(String.format("Adaptive particles: %d on screen (budget %d) -> %s",
                        com.simplify.client.particle.ParticleCuller.adaptiveCount(), SimplifyConfig.PARTICLES.adaptiveBudget,
                        f <= 1 ? "no thinning" : String.format("1 in %d kept beyond %s blocks, %d thinned", f,
                                com.simplify.client.lod.AdaptiveBudget.fmt(com.simplify.client.particle.ParticleCuller.adaptiveNearCut()),
                                Stats.sPartAdaptive)));
            }
        }

        if (d.f3ShowEntities) {
            Entity looked = lookedAtEntity(mc);
            if (looked != null) {
                Class<?> c = looked.getClass();
                out.add("Looking at: §b" + c.getName() + "§r  LOD " + (com.simplify.client.cull.EntityRules.neverLod(c) ? "§cexempt§r" : "§anormal§r")
                        + ", culling " + (com.simplify.client.cull.EntityRules.neverCull(c) ? "§cexempt§r" : "§anormal§r")
                        + "  §7(exempt key: " + keyInfo(exemptKey) + "§7)§r");
            }
        }

        if (d.f3ShowDebugModes) {
            out.add("Keys: freeze " + keyInfo(freezeKey) + ", wireframe " + keyInfo(wireframeKey)
                    + ", cull boxes " + keyInfo(cullBoxesKey));
            out.add("GPU particles: " + GpuParticles.statusString()
                    + "  Wireframe: " + onOff(d.wireframe) + "  Cull boxes: " + onOff(d.cullBoxes));
            if (d.cullBoxes) {
                out.add("§cred§r=occluded §eyellow§r=density §9blue§r=distance §dmagenta§r=cave section §6orange§r=particle cell"
                        + (d.cullBoxesShowLod ? " §agreen§r=LOD1 §bcyan§r=LOD2 §5purple§r=LOD3" : ""));
            }
        }
        return out;
    }

    /** Key name, plus a red warning if another binding uses the same key (only one of them would work). */
    private static String keyInfo(KeyBinding kb) {
        int code = kb.getKeyCode();
        if (code == 0) {
            return "§7unbound§r";
        }
        String name = net.minecraft.client.settings.GameSettings.getKeyDisplayString(code);
        for (KeyBinding other : Minecraft.getMinecraft().gameSettings.keyBindings) {
            if (other != kb && other.getKeyCode() == code) {
                return name + " §c(also used by \"" + net.minecraft.client.resources.I18n.format(other.getKeyDescription())
                        + "\" - rebind in Controls)§r";
            }
        }
        return name;
    }

    private static String onOff(boolean b) {
        return b ? "§aON§r" : "§cOFF§r";
    }

    private static String flag(boolean b) {
        return b ? "§aon§r" : "§coff§r"; // plain words: ✔/✘ aren't reliably in the 1.12 font
    }

    private SimplifyClient() {
    }
}
