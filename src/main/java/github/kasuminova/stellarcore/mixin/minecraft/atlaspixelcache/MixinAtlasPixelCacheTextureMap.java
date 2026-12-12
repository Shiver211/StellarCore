package github.kasuminova.stellarcore.mixin.minecraft.atlaspixelcache;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import github.kasuminova.stellarcore.client.texture.AtlasPixelDiskCache;
import net.minecraft.client.renderer.texture.Stitcher;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.common.ProgressManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.Set;

@Mixin(value = TextureMap.class, priority = 950)
public abstract class MixinAtlasPixelCacheTextureMap {

    @Final
    @Shadow(remap = false)
    private Set<ResourceLocation> loadedSprites;

    @Final
    @Shadow
    private Map<String, TextureAtlasSprite> mapUploadedSprites;

    @Final
    @Shadow
    private TextureAtlasSprite missingImage;

    @Shadow
    private int mipmapLevels;

    @Inject(
            method = "loadTexture(Lnet/minecraft/client/renderer/texture/Stitcher;Lnet/minecraft/client/resources/IResourceManager;Lnet/minecraft/util/ResourceLocation;Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;Lnet/minecraftforge/fml/common/ProgressManager$ProgressBar;II)I",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void stellar_core$fastPathCachedSprite(
            Stitcher stitcher,
            IResourceManager resourceManager,
            ResourceLocation location,
            TextureAtlasSprite sprite,
            ProgressManager.ProgressBar bar,
            int j,
            int k,
            CallbackInfoReturnable<Integer> cir
    ) {
        TextureMap self = (TextureMap) (Object) this;
        if (AtlasPixelDiskCache.isWarmSpriteCached(self, sprite)) {
            if (!this.loadedSprites.contains(location)) {
                this.loadedSprites.add(location);
                j = Math.min(j, Math.min(sprite.getIconWidth(), sprite.getIconHeight()));
                stitcher.addSprite(sprite);
            }
            cir.setReturnValue(j);
            return;
        }
        if (AtlasPixelDiskCache.isWarmSpriteMissing(self, sprite)) {
            this.loadedSprites.add(location);
            cir.setReturnValue(j);
        }
    }

    @WrapOperation(
            method = "finishLoading",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/texture/TextureUtil;allocateTextureImpl(IIII)V",
                    remap = true
            ),
            remap = false
    )
    private void stellar_core$uploadBulkAtlasAfterAllocate(
            int glTextureId,
            int mipmapLevelsIn,
            int width,
            int height,
            Operation<Void> original,
            @Local(argsOnly = true) Stitcher stitcher
    ) {
        original.call(glTextureId, mipmapLevelsIn, width, height);
        AtlasPixelDiskCache.onAtlasAllocated((TextureMap) (Object) this, stitcher, this.mipmapLevels);
    }

    @WrapOperation(
            method = "finishLoading",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/texture/TextureUtil;uploadTextureMipmap([[IIIIIZZ)V",
                    remap = true
            ),
            remap = false
    )
    private void stellar_core$skipUploadedCachedSprite(
            int[][] data,
            int width,
            int height,
            int originX,
            int originY,
            boolean blur,
            boolean clamp,
            Operation<Void> original,
            @Local TextureAtlasSprite sprite
    ) {
        if (AtlasPixelDiskCache.shouldSkipPerSpriteUpload((TextureMap) (Object) this, sprite)) {
            return;
        }
        original.call(data, width, height, originX, originY, blur, clamp);
    }

    @Inject(
            method = "finishLoading",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/ForgeHooksClient;onTextureStitchedPost(Lnet/minecraft/client/renderer/texture/TextureMap;)V",
                    remap = false
            ),
            remap = false
    )
    private void stellar_core$finishAtlasPixelCache(Stitcher stitcher, ProgressManager.ProgressBar bar, int j, int k, CallbackInfo ci) {
        AtlasPixelDiskCache.finishAtlas((TextureMap) (Object) this, stitcher, this.mapUploadedSprites, this.missingImage);
    }
}
