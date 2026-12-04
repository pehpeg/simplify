package com.simplify.client.cull;

/**
 * Per-entity level of detail, recomputed every frame in RenderManager.shouldRender and read by the
 * renderer mixins later in the same frame.
 * 0 = full detail, 1 = no shadow / single item model, 2 = also no layers and no name tag.
 */
public interface LodHolder {
    int simplify$getLod();

    void simplify$setLod(int lod);
}
