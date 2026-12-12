package github.kasuminova.stellarcore.mixin.minecraft.modelstartup;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import github.kasuminova.stellarcore.client.model.ModelStartupCache;
import github.kasuminova.stellarcore.client.texture.AtlasPixelDiskCache;
import github.kasuminova.stellarcore.common.util.StellarLog;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.ModelBakery;
import net.minecraftforge.client.model.ModelLoader;
import net.minecraftforge.fml.client.FMLClientHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ModelLoader.class)
public abstract class MixinStartupModelLoader extends ModelBakery {
    @Unique private static boolean stellar_core$measuredStartup;
    @Unique private boolean stellar_core$measure;
    @Unique private ModelStartupCache.Session stellar_core$session;

    protected MixinStartupModelLoader() {
        super(null, null, null);
    }

    @WrapOperation(method = "setupModelRegistry", at = @At(value = "INVOKE",
            target = "Lnet/minecraftforge/client/model/ModelLoader;loadBlocks()V"))
    private void stellar_core$loadBlocks(ModelLoader loader, Operation<Void> original) {
        if (stellar_core$measuredStartup || !FMLClientHandler.instance().isLoading()
                || Minecraft.getMinecraft().getResourceManager() != resourceManager) {
            original.call(loader);
            return;
        }
        stellar_core$measure = stellar_core$measuredStartup = true;
        AtlasPixelDiskCache.beginDecode(resourceManager);
        stellar_core$session = ModelStartupCache.open(resourceManager);
        stellar_core$measure("Blocks", loader, original);
    }

    @WrapOperation(method = "setupModelRegistry", at = @At(value = "INVOKE",
            target = "Lnet/minecraftforge/client/model/ModelLoader;loadVariantItemModels()V"))
    private void stellar_core$loadItems(ModelLoader loader, Operation<Void> original) {
        if (!stellar_core$measure) {
            original.call(loader);
            return;
        }
        try {
            stellar_core$measure("Items", loader, original);
            if (stellar_core$session != null) stellar_core$session.save();
        } finally {
            stellar_core$measure = false;
            stellar_core$session = null;
        }
    }

    @Unique
    private void stellar_core$measure(String stage, ModelLoader loader, Operation<Void> original) {
        ModelStartupCache.Phase phase = stellar_core$session == null ? null : stellar_core$session.beginPhase();
        long start = System.nanoTime();
        try {
            original.call(loader);
        } finally {
            long duration = ModelStartupCache.elapsed(start);
            String stats = phase != null ? phase.finish() : "cache=inactive";
            StellarLog.LOG.info("[StellarCore-ModelStartup] {} model loading took {}ms; {}.", stage, duration, stats);
        }
    }
}
