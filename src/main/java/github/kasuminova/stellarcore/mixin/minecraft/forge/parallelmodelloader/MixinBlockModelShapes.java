package github.kasuminova.stellarcore.mixin.minecraft.forge.parallelmodelloader;

import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.common.util.StellarEnvironment;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.BlockModelShapes;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelManager;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.renderer.block.statemap.BlockStateMapper;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 并行化 BlockModelShapes.reloadModels()：
 * 按方块并行计算 BlockStateMapper.getVariants(block) 并解析只读 modelManager.getModel(mrl)，
 * 跳过中间 22 万规模的 IdentityHashMap 构建与多次 rehash，直接预扩容写入 bakedModelStore。
 */
@Mixin(BlockModelShapes.class)
public abstract class MixinBlockModelShapes {

    @Shadow
    @Final
    @Mutable
    private Map<IBlockState, IBakedModel> bakedModelStore;

    @Shadow
    @Final
    private BlockStateMapper blockStateMapper;

    @Shadow
    @Final
    private ModelManager modelManager;

    @Inject(method = "reloadModels", at = @At("HEAD"), cancellable = true)
    private void stellar_core$parallelReloadModels(CallbackInfo ci) {
        if (!StellarCoreConfig.PERFORMANCE.vanilla.parallelModelLoader || !StellarEnvironment.shouldParallel()) {
            return;
        }
        ci.cancel();

        List<Block> blocks = new ArrayList<>(16384);
        for (Block block : Block.REGISTRY) {
            blocks.add(block);
        }

        final BlockStateMapper mapper = this.blockStateMapper;
        final ModelManager manager = this.modelManager;
        List<Object[]> batches = blocks.parallelStream()
                .map(block -> stellar_core$resolveBlock(mapper, manager, block))
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

        int total = 0;
        for (Object[] batch : batches) {
            total += ((IBlockState[]) batch[0]).length;
        }

        Map<IBlockState, IBakedModel> store = this.bakedModelStore;
        if (store.isEmpty() && total > 64) {
            if (store instanceof Reference2ObjectOpenHashMap) {
                store = new Reference2ObjectOpenHashMap<>(total + 64);
                this.bakedModelStore = store;
            } else if (store.getClass() == IdentityHashMap.class) {
                store = new IdentityHashMap<>(total + 64);
                this.bakedModelStore = store;
            }
        } else {
            store.clear();
        }

        for (Object[] batch : batches) {
            IBlockState[] states = (IBlockState[]) batch[0];
            IBakedModel[] models = (IBakedModel[]) batch[1];
            for (int i = 0; i < states.length; i++) {
                store.put(states[i], models[i]);
            }
        }
    }

    @Unique
    private static Object[] stellar_core$resolveBlock(BlockStateMapper mapper, ModelManager manager, Block block) {
        Object shared = ((AccessorBlockStateMapper) mapper).getBlockStateMap().get(block);
        if (shared == null) return stellar_core$collectStates(mapper, manager, block);
        // 同一个 IStateMapper 可能在多个方块间复用并返回同一张可变表。
        synchronized (shared) {
            return stellar_core$collectStates(mapper, manager, block);
        }
    }

    @Unique
    private static Object[] stellar_core$collectStates(BlockStateMapper mapper, ModelManager manager, Block block) {
        Map<IBlockState, ModelResourceLocation> variants = mapper.getVariants(block);
        if (variants == null || variants.isEmpty()) {
            return null;
        }
        List<IBlockState> valid = block.getBlockState().getValidStates();
        int n = Math.min(valid.size(), variants.size());
        IBlockState[] states = new IBlockState[n];
        IBakedModel[] models = new IBakedModel[n];
        int i = 0;
        for (IBlockState state : valid) {
            ModelResourceLocation location = variants.get(state);
            if (location == null) continue;
            states[i] = state;
            models[i] = manager.getModel(location);
            i++;
        }
        if (i != n) return new Object[]{java.util.Arrays.copyOf(states, i), java.util.Arrays.copyOf(models, i)};
        return new Object[]{states, models};
    }
}
