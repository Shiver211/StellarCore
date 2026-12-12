package github.kasuminova.stellarcore.client.model.bakedcache;

import com.google.common.base.Predicate;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache.AccessorBakedItemModel;
import github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache.AccessorItemOverride;
import github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache.AccessorMultipartBakedModel;
import github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache.AccessorPerspectiveMapWrapper;
import github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache.AccessorWeightedBakedModel;
import github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache.AccessorWeightedModel;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BakedQuadRetextured;
import net.minecraft.client.renderer.block.model.BuiltInModel;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemOverride;
import net.minecraft.client.renderer.block.model.ItemOverrideList;
import net.minecraft.client.renderer.block.model.ItemTransformVec3f;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.renderer.block.model.MultipartBakedModel;
import net.minecraft.client.renderer.block.model.SimpleBakedModel;
import net.minecraft.client.renderer.block.model.WeightedBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.model.BakedItemModel;
import net.minecraftforge.client.model.PerspectiveMapWrapper;
import net.minecraftforge.client.model.pipeline.UnpackedBakedQuad;
import net.minecraftforge.common.model.TRSRTransformation;
import net.minecraftforge.common.property.IExtendedBlockState;
import org.lwjgl.util.vector.Vector3f;

import javax.vecmath.Matrix4f;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * 纯数据 IBakedModel 整表二进制编解码器。
 * 支持共享节点、Post-Atlas 顶点池去重、BakedQuad 池去重、
 * 原版/Forge 标准模型类以及 FoamFix 动态物品模型类。
 */
public final class BakedModelCodec {

    static final byte KIND_MISSING = 0;
    static final byte KIND_SIMPLE = 1;
    static final byte KIND_WEIGHTED = 2;
    static final byte KIND_PERSPECTIVE = 3;
    static final byte KIND_BAKED_ITEM = 4;
    static final byte KIND_BUILTIN = 5;
    static final byte KIND_MULTIMODEL_BAKED = 6;
    static final byte KIND_FOAMY_DYNAMIC_ITEM = 7;
    static final byte KIND_FOAMY_STATIC_3D_ITEM = 8;
    static final byte KIND_FOAMY_DYNAMIC_3D_ITEM = 9;
    static final byte KIND_MULTIPART = 10;

    private static final int[] EMPTY_INTS = new int[0];

    private static final byte FMT_ITEM = 0;
    private static final byte FMT_BLOCK = 1;
    private static final byte FMT_OLDMODEL = 2;

    private static final EnumFacing[] FACINGS = EnumFacing.values();
    private static final ItemCameraTransforms.TransformType[] TRANSFORM_TYPES = ItemCameraTransforms.TransformType.values();

    private static final MultiModelHandles MULTI_MODEL = MultiModelHandles.init();
    private static final FoamFixHandles FOAMFIX = FoamFixHandles.init();
    private static final VanillaWrapperHandles VANILLA_WRAPPER = VanillaWrapperHandles.init();
    private static final QuadFlagsAccess QUAD_FLAGS = QuadFlagsAccess.init();
    private static final VanillaReflectFallback REFLECT = VanillaReflectFallback.init();

    private BakedModelCodec() {}

    /**
     * 判断一个 VertexFormat 是否为标准可缓存格式。
     */
    static byte encodeFormat(VertexFormat fmt) {
        if (fmt == null || fmt == DefaultVertexFormats.ITEM || fmt.equals(DefaultVertexFormats.ITEM)) return FMT_ITEM;
        if (fmt == DefaultVertexFormats.BLOCK || fmt.equals(DefaultVertexFormats.BLOCK)) return FMT_BLOCK;
        if (fmt == DefaultVertexFormats.OLDMODEL_POSITION_TEX_NORMAL || fmt.equals(DefaultVertexFormats.OLDMODEL_POSITION_TEX_NORMAL)) return FMT_OLDMODEL;
        return -1;
    }

    static VertexFormat decodeFormat(byte id) {
        switch (id) {
            case FMT_ITEM: return DefaultVertexFormats.ITEM;
            case FMT_BLOCK: return DefaultVertexFormats.BLOCK;
            case FMT_OLDMODEL: return DefaultVertexFormats.OLDMODEL_POSITION_TEX_NORMAL;
            default: throw new IllegalArgumentException("Unknown VertexFormat id: " + id);
        }
    }

    /**
     * 编码整份快照：包含静态纹理表、静态方块名、动态 MRL、共享字典与节点图。
     */
    public static byte[] encode(SnapshotData data) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(1024 * 1024);
        encode(data, new DataOutputStream(baos));
        return baos.toByteArray();
    }

    static void encode(SnapshotData data, DataOutputStream out) throws IOException {
        out.writeUTF(data.atlasLayoutHash);

        // 1. 静态依赖纹理列表（热启动直接注册到 TextureMap）
        writeStringArray(out, data.allModelTextures);

        // 2. 静态可跳过方块名集合
        writeStringArray(out, data.staticBlockNames);

        // 3. 节点中引用的 Sprite 字典
        writeStringArray(out, data.spriteNames);

        // 4. 去重顶点数组池
        out.writeInt(data.vertexDataPool.size());
        for (int[] vd : data.vertexDataPool) {
            out.writeInt(vd.length);
            for (int v : vd) {
                out.writeInt(v);
            }
        }

        // 5. 去重 BakedQuad 池
        out.writeInt(data.quadPool.size());
        for (QuadRec q : data.quadPool) {
            out.writeInt(q.vertexDataId);
            out.writeInt(q.tintIndex);
            out.writeByte(q.faceOrdinal);
            out.writeInt(q.spriteId);
            out.writeBoolean(q.applyDiffuseLighting);
            out.writeByte(q.formatId);
            out.writeInt(q.quadFlags);
        }

        // 6. ItemCameraTransforms 池
        out.writeInt(data.cameraTransformsPool.size());
        for (ItemCameraTransforms ict : data.cameraTransformsPool) {
            writeCameraTransforms(out, ict);
        }

        // 7. TRSR Map 池
        out.writeInt(data.trsrMapPool.size());
        for (ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> map : data.trsrMapPool) {
            out.writeByte(map.size());
            for (Map.Entry<ItemCameraTransforms.TransformType, TRSRTransformation> e : map.entrySet()) {
                out.writeByte(e.getKey().ordinal());
                writeMatrix(out, e.getValue().getMatrix());
            }
        }

        // 8. ItemOverrideList 池
        out.writeInt(data.overrideListPool.size());
        for (ItemOverrideList list : data.overrideListPool) {
            ImmutableList<ItemOverride> overrides = list.getOverrides();
            out.writeInt(overrides.size());
            for (ItemOverride ov : overrides) {
                out.writeUTF(ov.getLocation().toString());
                Map<ResourceLocation, Float> preds = getOverrideValues(ov);
                out.writeInt(preds.size());
                for (Map.Entry<ResourceLocation, Float> pe : preds.entrySet()) {
                    out.writeUTF(pe.getKey().toString());
                    out.writeFloat(pe.getValue());
                }
            }
        }

        // 9. 节点表（拓扑顺序：子节点 id 总是小于父节点 id）
        out.writeInt(data.nodes.size());
        for (NodeRec node : data.nodes) {
            node.write(out);
        }

        // 10. 静态 MRL -> nodeId 映射
        out.writeInt(data.mrlKeys.size());
        for (int i = 0; i < data.mrlKeys.size(); i++) {
            ModelResourceLocation mrl = data.mrlKeys.get(i);
            out.writeUTF(mrl.getNamespace());
            out.writeUTF(mrl.getPath());
            out.writeUTF(mrl.getVariant());
            out.writeInt(data.mrlNodeIds[i]);
        }

    }

    public static DecodedSnapshot decode(byte[] payload) throws IOException {
        ByteBuffer in = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);

        String atlasLayoutHash = readUtf(in);
        String[] allModelTextures = readStringArray(in);
        String[] staticBlockNames = readStringArray(in);
        String[] spriteNames = readStringArray(in);

        int vdCount = in.getInt();
        int[][] vertexDataPool = new int[vdCount][];
        for (int i = 0; i < vdCount; i++) {
            int len = in.getInt();
            if (len == 0) {
                vertexDataPool[i] = EMPTY_INTS;
            } else {
                int[] arr = new int[len];
                for (int j = 0; j < len; j++) {
                    arr[j] = in.getInt();
                }
                vertexDataPool[i] = arr;
            }
        }

        int quadCount = in.getInt();
        QuadRec[] quadPool = new QuadRec[quadCount];
        for (int i = 0; i < quadCount; i++) {
            int vdId = in.getInt();
            int tint = in.getInt();
            byte face = in.get();
            int spriteId = in.getInt();
            boolean diffuse = in.get() != 0;
            byte fmt = in.get();
            int qFlags = in.getInt();
            quadPool[i] = new QuadRec(vdId, tint, face, spriteId, diffuse, fmt, qFlags);
        }

        int ictCount = in.getInt();
        ItemCameraTransforms[] cameraTransformsPool = new ItemCameraTransforms[ictCount];
        for (int i = 0; i < ictCount; i++) {
            cameraTransformsPool[i] = readCameraTransforms(in);
        }

        int trsrCount = in.getInt();
        @SuppressWarnings("unchecked")
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrMapPool = new ImmutableMap[trsrCount];
        for (int i = 0; i < trsrCount; i++) {
            int size = in.get() & 0xFF;
            ImmutableMap.Builder<ItemCameraTransforms.TransformType, TRSRTransformation> b = ImmutableMap.builder();
            for (int j = 0; j < size; j++) {
                ItemCameraTransforms.TransformType type = TRANSFORM_TYPES[in.get() & 0xFF];
                Matrix4f mat = readMatrix(in);
                b.put(type, new TRSRTransformation(mat));
            }
            trsrMapPool[i] = b.build();
        }

        int ovCount = in.getInt();
        ItemOverrideList[] overrideListPool = new ItemOverrideList[ovCount];
        for (int i = 0; i < ovCount; i++) {
            int size = in.getInt();
            if (size == 0) {
                overrideListPool[i] = ItemOverrideList.NONE;
            } else {
                List<ItemOverride> list = new ArrayList<>(size);
                for (int j = 0; j < size; j++) {
                    ResourceLocation loc = new ResourceLocation(readUtf(in));
                    int pSize = in.getInt();
                    Map<ResourceLocation, Float> preds = new LinkedHashMap<>(pSize);
                    for (int k = 0; k < pSize; k++) {
                        preds.put(new ResourceLocation(readUtf(in)), in.getFloat());
                    }
                    list.add(new ItemOverride(loc, preds));
                }
                // getOverrides() 已经按优先级排列，构造器会再反转一次。
                Collections.reverse(list);
                overrideListPool[i] = new ItemOverrideList(list);
            }
        }

        int nodeCount = in.getInt();
        NodeRec[] nodes = new NodeRec[nodeCount];
        for (int i = 0; i < nodeCount; i++) {
            nodes[i] = NodeRec.read(in);
        }

        int mrlCount = in.getInt();
        ModelResourceLocation[] mrlKeys = new ModelResourceLocation[mrlCount];
        int[] mrlNodeIds = new int[mrlCount];
        for (int i = 0; i < mrlCount; i++) {
            String ns = readUtf(in);
            String path = readUtf(in);
            String variant = readUtf(in);
            mrlKeys[i] = new ModelResourceLocation(ns + ":" + path, variant);
            mrlNodeIds[i] = in.getInt();
        }

        return new DecodedSnapshot(
                atlasLayoutHash,
                allModelTextures,
                staticBlockNames,
                spriteNames,
                vertexDataPool,
                quadPool,
                cameraTransformsPool,
                trsrMapPool,
                overrideListPool,
                nodes,
                mrlKeys,
                mrlNodeIds
        );
    }

    /**
     * 收集器：尝试把冷启动后的纯数据 IBakedModel 编码为紧凑快照。
     */
    public static final class Builder {
        private final IBakedModel missingBaked;
        private final Map<IBakedModel, Block> multipartOwners;
        private final Object2IntOpenHashMap<String> spriteIndex = new Object2IntOpenHashMap<>();
        private final List<String> spriteNames = new ArrayList<>();

        private final Map<IntArrayKey, Integer> vertexDataIndex = new HashMap<>();
        private final List<int[]> vertexDataPool = new ArrayList<>();

        private final Map<QuadRec, Integer> quadIndex = new HashMap<>();
        private final List<QuadRec> quadPool = new ArrayList<>();

        private final Map<CameraTransformsKey, Integer> cameraIndex = new HashMap<>();
        private final List<ItemCameraTransforms> cameraPool = new ArrayList<>();

        private final Map<TrsrMapKey, Integer> trsrIndex = new HashMap<>();
        private final List<ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>> trsrPool = new ArrayList<>();

        private final Map<OverrideListKey, Integer> overrideIndex = new HashMap<>();
        private final List<ItemOverrideList> overridePool = new ArrayList<>();

        private final IdentityHashMap<IBakedModel, Integer> modelNodeIndex = new IdentityHashMap<>();
        private final List<NodeRec> nodes = new ArrayList<>();

        private final List<ModelResourceLocation> mrlKeys = new ArrayList<>();
        private final ObjectArrayList<Integer> mrlNodeIds = new ObjectArrayList<>();

        public Builder(IBakedModel missingBaked) {
            this(missingBaked, Collections.emptyMap());
        }

        public Builder(IBakedModel missingBaked, Map<IBakedModel, Block> multipartOwners) {
            this.missingBaked = missingBaked;
            this.multipartOwners = multipartOwners != null ? multipartOwners : Collections.emptyMap();
            spriteIndex.defaultReturnValue(-1);
        }

        /**
         * 尝试将 (mrl -> model) 纳入静态分区；若 model 或任意子节点不可安全序列化则返回 false。
         */
        public boolean tryAdd(ModelResourceLocation mrl, IBakedModel model) {
            if (model == missingBaked) return false;
            int nodeId = tryEncodeNode(model);
            if (nodeId < 0) {
                return false;
            }
            mrlKeys.add(mrl);
            mrlNodeIds.add(nodeId);
            return true;
        }

        public List<String> spriteNames() {
            return spriteNames;
        }

        public int staticModelCount() {
            return mrlKeys.size();
        }

        public SnapshotData build(String atlasLayoutHash, Collection<ResourceLocation> allModelTextures, Set<String> staticBlockNames) {
            String[] texArr = new String[allModelTextures.size()];
            int ti = 0;
            for (ResourceLocation rl : allModelTextures) {
                texArr[ti++] = rl.toString();
            }
            Arrays.sort(texArr);

            String[] blockArr = staticBlockNames.toArray(new String[0]);
            Arrays.sort(blockArr);

            String[] spriteArr = spriteNames.toArray(new String[0]);
            int[] nodeIds = new int[mrlNodeIds.size()];
            for (int i = 0; i < nodeIds.length; i++) {
                nodeIds[i] = mrlNodeIds.get(i);
            }

            return new SnapshotData(
                    atlasLayoutHash,
                    texArr,
                    blockArr,
                    spriteArr,
                    vertexDataPool,
                    quadPool,
                    cameraPool,
                    trsrPool,
                    overridePool,
                    nodes,
                    mrlKeys,
                    nodeIds
            );
        }

        private int tryEncodeNode(IBakedModel model) {
            if (model == null) {
                return -1;
            }
            Integer existing = modelNodeIndex.get(model);
            if (existing != null) {
                return existing;
            }
            if (model == missingBaked) {
                int id = nodes.size();
                nodes.add(new MissingNodeRec());
                modelNodeIndex.put(model, id);
                return id;
            }

            Class<?> cls = model.getClass();
            if (cls == SimpleBakedModel.class) {
                return encodeSimple((SimpleBakedModel) model);
            }
            if (cls == WeightedBakedModel.class) {
                return encodeWeighted((WeightedBakedModel) model);
            }
            if (cls == MultipartBakedModel.class) {
                return encodeMultipart((MultipartBakedModel) model);
            }
            if (cls == PerspectiveMapWrapper.class) {
                return encodePerspective((PerspectiveMapWrapper) model);
            }
            if (VANILLA_WRAPPER.isStaticMatch(model)) {
                return encodePerspective((PerspectiveMapWrapper) model);
            }
            if (cls == BakedItemModel.class) {
                return encodeBakedItem((BakedItemModel) model);
            }
            if (cls == BuiltInModel.class) {
                return encodeBuiltIn((BuiltInModel) model);
            }
            if (MULTI_MODEL.isMatch(cls)) {
                return encodeMultiModel(model);
            }
            if (FOAMFIX.isDynamicItem(cls)) {
                return encodeFoamyDynamicItem(model);
            }
            if (FOAMFIX.isStatic3DItem(cls)) {
                return encodeFoamyStatic3DItem(model);
            }
            if (FOAMFIX.isDynamic3DItem(cls)) {
                return encodeFoamyDynamic3DItem(model);
            }
            return -1;
        }

        private int encodeSimple(SimpleBakedModel model) {
            int ovId = tryInternOverrides(model.getOverrides());
            if (ovId < 0) return -1;

            int[] gen = tryInternQuads(model.getQuads(null, null, 0L));
            if (gen == null) return -1;

            int[][] faces = new int[6][];
            for (int i = 0; i < 6; i++) {
                int[] fq = tryInternQuads(model.getQuads(null, FACINGS[i], 0L));
                if (fq == null) return -1;
                faces[i] = fq;
            }

            int particleId = internSprite(model.getParticleTexture());
            int camId = internCameraTransforms(model.getItemCameraTransforms());
            int id = nodes.size();
            nodes.add(new SimpleNodeRec(gen, faces, model.isAmbientOcclusion(), model.isGui3d(), particleId, camId, ovId));
            modelNodeIndex.put(model, id);
            return id;
        }

        private int encodeWeighted(WeightedBakedModel model) {
            List<?> rawList = getWeightedModels(model);
            if (rawList == null || rawList.isEmpty()) return -1;
            int[] childIds = new int[rawList.size()];
            int[] weights = new int[rawList.size()];
            for (int i = 0; i < rawList.size(); i++) {
                Object entry = rawList.get(i);
                IBakedModel child = getWeightedEntryModel(entry);
                int cid = tryEncodeNode(child);
                if (cid < 0) return -1;
                childIds[i] = cid;
                weights[i] = ((net.minecraft.util.WeightedRandom.Item) entry).itemWeight;
            }
            int id = nodes.size();
            nodes.add(new WeightedNodeRec(childIds, weights));
            modelNodeIndex.put(model, id);
            return id;
        }

        private int encodeMultipart(MultipartBakedModel model) {
            Block owner = multipartOwners.get(model);
            if (owner == null) return -1;
            ResourceLocation regName = owner.getRegistryName();
            if (regName == null) return -1;
            Map<Predicate<IBlockState>, IBakedModel> selectors = getMultipartSelectors(model);
            if (selectors == null || selectors.isEmpty()) return -1;
            ImmutableList<IBlockState> validStates = owner.getBlockState().getValidStates();
            int stateCount = validStates.size();
            if (stateCount <= 0) return -1;

            int selectorCount = selectors.size();
            int[] subModelIds = new int[selectorCount];
            int wordCount = (stateCount + 63) >>> 6;
            long[][] bitsets = new long[selectorCount][wordCount];
            int idx = 0;
            for (Map.Entry<Predicate<IBlockState>, IBakedModel> entry : selectors.entrySet()) {
                Predicate<IBlockState> pred = entry.getKey();
                IBakedModel sub = entry.getValue();
                if (pred == null || sub == null) return -1;
                int subId = tryEncodeNode(sub);
                if (subId < 0) return -1;
                subModelIds[idx] = subId;
                long[] bits = bitsets[idx];
                try {
                    for (int s = 0; s < stateCount; s++) {
                        if (pred.apply(validStates.get(s))) {
                            bits[s >>> 6] |= (1L << (s & 63));
                        }
                    }
                } catch (Throwable t) {
                    return -1;
                }
                idx++;
            }
            int id = nodes.size();
            nodes.add(new MultipartNodeRec(regName.toString(), stateCount, subModelIds, bitsets));
            modelNodeIndex.put(model, id);
            return id;
        }

        private int encodePerspective(PerspectiveMapWrapper model) {
            int parentId = tryEncodeNode(getPerspectiveParent(model));
            if (parentId < 0) return -1;
            int trsrId = internTrsrMap(getPerspectiveTransforms(model));
            int id = nodes.size();
            nodes.add(new PerspectiveNodeRec(parentId, trsrId));
            modelNodeIndex.put(model, id);
            return id;
        }

        private int encodeBakedItem(BakedItemModel model) {
            int ovId = tryInternOverrides(getBakedItemOverrides(model));
            if (ovId < 0) return -1;
            int[] qIds = tryInternQuads(getBakedItemQuads(model));
            if (qIds == null) return -1;
            int particleId = internSprite(getBakedItemParticle(model));
            int trsrId = internTrsrMap(getBakedItemTransforms(model));
            boolean untransformed = getBakedItemGuiModel(model) != null;
            int id = nodes.size();
            nodes.add(new BakedItemNodeRec(qIds, particleId, trsrId, ovId, untransformed));
            modelNodeIndex.put(model, id);
            return id;
        }

        private int encodeBuiltIn(BuiltInModel model) {
            int ovId = tryInternOverrides(model.getOverrides());
            if (ovId < 0) return -1;
            int camId = internCameraTransforms(model.getItemCameraTransforms());
            int id = nodes.size();
            nodes.add(new BuiltInNodeRec(camId, ovId));
            modelNodeIndex.put(model, id);
            return id;
        }

        private int encodeMultiModel(IBakedModel model) {
            try {
                ResourceLocation loc = MULTI_MODEL.location(model);
                IBakedModel base = MULTI_MODEL.base(model);
                Map<String, IBakedModel> parts = MULTI_MODEL.parts(model);
                int baseId = base == null ? -1 : tryEncodeNode(base);
                if (base != null && baseId < 0) return -1;
                String[] partKeys = new String[parts.size()];
                int[] partIds = new int[parts.size()];
                int idx = 0;
                for (Map.Entry<String, IBakedModel> e : parts.entrySet()) {
                    int pid = tryEncodeNode(e.getValue());
                    if (pid < 0) return -1;
                    partKeys[idx] = e.getKey();
                    partIds[idx] = pid;
                    idx++;
                }
                int id = nodes.size();
                nodes.add(new MultiModelNodeRec(loc == null ? "" : loc.toString(), model.isGui3d(), baseId, partKeys, partIds));
                modelNodeIndex.put(model, id);
                return id;
            } catch (Throwable t) {
                return -1;
            }
        }

        private int encodeFoamyDynamicItem(IBakedModel model) {
            try {
                ItemOverrideList ov = FOAMFIX.dynOverrides(model);
                int ovId = tryInternOverrides(ov);
                if (ovId < 0) return -1;
                byte fmtId = encodeFormat(FOAMFIX.dynFormat(model));
                if (fmtId < 0) return -1;
                int[] qIds = tryInternQuads(FOAMFIX.dynFastQuads(model));
                if (qIds == null) return -1;
                List<TextureAtlasSprite> textures = FOAMFIX.dynTextures(model);
                if (textures == null) return -1;
                int[] texIds = new int[textures.size()];
                for (int i = 0; i < textures.size(); i++) {
                    texIds[i] = internSprite(textures.get(i));
                }
                int particleId = internSprite(FOAMFIX.dynParticle(model));
                int trsrId = internTrsrMap(FOAMFIX.dynTransforms(model));
                Optional<TRSRTransformation> opt = FOAMFIX.dynTransform(model);
                Matrix4f optMat = opt != null && opt.isPresent() ? opt.get().getMatrix() : null;
                int id = nodes.size();
                nodes.add(new FoamyDynamicItemNodeRec(qIds, particleId, trsrId, ovId, texIds, fmtId, optMat));
                modelNodeIndex.put(model, id);
                return id;
            } catch (Throwable t) {
                return -1;
            }
        }

        private int encodeFoamyStatic3DItem(IBakedModel model) {
            try {
                ItemOverrideList ov = FOAMFIX.stOverrides(model);
                int ovId = tryInternOverrides(ov);
                if (ovId < 0) return -1;
                byte fmtId = encodeFormat(FOAMFIX.stFormat(model));
                if (fmtId < 0) return -1;
                List<TextureAtlasSprite> textures = FOAMFIX.stTextures(model);
                if (textures == null) return -1;
                int[] texIds = new int[textures.size()];
                for (int i = 0; i < textures.size(); i++) {
                    texIds[i] = internSprite(textures.get(i));
                }
                int particleId = internSprite(FOAMFIX.stParticle(model));
                int trsrId = internTrsrMap(FOAMFIX.stTransforms(model));
                Optional<TRSRTransformation> opt = FOAMFIX.stTransform(model);
                Matrix4f optMat = opt != null && opt.isPresent() ? opt.get().getMatrix() : null;
                int id = nodes.size();
                nodes.add(new FoamyStatic3DItemNodeRec(trsrId, fmtId, particleId, ovId, texIds, optMat));
                modelNodeIndex.put(model, id);
                return id;
            } catch (Throwable t) {
                return -1;
            }
        }

        private int encodeFoamyDynamic3DItem(IBakedModel model) {
            try {
                IBakedModel parent = FOAMFIX.dyn3dParent(model);
                int parentId = tryEncodeNode(parent);
                if (parentId < 0) return -1;
                int id = nodes.size();
                nodes.add(new FoamyDynamic3DItemNodeRec(parentId));
                modelNodeIndex.put(model, id);
                return id;
            } catch (Throwable t) {
                return -1;
            }
        }

        private int[] tryInternQuads(List<BakedQuad> quads) {
            if (quads == null || quads.isEmpty()) {
                return new int[0];
            }
            int[] ids = new int[quads.size()];
            for (int i = 0; i < quads.size(); i++) {
                BakedQuad q = quads.get(i);
                if (q == null) return null;
                Class<?> qc = q.getClass();
                if (qc != BakedQuad.class && qc != UnpackedBakedQuad.class && qc != BakedQuadRetextured.class) {
                    return null;
                }
                byte fmtId = encodeFormat(q.getFormat());
                if (fmtId < 0) return null;
                int[] vd = q.getVertexData();
                if (vd == null) return null;
                int vdId = internVertexData(vd);
                int spriteId = internSprite(q.getSprite());
                byte faceOrd = q.getFace() == null ? (byte) -1 : (byte) q.getFace().ordinal();
                int qFlags = QUAD_FLAGS.read(q);
                QuadRec rec = new QuadRec(vdId, q.getTintIndex(), faceOrd, spriteId, q.shouldApplyDiffuseLighting(), fmtId, qFlags);
                Integer qid = quadIndex.get(rec);
                if (qid == null) {
                    qid = quadPool.size();
                    quadPool.add(rec);
                    quadIndex.put(rec, qid);
                }
                ids[i] = qid;
            }
            return ids;
        }

        private int internVertexData(int[] vd) {
            IntArrayKey key = new IntArrayKey(vd);
            Integer existing = vertexDataIndex.get(key);
            if (existing != null) {
                return existing;
            }
            int[] copy = Arrays.copyOf(vd, vd.length);
            int id = vertexDataPool.size();
            vertexDataPool.add(copy);
            vertexDataIndex.put(new IntArrayKey(copy), id);
            return id;
        }

        private int internSprite(TextureAtlasSprite sprite) {
            if (sprite == null) return -1;
            String name = sprite.getIconName();
            if (name == null) return -1;
            int id = spriteIndex.getInt(name);
            if (id >= 0) return id;
            id = spriteNames.size();
            spriteNames.add(name);
            spriteIndex.put(name, id);
            return id;
        }

        private int internCameraTransforms(ItemCameraTransforms ict) {
            ItemCameraTransforms target = ict == null ? ItemCameraTransforms.DEFAULT : ict;
            CameraTransformsKey key = new CameraTransformsKey(target);
            Integer id = cameraIndex.get(key);
            if (id != null) return id;
            id = cameraPool.size();
            cameraPool.add(target);
            cameraIndex.put(key, id);
            return id;
        }

        private int internTrsrMap(ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> map) {
            ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> target = map == null ? ImmutableMap.of() : map;
            TrsrMapKey key = new TrsrMapKey(target);
            Integer id = trsrIndex.get(key);
            if (id != null) return id;
            id = trsrPool.size();
            trsrPool.add(target);
            trsrIndex.put(key, id);
            return id;
        }

        private int tryInternOverrides(ItemOverrideList list) {
            if (list == null || list == ItemOverrideList.NONE) {
                return internPlainOverrides(ItemOverrideList.NONE);
            }
            // 仅缓存标准 ItemOverrideList（非自定义匿名/子类，如附魔/流体/匠魂自定义覆写）
            if (list.getClass() != ItemOverrideList.class) {
                return -1;
            }
            // Forge 在加载父模型时注册覆盖模型，不能只恢复父模型的烘焙结果。
            if (!list.getOverrides().isEmpty()) return -1;
            return internPlainOverrides(ItemOverrideList.NONE);
        }

        private int internPlainOverrides(ItemOverrideList list) {
            OverrideListKey key = new OverrideListKey(list);
            Integer id = overrideIndex.get(key);
            if (id != null) return id;
            id = overridePool.size();
            overridePool.add(list);
            overrideIndex.put(key, id);
            return id;
        }
    }

    public static final class SnapshotData {
        public final String atlasLayoutHash;
        public final String[] allModelTextures;
        public final String[] staticBlockNames;
        public final String[] spriteNames;
        public final List<int[]> vertexDataPool;
        public final List<QuadRec> quadPool;
        public final List<ItemCameraTransforms> cameraTransformsPool;
        public final List<ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>> trsrMapPool;
        public final List<ItemOverrideList> overrideListPool;
        public final List<NodeRec> nodes;
        public final List<ModelResourceLocation> mrlKeys;
        public final int[] mrlNodeIds;

        SnapshotData(
                String atlasLayoutHash,
                String[] allModelTextures,
                String[] staticBlockNames,
                String[] spriteNames,
                List<int[]> vertexDataPool,
                List<QuadRec> quadPool,
                List<ItemCameraTransforms> cameraTransformsPool,
                List<ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>> trsrMapPool,
                List<ItemOverrideList> overrideListPool,
                List<NodeRec> nodes,
                List<ModelResourceLocation> mrlKeys,
                int[] mrlNodeIds
        ) {
            this.atlasLayoutHash = atlasLayoutHash;
            this.allModelTextures = allModelTextures;
            this.staticBlockNames = staticBlockNames;
            this.spriteNames = spriteNames;
            this.vertexDataPool = vertexDataPool;
            this.quadPool = quadPool;
            this.cameraTransformsPool = cameraTransformsPool;
            this.trsrMapPool = trsrMapPool;
            this.overrideListPool = overrideListPool;
            this.nodes = nodes;
            this.mrlKeys = mrlKeys;
            this.mrlNodeIds = mrlNodeIds;
        }
    }

    public static final class DecodedSnapshot {
        public final String atlasLayoutHash;
        public final String[] allModelTextures;
        public final String[] staticBlockNames;
        public final String[] spriteNames;
        final int[][] vertexDataPool;
        final QuadRec[] quadPool;
        final ItemCameraTransforms[] cameraTransformsPool;
        final ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrMapPool;
        final ItemOverrideList[] overrideListPool;
        final NodeRec[] nodes;
        public final ModelResourceLocation[] mrlKeys;
        public final int[] mrlNodeIds;

        DecodedSnapshot(
                String atlasLayoutHash,
                String[] allModelTextures,
                String[] staticBlockNames,
                String[] spriteNames,
                int[][] vertexDataPool,
                QuadRec[] quadPool,
                ItemCameraTransforms[] cameraTransformsPool,
                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrMapPool,
                ItemOverrideList[] overrideListPool,
                NodeRec[] nodes,
                ModelResourceLocation[] mrlKeys,
                int[] mrlNodeIds
        ) {
            this.atlasLayoutHash = atlasLayoutHash;
            this.allModelTextures = allModelTextures;
            this.staticBlockNames = staticBlockNames;
            this.spriteNames = spriteNames;
            this.vertexDataPool = vertexDataPool;
            this.quadPool = quadPool;
            this.cameraTransformsPool = cameraTransformsPool;
            this.trsrMapPool = trsrMapPool;
            this.overrideListPool = overrideListPool;
            this.nodes = nodes;
            this.mrlKeys = mrlKeys;
            this.mrlNodeIds = mrlNodeIds;
        }

        /**
         * 将解码快照直接物化为 IBakedModel 数组（索引与 nodes 对齐）。
         */
        public IBakedModel[] materialize(TextureMap textureMap, IBakedModel missingBaked) {
            return materialize(textureMap::getAtlasSprite, name -> Block.REGISTRY.getObject(new ResourceLocation(name)), missingBaked);
        }

        public IBakedModel[] materialize(Function<String, TextureAtlasSprite> spriteLookup, IBakedModel missingBaked) {
            return materialize(spriteLookup, name -> Block.REGISTRY.getObject(new ResourceLocation(name)), missingBaked);
        }

        public IBakedModel[] materialize(Function<String, TextureAtlasSprite> spriteLookup,
                                         Function<String, Block> blockLookup,
                                         IBakedModel missingBaked) {
            TextureAtlasSprite[] sprites = new TextureAtlasSprite[spriteNames.length];
            for (int i = 0; i < spriteNames.length; i++) {
                sprites[i] = spriteLookup.apply(spriteNames[i]);
            }

            // 并行构造共享 BakedQuad 实例（已经去重）
            BakedQuad[] quads = new BakedQuad[quadPool.length];
            IntStream.range(0, quadPool.length).parallel().forEach(i -> {
                QuadRec r = quadPool[i];
                TextureAtlasSprite sprite = r.spriteId < 0 ? null : sprites[r.spriteId];
                EnumFacing face = r.faceOrdinal < 0 ? null : FACINGS[r.faceOrdinal];
                BakedQuad q = new BakedQuad(
                        vertexDataPool[r.vertexDataId],
                        r.tintIndex,
                        face,
                        sprite,
                        r.applyDiffuseLighting,
                        decodeFormat(r.formatId)
                );
                if (r.quadFlags != 0) {
                    QUAD_FLAGS.write(q, r.quadFlags);
                }
                quads[i] = q;
            });

            // 拓扑有序：子节点 id < 父节点 id，先并行物化所有叶子节点，再顺序物化极少数复合节点
            IBakedModel[] models = new IBakedModel[nodes.length];
            IntStream.range(0, nodes.length).parallel().forEach(i -> {
                NodeRec node = nodes[i];
                if (node.isLeaf()) {
                    models[i] = node.materialize(sprites, quads, cameraTransformsPool, trsrMapPool, overrideListPool, models, blockLookup, missingBaked);
                }
            });
            for (int i = 0; i < nodes.length; i++) {
                if (models[i] == null) {
                    models[i] = nodes[i].materialize(sprites, quads, cameraTransformsPool, trsrMapPool, overrideListPool, models, blockLookup, missingBaked);
                }
            }
            return models;
        }
    }

    static final class QuadRec {
        final int vertexDataId;
        final int tintIndex;
        final byte faceOrdinal;
        final int spriteId;
        final boolean applyDiffuseLighting;
        final byte formatId;
        final int quadFlags;
        private final int hash;

        QuadRec(int vertexDataId, int tintIndex, byte faceOrdinal, int spriteId, boolean applyDiffuseLighting, byte formatId, int quadFlags) {
            this.vertexDataId = vertexDataId;
            this.tintIndex = tintIndex;
            this.faceOrdinal = faceOrdinal;
            this.spriteId = spriteId;
            this.applyDiffuseLighting = applyDiffuseLighting;
            this.formatId = formatId;
            this.quadFlags = quadFlags;
            int h = vertexDataId;
            h = 31 * h + tintIndex;
            h = 31 * h + faceOrdinal;
            h = 31 * h + spriteId;
            h = 31 * h + (applyDiffuseLighting ? 1 : 0);
            h = 31 * h + formatId;
            h = 31 * h + quadFlags;
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof QuadRec)) return false;
            QuadRec q = (QuadRec) o;
            return vertexDataId == q.vertexDataId
                    && tintIndex == q.tintIndex
                    && faceOrdinal == q.faceOrdinal
                    && spriteId == q.spriteId
                    && applyDiffuseLighting == q.applyDiffuseLighting
                    && formatId == q.formatId
                    && quadFlags == q.quadFlags;
        }
    }

    abstract static class NodeRec {
        abstract byte kind();

        boolean isLeaf() {
            return false;
        }

        abstract void write(DataOutputStream out) throws IOException;

        abstract IBakedModel materialize(
                TextureAtlasSprite[] sprites,
                BakedQuad[] quads,
                ItemCameraTransforms[] cameras,
                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                ItemOverrideList[] overrides,
                IBakedModel[] nodes,
                Function<String, Block> blockLookup,
                IBakedModel missingBaked
        );

        static NodeRec read(ByteBuffer in) throws IOException {
            byte kind = in.get();
            switch (kind) {
                case KIND_MISSING: return new MissingNodeRec();
                case KIND_SIMPLE: return SimpleNodeRec.read(in);
                case KIND_WEIGHTED: return WeightedNodeRec.read(in);
                case KIND_PERSPECTIVE: return PerspectiveNodeRec.read(in);
                case KIND_BAKED_ITEM: return BakedItemNodeRec.read(in);
                case KIND_BUILTIN: return BuiltInNodeRec.read(in);
                case KIND_MULTIMODEL_BAKED: return MultiModelNodeRec.read(in);
                case KIND_FOAMY_DYNAMIC_ITEM: return FoamyDynamicItemNodeRec.read(in);
                case KIND_FOAMY_STATIC_3D_ITEM: return FoamyStatic3DItemNodeRec.read(in);
                case KIND_FOAMY_DYNAMIC_3D_ITEM: return FoamyDynamic3DItemNodeRec.read(in);
                case KIND_MULTIPART: return MultipartNodeRec.read(in);
                default: throw new IOException("Unknown BakedModel node kind: " + kind);
            }
        }
    }

    static final class MissingNodeRec extends NodeRec {
        @Override byte kind() { return KIND_MISSING; }
        @Override boolean isLeaf() { return true; }
        @Override void write(DataOutputStream out) throws IOException { out.writeByte(KIND_MISSING); }
        @Override IBakedModel materialize(TextureAtlasSprite[] s, BakedQuad[] q, ItemCameraTransforms[] c,
                                          ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] t,
                                          ItemOverrideList[] o, IBakedModel[] n, Function<String, Block> b, IBakedModel missing) {
            return missing;
        }
    }

    static final class SimpleNodeRec extends NodeRec {
        final int[] generalQuads;
        final int[][] faceQuads;
        final boolean ao;
        final boolean gui3d;
        final int particleId;
        final int cameraId;
        final int overrideId;

        SimpleNodeRec(int[] generalQuads, int[][] faceQuads, boolean ao, boolean gui3d, int particleId, int cameraId, int overrideId) {
            this.generalQuads = generalQuads;
            this.faceQuads = faceQuads;
            this.ao = ao;
            this.gui3d = gui3d;
            this.particleId = particleId;
            this.cameraId = cameraId;
            this.overrideId = overrideId;
        }

        @Override byte kind() { return KIND_SIMPLE; }
        @Override boolean isLeaf() { return true; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_SIMPLE);
            writeIntArray(out, generalQuads);
            for (int i = 0; i < 6; i++) writeIntArray(out, faceQuads[i]);
            out.writeBoolean(ao);
            out.writeBoolean(gui3d);
            out.writeInt(particleId);
            out.writeInt(cameraId);
            out.writeInt(overrideId);
        }

        static SimpleNodeRec read(ByteBuffer in) {
            int[] gen = readIntArray(in);
            int[][] faces = new int[6][];
            for (int i = 0; i < 6; i++) faces[i] = readIntArray(in);
            boolean ao = in.get() != 0;
            boolean gui3d = in.get() != 0;
            int particle = in.getInt();
            int cam = in.getInt();
            int ov = in.getInt();
            return new SimpleNodeRec(gen, faces, ao, gui3d, particle, cam, ov);
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            List<BakedQuad> genList = resolveQuadList(generalQuads, quads);
            EnumMap<EnumFacing, List<BakedQuad>> faceMap = new EnumMap<>(EnumFacing.class);
            for (int i = 0; i < 6; i++) {
                faceMap.put(FACINGS[i], resolveQuadList(faceQuads[i], quads));
            }
            TextureAtlasSprite particle = particleId < 0 ? null : sprites[particleId];
            return new SimpleBakedModel(genList, faceMap, ao, gui3d, particle, cameras[cameraId], overrides[overrideId]);
        }
    }

    static final class WeightedNodeRec extends NodeRec {
        final int[] childIds;
        final int[] weights;

        WeightedNodeRec(int[] childIds, int[] weights) {
            this.childIds = childIds;
            this.weights = weights;
        }

        @Override byte kind() { return KIND_WEIGHTED; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_WEIGHTED);
            out.writeInt(childIds.length);
            for (int i = 0; i < childIds.length; i++) {
                out.writeInt(childIds[i]);
                out.writeInt(weights[i]);
            }
        }

        static WeightedNodeRec read(ByteBuffer in) {
            int n = in.getInt();
            int[] c = new int[n];
            int[] w = new int[n];
            for (int i = 0; i < n; i++) {
                c[i] = in.getInt();
                w[i] = in.getInt();
            }
            return new WeightedNodeRec(c, w);
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            WeightedBakedModel.Builder b = new WeightedBakedModel.Builder();
            for (int i = 0; i < childIds.length; i++) {
                b.add(nodes[childIds[i]], weights[i]);
            }
            return b.build();
        }
    }

    static final class PerspectiveNodeRec extends NodeRec {
        final int parentId;
        final int trsrId;

        PerspectiveNodeRec(int parentId, int trsrId) {
            this.parentId = parentId;
            this.trsrId = trsrId;
        }

        @Override byte kind() { return KIND_PERSPECTIVE; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_PERSPECTIVE);
            out.writeInt(parentId);
            out.writeInt(trsrId);
        }

        static PerspectiveNodeRec read(ByteBuffer in) {
            return new PerspectiveNodeRec(in.getInt(), in.getInt());
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            return new PerspectiveMapWrapper(nodes[parentId], trsrs[trsrId]);
        }
    }

    static final class BakedItemNodeRec extends NodeRec {
        final int[] quadIds;
        final int particleId;
        final int trsrId;
        final int overrideId;
        final boolean untransformed;

        BakedItemNodeRec(int[] quadIds, int particleId, int trsrId, int overrideId, boolean untransformed) {
            this.quadIds = quadIds;
            this.particleId = particleId;
            this.trsrId = trsrId;
            this.overrideId = overrideId;
            this.untransformed = untransformed;
        }

        @Override byte kind() { return KIND_BAKED_ITEM; }
        @Override boolean isLeaf() { return true; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_BAKED_ITEM);
            writeIntArray(out, quadIds);
            out.writeInt(particleId);
            out.writeInt(trsrId);
            out.writeInt(overrideId);
            out.writeBoolean(untransformed);
        }

        static BakedItemNodeRec read(ByteBuffer in) {
            return new BakedItemNodeRec(readIntArray(in), in.getInt(), in.getInt(), in.getInt(), in.get() != 0);
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            ImmutableList<BakedQuad> list = resolveImmutableQuadList(quadIds, quads);
            TextureAtlasSprite particle = particleId < 0 ? null : sprites[particleId];
            return new BakedItemModel(list, particle, trsrs[trsrId], overrides[overrideId], untransformed);
        }
    }

    static final class BuiltInNodeRec extends NodeRec {
        final int cameraId;
        final int overrideId;

        BuiltInNodeRec(int cameraId, int overrideId) {
            this.cameraId = cameraId;
            this.overrideId = overrideId;
        }

        @Override byte kind() { return KIND_BUILTIN; }
        @Override boolean isLeaf() { return true; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_BUILTIN);
            out.writeInt(cameraId);
            out.writeInt(overrideId);
        }

        static BuiltInNodeRec read(ByteBuffer in) {
            return new BuiltInNodeRec(in.getInt(), in.getInt());
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            return new BuiltInModel(cameras[cameraId], overrides[overrideId]);
        }
    }

    static final class MultiModelNodeRec extends NodeRec {
        final String location;
        final boolean gui3d;
        final int baseId;
        final String[] partKeys;
        final int[] partIds;

        MultiModelNodeRec(String location, boolean gui3d, int baseId, String[] partKeys, int[] partIds) {
            this.location = location;
            this.gui3d = gui3d;
            this.baseId = baseId;
            this.partKeys = partKeys;
            this.partIds = partIds;
        }

        @Override byte kind() { return KIND_MULTIMODEL_BAKED; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_MULTIMODEL_BAKED);
            out.writeUTF(location);
            out.writeBoolean(gui3d);
            out.writeInt(baseId);
            out.writeInt(partKeys.length);
            for (int i = 0; i < partKeys.length; i++) {
                out.writeUTF(partKeys[i]);
                out.writeInt(partIds[i]);
            }
        }

        static MultiModelNodeRec read(ByteBuffer in) throws IOException {
            String loc = readUtf(in);
            boolean gui3d = in.get() != 0;
            int baseId = in.getInt();
            int n = in.getInt();
            String[] keys = new String[n];
            int[] ids = new int[n];
            for (int i = 0; i < n; i++) {
                keys[i] = readUtf(in);
                ids[i] = in.getInt();
            }
            return new MultiModelNodeRec(loc, gui3d, baseId, keys, ids);
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            ImmutableMap.Builder<String, IBakedModel> parts = ImmutableMap.builder();
            for (int i = 0; i < partKeys.length; i++) {
                parts.put(partKeys[i], nodes[partIds[i]]);
            }
            ResourceLocation rl = location.isEmpty() ? null : new ResourceLocation(location);
            IBakedModel base = baseId < 0 ? null : nodes[baseId];
            return MULTI_MODEL.create(rl, gui3d, base, parts.build());
        }
    }

    static final class FoamyDynamicItemNodeRec extends NodeRec {
        final int[] fastQuadIds;
        final int particleId;
        final int trsrId;
        final int overrideId;
        final int[] textureSpriteIds;
        final byte formatId;
        final Matrix4f optionalTransform;

        FoamyDynamicItemNodeRec(int[] fastQuadIds, int particleId, int trsrId, int overrideId, int[] textureSpriteIds, byte formatId, Matrix4f optionalTransform) {
            this.fastQuadIds = fastQuadIds;
            this.particleId = particleId;
            this.trsrId = trsrId;
            this.overrideId = overrideId;
            this.textureSpriteIds = textureSpriteIds;
            this.formatId = formatId;
            this.optionalTransform = optionalTransform;
        }

        @Override byte kind() { return KIND_FOAMY_DYNAMIC_ITEM; }
        @Override boolean isLeaf() { return true; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_FOAMY_DYNAMIC_ITEM);
            writeIntArray(out, fastQuadIds);
            out.writeInt(particleId);
            out.writeInt(trsrId);
            out.writeInt(overrideId);
            writeIntArray(out, textureSpriteIds);
            out.writeByte(formatId);
            out.writeBoolean(optionalTransform != null);
            if (optionalTransform != null) {
                writeMatrix(out, optionalTransform);
            }
        }

        static FoamyDynamicItemNodeRec read(ByteBuffer in) {
            int[] qIds = readIntArray(in);
            int pId = in.getInt();
            int tId = in.getInt();
            int oId = in.getInt();
            int[] texIds = readIntArray(in);
            byte fmt = in.get();
            Matrix4f mat = in.get() != 0 ? readMatrix(in) : null;
            return new FoamyDynamicItemNodeRec(qIds, pId, tId, oId, texIds, fmt, mat);
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            ImmutableList<BakedQuad> qList = resolveImmutableQuadList(fastQuadIds, quads);
            TextureAtlasSprite particle = particleId < 0 ? null : sprites[particleId];
            List<TextureAtlasSprite> texList = resolveSpriteList(textureSpriteIds, sprites);
            Optional<TRSRTransformation> opt = optionalTransform == null
                    ? Optional.empty() : Optional.of(new TRSRTransformation(optionalTransform));
            return FOAMFIX.createDynamicItem(qList, particle, trsrs[trsrId], overrides[overrideId], texList, decodeFormat(formatId), opt);
        }
    }

    static final class FoamyStatic3DItemNodeRec extends NodeRec {
        final int trsrId;
        final byte formatId;
        final int particleId;
        final int overrideId;
        final int[] textureSpriteIds;
        final Matrix4f optionalTransform;

        FoamyStatic3DItemNodeRec(int trsrId, byte formatId, int particleId, int overrideId, int[] textureSpriteIds, Matrix4f optionalTransform) {
            this.trsrId = trsrId;
            this.formatId = formatId;
            this.particleId = particleId;
            this.overrideId = overrideId;
            this.textureSpriteIds = textureSpriteIds;
            this.optionalTransform = optionalTransform;
        }

        @Override byte kind() { return KIND_FOAMY_STATIC_3D_ITEM; }
        @Override boolean isLeaf() { return true; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_FOAMY_STATIC_3D_ITEM);
            out.writeInt(trsrId);
            out.writeByte(formatId);
            out.writeInt(particleId);
            out.writeInt(overrideId);
            writeIntArray(out, textureSpriteIds);
            out.writeBoolean(optionalTransform != null);
            if (optionalTransform != null) {
                writeMatrix(out, optionalTransform);
            }
        }

        static FoamyStatic3DItemNodeRec read(ByteBuffer in) {
            int tId = in.getInt();
            byte fmt = in.get();
            int pId = in.getInt();
            int oId = in.getInt();
            int[] texIds = readIntArray(in);
            Matrix4f mat = in.get() != 0 ? readMatrix(in) : null;
            return new FoamyStatic3DItemNodeRec(tId, fmt, pId, oId, texIds, mat);
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            TextureAtlasSprite particle = particleId < 0 ? null : sprites[particleId];
            List<TextureAtlasSprite> texList = resolveSpriteList(textureSpriteIds, sprites);
            Optional<TRSRTransformation> opt = optionalTransform == null
                    ? Optional.empty() : Optional.of(new TRSRTransformation(optionalTransform));
            return FOAMFIX.createStatic3DItem(trsrs[trsrId], decodeFormat(formatId), particle, overrides[overrideId], texList, opt);
        }
    }

    static final class FoamyDynamic3DItemNodeRec extends NodeRec {
        final int parentId;

        FoamyDynamic3DItemNodeRec(int parentId) {
            this.parentId = parentId;
        }

        @Override byte kind() { return KIND_FOAMY_DYNAMIC_3D_ITEM; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_FOAMY_DYNAMIC_3D_ITEM);
            out.writeInt(parentId);
        }

        static FoamyDynamic3DItemNodeRec read(ByteBuffer in) {
            return new FoamyDynamic3DItemNodeRec(in.getInt());
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes, Function<String, Block> blockLookup, IBakedModel missing) {
            return FOAMFIX.createDynamic3DItem(nodes[parentId]);
        }
    }

    static final class MultipartNodeRec extends NodeRec {
        final String blockRegName;
        final int expectedStateCount;
        final int[] subModelIds;
        final long[][] selectorBitsets;

        MultipartNodeRec(String blockRegName, int expectedStateCount, int[] subModelIds, long[][] selectorBitsets) {
            this.blockRegName = blockRegName;
            this.expectedStateCount = expectedStateCount;
            this.subModelIds = subModelIds;
            this.selectorBitsets = selectorBitsets;
        }

        @Override byte kind() { return KIND_MULTIPART; }

        @Override
        void write(DataOutputStream out) throws IOException {
            out.writeByte(KIND_MULTIPART);
            out.writeUTF(blockRegName);
            out.writeInt(expectedStateCount);
            out.writeInt(subModelIds.length);
            int words = (expectedStateCount + 63) >>> 6;
            for (int i = 0; i < subModelIds.length; i++) {
                out.writeInt(subModelIds[i]);
                long[] bits = selectorBitsets[i];
                for (int w = 0; w < words; w++) {
                    out.writeLong(bits[w]);
                }
            }
        }

        static MultipartNodeRec read(ByteBuffer in) throws IOException {
            String blockName = readUtf(in);
            int stateCount = in.getInt();
            int selCount = in.getInt();
            int words = (stateCount + 63) >>> 6;
            int[] subIds = new int[selCount];
            long[][] bitsets = new long[selCount][words];
            for (int i = 0; i < selCount; i++) {
                subIds[i] = in.getInt();
                long[] bits = bitsets[i];
                for (int w = 0; w < words; w++) {
                    bits[w] = in.getLong();
                }
            }
            return new MultipartNodeRec(blockName, stateCount, subIds, bitsets);
        }

        @Override
        IBakedModel materialize(TextureAtlasSprite[] sprites, BakedQuad[] quads, ItemCameraTransforms[] cameras,
                                ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>[] trsrs,
                                ItemOverrideList[] overrides, IBakedModel[] nodes,
                                Function<String, Block> blockLookup, IBakedModel missing) {
            Block block = blockLookup.apply(blockRegName);
            if (block == null) {
                throw new IllegalStateException("Multipart block missing during materialize: " + blockRegName);
            }
            ImmutableList<IBlockState> validStates = block.getBlockState().getValidStates();
            if (validStates.size() != expectedStateCount) {
                throw new IllegalStateException("Multipart block state count mismatch for " + blockRegName
                        + ": expected " + expectedStateCount + ", got " + validStates.size());
            }
            Map<Predicate<IBlockState>, IBakedModel> map = new LinkedHashMap<>(subModelIds.length * 2);
            for (int i = 0; i < subModelIds.length; i++) {
                Predicate<IBlockState> pred = buildStatePredicate(validStates, selectorBitsets[i]);
                map.put(pred, nodes[subModelIds[i]]);
            }
            return new MultipartBakedModel(map);
        }

        private static Predicate<IBlockState> buildStatePredicate(ImmutableList<IBlockState> validStates, long[] bits) {
            int total = validStates.size();
            int count = 0;
            int firstIdx = -1;
            for (int w = 0; w < bits.length; w++) {
                long word = bits[w];
                if (word != 0L) {
                    if (firstIdx < 0) {
                        firstIdx = (w << 6) + Long.numberOfTrailingZeros(word);
                    }
                    count += Long.bitCount(word);
                }
            }
            // 每条 selector 必须使用独立 Predicate 实例（identity equals），避免多个同条件 selector 在 LinkedHashMap 中互相覆盖。
            if (count == 0) {
                return new NeverStatePredicate();
            }
            if (count == total) {
                return new AlwaysStatePredicate();
            }
            if (count == 1) {
                return new SingleStatePredicate(validStates.get(firstIdx));
            }
            ReferenceOpenHashSet<IBlockState> set = new ReferenceOpenHashSet<>(count);
            for (int w = 0; w < bits.length; w++) {
                long word = bits[w];
                while (word != 0L) {
                    int bit = Long.numberOfTrailingZeros(word);
                    int idx = (w << 6) + bit;
                    if (idx < total) {
                        set.add(validStates.get(idx));
                    }
                    word &= word - 1;
                }
            }
            return new MultiStatePredicate(set);
        }
    }

    private static IBlockState unwrapState(IBlockState state) {
        return state instanceof IExtendedBlockState ? ((IExtendedBlockState) state).getClean() : state;
    }

    private static final class NeverStatePredicate implements Predicate<IBlockState> {
        @Override
        public boolean apply(IBlockState input) {
            return false;
        }
    }

    private static final class AlwaysStatePredicate implements Predicate<IBlockState> {
        @Override
        public boolean apply(IBlockState input) {
            return input != null;
        }
    }

    private static final class SingleStatePredicate implements Predicate<IBlockState> {
        private final IBlockState target;

        SingleStatePredicate(IBlockState target) {
            this.target = target;
        }

        @Override
        public boolean apply(IBlockState input) {
            return input == target || (input != null && unwrapState(input) == target);
        }
    }

    private static final class MultiStatePredicate implements Predicate<IBlockState> {
        private final ReferenceOpenHashSet<IBlockState> allowed;

        MultiStatePredicate(ReferenceOpenHashSet<IBlockState> allowed) {
            this.allowed = allowed;
        }

        @Override
        public boolean apply(IBlockState input) {
            if (input == null) return false;
            return allowed.contains(input) || (input instanceof IExtendedBlockState && allowed.contains(((IExtendedBlockState) input).getClean()));
        }
    }

    private static List<BakedQuad> resolveQuadList(int[] ids, BakedQuad[] pool) {
        if (ids.length == 0) return Collections.emptyList();
        ObjectArrayList<BakedQuad> list = new ObjectArrayList<>(ids.length);
        for (int id : ids) list.add(pool[id]);
        return list;
    }

    private static ImmutableList<BakedQuad> resolveImmutableQuadList(int[] ids, BakedQuad[] pool) {
        if (ids.length == 0) return ImmutableList.of();
        ImmutableList.Builder<BakedQuad> b = ImmutableList.builder();
        for (int id : ids) b.add(pool[id]);
        return b.build();
    }

    private static List<TextureAtlasSprite> resolveSpriteList(int[] ids, TextureAtlasSprite[] sprites) {
        if (ids.length == 0) return Collections.emptyList();
        List<TextureAtlasSprite> list = new ArrayList<>(ids.length);
        for (int id : ids) list.add(id < 0 ? null : sprites[id]);
        return list;
    }

    private static void writeStringArray(DataOutputStream out, String[] arr) throws IOException {
        out.writeInt(arr.length);
        for (String s : arr) out.writeUTF(s);
    }

    private static String readUtf(ByteBuffer in) throws IOException {
        int len = in.getShort() & 0xFFFF;
        if (len == 0) {
            return "";
        }
        byte[] arr = in.array();
        int pos = in.arrayOffset() + in.position();
        in.position(in.position() + len);
        for (int i = 0; i < len; i++) {
            if (arr[pos + i] < 0) {
                byte[] tmp = new byte[len + 2];
                tmp[0] = (byte) (len >>> 8);
                tmp[1] = (byte) len;
                System.arraycopy(arr, pos, tmp, 2, len);
                return new DataInputStream(new ByteArrayInputStream(tmp)).readUTF();
            }
        }
        return new String(arr, pos, len, StandardCharsets.ISO_8859_1);
    }

    private static String[] readStringArray(ByteBuffer in) throws IOException {
        int n = in.getInt();
        String[] arr = new String[n];
        for (int i = 0; i < n; i++) arr[i] = readUtf(in);
        return arr;
    }

    private static void writeIntArray(DataOutputStream out, int[] arr) throws IOException {
        out.writeInt(arr.length);
        for (int v : arr) out.writeInt(v);
    }

    private static int[] readIntArray(ByteBuffer in) {
        int n = in.getInt();
        if (n == 0) return EMPTY_INTS;
        int[] arr = new int[n];
        for (int i = 0; i < n; i++) arr[i] = in.getInt();
        return arr;
    }

    private static void writeCameraTransforms(DataOutputStream out, ItemCameraTransforms ict) throws IOException {
        boolean isDefault = ict == ItemCameraTransforms.DEFAULT;
        out.writeBoolean(isDefault);
        if (isDefault) return;
        writeTransformVec(out, ict.thirdperson_left);
        writeTransformVec(out, ict.thirdperson_right);
        writeTransformVec(out, ict.firstperson_left);
        writeTransformVec(out, ict.firstperson_right);
        writeTransformVec(out, ict.head);
        writeTransformVec(out, ict.gui);
        writeTransformVec(out, ict.ground);
        writeTransformVec(out, ict.fixed);
    }

    private static ItemCameraTransforms readCameraTransforms(ByteBuffer in) {
        if (in.get() != 0) return ItemCameraTransforms.DEFAULT;
        return new ItemCameraTransforms(
                readTransformVec(in),
                readTransformVec(in),
                readTransformVec(in),
                readTransformVec(in),
                readTransformVec(in),
                readTransformVec(in),
                readTransformVec(in),
                readTransformVec(in)
        );
    }

    private static void writeTransformVec(DataOutputStream out, ItemTransformVec3f v) throws IOException {
        boolean isDef = v == null || v == ItemTransformVec3f.DEFAULT || v.equals(ItemTransformVec3f.DEFAULT);
        out.writeBoolean(isDef);
        if (isDef) return;
        out.writeFloat(v.rotation.x);
        out.writeFloat(v.rotation.y);
        out.writeFloat(v.rotation.z);
        out.writeFloat(v.translation.x);
        out.writeFloat(v.translation.y);
        out.writeFloat(v.translation.z);
        out.writeFloat(v.scale.x);
        out.writeFloat(v.scale.y);
        out.writeFloat(v.scale.z);
    }

    private static ItemTransformVec3f readTransformVec(ByteBuffer in) {
        if (in.get() != 0) return ItemTransformVec3f.DEFAULT;
        Vector3f rot = new Vector3f(in.getFloat(), in.getFloat(), in.getFloat());
        Vector3f trans = new Vector3f(in.getFloat(), in.getFloat(), in.getFloat());
        Vector3f scale = new Vector3f(in.getFloat(), in.getFloat(), in.getFloat());
        return new ItemTransformVec3f(rot, trans, scale);
    }

    private static void writeMatrix(DataOutputStream out, Matrix4f m) throws IOException {
        out.writeFloat(m.m00); out.writeFloat(m.m01); out.writeFloat(m.m02); out.writeFloat(m.m03);
        out.writeFloat(m.m10); out.writeFloat(m.m11); out.writeFloat(m.m12); out.writeFloat(m.m13);
        out.writeFloat(m.m20); out.writeFloat(m.m21); out.writeFloat(m.m22); out.writeFloat(m.m23);
        out.writeFloat(m.m30); out.writeFloat(m.m31); out.writeFloat(m.m32); out.writeFloat(m.m33);
    }

    private static Matrix4f readMatrix(ByteBuffer in) {
        return new Matrix4f(
                in.getFloat(), in.getFloat(), in.getFloat(), in.getFloat(),
                in.getFloat(), in.getFloat(), in.getFloat(), in.getFloat(),
                in.getFloat(), in.getFloat(), in.getFloat(), in.getFloat(),
                in.getFloat(), in.getFloat(), in.getFloat(), in.getFloat()
        );
    }

    // ---- Deduplication keys ----

    private static final class IntArrayKey {
        final int[] data;
        final int hash;

        IntArrayKey(int[] data) {
            this.data = data;
            this.hash = Arrays.hashCode(data);
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            return o instanceof IntArrayKey && Arrays.equals(data, ((IntArrayKey) o).data);
        }
    }

    private static final class CameraTransformsKey {
        final ItemCameraTransforms ict;
        final int hash;

        CameraTransformsKey(ItemCameraTransforms ict) {
            this.ict = ict;
            int h = 1;
            h = 31 * h + hashVec(ict.thirdperson_left);
            h = 31 * h + hashVec(ict.thirdperson_right);
            h = 31 * h + hashVec(ict.firstperson_left);
            h = 31 * h + hashVec(ict.firstperson_right);
            h = 31 * h + hashVec(ict.head);
            h = 31 * h + hashVec(ict.gui);
            h = 31 * h + hashVec(ict.ground);
            h = 31 * h + hashVec(ict.fixed);
            this.hash = h;
        }

        private static int hashVec(ItemTransformVec3f v) {
            return v == null ? 0 : v.hashCode();
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CameraTransformsKey)) return false;
            ItemCameraTransforms a = this.ict;
            ItemCameraTransforms b = ((CameraTransformsKey) o).ict;
            return eqVec(a.thirdperson_left, b.thirdperson_left)
                    && eqVec(a.thirdperson_right, b.thirdperson_right)
                    && eqVec(a.firstperson_left, b.firstperson_left)
                    && eqVec(a.firstperson_right, b.firstperson_right)
                    && eqVec(a.head, b.head)
                    && eqVec(a.gui, b.gui)
                    && eqVec(a.ground, b.ground)
                    && eqVec(a.fixed, b.fixed);
        }

        private static boolean eqVec(ItemTransformVec3f a, ItemTransformVec3f b) {
            return a == b || (a != null && a.equals(b));
        }
    }

    private static final class TrsrMapKey {
        final ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> map;
        final int hash;

        TrsrMapKey(ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> map) {
            this.map = map;
            this.hash = map.hashCode();
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            return o instanceof TrsrMapKey && map.equals(((TrsrMapKey) o).map);
        }
    }

    private static final class OverrideListKey {
        final ItemOverrideList list;
        final int hash;

        OverrideListKey(ItemOverrideList list) {
            this.list = list;
            int h = 1;
            for (ItemOverride ov : list.getOverrides()) {
                h = 31 * h + ov.getLocation().hashCode();
                h = 31 * h + getOverrideValues(ov).hashCode();
            }
            this.hash = h;
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof OverrideListKey)) return false;
            ImmutableList<ItemOverride> a = this.list.getOverrides();
            ImmutableList<ItemOverride> b = ((OverrideListKey) o).list.getOverrides();
            if (a.size() != b.size()) return false;
            for (int i = 0; i < a.size(); i++) {
                ItemOverride oa = a.get(i);
                ItemOverride ob = b.get(i);
                if (!oa.getLocation().equals(ob.getLocation())) return false;
                if (!getOverrideValues(oa).equals(getOverrideValues(ob))) return false;
            }
            return true;
        }
    }

    // ---- Reflection handles for Forge MultiModel$Baked & optional FoamFix item models ----

    private static final class MultiModelHandles {
        final Class<?> bakedClass;
        final Field fLocation;
        final Field fBase;
        final Field fParts;
        final Constructor<?> ctor;

        private MultiModelHandles(Class<?> bakedClass, Field fLocation, Field fBase, Field fParts, Constructor<?> ctor) {
            this.bakedClass = bakedClass;
            this.fLocation = fLocation;
            this.fBase = fBase;
            this.fParts = fParts;
            this.ctor = ctor;
        }

        static MultiModelHandles init() {
            try {
                Class<?> cls = Class.forName("net.minecraftforge.client.model.MultiModel$Baked");
                Field fLoc = cls.getDeclaredField("location");
                Field fBase = cls.getDeclaredField("base");
                Field fParts = cls.getDeclaredField("parts");
                fLoc.setAccessible(true);
                fBase.setAccessible(true);
                fParts.setAccessible(true);
                Constructor<?> ctor = cls.getDeclaredConstructor(ResourceLocation.class, boolean.class, IBakedModel.class, ImmutableMap.class);
                ctor.setAccessible(true);
                return new MultiModelHandles(cls, fLoc, fBase, fParts, ctor);
            } catch (Throwable ignored) {
                return new MultiModelHandles(null, null, null, null, null);
            }
        }

        boolean isMatch(Class<?> cls) {
            return bakedClass != null && cls == bakedClass;
        }

        ResourceLocation location(IBakedModel m) throws IllegalAccessException {
            return (ResourceLocation) fLocation.get(m);
        }

        IBakedModel base(IBakedModel m) throws IllegalAccessException {
            return (IBakedModel) fBase.get(m);
        }

        @SuppressWarnings("unchecked")
        Map<String, IBakedModel> parts(IBakedModel m) throws IllegalAccessException {
            return (Map<String, IBakedModel>) fParts.get(m);
        }

        IBakedModel create(ResourceLocation loc, boolean gui3d, IBakedModel base, ImmutableMap<String, IBakedModel> parts) {
            try {
                return (IBakedModel) ctor.newInstance(loc, gui3d, base, parts);
            } catch (Throwable t) {
                throw new RuntimeException("Failed to materialize MultiModel$Baked", t);
            }
        }
    }

    private static final class FoamFixHandles {
        final Class<?> dynCls;
        final Field dynTextures, dynParticle, dynFastQuads, dynTransforms, dynFormat, dynTransform, dynOverrides;
        final Constructor<?> dynCtor;

        final Class<?> stCls;
        final Field stTransforms, stFormat, stParticle, stOverrides, stTextures, stTransform;
        final Constructor<?> stCtor;

        final Class<?> dyn3dCls;
        final Field dyn3dParent;
        final Constructor<?> dyn3dCtor;

        private FoamFixHandles(
                Class<?> dynCls, Field dynTextures, Field dynParticle, Field dynFastQuads, Field dynTransforms,
                Field dynFormat, Field dynTransform, Field dynOverrides, Constructor<?> dynCtor,
                Class<?> stCls, Field stTransforms, Field stFormat, Field stParticle, Field stOverrides,
                Field stTextures, Field stTransform, Constructor<?> stCtor,
                Class<?> dyn3dCls, Field dyn3dParent, Constructor<?> dyn3dCtor
        ) {
            this.dynCls = dynCls;
            this.dynTextures = dynTextures;
            this.dynParticle = dynParticle;
            this.dynFastQuads = dynFastQuads;
            this.dynTransforms = dynTransforms;
            this.dynFormat = dynFormat;
            this.dynTransform = dynTransform;
            this.dynOverrides = dynOverrides;
            this.dynCtor = dynCtor;
            this.stCls = stCls;
            this.stTransforms = stTransforms;
            this.stFormat = stFormat;
            this.stParticle = stParticle;
            this.stOverrides = stOverrides;
            this.stTextures = stTextures;
            this.stTransform = stTransform;
            this.stCtor = stCtor;
            this.dyn3dCls = dyn3dCls;
            this.dyn3dParent = dyn3dParent;
            this.dyn3dCtor = dyn3dCtor;
        }

        static FoamFixHandles init() {
            Class<?> dc = null, sc = null, d3c = null;
            Field dt = null, dp = null, dfq = null, dtr = null, df = null, dopt = null, dov = null;
            Constructor<?> dctor = null;
            Field str = null, sf = null, sp = null, sov = null, st = null, sopt = null;
            Constructor<?> sctor = null;
            Field d3p = null;
            Constructor<?> d3ctor = null;
            try {
                dc = Class.forName("pl.asie.foamfix.client.FoamyItemLayerModel$DynamicItemModel");
                dt = field(dc, "textures");
                dp = field(dc, "particle");
                dfq = field(dc, "fastQuads");
                dtr = field(dc, "transforms");
                df = field(dc, "format");
                dopt = field(dc, "transform");
                dov = field(dc, "overrides");
                dctor = dc.getDeclaredConstructor(ImmutableList.class, TextureAtlasSprite.class, ImmutableMap.class,
                        ItemOverrideList.class, List.class, VertexFormat.class, Optional.class);
                dctor.setAccessible(true);
            } catch (Throwable ignored) {
                dc = null;
            }
            try {
                sc = Class.forName("pl.asie.foamfix.client.FoamyItemLayerModel$Static3DItemModel");
                str = field(sc, "transforms");
                sf = field(sc, "format");
                sp = field(sc, "particle");
                sov = field(sc, "overrides");
                st = field(sc, "textures");
                sopt = field(sc, "transform");
                sctor = sc.getDeclaredConstructor(ImmutableMap.class, VertexFormat.class, TextureAtlasSprite.class,
                        ItemOverrideList.class, List.class, Optional.class);
                sctor.setAccessible(true);
            } catch (Throwable ignored) {
                sc = null;
            }
            try {
                if (dc != null) {
                    d3c = Class.forName("pl.asie.foamfix.client.FoamyItemLayerModel$Dynamic3DItemModel");
                    d3p = field(d3c, "parent");
                    d3ctor = d3c.getDeclaredConstructor(dc);
                    d3ctor.setAccessible(true);
                }
            } catch (Throwable ignored) {
                d3c = null;
            }
            return new FoamFixHandles(dc, dt, dp, dfq, dtr, df, dopt, dov, dctor,
                    sc, str, sf, sp, sov, st, sopt, sctor, d3c, d3p, d3ctor);
        }

        private static Field field(Class<?> c, String name) throws NoSuchFieldException {
            Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        }

        boolean isDynamicItem(Class<?> c) { return dynCls != null && c == dynCls; }
        boolean isStatic3DItem(Class<?> c) { return stCls != null && c == stCls; }
        boolean isDynamic3DItem(Class<?> c) { return dyn3dCls != null && c == dyn3dCls; }

        IBakedModel dyn3dParent(IBakedModel m) throws IllegalAccessException { return (IBakedModel) dyn3dParent.get(m); }

        @SuppressWarnings("unchecked")
        List<TextureAtlasSprite> dynTextures(IBakedModel m) throws IllegalAccessException { return (List<TextureAtlasSprite>) dynTextures.get(m); }
        TextureAtlasSprite dynParticle(IBakedModel m) throws IllegalAccessException { return (TextureAtlasSprite) dynParticle.get(m); }
        @SuppressWarnings("unchecked")
        List<BakedQuad> dynFastQuads(IBakedModel m) throws IllegalAccessException { return (List<BakedQuad>) dynFastQuads.get(m); }
        @SuppressWarnings("unchecked")
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> dynTransforms(IBakedModel m) throws IllegalAccessException {
            return (ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>) dynTransforms.get(m);
        }
        VertexFormat dynFormat(IBakedModel m) throws IllegalAccessException { return (VertexFormat) dynFormat.get(m); }
        @SuppressWarnings("unchecked")
        Optional<TRSRTransformation> dynTransform(IBakedModel m) throws IllegalAccessException { return (Optional<TRSRTransformation>) dynTransform.get(m); }
        ItemOverrideList dynOverrides(IBakedModel m) throws IllegalAccessException { return (ItemOverrideList) dynOverrides.get(m); }

        @SuppressWarnings("unchecked")
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> stTransforms(IBakedModel m) throws IllegalAccessException {
            return (ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>) stTransforms.get(m);
        }
        VertexFormat stFormat(IBakedModel m) throws IllegalAccessException { return (VertexFormat) stFormat.get(m); }
        TextureAtlasSprite stParticle(IBakedModel m) throws IllegalAccessException { return (TextureAtlasSprite) stParticle.get(m); }
        ItemOverrideList stOverrides(IBakedModel m) throws IllegalAccessException { return (ItemOverrideList) stOverrides.get(m); }
        @SuppressWarnings("unchecked")
        List<TextureAtlasSprite> stTextures(IBakedModel m) throws IllegalAccessException { return (List<TextureAtlasSprite>) stTextures.get(m); }
        @SuppressWarnings("unchecked")
        Optional<TRSRTransformation> stTransform(IBakedModel m) throws IllegalAccessException { return (Optional<TRSRTransformation>) stTransform.get(m); }

        IBakedModel createDynamicItem(ImmutableList<BakedQuad> fastQuads, TextureAtlasSprite particle,
                                      ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> transforms,
                                      ItemOverrideList overrides, List<TextureAtlasSprite> textures,
                                      VertexFormat format, Optional<TRSRTransformation> transform) {
            try {
                return (IBakedModel) dynCtor.newInstance(fastQuads, particle, transforms, overrides, textures, format, transform);
            } catch (Throwable t) {
                throw new RuntimeException("Failed to materialize FoamyItemLayerModel$DynamicItemModel", t);
            }
        }

        IBakedModel createStatic3DItem(ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> transforms,
                                       VertexFormat format, TextureAtlasSprite particle, ItemOverrideList overrides,
                                       List<TextureAtlasSprite> textures, Optional<TRSRTransformation> transform) {
            try {
                return (IBakedModel) stCtor.newInstance(transforms, format, particle, overrides, textures, transform);
            } catch (Throwable t) {
                throw new RuntimeException("Failed to materialize FoamyItemLayerModel$Static3DItemModel", t);
            }
        }

        IBakedModel createDynamic3DItem(IBakedModel parent) {
            try {
                return (IBakedModel) dyn3dCtor.newInstance(parent);
            } catch (Throwable t) {
                throw new RuntimeException("Failed to materialize FoamyItemLayerModel$Dynamic3DItemModel", t);
            }
        }
    }

    // ---- Accessor helpers with reflective fallback for non-Mixin unit tests ----

    @SuppressWarnings("unchecked")
    private static Map<ResourceLocation, Float> getOverrideValues(ItemOverride ov) {
        if (ov instanceof AccessorItemOverride) return ((AccessorItemOverride) ov).stellar_core$getMapResourceValues();
        return (Map<ResourceLocation, Float>) REFLECT.get(REFLECT.overrideValues, ov);
    }

    private static List<?> getWeightedModels(WeightedBakedModel m) {
        if (m instanceof AccessorWeightedBakedModel) return ((AccessorWeightedBakedModel) m).stellar_core$getModels();
        return (List<?>) REFLECT.get(REFLECT.weightedModels, m);
    }

    private static IBakedModel getWeightedEntryModel(Object entry) {
        if (entry instanceof AccessorWeightedModel) return ((AccessorWeightedModel) entry).stellar_core$getModel();
        return (IBakedModel) REFLECT.get(REFLECT.weightedEntryModel, entry);
    }

    private static IBakedModel getPerspectiveParent(PerspectiveMapWrapper m) {
        if (m instanceof AccessorPerspectiveMapWrapper) return ((AccessorPerspectiveMapWrapper) m).stellar_core$getParent();
        return (IBakedModel) REFLECT.get(REFLECT.perspParent, m);
    }

    @SuppressWarnings("unchecked")
    private static ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> getPerspectiveTransforms(PerspectiveMapWrapper m) {
        if (m instanceof AccessorPerspectiveMapWrapper) return ((AccessorPerspectiveMapWrapper) m).stellar_core$getTransforms();
        return (ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>) REFLECT.get(REFLECT.perspTransforms, m);
    }

    @SuppressWarnings("unchecked")
    private static ImmutableList<BakedQuad> getBakedItemQuads(BakedItemModel m) {
        if (m instanceof AccessorBakedItemModel) return ((AccessorBakedItemModel) m).stellar_core$getQuads();
        return (ImmutableList<BakedQuad>) REFLECT.get(REFLECT.bakedItemQuads, m);
    }

    private static TextureAtlasSprite getBakedItemParticle(BakedItemModel m) {
        if (m instanceof AccessorBakedItemModel) return ((AccessorBakedItemModel) m).stellar_core$getParticle();
        return (TextureAtlasSprite) REFLECT.get(REFLECT.bakedItemParticle, m);
    }

    @SuppressWarnings("unchecked")
    private static ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> getBakedItemTransforms(BakedItemModel m) {
        if (m instanceof AccessorBakedItemModel) return ((AccessorBakedItemModel) m).stellar_core$getTransforms();
        return (ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>) REFLECT.get(REFLECT.bakedItemTransforms, m);
    }

    private static ItemOverrideList getBakedItemOverrides(BakedItemModel m) {
        if (m instanceof AccessorBakedItemModel) return ((AccessorBakedItemModel) m).stellar_core$getOverrides();
        return (ItemOverrideList) REFLECT.get(REFLECT.bakedItemOverrides, m);
    }

    private static IBakedModel getBakedItemGuiModel(BakedItemModel m) {
        if (m instanceof AccessorBakedItemModel) return ((AccessorBakedItemModel) m).stellar_core$getGuiModel();
        return (IBakedModel) REFLECT.get(REFLECT.bakedItemGuiModel, m);
    }

    @SuppressWarnings("unchecked")
    private static Map<Predicate<IBlockState>, IBakedModel> getMultipartSelectors(MultipartBakedModel m) {
        if (m instanceof AccessorMultipartBakedModel) return ((AccessorMultipartBakedModel) m).stellar_core$getSelectors();
        return (Map<Predicate<IBlockState>, IBakedModel>) REFLECT.get(REFLECT.multipartSelectors, m);
    }

    private static final class VanillaReflectFallback {
        final Field overrideValues;
        final Field weightedModels;
        final Field weightedEntryModel;
        final Field perspParent;
        final Field perspTransforms;
        final Field bakedItemQuads;
        final Field bakedItemParticle;
        final Field bakedItemTransforms;
        final Field bakedItemOverrides;
        final Field bakedItemGuiModel;
        final Field multipartSelectors;

        private VanillaReflectFallback(
                Field overrideValues, Field weightedModels, Field weightedEntryModel,
                Field perspParent, Field perspTransforms,
                Field bakedItemQuads, Field bakedItemParticle, Field bakedItemTransforms,
                Field bakedItemOverrides, Field bakedItemGuiModel, Field multipartSelectors
        ) {
            this.overrideValues = overrideValues;
            this.weightedModels = weightedModels;
            this.weightedEntryModel = weightedEntryModel;
            this.perspParent = perspParent;
            this.perspTransforms = perspTransforms;
            this.bakedItemQuads = bakedItemQuads;
            this.bakedItemParticle = bakedItemParticle;
            this.bakedItemTransforms = bakedItemTransforms;
            this.bakedItemOverrides = bakedItemOverrides;
            this.bakedItemGuiModel = bakedItemGuiModel;
            this.multipartSelectors = multipartSelectors;
        }

        static VanillaReflectFallback init() {
            Class<?> wmCls = null;
            try {
                wmCls = Class.forName("net.minecraft.client.renderer.block.model.WeightedBakedModel$WeightedModel");
            } catch (Throwable ignored) {
            }
            return new VanillaReflectFallback(
                    findField(ItemOverride.class, "mapResourceValues", "field_188029_b"),
                    findField(WeightedBakedModel.class, "models", "field_177565_b"),
                    wmCls == null ? null : findField(wmCls, "model", "field_185281_b"),
                    findField(PerspectiveMapWrapper.class, "parent"),
                    findField(PerspectiveMapWrapper.class, "transforms"),
                    findField(BakedItemModel.class, "quads"),
                    findField(BakedItemModel.class, "particle"),
                    findField(BakedItemModel.class, "transforms"),
                    findField(BakedItemModel.class, "overrides"),
                    findField(BakedItemModel.class, "guiModel"),
                    findField(MultipartBakedModel.class, "selectors", "field_188626_f")
            );
        }

        private static Field findField(Class<?> cls, String... names) {
            for (String n : names) {
                try {
                    Field f = cls.getDeclaredField(n);
                    f.setAccessible(true);
                    return f;
                } catch (NoSuchFieldException ignored) {
                }
            }
            return null;
        }

        Object get(Field f, Object target) {
            try {
                return f.get(target);
            } catch (Throwable t) {
                throw new RuntimeException("Reflective field read failed", t);
            }
        }
    }

    /**
     * 识别 Forge VanillaModelWrapper.bakeNormal 生成的匿名 PerspectiveMapWrapper 子类：
     * 当 ModelBlockAnimation 无动画剪辑（clips 为空，占 99.9% 方块模型）时等价于标准 PerspectiveMapWrapper。
     */
    private static final class VanillaWrapperHandles {
        final Class<?> anonCls;
        final Field fOuterWrapper;
        final Field fAnimation;

        private VanillaWrapperHandles(Class<?> anonCls, Field fOuterWrapper, Field fAnimation) {
            this.anonCls = anonCls;
            this.fOuterWrapper = fOuterWrapper;
            this.fAnimation = fAnimation;
        }

        static VanillaWrapperHandles init() {
            try {
                Class<?> anon = Class.forName("net.minecraftforge.client.model.ModelLoader$VanillaModelWrapper$1");
                Class<?> wrapper = Class.forName("net.minecraftforge.client.model.ModelLoader$VanillaModelWrapper");
                Field fOuter = null;
                for (Field f : anon.getDeclaredFields()) {
                    if (f.getType() == wrapper) {
                        f.setAccessible(true);
                        fOuter = f;
                        break;
                    }
                }
                Field fAnim = wrapper.getDeclaredField("animation");
                fAnim.setAccessible(true);
                if (fOuter != null) {
                    return new VanillaWrapperHandles(anon, fOuter, fAnim);
                }
            } catch (Throwable ignored) {
            }
            return new VanillaWrapperHandles(null, null, null);
        }

        boolean isStaticMatch(IBakedModel model) {
            if (anonCls == null || model.getClass() != anonCls) {
                return false;
            }
            try {
                Object outer = fOuterWrapper.get(model);
                if (outer == null) return false;
                Object anim = fAnimation.get(outer);
                if (anim == null) return true;
                return ((net.minecraftforge.client.model.animation.ModelBlockAnimation) anim).getClips().isEmpty();
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /**
     * 兼容 Actinium / Celeritas / Embeddium 添加到 BakedQuad 的 flags 字段（如 VANILLA_SHADING）。
     */
    private static final class QuadFlagsAccess {
        final Field fFlags;

        private QuadFlagsAccess(Field fFlags) {
            this.fFlags = fFlags;
        }

        static QuadFlagsAccess init() {
            try {
                Field f = BakedQuad.class.getDeclaredField("flags");
                if (f.getType() == int.class) {
                    f.setAccessible(true);
                    return new QuadFlagsAccess(f);
                }
            } catch (Throwable ignored) {
            }
            return new QuadFlagsAccess(null);
        }

        int read(BakedQuad quad) {
            if (fFlags == null) return 0;
            try {
                return fFlags.getInt(quad);
            } catch (Throwable ignored) {
                return 0;
            }
        }

        void write(BakedQuad quad, int flags) {
            if (fFlags == null) return;
            try {
                fFlags.setInt(quad, flags);
            } catch (Throwable ignored) {
            }
        }
    }
}
