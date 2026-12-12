package github.kasuminova.stellarcore.mixin.geckolib;

import github.kasuminova.stellarcore.client.resource.ZipAssetIndex;
import net.minecraft.client.resources.FileResourcePack;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.zip.ZipFile;

@Pseudo
@Mixin(targets = "software.bernie.geckolib3.resource.GeckoLibCache", remap = false)
public abstract class MixinGeckoLibCache {
    @Inject(method = "enumerateZipFile", at = @At("HEAD"), cancellable = true, require = 0)
    private void stellar_core$collect(FileResourcePack pack, String folder, ZipFile zip, Predicate<String> filter,
                                      List<ResourceLocation> result, CallbackInfo ci) {
        if (zip == null || !(pack instanceof ZipAssetIndex.Provider)) return;
        Set<String> visible = pack.getResourceDomains();
        ZipAssetIndex index = ((ZipAssetIndex.Provider) pack).stellar_core$index(zip);
        if (index != null && index.collect(folder, visible, filter,
                (domain, path) -> result.add(new ResourceLocation(domain, path)))) ci.cancel();
    }
}
