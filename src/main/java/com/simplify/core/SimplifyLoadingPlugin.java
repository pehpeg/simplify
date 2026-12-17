package com.simplify.core;

import com.google.common.collect.ImmutableList;
import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;
import zone.rong.mixinbooter.IEarlyMixinLoader;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Map;

/**
 * Coremod entry point. Its only job is to hand our mixin config to MixinBooter early,
 * because every class we touch (RenderManager, ParticleManager, Particle, ...) is vanilla.
 * Sorting index is high so we apply after Relictium's own mixins.
 */
@IFMLLoadingPlugin.Name("SimplifyCore")
@IFMLLoadingPlugin.MCVersion("1.12.2")
@IFMLLoadingPlugin.SortingIndex(1500)
public class SimplifyLoadingPlugin implements IFMLLoadingPlugin, IEarlyMixinLoader {

    public SimplifyLoadingPlugin() {
        // VulkanMod-Next's "Smart Leaves" hooks the same leaf-face check as Simplify's leaf culling, and whichever runs
        // first wins. Simplify's leaf modes cover it (and INTERIOR keeps tree outlines), so pin theirs off; VulkanMod-Next
        // reads this property when it loads its config and shows the setting as held by another mod.
        if (System.getProperty("vulkanmodnext.smartLeaves") == null) {
            System.setProperty("vulkanmodnext.smartLeaves", "false");
        }
    }

    @Override
    public List<String> getMixinConfigs() {
        // The Relictium config is "required": false, so it is simply skipped when Relictium is not installed.
        return ImmutableList.of("mixins.simplify.json", "mixins.simplify.relictium.json", "mixins.simplify.vulkanmodnext.json", "mixins.simplify.hudmods.json");
    }

    @Override
    public String[] getASMTransformerClass() {
        return null;
    }

    @Override
    public String getModContainerClass() {
        return null;
    }

    @Nullable
    @Override
    public String getSetupClass() {
        return null;
    }

    @Override
    public void injectData(Map<String, Object> data) {
    }

    @Override
    public String getAccessTransformerClass() {
        return null;
    }
}
