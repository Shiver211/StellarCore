package github.kasuminova.stellarcore.mixin.minecraft.forge.modeltransform;

import com.google.common.collect.ImmutableMap;
import github.kasuminova.stellarcore.client.pool.ModelTransformPool;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraftforge.client.model.PerspectiveMapWrapper;
import net.minecraftforge.common.model.TRSRTransformation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = PerspectiveMapWrapper.class, remap = false)
public abstract class MixinPerspectiveMapWrapper {

    @Final
    @Shadow
    @Mutable
    private ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> transforms;

    @Inject(
            method = "<init>(Lnet/minecraft/client/renderer/block/model/IBakedModel;Lcom/google/common/collect/ImmutableMap;)V",
            at = @At("RETURN")
    )
    private void stellar_core$canonicalizeTransforms(
            final IBakedModel parent,
            final ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> transforms,
            final CallbackInfo ci
    ) {
        this.transforms = ModelTransformPool.canonicalizeTransforms(this.transforms);
    }
}
