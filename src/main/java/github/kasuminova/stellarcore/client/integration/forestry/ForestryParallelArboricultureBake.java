package github.kasuminova.stellarcore.client.integration.forestry;

import com.google.common.collect.ImmutableMap;
import github.kasuminova.stellarcore.common.util.StellarLog;
import net.minecraft.block.Block;
import net.minecraft.block.state.BlockStateContainer;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.ItemMeshDefinition;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.renderer.block.model.multipart.Multipart;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.registry.IRegistry;
import net.minecraftforge.client.event.ModelBakeEvent;
import net.minecraftforge.client.model.IModel;
import net.minecraftforge.client.model.ModelLoaderRegistry;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * 去重并并行化 Forestry 林业木质模型在 ModelBakeEvent 期间的重贴图流程。
 *
 * 相比原版 ProxyArboricultureClient.onModelBake：
 * 1. 先按目标 ModelResourceLocation 去重（消除同方块多 state 重复重贴图同一物品/方块模型的冗余工作）；
 * 2. 在主线程预解析全部 ~20 个基础模板 IModel 及 Multipart.setStateContainer，避免工作线程竞争；
 * 3. 在 ForkJoinPool 上并行执行 WoodBlockKind.retextureModel + SimpleRetexturedModel 构造；
 * 4. 在主线程统一写回 ModelRegistry。
 * 若 Forestry 类结构与预期不符，安全回退到原版逻辑。
 */
public final class ForestryParallelArboricultureBake {

    private static final String LOG_PREFIX = "[StellarCore-ForestryParallelBake] ";
    private static volatile Handles handles;
    private static volatile boolean initAttempted;

    private ForestryParallelArboricultureBake() {}

    public static boolean run(ModelBakeEvent event) {
        Handles h = getHandles();
        if (h == null) {
            return false;
        }
        long start = System.nanoTime();
        try {
            IRegistry<ModelResourceLocation, IBakedModel> modelRegistry = event.getModelRegistry();
            Set<?> woodModelEntries = h.woodModelEntrys();
            Map<?, ?> stateMappers = h.stateMappers();
            Map<Item, ?> shapers = h.shapers();

            // 保持与原版一致的覆盖语义（同一目标 MRL 以最后一次写入为准）
            Map<ModelResourceLocation, RetextureTask> tasksByTarget = new LinkedHashMap<>();
            Map<ResourceLocation, IModel> defaultModels = new HashMap<>();

            int rawStateCount = 0;
            for (Object entry : woodModelEntries) {
                Block block = (Block) h.fWoodTyped.get(entry);
                boolean withVariants = h.fWithVariants.getBoolean(entry);
                Object blockKind = h.mGetBlockKind.invoke(block);
                Object stateMapper = stateMappers.get(block);
                BlockStateContainer stateContainer = block.getBlockState();

                for (IBlockState state : stateContainer.getValidStates()) {
                    rawStateCount++;
                    Object woodType;
                    ItemStack itemStack;
                    if (withVariants) {
                        int meta = block.getMetaFromState(state);
                        woodType = h.mGetWoodType.invoke(block, meta);
                        itemStack = new ItemStack(block, 1, meta);
                    } else {
                        woodType = h.mGetWoodType.invoke(block, 0);
                        itemStack = new ItemStack(block);
                    }

                    Object shaper = shapers.get(itemStack.getItem());
                    @SuppressWarnings("unchecked")
                    ImmutableMap<String, String> textures = (ImmutableMap<String, String>) h.mGetTextures.invoke(null, woodType, blockKind);

                    if (shaper != null && blockKind != h.doorKind) {
                        ResourceLocation defaultLoc = (ResourceLocation) h.mItemDefaultLoc.invoke(shaper, itemStack);
                        ModelResourceLocation targetMrl = ((ItemMeshDefinition) shaper).getModelLocation(itemStack);
                        IModel defaultModel = defaultModels.computeIfAbsent(defaultLoc, ModelLoaderRegistry::getModelOrMissing);
                        tasksByTarget.put(targetMrl, new RetextureTask(targetMrl, defaultModel, blockKind, woodType, textures));
                    }

                    if (stateMapper != null) {
                        ModelResourceLocation defaultLoc = (ModelResourceLocation) h.mBlockDefaultLoc.invoke(stateMapper, state);
                        IModel defaultModel = defaultModels.computeIfAbsent(defaultLoc, ModelLoaderRegistry::getModelOrMissing);
                        if (h.multipartModelClass.isInstance(defaultModel)) {
                            Multipart multipart = (Multipart) h.mGetMultipart.invoke(defaultModel);
                            multipart.setStateContainer(stateContainer);
                        }
                        ModelResourceLocation targetMrl = (ModelResourceLocation) h.mBlockModelLoc.invoke(stateMapper, state);
                        tasksByTarget.put(targetMrl, new RetextureTask(targetMrl, defaultModel, blockKind, woodType, textures));
                    }
                }
            }

            List<RetextureTask> taskList = new ArrayList<>(tasksByTarget.values());
            IBakedModel[] bakedResults = new IBakedModel[taskList.size()];
            AtomicReference<Throwable> firstError = new AtomicReference<>();

            IntStream.range(0, taskList.size()).parallel().forEach(i -> {
                if (firstError.get() != null) return;
                RetextureTask task = taskList.get(i);
                try {
                    IModel retextured = (IModel) h.mRetextureModel.invoke(task.blockKind, task.defaultModel, task.woodType, task.textures);
                    bakedResults[i] = (IBakedModel) h.cSimpleRetexturedModel.newInstance(retextured);
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                }
            });

            if (firstError.get() != null) {
                StellarLog.LOG.warn(LOG_PREFIX + "Parallel retexturing failed, falling back to vanilla Forestry handler.", firstError.get());
                return false;
            }

            for (int i = 0; i < taskList.size(); i++) {
                modelRegistry.putObject(taskList.get(i).targetMrl, bakedResults[i]);
            }

            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            StellarLog.LOG.info(LOG_PREFIX + "Retextured {} unique wood models (deduplicated from {} states, {} templates) in {}ms.",
                    taskList.size(), rawStateCount, defaultModels.size(), ms);
            return true;
        } catch (Throwable t) {
            StellarLog.LOG.warn(LOG_PREFIX + "Unexpected error during parallel wood model bake, falling back.", t);
            return false;
        }
    }

    private static Handles getHandles() {
        if (!initAttempted) {
            synchronized (ForestryParallelArboricultureBake.class) {
                if (!initAttempted) {
                    handles = Handles.init();
                    initAttempted = true;
                }
            }
        }
        return handles;
    }

    private static final class RetextureTask {
        final ModelResourceLocation targetMrl;
        final IModel defaultModel;
        final Object blockKind;
        final Object woodType;
        final ImmutableMap<String, String> textures;

        RetextureTask(ModelResourceLocation targetMrl, IModel defaultModel, Object blockKind, Object woodType, ImmutableMap<String, String> textures) {
            this.targetMrl = targetMrl;
            this.defaultModel = defaultModel;
            this.blockKind = blockKind;
            this.woodType = woodType;
            this.textures = textures;
        }
    }

    private static final class Handles {
        final Field fWoodModelEntrys;
        final Field fStateMappers;
        final Field fShapers;
        final Field fWoodTyped;
        final Field fWithVariants;

        final Method mGetBlockKind;
        final Method mGetWoodType;
        final Method mGetTextures;
        final Method mItemDefaultLoc;
        final Method mBlockDefaultLoc;
        final Method mBlockModelLoc;
        final Method mRetextureModel;
        final Class<?> multipartModelClass;
        final Method mGetMultipart;
        final Object doorKind;
        final Constructor<?> cSimpleRetexturedModel;

        private Handles(
                Field fWoodModelEntrys, Field fStateMappers, Field fShapers,
                Field fWoodTyped, Field fWithVariants,
                Method mGetBlockKind, Method mGetWoodType, Method mGetTextures,
                Method mItemDefaultLoc, Method mBlockDefaultLoc, Method mBlockModelLoc,
                Method mRetextureModel, Class<?> multipartModelClass, Method mGetMultipart,
                Object doorKind, Constructor<?> cSimpleRetexturedModel
        ) {
            this.fWoodModelEntrys = fWoodModelEntrys;
            this.fStateMappers = fStateMappers;
            this.fShapers = fShapers;
            this.fWoodTyped = fWoodTyped;
            this.fWithVariants = fWithVariants;
            this.mGetBlockKind = mGetBlockKind;
            this.mGetWoodType = mGetWoodType;
            this.mGetTextures = mGetTextures;
            this.mItemDefaultLoc = mItemDefaultLoc;
            this.mBlockDefaultLoc = mBlockDefaultLoc;
            this.mBlockModelLoc = mBlockModelLoc;
            this.mRetextureModel = mRetextureModel;
            this.multipartModelClass = multipartModelClass;
            this.mGetMultipart = mGetMultipart;
            this.doorKind = doorKind;
            this.cSimpleRetexturedModel = cSimpleRetexturedModel;
        }

        static Handles init() {
            try {
                Class<?> proxyCls = Class.forName("forestry.arboriculture.proxy.ProxyArboricultureClient");
                Field fEntries = field(proxyCls, "woodModelEntrys");
                Field fMappers = field(proxyCls, "stateMappers");
                Field fShapers = field(proxyCls, "shapers");

                Class<?> entryCls = Class.forName("forestry.core.models.WoodModelEntry");
                Field fWoodTyped = field(entryCls, "woodTyped");
                Field fWithVariants = field(entryCls, "withVariants");

                Class<?> iWoodTyped = Class.forName("forestry.arboriculture.IWoodTyped");
                Class<?> iWoodType = Class.forName("forestry.api.arboriculture.IWoodType");
                Class<?> woodBlockKind = Class.forName("forestry.api.arboriculture.WoodBlockKind");
                Class<?> texManager = Class.forName("forestry.arboriculture.models.WoodTextureManager");
                Class<?> itemMesh = Class.forName("forestry.api.arboriculture.IWoodItemMeshDefinition");
                Class<?> stateMapper = Class.forName("forestry.api.arboriculture.IWoodStateMapper");
                Class<?> multipartModel = Class.forName("forestry.arboriculture.models.MultipartModel");
                Class<?> simpleRetextured = Class.forName("forestry.core.models.SimpleRetexturedModel");

                Method mGetBlockKind = iWoodTyped.getMethod("getBlockKind");
                Method mGetWoodType = iWoodTyped.getMethod("getWoodType", int.class);
                Method mGetTextures = texManager.getMethod("getTextures", iWoodType, woodBlockKind);
                Method mItemDefaultLoc = itemMesh.getMethod("getDefaultModelLocation", ItemStack.class);
                Method mBlockDefaultLoc = stateMapper.getMethod("getDefaultModelResourceLocation", IBlockState.class);
                Method mBlockModelLoc = stateMapper.getMethod("getModelLocation", IBlockState.class);
                Method mRetextureModel = woodBlockKind.getMethod("retextureModel", IModel.class, iWoodType, ImmutableMap.class);
                Method mGetMultipart = multipartModel.getMethod("getMultipart");
                Object doorKind = woodBlockKind.getField("DOOR").get(null);
                Constructor<?> cSimpleRetextured = simpleRetextured.getConstructor(IModel.class);

                return new Handles(
                        fEntries, fMappers, fShapers, fWoodTyped, fWithVariants,
                        mGetBlockKind, mGetWoodType, mGetTextures,
                        mItemDefaultLoc, mBlockDefaultLoc, mBlockModelLoc,
                        mRetextureModel, multipartModel, mGetMultipart,
                        doorKind, cSimpleRetextured
                );
            } catch (Throwable t) {
                StellarLog.LOG.warn(LOG_PREFIX + "Could not bind Forestry arboriculture classes; keeping vanilla path.", t);
                return null;
            }
        }

        private static Field field(Class<?> cls, String name) throws NoSuchFieldException {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        }

        @SuppressWarnings("unchecked")
        Set<?> woodModelEntrys() throws IllegalAccessException {
            return (Set<?>) fWoodModelEntrys.get(null);
        }

        @SuppressWarnings("unchecked")
        Map<?, ?> stateMappers() throws IllegalAccessException {
            return (Map<?, ?>) fStateMappers.get(null);
        }

        @SuppressWarnings("unchecked")
        Map<Item, ?> shapers() throws IllegalAccessException {
            return (Map<Item, ?>) fShapers.get(null);
        }
    }
}
