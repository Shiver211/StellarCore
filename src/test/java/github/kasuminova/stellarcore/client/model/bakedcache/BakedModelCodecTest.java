package github.kasuminova.stellarcore.client.model.bakedcache;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.properties.PropertyBool;
import net.minecraft.block.state.BlockStateContainer;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BuiltInModel;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemOverrideList;
import net.minecraft.client.renderer.block.model.ItemOverride;
import net.minecraft.client.renderer.block.model.ItemTransformVec3f;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.renderer.block.model.MultipartBakedModel;
import net.minecraft.client.renderer.block.model.SimpleBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.model.BakedItemModel;
import net.minecraftforge.client.model.PerspectiveMapWrapper;
import net.minecraftforge.common.model.TRSRTransformation;
import org.junit.Test;
import org.lwjgl.util.vector.Vector3f;

import javax.vecmath.Matrix4f;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class BakedModelCodecTest {

    private static final class StubSprite extends TextureAtlasSprite {
        StubSprite(String name) {
            super(name);
            setIconWidth(16);
            setIconHeight(16);
            initSprite(256, 256, 16, 32, false);
        }
    }

    private static final class CustomDynamicModel implements IBakedModel {
        @Override public List<BakedQuad> getQuads(IBlockState state, EnumFacing side, long rand) { return Collections.emptyList(); }
        @Override public boolean isAmbientOcclusion() { return false; }
        @Override public boolean isGui3d() { return false; }
        @Override public boolean isBuiltInRenderer() { return false; }
        @Override public TextureAtlasSprite getParticleTexture() { return null; }
        @Override public ItemOverrideList getOverrides() { return ItemOverrideList.NONE; }
    }

    @Test
    public void missingAndOverrideRootsRequireForgeRegistration() throws Exception {
        ModelResourceLocation key = new ModelResourceLocation("test:bow", "inventory");
        BuiltInModel missing = new BuiltInModel(ItemCameraTransforms.DEFAULT, ItemOverrideList.NONE);
        BakedModelCodec.Builder builder = new BakedModelCodec.Builder(missing);
        ItemOverrideList rules = new ItemOverrideList(Arrays.asList(
                new ItemOverride(new net.minecraft.util.ResourceLocation("test:low"), Collections.emptyMap()),
                new ItemOverride(new net.minecraft.util.ResourceLocation("test:high"), Collections.emptyMap())));
        assertFalse(builder.tryAdd(key, missing));
        assertFalse(builder.tryAdd(key, new BuiltInModel(ItemCameraTransforms.DEFAULT, rules)));
        assertEquals(0, builder.staticModelCount());
        BakedModelCodec.SnapshotData data = builder.build("atlas", Collections.emptyList(), Collections.emptySet());
        data.overrideListPool.add(rules);
        BakedModelCodec.DecodedSnapshot decoded = BakedModelCodec.decode(BakedModelCodec.encode(data));
        ItemOverrideList result = decoded.overrideListPool[decoded.overrideListPool.length - 1];
        assertEquals("test:high", result.getOverrides().get(0).getLocation().toString());
        assertEquals("test:low", result.getOverrides().get(1).getLocation().toString());
    }

    @Test
    public void roundTripPureDataModelsAndRejectCustom() throws Exception {
        StubSprite stone = new StubSprite("minecraft:blocks/stone");
        StubSprite sword = new StubSprite("minecraft:items/iron_sword");
        Map<String, TextureAtlasSprite> sprites = new HashMap<>();
        sprites.put(stone.getIconName(), stone);
        sprites.put(sword.getIconName(), sword);

        int[] vd = new int[28];
        for (int i = 0; i < 28; i++) vd[i] = 0x1000 + i;
        BakedQuad q1 = new BakedQuad(vd, -1, EnumFacing.NORTH, stone, true, DefaultVertexFormats.ITEM);
        BakedQuad q2 = new BakedQuad(Arrays.copyOf(vd, 28), -1, EnumFacing.NORTH, stone, true, DefaultVertexFormats.ITEM);

        EnumMap<EnumFacing, List<BakedQuad>> faces = new EnumMap<>(EnumFacing.class);
        for (EnumFacing f : EnumFacing.values()) {
            faces.put(f, f == EnumFacing.NORTH ? Collections.singletonList(q1) : Collections.emptyList());
        }
        ItemCameraTransforms cam = new ItemCameraTransforms(
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                new ItemTransformVec3f(new Vector3f(30, 45, 0), new Vector3f(0, 0, 0), new Vector3f(0.625f, 0.625f, 0.625f)),
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT
        );
        SimpleBakedModel simple = new SimpleBakedModel(Collections.singletonList(q2), faces, true, true, stone, cam, ItemOverrideList.NONE);

        Matrix4f mat = new Matrix4f();
        mat.setIdentity();
        mat.m03 = 0.25f;
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> trsr = ImmutableMap.of(
                ItemCameraTransforms.TransformType.GUI, new TRSRTransformation(mat)
        );
        BakedItemModel itemModel = new BakedItemModel(ImmutableList.of(q1), sword, trsr, ItemOverrideList.NONE, false);
        BuiltInModel builtIn = new BuiltInModel(ItemCameraTransforms.DEFAULT, ItemOverrideList.NONE);
        IBakedModel missing = new CustomDynamicModel();

        BakedModelCodec.Builder builder = new BakedModelCodec.Builder(missing);
        ModelResourceLocation mrlBlock = new ModelResourceLocation("minecraft:stone", "normal");
        ModelResourceLocation mrlItem = new ModelResourceLocation("minecraft:iron_sword", "inventory");
        ModelResourceLocation mrlBuiltIn = new ModelResourceLocation("minecraft:chest", "inventory");
        ModelResourceLocation mrlCustom = new ModelResourceLocation("mod:dynamic", "normal");

        assertTrue(builder.tryAdd(mrlBlock, simple));
        assertTrue(builder.tryAdd(mrlItem, itemModel));
        assertTrue(builder.tryAdd(mrlBuiltIn, builtIn));
        assertFalse(builder.tryAdd(mrlCustom, new CustomDynamicModel()));

        BakedModelCodec.SnapshotData snap = builder.build(
                "atlas-hash-1",
                Arrays.asList(new ResourceLocation("minecraft:blocks/stone"), new ResourceLocation("minecraft:items/iron_sword")),
                Collections.singleton("minecraft:stone")
        );
        // q1 and q2 have identical vertex data & attributes -> deduplicated to 1 entry!
        assertEquals(1, snap.vertexDataPool.size());
        assertEquals(1, snap.quadPool.size());

        byte[] encoded = BakedModelCodec.encode(snap);
        BakedModelCodec.DecodedSnapshot decoded = BakedModelCodec.decode(encoded);

        assertEquals("atlas-hash-1", decoded.atlasLayoutHash);
        assertArrayEquals(new String[]{"minecraft:stone"}, decoded.staticBlockNames);
        assertEquals(3, decoded.mrlKeys.length);

        IBakedModel[] materialized = decoded.materialize(sprites::get, missing);
        IBakedModel mBlock = materialized[decoded.mrlNodeIds[0]];
        assertTrue(mBlock instanceof SimpleBakedModel);
        assertEquals(stone, mBlock.getParticleTexture());
        assertTrue(mBlock.isAmbientOcclusion());
        assertTrue(mBlock.isGui3d());
        assertArrayEquals(vd, mBlock.getQuads(null, EnumFacing.NORTH, 0L).get(0).getVertexData());
        assertSame(mBlock.getQuads(null, null, 0L).get(0), mBlock.getQuads(null, EnumFacing.NORTH, 0L).get(0));
        assertEquals(30f, mBlock.getItemCameraTransforms().gui.rotation.x, 1e-6f);

        IBakedModel mItem = materialized[decoded.mrlNodeIds[1]];
        assertTrue(mItem instanceof BakedItemModel);
        assertEquals(sword, mItem.getParticleTexture());
        assertEquals(1, mItem.getQuads(null, null, 0L).size());

        IBakedModel mBuiltIn = materialized[decoded.mrlNodeIds[2]];
        assertTrue(mBuiltIn instanceof BuiltInModel);
        assertTrue(mBuiltIn.isBuiltInRenderer());

        // PerspectiveMapWrapper test
        PerspectiveMapWrapper wrapped = new PerspectiveMapWrapper(simple, trsr);
        BakedModelCodec.Builder b2 = new BakedModelCodec.Builder(missing);
        assertTrue(b2.tryAdd(mrlBlock, wrapped));
        BakedModelCodec.DecodedSnapshot d2 = BakedModelCodec.decode(BakedModelCodec.encode(b2.build("h", Collections.emptyList(), Collections.emptySet())));
        IBakedModel[] mat2 = d2.materialize(sprites::get, missing);
        assertTrue(mat2[d2.mrlNodeIds[0]] instanceof PerspectiveMapWrapper);
    }

    @Test
    public void roundTripMultipartBakedModelIncludingDuplicatePredicates() throws Exception {
        final PropertyBool propA = PropertyBool.create("a");
        final PropertyBool propB = PropertyBool.create("b");
        java.lang.reflect.Field fUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        fUnsafe.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) fUnsafe.get(null);
        final ResourceLocation regName = new ResourceLocation("testmod", "test_fence");
        StubMultipartBlock testBlock = (StubMultipartBlock) unsafe.allocateInstance(StubMultipartBlock.class);
        java.lang.reflect.Field fDelegate = net.minecraftforge.registries.IForgeRegistryEntry.Impl.class.getDeclaredField("delegate");
        fDelegate.setAccessible(true);
        fDelegate.set(testBlock, new net.minecraftforge.registries.IRegistryDelegate<Block>() {
            @Override public Block get() { return testBlock; }
            @Override public ResourceLocation name() { return regName; }
            @Override public Class<Block> type() { return Block.class; }
        });
        testBlock.customState = new BlockStateContainer(testBlock, propA, propB);
        ImmutableList<IBlockState> states = testBlock.getBlockState().getValidStates();
        assertEquals(4, states.size());

        StubSprite sp = new StubSprite("minecraft:blocks/stone");
        Map<String, TextureAtlasSprite> sprites = Collections.singletonMap("minecraft:blocks/stone", sp);
        IBakedModel missing = new BuiltInModel(ItemCameraTransforms.DEFAULT, ItemOverrideList.NONE);

        SimpleBakedModel part1 = makeSimple(sp, 1);
        SimpleBakedModel part2 = makeSimple(sp, 2);
        SimpleBakedModel part3 = makeSimple(sp, 3);
        SimpleBakedModel part4 = makeSimple(sp, 4);

        MultipartBakedModel.Builder mb = new MultipartBakedModel.Builder();
        mb.putModel(s -> true, part1);
        mb.putModel(s -> true, part2); // second identical-condition selector must not collide
        mb.putModel(s -> s != null && s.getValue(propA), part3); // multi-state (2 of 4)
        mb.putModel(s -> s != null && s.getValue(propA) && s.getValue(propB), part4); // single-state (1 of 4)
        IBakedModel multipart = mb.makeMultipartModel();

        Map<IBakedModel, Block> owners = new IdentityHashMap<>();
        owners.put(multipart, testBlock);

        ModelResourceLocation mrl = new ModelResourceLocation("testmod:test_fence", "a=true,b=true");
        BakedModelCodec.Builder builder = new BakedModelCodec.Builder(missing, owners);
        assertTrue(builder.tryAdd(mrl, multipart));

        byte[] encoded = BakedModelCodec.encode(builder.build("h", Collections.emptyList(), Collections.singleton("testmod:test_fence")));
        BakedModelCodec.DecodedSnapshot decoded = BakedModelCodec.decode(encoded);
        IBakedModel[] mat = decoded.materialize(sprites::get, name -> "testmod:test_fence".equals(name) ? testBlock : null, missing);
        IBakedModel out = mat[decoded.mrlNodeIds[0]];
        assertTrue(out instanceof MultipartBakedModel);

        // Verify exact quad counts per state match the original multipart model
        for (IBlockState st : states) {
            List<BakedQuad> expected = multipart.getQuads(st, null, 0L);
            List<BakedQuad> actual = out.getQuads(st, null, 0L);
            assertEquals("Quad count mismatch for " + st, expected.size(), actual.size());
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i).getTintIndex(), actual.get(i).getTintIndex());
            }
        }
    }

    private static SimpleBakedModel makeSimple(TextureAtlasSprite sp, int tint) {
        int[] vd = new int[28];
        vd[0] = tint;
        BakedQuad q = new BakedQuad(vd, tint, EnumFacing.UP, sp, true, DefaultVertexFormats.ITEM);
        Map<EnumFacing, List<BakedQuad>> faces = new EnumMap<>(EnumFacing.class);
        for (EnumFacing f : EnumFacing.values()) {
            faces.put(f, Collections.emptyList());
        }
        return new SimpleBakedModel(Collections.singletonList(q), faces, true, true, sp, ItemCameraTransforms.DEFAULT, ItemOverrideList.NONE);
    }

    private static final class StubMultipartBlock extends Block {
        BlockStateContainer customState;

        StubMultipartBlock() {
            super(Material.ROCK);
        }

        @Override
        public BlockStateContainer getBlockState() {
            return customState;
        }
    }
}
