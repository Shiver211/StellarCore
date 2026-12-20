package github.kasuminova.stellarcore.mixin.minecraft.forge.vanillamodel;

import com.google.common.collect.ImmutableMap;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelBlock;
import net.minecraft.client.renderer.block.model.SimpleBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.model.PerspectiveMapWrapper;
import net.minecraftforge.client.model.animation.ModelBlockAnimation;
import net.minecraftforge.common.model.IModelState;
import net.minecraftforge.common.model.TRSRTransformation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.function.Function;

@Mixin(targets = "net.minecraftforge.client.model.ModelLoader$VanillaModelWrapper", remap = false)
public abstract class MixinVanillaModelWrapper {

    @Final
    @Shadow
    private ModelBlockAnimation animation;

    @Inject(
            method = "bakeNormal",
            at = @At(
                    value = "NEW",
                    target = "net/minecraftforge/client/model/ModelLoader$VanillaModelWrapper$1"
            ),
            cancellable = true
    )
    private void stellar_core$returnPlainPerspectiveWrapper(
            final ModelBlock model,
            final IModelState perState,
            final IModelState modelState,
            final List<TRSRTransformation> newTransforms,
            final VertexFormat format,
            final Function<ResourceLocation, TextureAtlasSprite> bakedTextureGetter,
            final boolean uvLocked,
            final CallbackInfoReturnable<IBakedModel> cir,
            @Local final SimpleBakedModel.Builder builder
    ) {
        if (stellar_core$isStaticAnimation(this.animation)) {
            cir.setReturnValue(new PerspectiveMapWrapper(builder.makeBakedModel(), perState));
        }
    }

    @Unique
    private static boolean stellar_core$isStaticAnimation(final ModelBlockAnimation animation) {
        if (animation == null) {
            return true;
        }
        ImmutableMap<String, ?> clips = animation.getClips();
        if (clips != null && !clips.isEmpty()) {
            return false;
        }
        ImmutableMap<String, ImmutableMap<String, float[]>> joints =
                ((AccessorModelBlockAnimation) animation).stellar_core$getJoints();
        return joints == null || joints.isEmpty();
    }
}
