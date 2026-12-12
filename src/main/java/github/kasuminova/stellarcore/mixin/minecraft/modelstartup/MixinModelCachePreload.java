package github.kasuminova.stellarcore.mixin.minecraft.modelstartup;

import github.kasuminova.stellarcore.client.integration.ccl.CCLBlockStateCache;
import github.kasuminova.stellarcore.client.model.ModelStartupCache;
import github.kasuminova.stellarcore.client.model.bakedcache.BakedModelDiskCache;
import github.kasuminova.stellarcore.client.texture.AtlasPixelDiskCache;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.client.FMLClientHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Path;

@Mixin(value = FMLClientHandler.class, remap = false)
public abstract class MixinModelCachePreload {
    @Inject(method = "beginMinecraftLoading", at = @At("TAIL"), require = 1)
    private void stellar_core$preloadModelCaches(CallbackInfo ci) {
        Path gameDir = Minecraft.getMinecraft().gameDir.toPath();
        ModelStartupCache.preload(gameDir);
        BakedModelDiskCache.preload(gameDir);
        AtlasPixelDiskCache.preload(gameDir);
        CCLBlockStateCache.preload(gameDir);
    }
}
