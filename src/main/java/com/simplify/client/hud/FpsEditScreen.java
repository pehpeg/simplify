package com.simplify.client.hud;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraftforge.common.config.Config;
import net.minecraftforge.common.config.ConfigManager;
import org.lwjgl.input.Mouse;

import java.io.IOException;

/**
 * Drag the FPS counter anywhere; scroll (or -/+) to resize. Saved as a fraction of the screen size, so it stays put
 * when the window or GUI scale changes.
 */
public class FpsEditScreen extends GuiScreen {
    private static final int DONE = 0, RESET = 1, SMALLER = 2, BIGGER = 3;
    private final GuiScreen parent;
    private boolean dragging;
    private int grabX, grabY;

    public FpsEditScreen(GuiScreen parent) {
        this.parent = parent;
    }

    @Override
    public void initGui() {
        buttonList.clear();
        int cy = height / 2 + 30;
        buttonList.add(new GuiButton(SMALLER, width / 2 - 100, cy, 20, 20, "-"));
        buttonList.add(new GuiButton(BIGGER, width / 2 + 80, cy, 20, 20, "+"));
        buttonList.add(new GuiButton(RESET, width / 2 - 76, cy, 74, 20, "Reset"));
        buttonList.add(new GuiButton(DONE, width / 2 + 2, cy, 74, 20, "Done"));
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawRect(0, 0, width, height, 0x40000000);
        ScaledResolution res = new ScaledResolution(mc);
        FpsOverlay.draw(mc, res);
        int[] b = FpsOverlay.bounds(mc, res);
        boolean hover = inside(mouseX, mouseY, b);
        int c = dragging ? 0xFFFFFF55 : hover ? 0xFFFFFFFF : 0xAAFFFFFF;
        drawHorizontalLine(b[0] - 1, b[0] + b[2], b[1] - 1, c);
        drawHorizontalLine(b[0] - 1, b[0] + b[2], b[1] + b[3], c);
        drawVerticalLine(b[0] - 1, b[1] - 1, b[1] + b[3], c);
        drawVerticalLine(b[0] + b[2], b[1] - 1, b[1] + b[3], c);
        drawCenteredString(fontRenderer, "Drag the FPS counter anywhere. Scroll or -/+ to resize.", width / 2, height / 2 - 4, 0xFFFFFF);
        drawCenteredString(fontRenderer, String.format("Size: %.2fx", SimplifyConfig.HUD.fpsScale), width / 2, height / 2 + 12, 0xAAAAAA);
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private static boolean inside(int x, int y, int[] b) {
        return x >= b[0] && x < b[0] + b[2] && y >= b[1] && y < b[1] + b[3];
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int button) throws IOException {
        int[] b = FpsOverlay.bounds(mc, new ScaledResolution(mc));
        if (button == 0 && inside(mouseX, mouseY, b)) {
            dragging = true;
            grabX = mouseX - b[0];
            grabY = mouseY - b[1];
            return;
        }
        super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    protected void mouseClickMove(int mouseX, int mouseY, int button, long timeSinceLastClick) {
        if (dragging) {
            SimplifyConfig.Hud cfg = SimplifyConfig.HUD;
            cfg.fpsPosition = SimplifyConfig.Corner.CUSTOM;
            cfg.fpsX = clamp01((mouseX - grabX) / (double) width);
            cfg.fpsY = clamp01((mouseY - grabY) / (double) height);
        }
    }

    @Override
    protected void mouseReleased(int mouseX, int mouseY, int state) {
        dragging = false;
        super.mouseReleased(mouseX, mouseY, state);
    }

    @Override
    public void handleMouseInput() throws IOException {
        super.handleMouseInput();
        int wheel = Mouse.getEventDWheel();
        if (wheel != 0) {
            resize(wheel > 0 ? 0.25 : -0.25);
        }
    }

    private void resize(double delta) {
        SimplifyConfig.Hud cfg = SimplifyConfig.HUD;
        cfg.fpsScale = Math.max(0.5, Math.min(6.0, Math.round((cfg.fpsScale + delta) * 4) / 4.0));
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        switch (button.id) {
            case SMALLER:
                resize(-0.25);
                break;
            case BIGGER:
                resize(0.25);
                break;
            case RESET:
                SimplifyConfig.HUD.fpsPosition = SimplifyConfig.Corner.TOP_LEFT;
                SimplifyConfig.HUD.fpsScale = 2.0;
                SimplifyConfig.HUD.fpsX = 0.01;
                SimplifyConfig.HUD.fpsY = 0.01;
                break;
            case DONE:
            default:
                mc.displayGuiScreen(parent);
                break;
        }
    }

    @Override
    public void onGuiClosed() {
        ConfigManager.sync(Simplify.MODID, Config.Type.INSTANCE);
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    private static double clamp01(double v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }
}
