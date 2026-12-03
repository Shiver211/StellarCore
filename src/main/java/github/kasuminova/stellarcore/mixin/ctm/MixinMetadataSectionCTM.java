package github.kasuminova.stellarcore.mixin.ctm;

import github.kasuminova.stellarcore.client.resource.CtmBloomLayerFallback;
import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import net.minecraft.util.BlockRenderLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import team.chisel.ctm.client.texture.IMetadataSectionCTM;

@Mixin(value = IMetadataSectionCTM.V1.class, remap = false)
public class MixinMetadataSectionCTM {

    @Redirect(method = "fromJson", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/BlockRenderLayer;valueOf(Ljava/lang/String;)Lnet/minecraft/util/BlockRenderLayer;"), require = 1)
    private static BlockRenderLayer stellar_core$resolveLayer(final String name) {
        return CtmBloomLayerFallback.resolve(name, StellarCoreConfig.BUG_FIXES.ctm.translucentBloomTextures);
    }
}
