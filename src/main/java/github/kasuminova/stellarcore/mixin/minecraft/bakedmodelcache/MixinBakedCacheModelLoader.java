package github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import github.kasuminova.stellarcore.client.model.bakedcache.BakedModelDiskCache;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelBakery;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.renderer.texture.ITextureMapPopulator;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.item.Item;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.registry.IRegistry;
import net.minecraftforge.client.model.ModelLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Set;

@Mixin(value = ModelLoader.class, priority = 950)
public abstract class MixinBakedCacheModelLoader extends ModelBakery {

    @SuppressWarnings("DataFlowIssue")
    protected MixinBakedCacheModelLoader() {
        super(null, null, null);
    }

    @WrapOperation(
            method = "loadItemModels",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/model/ModelLoader;getVariantNames(Lnet/minecraft/item/Item;)Ljava/util/List;"
            )
    )
    private List<String> stellar_core$skipStaticItemVariants(ModelLoader loader, Item item, Operation<List<String>> original) {
        List<String> variants = original.call(loader, item);
        return BakedModelDiskCache.filterItemVariants(variants);
    }

    @WrapOperation(
            method = "setupModelRegistry",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/texture/TextureMap;loadSprites(Lnet/minecraft/client/resources/IResourceManager;Lnet/minecraft/client/renderer/texture/ITextureMapPopulator;)V"
            )
    )
    private void stellar_core$injectStaticTexturesBeforeAtlas(
            TextureMap map,
            IResourceManager manager,
            ITextureMapPopulator populator,
            Operation<Void> original,
            @Local(name = "textures") Set<ResourceLocation> textures
    ) {
        BakedModelDiskCache.onTexturesCollected(textures);
        original.call(map, manager, populator);
    }

    @Inject(
            method = "setupModelRegistry",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/google/common/collect/Maps;newHashMap()Ljava/util/HashMap;",
                    remap = false
            )
    )
    private void stellar_core$prepareAfterAtlas(
            CallbackInfoReturnable<IRegistry<ModelResourceLocation, IBakedModel>> cir,
            @Local(name = "missingBaked") IBakedModel missingBaked
    ) {
        int dynamicCount = ((AccessorModelLoader) (Object) this).stellar_core$getStateModels().size();
        if (!BakedModelDiskCache.isWarmSkipping()) {
            BakedModelDiskCache.preSizeBakedRegistry(this.bakedRegistry, dynamicCount + 1024);
            return;
        }
        BakedModelDiskCache.prepareAfterAtlas(this.textureMap, missingBaked, this.bakedRegistry, dynamicCount);
    }

    @Inject(method = "setupModelRegistry", at = @At("RETURN"))
    private void stellar_core$insertMaterializedStaticModels(
            CallbackInfoReturnable<IRegistry<ModelResourceLocation, IBakedModel>> cir
    ) {
        BakedModelDiskCache.insertMaterializedModels(this.bakedRegistry);
    }
}
