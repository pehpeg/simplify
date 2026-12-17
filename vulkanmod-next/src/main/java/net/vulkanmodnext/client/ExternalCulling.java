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
    private static volatile LongPredicate hidden;
    private static volatile java.util.function.LongSupplier hiddenVersion;
    private static java.util.List<?> filterIn;
    private static int filterInSize = -1;
    private static int filterInGeneration;
    private static long filterVersion;
    private static final java.util.ArrayList<Object> filterOut = new java.util.ArrayList<>();
    private static long filteredAway;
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

    /**
     * Set by the culling mod: which sections it has proven hidden right now, and a number that changes whenever that
     * answer may have changed. The layer lists then leave hidden sections out, worked out once per change instead of
     * once per section per layer per frame.
     */
    public static void setHidden(LongPredicate predicate, java.util.function.LongSupplier version) {
        hidden = predicate;
        hiddenVersion = version;
        filterIn = null;
    }

    /**
     * The geometry sections without the ones the culling mod has hidden. Cached: rebuilt only when the input list,
     * the chunk-list generation or the culler's version changes. When the result differs from last time the kept
     * draw lists are told to rebuild.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static java.util.List filter(java.util.List in, int generation) {
        LongPredicate p = hidden;
        java.util.function.LongSupplier vs = hiddenVersion;
        if (p == null || vs == null) {
            return in;
        }
        long v;
        try {
            v = vs.getAsLong();
        } catch (Throwable t) {
            hidden = null;
            return in;
        }
        if (in == filterIn && in.size() == filterInSize && generation == filterInGeneration && v == filterVersion) {
            return filterOut;
        }
        int before = filterOut.size();
        long beforeHash = 1;
        for (Object o : filterOut) {
            beforeHash = beforeHash * 31 + System.identityHashCode(o);
        }
        filterOut.clear();
        long afterHash = 1;
        try {
            for (Object o : in) {
                net.minecraft.util.math.BlockPos pos = ((RenderInfo) o).vulkanmodnext$chunk().getPosition();
                if (p.test(key(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4))) {
                    filteredAway++;
                    continue;
                }
                filterOut.add(o);
                afterHash = afterHash * 31 + System.identityHashCode(o);
            }
        } catch (Throwable t) {
            hidden = null; // a broken hook costs the saving, never the world
            filterIn = null;
            return in;
        }
        filterIn = in;
        filterInSize = in.size();
        filterVersion = v;
        if (before != filterOut.size() || beforeHash != afterHash) {
            TerrainHooks.noteChunkListChanged();
        }
        // after our own bump, so the next layer this frame reuses the result instead of working it out again
        filterInGeneration = TerrainHooks.chunkListGeneration();
        return filterOut;
    }

    public static long takeFilteredAway() {
        long f = filteredAway;
        filteredAway = 0;
        return f;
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
