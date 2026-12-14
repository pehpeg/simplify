package com.simplify.mixin.block;

import com.simplify.SimplifyConfig;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Leaf culling. With fancy leaves, vanilla draws every face between two leaf blocks, so a tree canopy is mostly
 * hidden inner faces. Relictium's chunk builder asks shouldSideBeRendered for every face, so this applies there.
 * Neighbours are recognised by material, so modded leaves count as leaves too.
 */
@Mixin(BlockLeaves.class)
public abstract class MixinBlockLeaves {

    @Inject(method = "shouldSideBeRendered", at = @At("HEAD"), cancellable = true)
    private void simplify$cullLeafFace(IBlockState state, IBlockAccess world, BlockPos pos, EnumFacing side,
                                       CallbackInfoReturnable<Boolean> cir) {
        // the mode chunks are being built with (changes only together with a chunk reload, so all chunks match)
        SimplifyConfig.LeafMode mode = com.simplify.client.SimplifyClient.meshedLeaves;
        if (mode == null) {
            mode = SimplifyConfig.enabled ? SimplifyConfig.LEAVES.mode : SimplifyConfig.LeafMode.OFF;
        }
        if (mode == SimplifyConfig.LeafMode.OFF) {
            return;
        }
        BlockPos n = pos.offset(side);
        if (world.getBlockState(n).getMaterial() != Material.LEAVES) {
            return; // faces towards air, logs, etc. are handled normally
        }
        if (mode == SimplifyConfig.LeafMode.HOLLOW) {
            cir.setReturnValue(false);
            return;
        }
        if (mode == SimplifyConfig.LeafMode.INTERIOR) {
            // a block buried in leaves draws nothing; the outer layer doesn't draw the faces that point into it
            if (simplify$interior(world, pos) || simplify$interior(world, n)) {
                cir.setReturnValue(false);
            }
            return;
        }
        // SMART: the neighbour leaf is itself covered from that side, so this face can only be glimpsed
        // through two layers of leaves. Hide it.
        IBlockState beyond = world.getBlockState(n.offset(side));
        if (beyond.getMaterial() == Material.LEAVES || beyond.isOpaqueCube()) {
            cir.setReturnValue(false);
        }
    }

    /** Leaf block with a leaf or solid block on all six sides: nothing of it can be seen. */
    private static boolean simplify$interior(IBlockAccess world, BlockPos p) {
        for (EnumFacing f : EnumFacing.values()) {
            IBlockState s = world.getBlockState(p.offset(f));
            if (s.getMaterial() != Material.LEAVES && !s.isOpaqueCube()) {
                return false;
            }
        }
        return true;
    }
}
