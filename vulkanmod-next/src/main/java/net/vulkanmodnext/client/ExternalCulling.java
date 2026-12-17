package net.vulkanmodnext.client;

import java.util.function.LongPredicate;

/**
 * A door for a culling mod (Simplify) to tell the visibility walk which sections are sealed off from the camera.
 *
 * <p>"Sealed" means no open path of air connects the section to the camera - a cave behind solid rock - so nothing
 * in it, and nothing reached only through it, can be on screen. The walk still lists such a section (so the game
 * keeps rebuilding it) but does not walk on through it and does not hand its block entities to the renderer. That
 * is what saves time while moving: the walk stops at the rock instead of crawling every cave under the player.
 *
 * <p>Keys are packed as {@link #key(int, int, int)}: section x and z in 22 bits each, section y in 20 bits.
 * Nothing here is set unless another mod sets it, and every failure of the predicate is treated as "not sealed".
 */
public final class ExternalCulling {

    private static volatile LongPredicate sealed;
    private static volatile boolean rewalk;
    private static long pruned;

    private ExternalCulling() {
    }

    public static long key(int sectionX, int sectionY, int sectionZ) {
        return ((long) (sectionX & 0x3FFFFF) << 42) | ((long) (sectionZ & 0x3FFFFF) << 20) | (long) (sectionY & 0xFFFFF);
    }

    /** Set by the culling mod; null turns it off. */
    public static void setSealed(LongPredicate predicate) {
        sealed = predicate;
        rewalk = true;
    }

    /** The culling mod's answer changed (a cave was opened, the camera moved into another room): walk again now. */
    public static void requestRewalk() {
        rewalk = true;
    }

    static boolean consumeRewalk() {
        boolean r = rewalk;
        rewalk = false;
        return r;
    }

    public static boolean active() {
        return sealed != null;
    }

    static boolean isSealed(int sectionX, int sectionY, int sectionZ) {
        LongPredicate p = sealed;
        if (p == null) {
            return false;
        }
        try {
            if (p.test(key(sectionX, sectionY, sectionZ))) {
                pruned++;
                return true;
            }
        } catch (Throwable t) {
            sealed = null; // a broken hook costs the saving, never the world
        }
        return false;
    }

    /** For the diagnostics line: sections the walk stopped at since the last call. */
    public static long takePruned() {
        long p = pruned;
        pruned = 0;
        return p;
    }

    /** Package-private bridge for the mixin, which lives in another package. */
    public static boolean takeRewalkRequest() {
        return consumeRewalk();
    }
}
