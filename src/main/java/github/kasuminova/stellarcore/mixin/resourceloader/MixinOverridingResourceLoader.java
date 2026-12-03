package github.kasuminova.stellarcore.mixin.resourceloader;

import github.kasuminova.stellarcore.client.resource.ResourceLoaderIndexSupport;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;
import java.io.InputStream;

@Pseudo
@Mixin(targets = "lumien.resourceloader.loader.OverridingResourceLoader", remap = false)
public abstract class MixinOverridingResourceLoader {
    @Shadow boolean debug;
    @Unique private File stellar_core$rootDir;

    @Unique
    private File stellar_core$getRootDir() {
        File dir = stellar_core$rootDir;
        if (dir == null) {
            dir = ResourceLoaderIndexSupport.resolveGameSubdir("oresources");
            stellar_core$rootDir = dir;
        }
        return dir;
    }

    @Inject(method = {"resourceExists", "func_110589_b"}, at = @At("HEAD"), cancellable = true, require = 1)
    private void stellar_core$resourceExists(ResourceLocation location, CallbackInfoReturnable<Boolean> cir) {
        if (!debug) {
            ResourceLoaderIndexSupport.handleResourceExists(stellar_core$getRootDir(), location, cir);
        }
    }

    @Inject(method = {"getInputStream", "func_110590_a"}, at = @At("HEAD"), cancellable = true, require = 1)
    private void stellar_core$getInputStream(ResourceLocation location, CallbackInfoReturnable<InputStream> cir) {
        if (!debug) {
            ResourceLoaderIndexSupport.handleGetInputStream(stellar_core$getRootDir(), location, cir);
        }
    }
}
