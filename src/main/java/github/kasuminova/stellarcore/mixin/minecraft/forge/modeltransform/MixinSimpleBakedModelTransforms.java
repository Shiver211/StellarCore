package github.kasuminova.stellarcore.mixin.minecraft.forge.modeltransform;

import github.kasuminova.stellarcore.client.pool.ModelTransformPool;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.SimpleBakedModel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SimpleBakedModel.class)
public abstract class MixinSimpleBakedModelTransforms {

    @Final
    @Shadow
    @Mutable
    protected ItemCameraTransforms cameraTransforms;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void stellar_core$canonicalizeCameraTransforms(final CallbackInfo ci) {
        this.cameraTransforms = ModelTransformPool.canonicalizeCameraTransforms(this.cameraTransforms);
    }
}
