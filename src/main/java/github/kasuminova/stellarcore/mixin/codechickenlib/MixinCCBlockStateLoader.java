package github.kasuminova.stellarcore.mixin.codechickenlib;

import github.kasuminova.stellarcore.client.integration.ccl.CCLBlockStateCache;
import net.minecraft.client.renderer.block.model.ModelBlockDefinition;
import net.minecraft.client.renderer.block.statemap.BlockStateMapper;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "codechicken.lib.model.loader.blockstate.CCBlockStateLoader", remap = false)
public abstract class MixinCCBlockStateLoader {

    @Inject(method = "loadBakery", at = @At("HEAD"))
    private void stellar_core$beginCclCache(BlockStateMapper mapper, IResourceManager manager, CallbackInfo ci) {
        CCLBlockStateCache.onLoadBakeryStart(manager);
    }

    @Inject(method = "loadBakery", at = @At("RETURN"))
    private void stellar_core$endCclCache(BlockStateMapper mapper, IResourceManager manager, CallbackInfo ci) {
        CCLBlockStateCache.onLoadBakeryEnd();
    }

    @Inject(method = "canLoad", at = @At("HEAD"), cancellable = true)
    private static void stellar_core$skipKnownNonCcl(IResourceManager manager, ResourceLocation location, CallbackInfoReturnable<Boolean> cir) {
        if (CCLBlockStateCache.isKnownNonCcl(location)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "canLoad", at = @At("RETURN"))
    private static void stellar_core$recordMissingCcl(IResourceManager manager, ResourceLocation location, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            CCLBlockStateCache.recordNonCcl(location);
        }
    }

    @Inject(method = "loadMBD", at = @At("RETURN"))
    private void stellar_core$recordNonCclMbd(ResourceLocation location, CallbackInfoReturnable<ModelBlockDefinition> cir) {
        if (cir.getReturnValue() == null) {
            CCLBlockStateCache.recordNonCcl(location);
        }
    }
}
