package github.kasuminova.stellarcore.mixin.ctm;

import github.kasuminova.stellarcore.client.resource.CtmBloomLayerFallback;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.data.IMetadataSection;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import team.chisel.ctm.client.util.ResourceUtil;

import java.io.IOException;

@Mixin(value = ResourceUtil.class, remap = false)
public class MixinResourceUtilBloom {

    // 未启用并行缓存时，原版 CTM 的读取也需要纹理路径上下文。
    @Redirect(method = "getMetadata(Lnet/minecraft/util/ResourceLocation;)Lteam/chisel/ctm/client/texture/IMetadataSectionCTM;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/resources/IResource;getMetadata(Ljava/lang/String;)Lnet/minecraft/client/resources/data/IMetadataSection;", remap = true),
            require = 1)
    private static IMetadataSection stellar_core$readMetadata(final IResource resource, final String section,
                                                             final ResourceLocation location) throws IOException {
        return CtmBloomLayerFallback.read(location, () -> resource.getMetadata(section));
    }
}
