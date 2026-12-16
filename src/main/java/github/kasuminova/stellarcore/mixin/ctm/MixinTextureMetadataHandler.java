package github.kasuminova.stellarcore.mixin.ctm;

import github.kasuminova.stellarcore.client.integration.ctm.CTMBakeHelper;
import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.common.util.StellarEnvironment;
import github.kasuminova.stellarcore.common.util.StellarLog;
import github.kasuminova.stellarcore.shaded.org.jctools.maps.NonBlockingHashMap;
import github.kasuminova.stellarcore.shaded.org.jctools.queues.atomic.MpscLinkedAtomicQueue;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelBlock;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.Tuple;
import net.minecraft.util.registry.IRegistry;
import net.minecraftforge.client.event.ModelBakeEvent;
import net.minecraftforge.client.model.IModel;
import net.minecraftforge.client.model.ModelLoader;
import net.minecraftforge.client.model.ModelLoaderRegistry;
import net.minecraftforge.fml.relauncher.ReflectionHelper;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.chisel.ctm.CTM;
import team.chisel.ctm.api.model.IModelCTM;
import team.chisel.ctm.client.model.ModelBakedCTM;
import team.chisel.ctm.client.model.ModelCTM;
import team.chisel.ctm.client.model.parsing.ModelLoaderCTM;
import team.chisel.ctm.client.texture.IMetadataSectionCTM;
import team.chisel.ctm.client.util.ResourceUtil;
import team.chisel.ctm.client.util.TextureMetadataHandler;

import javax.annotation.Nonnull;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

@SuppressWarnings("StaticVariableMayNotBeInitialized")
@Mixin(value = TextureMetadataHandler.class, remap = false)
public abstract class MixinTextureMetadataHandler {

    @Final
    @Shadow
    private static Class<?> vanillaModelWrapperClass;

    @Final
    @Shadow
    private static Field modelWrapperModel;

    @Final
    @Shadow
    private static Class<?> multipartModelClass;

    @Final
    @Shadow
    private static Field multipartPartModels;

    @Unique
    private final Map<ResourceLocation, Boolean> stellar_core$wrappedModelsConcurrent = new NonBlockingHashMap<>();

    @Nonnull
    @Shadow
    protected abstract IBakedModel wrap(final IModel model, final IBakedModel object) throws IOException;

    /**
     * @author Kasumi_Nova
     * @reason Parallel loading + IModel deduplication + fast metadata-only ModelCTM initialization
     */
    @SuppressWarnings("deprecation")
    @Inject(method = "onModelBake", at = @At("HEAD"), cancellable = true)
    public void onModelBake(final ModelBakeEvent event, final CallbackInfo ci) {
        if (!StellarCoreConfig.PERFORMANCE.ctm.textureMetadataHandler || !StellarEnvironment.shouldParallel()) {
            return;
        }
        ci.cancel();

        long start = System.nanoTime();
        Map<ModelResourceLocation, IModel> stateModels = ReflectionHelper.getPrivateValue(ModelLoader.class, event.getModelLoader(), "stateModels");
        IRegistry<ModelResourceLocation, IBakedModel> registry = event.getModelRegistry();
        Queue<Tuple<ModelResourceLocation, IBakedModel>> wrappedConcurrent = new MpscLinkedAtomicQueue<>();

        final TextureMap textureMap = Minecraft.getMinecraft().getTextureMapBlocks();
        final Function<ResourceLocation, TextureAtlasSprite> spriteGetter = rl -> textureMap.getAtlasSprite(rl.toString());

        final Map<CTMBakeHelper.IdentityKey<IModel>, Boolean> shouldWrapByModel = new ConcurrentHashMap<>(4096);
        final Map<CTMBakeHelper.IdentityKey<IModel>, CTMBakeHelper.CachedCtm> ctmByModel = new ConcurrentHashMap<>(1024);
        final Map<CTMBakeHelper.PairIdentityKey, IBakedModel> bakedByPair = new ConcurrentHashMap<>(4096);
        final AtomicInteger fastBuiltCount = new AtomicInteger();
        final AtomicInteger fallbackCount = new AtomicInteger();
        final AtomicInteger wrappedCount = new AtomicInteger();

        registry.getKeys().parallelStream().forEach(mrl -> {
            IModel rootModel = stateModels.get(mrl);
            if (rootModel == null || rootModel instanceof IModelCTM || ModelLoaderCTM.parsedLocations.contains(mrl)) {
                return;
            }

            CTMBakeHelper.IdentityKey<IModel> rootKey = new CTMBakeHelper.IdentityKey<>(rootModel);
            boolean shouldWrap = shouldWrapByModel.computeIfAbsent(rootKey, k -> stellar_core$checkShouldWrap(mrl, rootModel));
            stellar_core$wrappedModelsConcurrent.put(mrl, shouldWrap ? Boolean.TRUE : Boolean.FALSE);

            if (shouldWrap) {
                IBakedModel existingBaked = registry.getObject(mrl);
                if (existingBaked == null) {
                    return;
                }
                CTMBakeHelper.PairIdentityKey pairKey = new CTMBakeHelper.PairIdentityKey(rootModel, existingBaked);
                IBakedModel cachedBaked = bakedByPair.get(pairKey);
                if (cachedBaked != null) {
                    wrappedConcurrent.offer(new Tuple<>(mrl, cachedBaked));
                    wrappedCount.incrementAndGet();
                    return;
                }

                CTMBakeHelper.CachedCtm cachedCtm = ctmByModel.computeIfAbsent(rootKey, rk -> {
                    ModelCTM built = CTMBakeHelper.tryBuildFastModelCtm(
                            rootModel, spriteGetter,
                            vanillaModelWrapperClass, modelWrapperModel, multipartModelClass, multipartPartModels
                    );
                    if (built != null) {
                        fastBuiltCount.incrementAndGet();
                        return CTMBakeHelper.CachedCtm.of(built);
                    }
                    fallbackCount.incrementAndGet();
                    try {
                        IBakedModel fallbackWrapped = wrap(rootModel, existingBaked);
                        if (fallbackWrapped instanceof ModelBakedCTM) {
                            return CTMBakeHelper.CachedCtm.of(((ModelBakedCTM) fallbackWrapped).getModel());
                        }
                        return CTMBakeHelper.CachedCtm.unshared();
                    } catch (IOException e) {
                        CTM.logger.error("Could not wrap model " + mrl + ". Aborting...", e);
                        return CTMBakeHelper.CachedCtm.failed();
                    }
                });
                if (cachedCtm.failed) {
                    return;
                }

                IBakedModel wrapped = bakedByPair.computeIfAbsent(pairKey, pk -> {
                    if (cachedCtm.model != null) {
                        return new ModelBakedCTM(cachedCtm.model, existingBaked);
                    }
                    try {
                        return wrap(rootModel, existingBaked);
                    } catch (IOException e) {
                        CTM.logger.error("Could not wrap model " + mrl + ". Aborting...", e);
                        return null;
                    }
                });
                if (wrapped != null) {
                    wrappedConcurrent.offer(new Tuple<>(mrl, wrapped));
                    wrappedCount.incrementAndGet();
                }
            }
        });
        Tuple<ModelResourceLocation, IBakedModel> tuple;
        while ((tuple = wrappedConcurrent.poll()) != null) {
            registry.putObject(tuple.getFirst(), tuple.getSecond());
        }
        stellar_core$wrappedModelsConcurrent.clear();
        StellarLog.LOG.info("[StellarCore-CTMBake] Wrapped {} CTM models ({} unique IModels, {} fast-built, {} fallback) in {}ms.",
                wrappedCount.get(), ctmByModel.size(), fastBuiltCount.get(), fallbackCount.get(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    @Unique
    @SuppressWarnings("unchecked")
    private boolean stellar_core$checkShouldWrap(ModelResourceLocation mrl, IModel rootModel) {
        Deque<ResourceLocation> dependencies = new ArrayDeque<>();
        Set<ResourceLocation> seenModels = new ObjectOpenHashSet<>();
        dependencies.push(mrl);
        seenModels.add(mrl);
        boolean shouldWrap = stellar_core$wrappedModelsConcurrent.getOrDefault(mrl, Boolean.FALSE);

        while (!shouldWrap && !dependencies.isEmpty()) {
            ResourceLocation dep = dependencies.pop();
            IModel model;
            try {
                model = dep == mrl ? rootModel : ModelLoaderRegistry.getModel(dep);
            } catch (Exception e) {
                continue;
            }

            Set<ResourceLocation> textures = new ObjectOpenHashSet<>(model.getTextures());
            if (vanillaModelWrapperClass.isAssignableFrom(model.getClass())) {
                ModelBlock parent;
                try {
                    parent = ((ModelBlock) modelWrapperModel.get(model)).parent;
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
                while (parent != null) {
                    for (String texStr : parent.textures.values()) {
                        if (!texStr.startsWith("#")) {
                            textures.add(new ResourceLocation(texStr));
                        }
                    }
                    parent = parent.parent;
                }
            }

            Set<ResourceLocation> newDependencies = new ObjectOpenHashSet<>(model.getDependencies());
            if (multipartModelClass.isAssignableFrom(model.getClass())) {
                Map<?, IModel> partModels;
                try {
                    partModels = (Map<?, IModel>) multipartPartModels.get(model);
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
                textures = partModels.values().stream()
                        .map(IModel::getTextures)
                        .flatMap(Collection::stream)
                        .collect(Collectors.toSet());
                for (IModel part : partModels.values()) {
                    newDependencies.addAll(part.getDependencies());
                }
            }

            for (ResourceLocation tex : textures) {
                IMetadataSectionCTM meta = null;
                try {
                    meta = ResourceUtil.getMetadata(ResourceUtil.spriteToAbsolute(tex));
                } catch (IOException ignored) {
                }
                if (meta != null) {
                    shouldWrap = true;
                    break;
                }
            }

            for (ResourceLocation newDependency : newDependencies) {
                if (seenModels.add(newDependency)) {
                    dependencies.push(newDependency);
                }
            }
        }
        return shouldWrap;
    }
}
