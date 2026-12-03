package github.kasuminova.stellarcore.mixin.ctm;

import com.google.gson.JsonParseException;
import github.kasuminova.stellarcore.client.resource.CtmBloomLayerFallback;
import github.kasuminova.stellarcore.client.resource.ResourceMetadataCache;
import github.kasuminova.stellarcore.shaded.org.jctools.maps.NonBlockingHashMap;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.IResource;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.chisel.ctm.client.texture.IMetadataSectionCTM;
import team.chisel.ctm.client.util.ResourceUtil;

import java.io.FileNotFoundException;
import java.io.IOException;

@Mixin(value = ResourceUtil.class, remap = false)
public class MixinResourceUtil {

    @Unique
    private static final ResourceMetadataCache<ResourceLocation, IMetadataSectionCTM> stellar_core$metadata = new ResourceMetadataCache<>();

    @Unique
    private static final NonBlockingHashMap<String, ResourceLocation> stellar_core$absoluteLocations = new NonBlockingHashMap<>();

    @Redirect(method = {
            "getMetadata(Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;)Lteam/chisel/ctm/client/texture/IMetadataSectionCTM;",
            "getResource(Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;)Lnet/minecraft/client/resources/IResource;"
        }, at = @At(value = "INVOKE",
            target = "Lteam/chisel/ctm/client/util/ResourceUtil;toResourceLocation(Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;)Lnet/minecraft/util/ResourceLocation;"), require = 1)
    private static ResourceLocation stellar_core$reuseAbsoluteLocation(final TextureAtlasSprite sprite) {
        final String name = sprite.getIconName();
        ResourceLocation location = stellar_core$absoluteLocations.get(name);
        if (location == null) {
            location = ResourceUtil.spriteToAbsolute(new ResourceLocation(name));
            final ResourceLocation previous = stellar_core$absoluteLocations.putIfAbsent(name, location);
            if (previous != null) {
                location = previous;
            }
        }
        // The caller still invokes spriteToAbsolute; it is idempotent for an absolute location.
        return location;
    }

    @Inject(method = "invalidateCaches", at = @At("RETURN"), require = 1)
    private static void stellar_core$clearLocations(final CallbackInfo ci) {
        stellar_core$metadata.clear();
        stellar_core$absoluteLocations.clear();
    }

    @Inject(
            method = "getMetadata(Lnet/minecraft/util/ResourceLocation;)Lteam/chisel/ctm/client/texture/IMetadataSectionCTM;",
            at = @At("HEAD"), cancellable = true, require = 1
    )
    private static void stellar_core$getMetadata(final ResourceLocation location,
                                                 final CallbackInfoReturnable<IMetadataSectionCTM> cir) throws IOException {
        cir.setReturnValue(stellar_core$metadata.get(location, MixinResourceUtil::stellar_core$loadMetadata));
    }

    @Unique
    private static IMetadataSectionCTM stellar_core$loadMetadata(final ResourceLocation location) throws IOException {
        // 沿用 CTM 的资源优先级、关流和异常语义，只替换缓存协调方式。
        try (IResource resource = ResourceUtil.getResource(location)) {
            return CtmBloomLayerFallback.read(location, () -> resource.getMetadata("ctm"));
        } catch (FileNotFoundException missing) {
            return null;
        } catch (JsonParseException failure) {
            throw new IOException("Error loading metadata for location " + location, failure);
        }
    }

}
