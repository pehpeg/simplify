package com.simplify.client.gl;

import com.simplify.SimplifyConfig;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * Answers "what is the GL state right now" questions from GlStateManager's record instead of the driver.
 * Every glGet / glIsEnabled makes the CPU wait for the driver (on NVIDIA it syncs with the driver thread),
 * and mods that save the state around each HUD effect ask ~19 of them per effect, per frame.
 *
 * Only state the game records reliably is answered here; anything else (the current shader program,
 * a colour after GlStateManager.resetColor) still goes to the driver. The first pushes, and one in
 * every 512 after, are checked against the driver; if the record keeps disagreeing (a mod changing the
 * state behind the game's back), the cache switches itself off for the session and says so in the log.
 */
public final class GlStateCache {
    private GlStateCache() {}

    private static final Logger LOG = LogManager.getLogger("Simplify");
    private static final int UNKNOWN = Integer.MIN_VALUE;
    private static final IntBuffer IB = BufferUtils.createIntBuffer(16);
    private static final FloatBuffer FB = BufferUtils.createFloatBuffer(16);

    private static long pushes;
    private static boolean verifying, pushMismatch, off;
    private static int verified, mismatched;
    private static final java.util.Set<Integer> reported = new java.util.HashSet<>();
    // per question: [times checked, times the record was wrong]; a question that is often wrong goes back to the driver
    private static final java.util.Map<Integer, int[]> checks = new java.util.HashMap<>();
    private static final java.util.Set<Integer> untrusted = new java.util.HashSet<>();

    /** While a save looks at another texture unit's capabilities without switching to it: that unit's index, else -1. */
    private static int virtualUnit = -1;

    /** The shader program in use, as set through OpenGlHelper.glUseProgram (see MixinOpenGlHelperProgram). */
    public static int program;

    // stats for F3 / the profile report
    public static long answered, passedThrough;

    private static boolean use() {
        return !off && SimplifyConfig.enabled && SimplifyConfig.glStateCache;
    }

    /** At the start of a save: decides whether this one is checked against the driver. */
    public static void beginPush() {
        virtualUnit = -1;
        if (verifying) endCheck();
        if (!use()) return;
        pushes++;
        verifying = pushes <= 64 || pushes % 512 == 0;
        pushMismatch = false;
    }

    private static void endCheck() {
        verifying = false;
        verified++;
        if (pushMismatch) mismatched++;
        if (verified >= 64 && mismatched * 2 >= verified && untrusted.size() >= 4) {
            off = true;
            LOG.warn("Simplify: GL state cache switched off: the game's record of the GL state disagreed with the driver in {} of {} checks", mismatched, verified);
        }
    }

    public static boolean isOff() {
        return off;
    }

    private static boolean trusted(int pname) {
        return untrusted.isEmpty() || !untrusted.contains(pname);
    }

    private static void checked(int pname, boolean wrong) {
        int[] c = checks.get(pname);
        if (c == null) checks.put(pname, c = new int[2]);
        c[0]++;
        if (wrong) c[1]++;
        if (c[0] >= 16 && c[1] * 4 >= c[0] && untrusted.add(pname)) {
            LOG.warn("Simplify: GL state cache: the record of 0x{} was wrong in {} of {} checks, asking the driver for it from now on", Integer.toHexString(pname), c[1], c[0]);
        }
    }

    private static void mismatch(int pname, Object cached, Object real) {
        pushMismatch = true;
        if (reported.size() < 32 && reported.add(pname)) {
            LOG.info("Simplify: GL state cache: 0x{} recorded {} but the driver says {}", Integer.toHexString(pname), cached, real);
        }
    }

    // ------------------------------------------------------------------ integers

    public static int getInt(int pname) {
        if (!use()) return realInt(pname);
        int v = trusted(pname) ? cachedInt(pname) : UNKNOWN;
        if (v == UNKNOWN) {
            passedThrough++;
            return realInt(pname);
        }
        if (verifying) {
            int r = realInt(pname);
            checked(pname, r != v);
            if (r != v) mismatch(pname, v, r);
            return r;
        }
        answered++;
        return v;
    }

    private static int realInt(int pname) {
        IB.clear();
        GL11.glGetInteger(pname, IB);
        return IB.get(0);
    }

    private static int cachedInt(int pname) {
        switch (pname) {
            case 0x8B8D: return program;                                            // GL_CURRENT_PROGRAM
            case 0x84E0: return OpenGlHelper.defaultTexUnit + GlStateManager.activeTextureUnit; // GL_ACTIVE_TEXTURE
            case GL11.GL_DEPTH_FUNC: return GlStateManager.depthState.depthFunc;
            case GL11.GL_SHADE_MODEL: return GlStateManager.activeShadeModel;
            case 0x80C9: return GlStateManager.blendState.srcFactor;        // GL_BLEND_SRC_RGB
            case 0x80C8: return GlStateManager.blendState.dstFactor;        // GL_BLEND_DST_RGB
            case 0x80CB: return GlStateManager.blendState.srcFactorAlpha;   // GL_BLEND_SRC_ALPHA
            case 0x80CA: return GlStateManager.blendState.dstFactorAlpha;   // GL_BLEND_DST_ALPHA
            default: return UNKNOWN;
        }
    }

    // ------------------------------------------------------------------ capabilities

    public static boolean isEnabled(int cap) {
        if (!use()) return GL11.glIsEnabled(cap);
        int v = trusted(cap) ? cachedCap(cap) : -1;
        if (v < 0) {
            passedThrough++;
            return GL11.glIsEnabled(cap);
        }
        boolean c = v == 1;
        if (verifying) {
            boolean r = GL11.glIsEnabled(cap);
            checked(cap, r != c);
            if (r != c) mismatch(cap, c, r);
            return r;
        }
        answered++;
        return c;
    }

    private static int b(GlStateManager.BooleanState s) {
        return s == null ? -1 : (s.currentState ? 1 : 0);
    }

    private static int cachedCap(int cap) {
        switch (cap) {
            case GL11.GL_BLEND: return b(GlStateManager.blendState.blend);
            case GL11.GL_ALPHA_TEST: return b(GlStateManager.alphaState.alphaTest);
            case GL11.GL_DEPTH_TEST: return b(GlStateManager.depthState.depthTest);
            case GL11.GL_CULL_FACE: return b(GlStateManager.cullState.cullFace);
            case GL11.GL_LIGHTING: return b(GlStateManager.lightingState);
            case GL11.GL_FOG: return b(GlStateManager.fogState.fog);
            case GL11.GL_COLOR_MATERIAL: return b(GlStateManager.colorMaterialState.colorMaterial);
            case GL11.GL_TEXTURE_2D: {
                int u = virtualUnit >= 0 ? virtualUnit : GlStateManager.activeTextureUnit;
                GlStateManager.TextureState[] t = GlStateManager.textureState;
                return u >= 0 && u < t.length ? b(t[u].texture2DState) : -1;
            }
            default: return -1;
        }
    }

    /**
     * For a restore that sets a capability "on the card and in the game's record whatever the record thought":
     * true when the record (trusted, and checked against the driver) already says so, so the two driver calls can be skipped.
     */
    public static boolean capAlreadySet(int cap, boolean on) {
        if (!use() || verifying || !trusted(cap)) return false;
        int v = cachedCap(cap);
        return v >= 0 && (v == 1) == on;
    }

    /**
     * GlGuard's unit(u) switches to the other unit and back, so the driver is told twice even when the game's
     * record already has it right (two driver calls). With a trusted record (ACTIVE_TEXTURE checked against
     * the driver) one ordinary GlStateManager switch does, and it skips the call when nothing changes.
     * In a save, looking at the lightmap unit's TEXTURE_2D needs no switch at all: it only notes the unit.
     */
    public static void saveUnit(int unit) {
        if (unit != OpenGlHelper.defaultTexUnit && unitTrusted() && trusted(GL11.GL_TEXTURE_2D)) {
            int u = unit - OpenGlHelper.defaultTexUnit;
            if (u >= 0 && u < GlStateManager.textureState.length) {
                virtualUnit = u;
                answered++;
                return;
            }
        }
        virtualUnit = -1;
        restoreUnit(unit);
    }

    public static void restoreUnit(int unit) {
        if (unitTrusted()) {
            GlStateManager.setActiveTexture(unit);
            return;
        }
        // GlGuard's own way: through the other unit, so the driver is told whatever the record thought
        GlStateManager.setActiveTexture(unit == OpenGlHelper.defaultTexUnit ? OpenGlHelper.lightmapTexUnit : OpenGlHelper.defaultTexUnit);
        GlStateManager.setActiveTexture(unit);
    }

    private static boolean unitTrusted() {
        return use() && !verifying && trusted(0x84E0);
    }

    /**
     * GlGuard.hud() puts the HUD state in place by switching every setting the wrong way and back
     * (depth mask, blend, blend function, texture, lighting, colour, texture unit), so the driver is told
     * each one twice whatever the game's record says: a dozen driver calls per effect. With the record
     * trusted for all of them (checked against the driver), the same state is set the ordinary way, and
     * GlStateManager skips whatever is already right. Returns false when the record can't be trusted;
     * the original then runs.
     */
    public static boolean hudFast() {
        if (!unitTrusted() || !trusted(GL11.GL_DEPTH_WRITEMASK) || !trusted(GL11.GL_BLEND) || !trusted(GL11.GL_TEXTURE_2D)
                || !trusted(GL11.GL_LIGHTING) || !trusted(GL11.GL_CURRENT_COLOR)
                || !trusted(0x80C9) || !trusted(0x80C8) || !trusted(0x80CB) || !trusted(0x80CA)) {
            return false;
        }
        GlStateManager.depthMask(false);
        restoreUnit(OpenGlHelper.defaultTexUnit);
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.color(1f, 1f, 1f, 1f);
        answered++;
        return true;
    }

    // ------------------------------------------------------------------ the rest

    public static boolean getBoolean(int pname) {
        if (use() && pname == GL11.GL_DEPTH_WRITEMASK && trusted(pname)) {
            boolean c = GlStateManager.depthState.maskEnabled;
            if (verifying) {
                boolean r = GL11.glGetBoolean(pname);
                checked(pname, r != c);
                if (r != c) mismatch(pname, c, r);
                return r;
            }
            answered++;
            return c;
        }
        passedThrough++;
        return GL11.glGetBoolean(pname);
    }

    /** Fills buf from its position, like glGetFloat, without moving the position. */
    public static void getFloat(int pname, FloatBuffer buf) {
        if (use() && pname == GL11.GL_CURRENT_COLOR && trusted(pname)) {
            GlStateManager.Color col = GlStateManager.colorState;
            float r = col.red, g = col.green, bl = col.blue, a = col.alpha;
            if (r >= 0f && g >= 0f && bl >= 0f && a >= 0f) {   // after resetColor the record is -1: unknown
                if (verifying) {
                    GL11.glGetFloat(pname, buf);
                    int p = buf.position();
                    boolean wrong = Math.abs(buf.get(p) - r) > 0.004f || Math.abs(buf.get(p + 1) - g) > 0.004f
                            || Math.abs(buf.get(p + 2) - bl) > 0.004f || Math.abs(buf.get(p + 3) - a) > 0.004f;
                    checked(pname, wrong);
                    if (wrong) {
                        mismatch(pname, r + "," + g + "," + bl + "," + a, buf.get(p) + "," + buf.get(p + 1) + "," + buf.get(p + 2) + "," + buf.get(p + 3));
                    }
                    return;
                }
                int p = buf.position();
                buf.put(p, r).put(p + 1, g).put(p + 2, bl).put(p + 3, a);
                answered++;
                return;
            }
        }
        passedThrough++;
        GL11.glGetFloat(pname, buf);
    }
}
