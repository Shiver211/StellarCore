package github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import github.kasuminova.stellarcore.client.model.bakedcache.BakedModelDiskCache;
import net.minecraft.client.renderer.BlockModelShapes;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelManager;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.registry.IRegistry;
import net.minecraftforge.client.model.ModelLoader;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ModelManager.class, priority = 950)
public abstract class MixinBakedCacheModelManager {

    @Final
    @Shadow
    private TextureMap texMap;

    @Final
    @Shadow
    private BlockModelShapes modelProvider;

    @Shadow
    private IBakedModel defaultModel;

    @WrapOperation(
            method = "onResourceManagerReload",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/model/ModelLoader;setupModelRegistry()Lnet/minecraft/util/registry/IRegistry;"
            )
    )
    private IRegistry<ModelResourceLocation, IBakedModel> stellar_core$setupRegistry(
            ModelLoader loader, Operation<IRegistry<ModelResourceLocation, IBakedModel>> original,
            @Local(argsOnly = true) IResourceManager resourceManager, @Local LocalRef<ModelLoader> currentLoader) {
        BakedModelDiskCache.beginStartupSession(resourceManager);
        try {
            return original.call(loader);
        } catch (BakedModelDiskCache.RetryColdBake failure) {
            BakedModelDiskCache.retryCold(failure);
            // 同时替换 Forge 随后传入 ModelBakeEvent 的局部变量，不能沿用部分加载的 loader。
            ModelLoader fresh = new ModelLoader(resourceManager, this.texMap, this.modelProvider);
            currentLoader.set(fresh);
            return original.call(fresh);
        }
    }

    @WrapOperation(
            method = "onResourceManagerReload",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/ForgeHooksClient;onModelBake(Lnet/minecraft/client/renderer/block/model/ModelManager;Lnet/minecraft/util/registry/IRegistry;Lnet/minecraftforge/client/model/ModelLoader;)V",
                    remap = false
            )
    )
    private void stellar_core$wrapOnModelBake(
            ModelManager modelManager,
            IRegistry<ModelResourceLocation, IBakedModel> modelRegistry,
            ModelLoader modelLoader,
            Operation<Void> original
    ) {
        BakedModelDiskCache.capturePreModelBake(
                modelRegistry,
                this.defaultModel,
                ((AccessorModelLoader) (Object) modelLoader).stellar_core$getMultipartDefinitions().keySet(),
                this.modelProvider,
                this.texMap
        );
        original.call(modelManager, modelRegistry, modelLoader);
        BakedModelDiskCache.finishAfterModelBake(modelRegistry);
    }

    @Inject(method = "onResourceManagerReload", at = @At("RETURN"))
    private void stellar_core$endBakedCacheSession(IResourceManager resourceManager, CallbackInfo ci) {
        BakedModelDiskCache.closeSession();
    }
}
