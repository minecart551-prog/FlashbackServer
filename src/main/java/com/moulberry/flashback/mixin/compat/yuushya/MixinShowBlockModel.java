package com.moulberry.flashback.mixin.compat.yuushya;

import com.moulberry.flashback.Flashback;
import com.moulberry.mixinconstraints.annotations.IfModLoaded;
import net.fabricmc.fabric.api.renderer.v1.render.RenderContext;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * [Diag] Logs what Yuushya's show block model sees on the client when it tries to emit quads.
 */
@IfModLoaded("yuushya_modelling")
@Pseudo
@Mixin(targets = "com.yuushya.modelling.fabriclike.client.ShowBlockModel", remap = false)
public class MixinShowBlockModel {

    @Unique
    private static final AtomicInteger flashback$nullBeLogs = new AtomicInteger();

    @Unique
    private static final AtomicInteger flashback$emptyBeLogs = new AtomicInteger();

    @Unique
    private static final AtomicInteger flashback$okLogs = new AtomicInteger();

    @Inject(method = "emitBlockQuads", at = @At("HEAD"))
    private void flashback$logEmitBlockQuads(BlockAndTintGetter blockView, BlockState state, BlockPos pos,
                                             Supplier<RandomSource> randomSupplier, RenderContext context,
                                             CallbackInfo ci) {
        if (!Flashback.isInReplay()) {
            return;
        }
        BlockEntity blockEntity = blockView.getBlockEntity(pos);
        if (blockEntity == null) {
            int n = flashback$nullBeLogs.incrementAndGet();
            if (n <= 20) {
                Flashback.LOGGER.warn("[Diag] ShowBlockModel.emitBlockQuads at {} in {}: BE is NULL (view={})",
                        pos, state, blockView.getClass().getName());
            }
        } else {
            CompoundTag tag = blockEntity.getUpdateTag();
            ListTag blocks = tag.getList("Blocks", 10);
            if (blocks.isEmpty()) {
                int n = flashback$emptyBeLogs.incrementAndGet();
                if (n <= 20) {
                    Flashback.LOGGER.warn("[Diag] ShowBlockModel.emitBlockQuads at {}: BE {} has NO Blocks data (tag keys={})",
                            pos, blockEntity.getClass().getName(), tag.getAllKeys());
                }
            } else {
                int n = flashback$okLogs.incrementAndGet();
                if (n <= 10) {
                    Flashback.LOGGER.info("[Diag] ShowBlockModel.emitBlockQuads at {}: BE {} Blocks={} first={}",
                            pos, blockEntity.getClass().getName(), blocks.size(),
                            blocks.getCompound(0).getCompound("BlockState"));
                }
            }
        }
    }

}
