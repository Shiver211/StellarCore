package github.kasuminova.stellarcore.mixin.minecraft.forge.bakedquad;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import github.kasuminova.stellarcore.client.pool.StellarUnpackedDataPool;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.client.model.pipeline.IVertexConsumer;
import net.minecraftforge.client.model.pipeline.UnpackedBakedQuad;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(UnpackedBakedQuad.class)
public class MixinUnpackedBakedQuad {

    @Final
    @Mutable
    @Shadow(remap = false)
    protected float[][][] unpackedData;

    @SuppressWarnings("ConstantValue")
    @Inject(method = "<init>", at = @At("RETURN"))
    private void injectInit(final float[][][] unpackedData, final int tint, final EnumFacing orientation, final TextureAtlasSprite texture, final boolean applyDiffuseLighting, final VertexFormat format, final CallbackInfo ci) {
        if ((Object) (this).getClass() == UnpackedBakedQuad.class) {
            StellarUnpackedDataPool.canonicalizeAsync(unpackedData, (canonicalizedData) -> this.unpackedData = canonicalizedData);
        }
    }

    @WrapOperation(
            method = "pipe",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/model/pipeline/IVertexConsumer;put(I[F)V",
                    ordinal = 0
            ),
            remap = false
    )
    private void stellar_core$copyUnpackedElementOnPipe(final IVertexConsumer parent, final int element, final float[] data, final Operation<Void> original) {
        // Forge 的 pipe() 直接传出内部数组引用，Mantle 等消费端会原地覆写颜色分量，必须拷贝以保护共享池数据。
        original.call(parent, element, data.length > 0 ? data.clone() : data);
    }

}
