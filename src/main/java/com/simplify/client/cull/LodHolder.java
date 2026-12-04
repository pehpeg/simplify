package com.simplify.client.cull;

/**
 * Per-entity level of detail, recomputed every frame in RenderManager.shouldRender and read by the
 * renderer mixins later in the same frame.
 * 0 = full detail, 1 = no shadow / single item model, 2 = also no layers and no name tag,
 * 3 = impostor (flat captured picture) for living mobs.
 */
public interface LodHolder {
    int simplify$getLod();

    void simplify$setLod(int lod);

    /** Frame in which the cull decision below was made (-1 = never). */
    long simplify$getCullFrame();

    boolean simplify$wasCulled();

    void simplify$setCullResult(long frame, boolean culled);

    /** Cached impostor key (mob class + texture), computed once per entity. */
    Object simplify$getImpostorKey();

    void simplify$setImpostorKey(Object key);
}
