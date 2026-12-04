package com.simplify.client.cull;

/**
 * Duck interface mixed into Entity and TileEntity. The occlusion thread writes, the render thread reads.
 */
public interface Cullable {
    /** Written by the occlusion thread. */
    void simplify$setOcclusionResult(boolean occluded, long timeNanos);

    /** True only if the latest occlusion result says "hidden" and is still fresh. */
    boolean simplify$isOccluded(long nowNanos);
}
