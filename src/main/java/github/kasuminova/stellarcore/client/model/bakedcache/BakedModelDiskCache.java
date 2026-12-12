package github.kasuminova.stellarcore.client.model.bakedcache;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import github.kasuminova.stellarcore.client.cache.ParallelChunkCodec;
import github.kasuminova.stellarcore.client.cache.StartupPackFingerprint;
import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.common.config.category.Performance;
import github.kasuminova.stellarcore.common.util.StellarLog;
import github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache.AccessorRegistrySimple;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BlockModelShapes;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.renderer.block.model.MultipartBakedModel;
import net.minecraft.client.renderer.block.statemap.BlockStateMapper;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.registry.IRegistry;
import net.minecraftforge.client.model.ModelLoader;
import net.minecraftforge.fml.client.FMLClientHandler;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 跨启动分区 BakedRegistry 整表磁盘快照。
 *
 * 原理：
 * 1. 冷启动时记录 setupModelRegistry() 烘焙完成后的全量 (MRL -> IBakedModel) 映射，
 *    并在 ModelBakeEvent 后排除被替换、缺失和需要注册覆盖依赖的模型。
 * 2. 将可序列化的 MRL 划入静态分区，连同全局纹理表、静态方块名集合
 *    及去重后的 Post-Atlas 顶点/Quad 池一并压缩落盘（绑定全局指纹 + Stitcher 图集布局哈希）。
 * 3. 热启动命中指纹后，loadBlocks / loadItemModels 直接跳过静态分区（~85-95% 模型），
 *    仅加载并烘焙少量动态/自定义模型；图集就绪后校验图集布局哈希，并行直出全部静态 IBakedModel。
 *    若图集布局发生意外变化，自动无缝回退至冷加载并重建快照。
 */
public final class BakedModelDiskCache {

    private static final int MAGIC = 0x5343424D; // 'SCBM'
    private static final int FORMAT_VERSION = 5;
    private static final String CACHE_FILE_NAME = "stellarcore-baked-models.dat";
    private static final String LOG_PREFIX = "[StellarCore-BakedModelCache] ";

    private static final String WATERLOGGED_PLANT_CLASS = "xy177.farmersfuturedelight.client.model.WaterloggedPlantBakedModel";
    private static final String FOAMY_MULTIPART_CLASS = "pl.asie.foamfix.client.FoamyMultipartBakedModel";
    private static volatile Field waterloggedPlantModelField;
    private static volatile boolean waterloggedFieldResolved;

    private static volatile CompletableFuture<PreloadedSnapshot> pendingRead;
    private static volatile Session active;
    private static volatile boolean startupConsumed;

    private BakedModelDiskCache() {}

    public static boolean isEnabled() {
        Performance.Vanilla cfg = StellarCoreConfig.PERFORMANCE.vanilla;
        return cfg.bakedModelDiskCache
                && cfg.parallelModelLoader
                && cfg.stitcherCache
                && !FMLClientHandler.instance().hasOptifine();
    }

    public static void preload(Path gameDir) {
        if (!isEnabled() || pendingRead != null) {
            return;
        }
        StartupPackFingerprint.preload(gameDir);
        Path cacheFile = gameDir.resolve("cache").resolve(CACHE_FILE_NAME);
        pendingRead = CompletableFuture.supplyAsync(() -> loadAndDecode(cacheFile));
    }

    private static PreloadedSnapshot loadAndDecode(Path cacheFile) {
        long start = System.nanoTime();
        try {
            ParallelChunkCodec.CompressedBlob blob = ParallelChunkCodec.readCompressed(cacheFile, MAGIC, FORMAT_VERSION, StartupPackFingerprint.enginePrefix());
            if (blob == null) {
                return null;
            }
            byte[] raw = blob.decompress();
            BakedModelCodec.DecodedSnapshot decoded = BakedModelCodec.decode(raw);
            Set<String> staticBlockNames = new ObjectOpenHashSet<>(decoded.staticBlockNames);
            Set<ModelResourceLocation> staticMrls = new ObjectOpenHashSet<>(decoded.mrlKeys);
            long ms = elapsedMs(start);
            StellarLog.LOG.info(LOG_PREFIX + "Preloaded & decoded snapshot ({} static models, {} raw MiB) in {}ms.",
                    decoded.mrlKeys.length, String.format("%.2f", raw.length / (1024.0 * 1024.0)), ms);
            return new PreloadedSnapshot(blob.headerKey(), decoded, staticBlockNames, staticMrls);
        } catch (Throwable t) {
            StellarLog.LOG.warn(LOG_PREFIX + "Failed to preload/decode snapshot, will rebuild.", t);
            return null;
        }
    }

    public static Session beginStartupSession(IResourceManager manager) {
        if (startupConsumed || !isEnabled() || !FMLClientHandler.instance().isLoading()) {
            return null;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.getResourceManager() != manager) {
            return null;
        }
        startupConsumed = true;

        long start = System.nanoTime();
        String fingerprint = StartupPackFingerprint.resolve(manager);
        if (fingerprint == null || fingerprint.isEmpty()) {
            pendingRead = null;
            StellarLog.LOG.info(LOG_PREFIX + "Global fingerprint unavailable, disabled for this launch.");
            return null;
        }

        Path cacheFile = StartupPackFingerprint.gameDir().resolve("cache").resolve(CACHE_FILE_NAME);
        CompletableFuture<PreloadedSnapshot> future = pendingRead;
        pendingRead = null;
        PreloadedSnapshot pre = null;
        if (future != null) {
            try {
                pre = future.join();
            } catch (Throwable t) {
                StellarLog.LOG.warn(LOG_PREFIX + "Preload task failed, falling back to cold record.", t);
            }
        } else {
            pre = loadAndDecode(cacheFile);
        }

        if (pre != null && fingerprint.equals(pre.fingerprint)) {
            Session session = Session.warm(manager, cacheFile, fingerprint, pre.decoded, pre.staticBlockNames, pre.staticMrls);
            active = session;
            StellarLog.LOG.info(LOG_PREFIX + "Warm cache HIT: {} static models, {} static blocks, {} textures (ready in {}ms).",
                    pre.decoded.mrlKeys.length, pre.decoded.staticBlockNames.length, pre.decoded.allModelTextures.length, elapsedMs(start));
            return session;
        } else if (pre == null) {
            StellarLog.LOG.info(LOG_PREFIX + "Cold launch (snapshot file not found or upgraded), will record after baking.");
        } else {
            StellarLog.LOG.info(LOG_PREFIX + "Cold launch (pack/registry fingerprint changed), will rebuild snapshot.");
        }

        Session session = Session.cold(manager, cacheFile, fingerprint);
        active = session;
        return session;
    }

    public static Session active() {
        return active;
    }

    public static boolean isWarmSkipping() {
        Session s = active;
        return s != null && s.warmSkipping;
    }

    public static boolean shouldSkipBlock(Block block) {
        Session s = active;
        if (s == null || !s.warmSkipping || block == null) {
            return false;
        }
        ResourceLocation reg = block.getRegistryName();
        if (reg == null) {
            return false;
        }
        if (s.staticBlockNames.contains(reg.toString())) {
            s.skippedBlocks.incrementAndGet();
            return true;
        }
        return false;
    }

    public static List<String> filterItemVariants(List<String> variants) {
        Session s = active;
        if (s == null || !s.warmSkipping || variants == null || variants.isEmpty()) {
            return variants;
        }
        List<String> dynamic = null;
        int n = variants.size();
        for (int i = 0; i < n; i++) {
            String variant = variants.get(i);
            ModelResourceLocation mrl = ModelLoader.getInventoryVariant(variant);
            if (s.staticMrls.contains(mrl)) {
                s.skippedItemVariants.incrementAndGet();
                if (dynamic == null) {
                    dynamic = new ArrayList<>(Math.max(1, n - 1));
                    for (int j = 0; j < i; j++) {
                        dynamic.add(variants.get(j));
                    }
                }
            } else if (dynamic != null) {
                dynamic.add(variant);
            }
        }
        if (dynamic == null) {
            return variants;
        }
        return dynamic.isEmpty() ? Collections.emptyList() : dynamic;
    }

    public static void onTexturesCollected(Set<ResourceLocation> textures) {
        Session s = active;
        if (s == null) {
            return;
        }
        if (s.warmSkipping && s.decoded != null) {
            for (String tex : s.decoded.allModelTextures) {
                textures.add(new ResourceLocation(tex));
            }
        }
        s.allModelTextures = new ArrayList<>(textures);
    }

    /**
     * 预扩容 bakedRegistry 底层哈希表（尤其是 LoliASM 的 Object2ReferenceOpenHashMap），
     * 避免从 Object2ObjectOpenHashMap（相同 HashCommon.mix 顺序）批量导入时产生 O(N^2) 线性探测风暴和多次 rehash。
     */
    @SuppressWarnings("unchecked")
    public static void preSizeBakedRegistry(IRegistry<ModelResourceLocation, IBakedModel> bakedRegistry, int expectedEntries) {
        if (expectedEntries <= 32 || !(bakedRegistry instanceof AccessorRegistrySimple)) {
            return;
        }
        try {
            AccessorRegistrySimple<ModelResourceLocation, IBakedModel> acc =
                    (AccessorRegistrySimple<ModelResourceLocation, IBakedModel>) bakedRegistry;
            Map<ModelResourceLocation, IBakedModel> underlying = acc.stellar_core$getRegistryObjects();
            if (underlying == null || !underlying.isEmpty()) {
                return;
            }
            if (underlying instanceof Object2ReferenceOpenHashMap) {
                acc.stellar_core$setRegistryObjects(new Object2ReferenceOpenHashMap<>(expectedEntries));
            } else if (underlying.getClass() == HashMap.class) {
                acc.stellar_core$setRegistryObjects(new HashMap<>(Math.max(16, (int) (expectedEntries / 0.75f) + 1)));
            }
        } catch (Throwable t) {
            StellarLog.LOG.debug(LOG_PREFIX + "Skipped pre-sizing bakedRegistry.", t);
        }
    }

    /**
     * 图集加载完毕后校验图集布局哈希，并在后台与动态模型烘焙并行物化静态分区模型。
     * 注意：不在此时向 bakedRegistry 写入，而是延迟到 stateModels 全部插入完毕后（setupModelRegistry RETURN），
     * 彻底避免 fastutil 开放寻址表的有序哈希碰撞风暴。
     *
     * @return true 表示热命中且已启动后台物化；false 表示非热模式或图集布局失配需要回退。
     */
    public static boolean prepareAfterAtlas(TextureMap textureMap, IBakedModel missingBaked,
                                            IRegistry<ModelResourceLocation, IBakedModel> bakedRegistry,
                                            int dynamicModelCount) {
        Session s = active;
        if (s == null || !s.warmSkipping || s.decoded == null) {
            return false;
        }
        long start = System.nanoTime();
        String currentLayout = computeAtlasLayoutHash(textureMap, s.decoded.spriteNames);
        if (!currentLayout.equals(s.decoded.atlasLayoutHash)) {
            StellarLog.LOG.warn(LOG_PREFIX + "Atlas layout hash mismatch after stitching (expected {}, got {}), falling back to full cold bake.",
                    s.decoded.atlasLayoutHash.substring(0, Math.min(12, s.decoded.atlasLayoutHash.length())),
                    currentLayout.substring(0, Math.min(12, currentLayout.length())));
            throw new RetryColdBake("Atlas layout changed", null);
        }

        preSizeBakedRegistry(bakedRegistry, dynamicModelCount + s.decoded.mrlKeys.length + 1024);

        final BakedModelCodec.DecodedSnapshot decoded = s.decoded;
        s.materializeStartNano = start;
        s.materializationFuture = CompletableFuture.supplyAsync(() -> decoded.materialize(textureMap, missingBaked));
        return true;
    }

    /**
     * 在 setupModelRegistry() 的 RETURN 处（stateModels 已全部写入 bakedRegistry 之后）
     * 回收后台物化结果并将全部静态模型批量注入 bakedRegistry。
     */
    public static void insertMaterializedModels(IRegistry<ModelResourceLocation, IBakedModel> bakedRegistry) {
        Session s = active;
        if (s == null || !s.warmSkipping || s.decoded == null || s.materializationFuture == null) {
            return;
        }
        long insertStart = System.nanoTime();
        try {
            IBakedModel[] materialized = s.materializationFuture.join();
            s.materializationFuture = null;
            ModelResourceLocation[] keys = s.decoded.mrlKeys;
            int[] nodeIds = s.decoded.mrlNodeIds;
            for (int i = 0; i < keys.length; i++) {
                bakedRegistry.putObject(keys[i], materialized[nodeIds[i]]);
            }
            s.warmMaterialized = true;
            StellarLog.LOG.info(LOG_PREFIX + "Injected {} static models in {}ms (total overlap {}ms; skipped {} blocks, {} item variants).",
                    keys.length, elapsedMs(insertStart), elapsedMs(s.materializeStartNano),
                    s.skippedBlocks.get(), s.skippedItemVariants.get());
        } catch (RuntimeException t) {
            throw new RetryColdBake("Failed to restore static models", t);
        }
    }

    public static final class RetryColdBake extends RuntimeException {
        private RetryColdBake(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static void retryCold(RetryColdBake failure) {
        StellarLog.LOG.warn(LOG_PREFIX + "Retrying registry setup without the snapshot.", failure);
        Session s = active;
        // 只有全新的注册表成功完成事件后才能重建快照。
        active = Session.cold(s.manager, s.cacheFile, s.fingerprint);
    }

    public static void capturePreModelBake(
            IRegistry<ModelResourceLocation, IBakedModel> bakedRegistry,
            IBakedModel missingBaked,
            Set<ModelResourceLocation> multipartMrls,
            BlockModelShapes blockModelShapes,
            TextureMap textureMap
    ) {
        Session s = active;
        if (s == null || s.warmMaterialized) {
            return;
        }
        Set<ModelResourceLocation> keys = bakedRegistry.getKeys();
        Map<ModelResourceLocation, IBakedModel> snapshot = new Object2ReferenceOpenHashMap<>(keys.size());
        Set<IBakedModel> identitySet = Collections.newSetFromMap(new IdentityHashMap<>(keys.size()));
        for (ModelResourceLocation mrl : keys) {
            IBakedModel model = bakedRegistry.getObject(mrl);
            if (model != null) {
                snapshot.put(mrl, model);
                identitySet.add(model);
            }
        }
        s.preBakeModels = snapshot;
        s.preBakeIdentitySet = identitySet;
        s.missingBaked = missingBaked;
        s.multipartMrls = new HashSet<>(multipartMrls);
        s.blockModelShapes = blockModelShapes;
        s.textureMap = textureMap;
    }

    public static void finishAfterModelBake(IRegistry<ModelResourceLocation, IBakedModel> postBakeRegistry) {
        Session s = active;
        if (s == null) {
            return;
        }
        if (s.warmMaterialized || s.preBakeModels == null) {
            return;
        }

        // 精准识别在 onModelBake 中被真正替换/包装（非 FoamFix 同实例去重 / 非纯 bakedRegistry 后置包装器）的 MRL
        Set<ModelResourceLocation> replacedInOnModelBake = new ObjectOpenHashSet<>();
        Map<String, Integer> replacedPostClasses = new HashMap<>();
        for (Map.Entry<ModelResourceLocation, IBakedModel> entry : s.preBakeModels.entrySet()) {
            IBakedModel pre = entry.getValue();
            IBakedModel post = postBakeRegistry.getObject(entry.getKey());
            if (post == null || (post != pre && !s.preBakeIdentitySet.contains(post) && !isPurePostBakeWrapper(pre, post, s.preBakeIdentitySet))) {
                replacedInOnModelBake.add(entry.getKey());
                String clsName = post == null ? "null" : post.getClass().getName();
                replacedPostClasses.merge(clsName, 1, Integer::sum);
            }
        }
        s.replacedInOnModelBake = replacedInOnModelBake;
        s.replacedPostClasses = replacedPostClasses;
        s.preBakeIdentitySet = null;

        // 在主线程快速收集 Block -> MRL 归属与 MultipartBakedModel -> 唯一所属 Block（BlockStateMapper 仅读取，耗时 ~20ms）
        final Map<String, Set<ModelResourceLocation>> blockToMrls = new HashMap<>();
        final IdentityHashMap<IBakedModel, Block> multipartOwners = new IdentityHashMap<>();
        final Set<IBakedModel> ambiguousMultiparts = Collections.newSetFromMap(new IdentityHashMap<>());
        if (s.blockModelShapes != null) {
            BlockStateMapper mapper = s.blockModelShapes.getBlockStateMapper();
            for (Block block : Block.REGISTRY) {
                ResourceLocation reg = block.getRegistryName();
                if (reg == null) continue;
                Map<IBlockState, ModelResourceLocation> variants = mapper.getVariants(block);
                if (variants != null && !variants.isEmpty()) {
                    Set<ModelResourceLocation> mrls = new ObjectOpenHashSet<>();
                    for (IBlockState state : block.getBlockState().getValidStates()) {
                        ModelResourceLocation location = variants.get(state);
                        if (location != null) mrls.add(location);
                    }
                    blockToMrls.put(reg.toString(), mrls);
                    for (ModelResourceLocation mrl : mrls) {
                        IBakedModel preModel = s.preBakeModels.get(mrl);
                        if (preModel instanceof MultipartBakedModel && !ambiguousMultiparts.contains(preModel)) {
                            Block existing = multipartOwners.putIfAbsent(preModel, block);
                            if (existing != null && existing != block) {
                                multipartOwners.remove(preModel);
                                ambiguousMultiparts.add(preModel);
                            }
                        }
                    }
                }
            }
        }

        final Session toSave = s;
        StartupPackFingerprint.deferSave(() -> saveColdSnapshot(toSave, blockToMrls, multipartOwners));
    }

    private static boolean isPurePostBakeWrapper(IBakedModel pre, IBakedModel post, Set<IBakedModel> preIdentitySet) {
        String clsName = post.getClass().getName();
        if (FOAMY_MULTIPART_CLASS.equals(clsName)) {
            return pre instanceof MultipartBakedModel;
        }
        if (WATERLOGGED_PLANT_CLASS.equals(clsName)) {
            IBakedModel inner = extractWaterloggedPlantModel(post);
            if (inner == null) {
                return false;
            }
            if (inner == pre || preIdentitySet.contains(inner)) {
                return true;
            }
            return FOAMY_MULTIPART_CLASS.equals(inner.getClass().getName()) && pre instanceof MultipartBakedModel;
        }
        return false;
    }

    private static IBakedModel extractWaterloggedPlantModel(IBakedModel wrapper) {
        Field f = waterloggedPlantModelField;
        if (!waterloggedFieldResolved) {
            try {
                Field found = wrapper.getClass().getDeclaredField("plantModel");
                found.setAccessible(true);
                waterloggedPlantModelField = found;
                f = found;
            } catch (Throwable ignored) {
                f = null;
            } finally {
                waterloggedFieldResolved = true;
            }
        }
        if (f == null) {
            return null;
        }
        try {
            return (IBakedModel) f.get(wrapper);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void closeSession() {
        active = null;
        StartupPackFingerprint.flushDeferredSaves();
    }

    private static void saveColdSnapshot(Session s, Map<String, Set<ModelResourceLocation>> blockToMrls,
                                         Map<IBakedModel, Block> multipartOwners) {
        long start = System.nanoTime();
        try {
            BakedModelCodec.Builder builder = new BakedModelCodec.Builder(s.missingBaked, multipartOwners);
            Set<ModelResourceLocation> staticMrls = new ObjectOpenHashSet<>();
            int dynamicReplaced = 0;
            int dynamicMultipart = 0;
            int dynamicUnsupported = 0;
            Map<String, Integer> unsupportedClasses = new HashMap<>();

            for (Map.Entry<ModelResourceLocation, IBakedModel> entry : s.preBakeModels.entrySet()) {
                ModelResourceLocation mrl = entry.getKey();
                if (ModelLoader.MODEL_MISSING.equals(mrl)) {
                    continue;
                }
                if (s.replacedInOnModelBake != null && s.replacedInOnModelBake.contains(mrl)) {
                    dynamicReplaced++;
                    continue;
                }
                IBakedModel pre = entry.getValue();
                if (builder.tryAdd(mrl, pre)) {
                    staticMrls.add(mrl);
                } else if (pre instanceof MultipartBakedModel || (s.multipartMrls != null && s.multipartMrls.contains(mrl))) {
                    dynamicMultipart++;
                } else {
                    dynamicUnsupported++;
                    String clsName = pre == null ? "null" : pre.getClass().getName();
                    unsupportedClasses.merge(clsName, 1, Integer::sum);
                }
            }
            int dynamicCount = dynamicReplaced + dynamicMultipart + dynamicUnsupported;

            // 仅当一个方块的所有状态 MRL 全部位于静态分区时，才标记该方块可在 loadBlocks 中整块跳过
            Set<String> staticBlockNames = new HashSet<>();
            for (Map.Entry<String, Set<ModelResourceLocation>> be : blockToMrls.entrySet()) {
                Set<ModelResourceLocation> mrls = be.getValue();
                if (mrls.isEmpty()) continue;
                boolean allStatic = true;
                for (ModelResourceLocation mrl : mrls) {
                    if (!staticMrls.contains(mrl)) {
                        allStatic = false;
                        break;
                    }
                }
                if (allStatic) {
                    staticBlockNames.add(be.getKey());
                }
            }

            String[] spriteNames = builder.spriteNames().toArray(new String[0]);
            String atlasLayoutHash = computeAtlasLayoutHash(s.textureMap, spriteNames);
            Collection<ResourceLocation> textures = s.allModelTextures != null ? s.allModelTextures : Collections.emptyList();
            BakedModelCodec.SnapshotData data = builder.build(atlasLayoutHash, textures, staticBlockNames);

            int bytes = ParallelChunkCodec.writeStream(s.cacheFile, MAGIC, FORMAT_VERSION, s.fingerprint,
                    out -> BakedModelCodec.encode(data, out));
            String topUnsupported = formatTopClasses(unsupportedClasses, 6);
            String topReplaced = formatTopClasses(s.replacedPostClasses, 6);
            StellarLog.LOG.info(LOG_PREFIX + "Saved snapshot: {} static models ({} static blocks), {} dynamic (replaced={}, multipart={}, unsupported={}), {} quads, {} raw MiB in {}ms. topUnsupported=[{}], topReplaced=[{}]",
                    staticMrls.size(), staticBlockNames.size(), dynamicCount, dynamicReplaced, dynamicMultipart, dynamicUnsupported,
                    data.quadPool.size(), String.format("%.2f", bytes / (1024.0 * 1024.0)), elapsedMs(start),
                    topUnsupported, topReplaced);
        } catch (Throwable t) {
            StellarLog.LOG.warn(LOG_PREFIX + "Failed to save baked model snapshot.", t);
        }
    }

    private static String formatTopClasses(Map<String, Integer> counts, int limit) {
        if (counts == null || counts.isEmpty()) {
            return "";
        }
        List<Map.Entry<String, Integer>> top = new ArrayList<>(counts.entrySet());
        top.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(limit, top.size()); i++) {
            if (i > 0) sb.append(", ");
            sb.append(abbreviateClassName(top.get(i).getKey())).append('=').append(top.get(i).getValue());
        }
        return sb.toString();
    }

    private static String abbreviateClassName(String name) {
        if (name == null) return "null";
        if (name.startsWith("pl.asie.foamfix.client.")) {
            return "ff." + name.substring("pl.asie.foamfix.client.".length());
        }
        if (name.startsWith("net.minecraft.client.renderer.block.model.")) {
            return "mc." + name.substring("net.minecraft.client.renderer.block.model.".length());
        }
        if (name.startsWith("net.minecraftforge.client.model.")) {
            return "forge." + name.substring("net.minecraftforge.client.model.".length());
        }
        int lastDot = name.lastIndexOf('.');
        if (lastDot > 0) {
            int prevDot = name.lastIndexOf('.', lastDot - 1);
            if (prevDot > 0) {
                return name.substring(prevDot + 1);
            }
        }
        return name;
    }

    public static String computeAtlasLayoutHash(TextureMap textureMap, String[] spriteNames) {
        Hasher hasher = Hashing.sha256().newHasher();
        hasher.putInt(spriteNames.length);
        for (String name : spriteNames) {
            TextureAtlasSprite sp = textureMap.getAtlasSprite(name);
            byte[] nb = name.getBytes(StandardCharsets.UTF_8);
            hasher.putInt(nb.length);
            hasher.putBytes(nb);
            if (sp == null) {
                hasher.putByte((byte) 0);
            } else {
                hasher.putByte((byte) 1);
                hasher.putInt(sp.getOriginX());
                hasher.putInt(sp.getOriginY());
                hasher.putInt(sp.getIconWidth());
                hasher.putInt(sp.getIconHeight());
                hasher.putInt(Float.floatToRawIntBits(sp.getMinU()));
                hasher.putInt(Float.floatToRawIntBits(sp.getMaxU()));
                hasher.putInt(Float.floatToRawIntBits(sp.getMinV()));
                hasher.putInt(Float.floatToRawIntBits(sp.getMaxV()));
            }
        }
        return hasher.hash().toString();
    }

    private static long elapsedMs(long startNano) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNano);
    }

    private static final class PreloadedSnapshot {
        final String fingerprint;
        final BakedModelCodec.DecodedSnapshot decoded;
        final Set<String> staticBlockNames;
        final Set<ModelResourceLocation> staticMrls;

        PreloadedSnapshot(String fingerprint, BakedModelCodec.DecodedSnapshot decoded,
                          Set<String> staticBlockNames, Set<ModelResourceLocation> staticMrls) {
            this.fingerprint = fingerprint;
            this.decoded = decoded;
            this.staticBlockNames = staticBlockNames;
            this.staticMrls = staticMrls;
        }
    }

    public static final class Session {
        final IResourceManager manager;
        final Path cacheFile;
        final String fingerprint;
        volatile boolean warmSkipping;
        volatile boolean warmMaterialized;

        BakedModelCodec.DecodedSnapshot decoded;
        Set<String> staticBlockNames;
        Set<ModelResourceLocation> staticMrls;
        volatile CompletableFuture<IBakedModel[]> materializationFuture;
        volatile long materializeStartNano;
        final AtomicInteger skippedBlocks = new AtomicInteger();
        final AtomicInteger skippedItemVariants = new AtomicInteger();

        // Cold record state
        volatile Collection<ResourceLocation> allModelTextures;
        Map<ModelResourceLocation, IBakedModel> preBakeModels;
        Set<IBakedModel> preBakeIdentitySet;
        Set<ModelResourceLocation> replacedInOnModelBake;
        Map<String, Integer> replacedPostClasses;
        IBakedModel missingBaked;
        Set<ModelResourceLocation> multipartMrls;
        BlockModelShapes blockModelShapes;
        TextureMap textureMap;

        private Session(IResourceManager manager, Path cacheFile, String fingerprint) {
            this.manager = manager;
            this.cacheFile = cacheFile;
            this.fingerprint = fingerprint;
        }

        static Session warm(IResourceManager manager, Path cacheFile, String fingerprint,
                            BakedModelCodec.DecodedSnapshot decoded,
                            Set<String> staticBlockNames, Set<ModelResourceLocation> staticMrls) {
            Session s = new Session(manager, cacheFile, fingerprint);
            s.warmSkipping = true;
            s.decoded = decoded;
            s.staticBlockNames = staticBlockNames;
            s.staticMrls = staticMrls;
            return s;
        }

        static Session cold(IResourceManager manager, Path cacheFile, String fingerprint) {
            return new Session(manager, cacheFile, fingerprint);
        }

    }
}
