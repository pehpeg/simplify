package com.simplify.client.hud;

import com.simplify.SimplifyConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;

import java.util.Arrays;

/**
 * Large on-screen FPS counter. Frame times are measured between render ticks; the 1% low is the FPS of the
 * slowest 1% of the last 600 frames, which shows stutter that an average hides.
 * Position: a corner, or anywhere (CUSTOM) by dragging it in {@link FpsEditScreen}.
 */
public final class FpsOverlay {
    private static final int SAMPLES = 600;
    private static final long[] frameNanos = new long[SAMPLES];
    private static final long[] sorted = new long[SAMPLES];
    private static int index, filled;
    private static long lastFrame;

    private static int lowFps;
    private static float avgMs;
    private static long lastStatsUpdate;

    /** RenderTickEvent START. */
    public static void onFrameStart() {
        long now = System.nanoTime();
        if (lastFrame != 0) {
            long dt = now - lastFrame;
            if (dt > 0 && dt < 5_000_000_000L) { // ignore pauses longer than 5 s
                frameNanos[index] = dt;
                index = (index + 1) % SAMPLES;
                if (filled < SAMPLES) {
                    filled++;
                }
            }
        }
        lastFrame = now;

        // Percentiles don't need to update every frame.
        if (now - lastStatsUpdate > 250_000_000L && filled > 10) {
            lastStatsUpdate = now;
            System.arraycopy(frameNanos, 0, sorted, 0, filled);
            Arrays.sort(sorted, 0, filled);
            int p99 = Math.min(filled - 1, (int) Math.floor(filled * 0.99));
            lowFps = (int) Math.round(1e9 / sorted[p99]);
            long sum = 0;
            int n = Math.min(filled, 60);
            for (int i = 0; i < n; i++) {
                sum += frameNanos[(index - 1 - i + SAMPLES) % SAMPLES];
            }
            avgMs = (float) (sum / (double) n / 1e6);
        }
    }

    static String text() {
        SimplifyConfig.Hud cfg = SimplifyConfig.HUD;
        StringBuilder sb = new StringBuilder().append(Minecraft.getDebugFPS()).append(" FPS");
        if (cfg.fpsShowOnePercentLow && filled > 10) {
            sb.append("  1% low ").append(lowFps);
        }
        if (cfg.fpsShowFrameTime && filled > 10) {
            sb.append(String.format("  %.1f ms", avgMs));
        }
        return sb.toString();
    }

    /**
     * Counter rectangle in GUI pixels: {x, y, width, height} (the background box, already scaled).
     */
    static int[] bounds(Minecraft mc, ScaledResolution res) {
        SimplifyConfig.Hud cfg = SimplifyConfig.HUD;
        FontRenderer font = mc.fontRenderer;
        float scale = (float) cfg.fpsScale;
        int w = Math.round((font.getStringWidth(text()) + 4) * scale);
        int h = Math.round((font.FONT_HEIGHT + 2) * scale);
        int sw = res.getScaledWidth(), sh = res.getScaledHeight();
        int m = cfg.fpsMargin;
        int x, y;
        switch (cfg.fpsPosition) {
            case TOP_RIGHT:
                x = sw - w - m;
                y = m;
                break;
            case BOTTOM_LEFT:
                x = m;
                y = sh - h - m;
                break;
            case BOTTOM_RIGHT:
                x = sw - w - m;
                y = sh - h - m;
                break;
            case CUSTOM:
                x = (int) Math.round(cfg.fpsX * sw);
                y = (int) Math.round(cfg.fpsY * sh);
                break;
            case TOP_LEFT:
            default:
                x = m;
                y = m;
                break;
        }
        // always keep it fully on screen
        x = Math.max(0, Math.min(x, sw - w));
        y = Math.max(0, Math.min(y, sh - h));
        return new int[]{x, y, w, h};
    }

    /** RenderGameOverlayEvent.Post (ALL). */
    public static void render() {
        SimplifyConfig.Hud cfg = SimplifyConfig.HUD;
        Minecraft mc = Minecraft.getMinecraft();
        if (!cfg.fpsCounter || mc.gameSettings.hideGUI || (cfg.fpsHideWithF3 && mc.gameSettings.showDebugInfo)
                || mc.currentScreen instanceof FpsEditScreen) {
            return;
        }
        draw(mc, new ScaledResolution(mc));
    }

    /** Draws the counter at its configured place. Also used by the edit screen. */
    static void draw(Minecraft mc, ScaledResolution res) {
        SimplifyConfig.Hud cfg = SimplifyConfig.HUD;
        int fps = Minecraft.getDebugFPS();
        int color;
        if (cfg.fpsColorMode == SimplifyConfig.FpsColorMode.DYNAMIC) {
            color = fps >= 60 ? 0x55FF55 : fps >= 30 ? 0xFFFF55 : 0xFF5555;
        } else {
            try {
                color = Integer.parseInt(cfg.fpsColor.replace("#", "").trim(), 16) & 0xFFFFFF;
            } catch (NumberFormatException e) {
                color = 0xFFFFFF;
            }
        }
        int[] b = bounds(mc, res);
        float scale = (float) cfg.fpsScale;
        GlStateManager.pushMatrix();
        GlStateManager.translate(b[0], b[1], 0);
        GlStateManager.scale(scale, scale, 1f);
        String text = text();
        FontRenderer font = mc.fontRenderer;
        if (cfg.fpsBackground) {
            Gui.drawRect(0, 0, font.getStringWidth(text) + 4, font.FONT_HEIGHT + 2, 0x90000000);
        }
        font.drawStringWithShadow(text, 2, 2, color);
        GlStateManager.popMatrix();
        GlStateManager.color(1f, 1f, 1f, 1f);
    }

    private FpsOverlay() {
    }
}
