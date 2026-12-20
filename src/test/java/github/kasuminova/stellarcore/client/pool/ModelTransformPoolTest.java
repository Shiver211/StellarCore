package github.kasuminova.stellarcore.client.pool;

import com.google.common.collect.ImmutableMap;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemTransformVec3f;
import net.minecraftforge.common.model.TRSRTransformation;
import org.junit.Test;
import org.lwjgl.util.vector.Vector3f;

import javax.vecmath.Matrix4f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

@SuppressWarnings("deprecation")
public class ModelTransformPoolTest {

    @Test
    public void deduplicatesTransformMapsAndSharedTrsrEntries() {
        AtomicBoolean frozen = new AtomicBoolean(false);
        ModelTransformPool pool = new ModelTransformPool(frozen::get);

        assertSame(ImmutableMap.of(), pool.canonicalizeTransformsInternal(ImmutableMap.of()));
        assertNull(pool.canonicalizeTransformsInternal(null));

        TRSRTransformation gui1 = new TRSRTransformation(translationMatrix(1.0F, 2.0F, 3.0F));
        TRSRTransformation gui2 = new TRSRTransformation(translationMatrix(1.0F, 2.0F, 3.0F));
        TRSRTransformation ground1 = new TRSRTransformation(translationMatrix(0.0F, 0.5F, 0.0F));
        TRSRTransformation ground2 = new TRSRTransformation(translationMatrix(0.0F, 0.5F, 0.0F));
        TRSRTransformation identityCopy = new TRSRTransformation(identityMatrix());

        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> mapA = ImmutableMap.of(
                ItemCameraTransforms.TransformType.GUI, gui1,
                ItemCameraTransforms.TransformType.GROUND, ground1
        );
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> mapB = ImmutableMap.of(
                ItemCameraTransforms.TransformType.GUI, gui2,
                ItemCameraTransforms.TransformType.GROUND, ground2
        );

        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> canonA = pool.canonicalizeTransformsInternal(mapA);
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> canonB = pool.canonicalizeTransformsInternal(mapB);
        assertSame(canonA, canonB);
        assertEquals(1, pool.getTransformMapUniqueCount());
        assertEquals(2, pool.getTrsrUniqueCount());

        // 不同 Map 若包含相等的 TRSRTransformation，也应共享同一个 TRSR 实例；单位阵归一为 TRSRTransformation.identity()。
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> mapC = ImmutableMap.of(
                ItemCameraTransforms.TransformType.GUI, new TRSRTransformation(translationMatrix(1.0F, 2.0F, 3.0F)),
                ItemCameraTransforms.TransformType.FIXED, identityCopy
        );
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> canonC = pool.canonicalizeTransformsInternal(mapC);
        assertSame(canonA.get(ItemCameraTransforms.TransformType.GUI), canonC.get(ItemCameraTransforms.TransformType.GUI));
        assertSame(TRSRTransformation.identity(), canonC.get(ItemCameraTransforms.TransformType.FIXED));
        assertEquals(2, pool.getTransformMapUniqueCount());
        assertEquals(2, pool.getTrsrUniqueCount());

        // 冻结并清理后不再回填池。
        frozen.set(true);
        pool.clearInternal();
        assertEquals(0, pool.getTransformMapUniqueCount());
        assertEquals(0, pool.getTrsrUniqueCount());

        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> runtimeMap = ImmutableMap.of(
                ItemCameraTransforms.TransformType.HEAD, new TRSRTransformation(translationMatrix(4.0F, 5.0F, 6.0F))
        );
        assertSame(runtimeMap, pool.canonicalizeTransformsInternal(runtimeMap));
        assertEquals(0, pool.getTransformMapUniqueCount());
    }

    @Test
    public void deduplicatesCameraTransformsWhilePreservingDefaultIdentityAndSubclasses() {
        AtomicBoolean frozen = new AtomicBoolean(false);
        ModelTransformPool pool = new ModelTransformPool(frozen::get);

        assertSame(ItemCameraTransforms.DEFAULT, pool.canonicalizeCameraTransformsInternal(ItemCameraTransforms.DEFAULT));
        assertNull(pool.canonicalizeCameraTransformsInternal(null));

        // 拷贝出来的全 DEFAULT 实例应直接归约到 ItemCameraTransforms.DEFAULT 且不入池。
        ItemCameraTransforms defaultCopy = new ItemCameraTransforms(ItemCameraTransforms.DEFAULT);
        assertSame(ItemCameraTransforms.DEFAULT, pool.canonicalizeCameraTransformsInternal(defaultCopy));
        assertEquals(0, pool.getCameraTransformsUniqueCount());

        // 值相同但非 DEFAULT 引用的 ItemTransformVec3f 必须保留 hasTransform() == true 语义，不能合并成 DEFAULT。
        ItemTransformVec3f nonDefaultZero = new ItemTransformVec3f(
                new Vector3f(0.0F, 0.0F, 0.0F),
                new Vector3f(0.0F, 0.0F, 0.0F),
                new Vector3f(1.0F, 1.0F, 1.0F)
        );
        ItemCameraTransforms withExplicitZero = new ItemCameraTransforms(
                nonDefaultZero,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT
        );
        ItemCameraTransforms canonExplicitZero = pool.canonicalizeCameraTransformsInternal(withExplicitZero);
        assertNotSame(ItemCameraTransforms.DEFAULT, canonExplicitZero);
        assertTrue(canonExplicitZero.hasCustomTransform(ItemCameraTransforms.TransformType.THIRD_PERSON_LEFT_HAND));

        // 内部引用本就相同的两个 ItemCameraTransforms（如继承或拷贝构造）应安全合并到同一实例。
        ItemTransformVec3f sharedThirdPerson = new ItemTransformVec3f(
                new Vector3f(30.0F, 45.0F, 0.0F), new Vector3f(0.0F, 0.25F, 0.0F), new Vector3f(0.5F, 0.5F, 0.5F)
        );
        ItemTransformVec3f sharedGui = new ItemTransformVec3f(
                new Vector3f(30.0F, 225.0F, 0.0F), new Vector3f(0.0F, 0.0F, 0.0F), new Vector3f(0.625F, 0.625F, 0.625F)
        );
        ItemCameraTransforms shared1 = new ItemCameraTransforms(
                sharedThirdPerson,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                sharedGui,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT
        );
        ItemCameraTransforms shared2 = new ItemCameraTransforms(shared1);
        assertSame(shared1, pool.canonicalizeCameraTransformsInternal(shared1));
        assertSame(shared1, pool.canonicalizeCameraTransformsInternal(shared2));

        // 独立创建的可变 ItemTransformVec3f 即使数值完全一致也不能跨模型合并，防止修改一方污染另一方。
        ItemCameraTransforms modelA = new ItemCameraTransforms(
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                new ItemTransformVec3f(new Vector3f(0.0F, 0.0F, 0.0F), new Vector3f(0.0F, 0.0F, 0.0F), new Vector3f(1.0F, 2.0F, 1.0F)),
                ItemTransformVec3f.DEFAULT
        );
        ItemCameraTransforms modelB = new ItemCameraTransforms(
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                ItemTransformVec3f.DEFAULT,
                new ItemTransformVec3f(new Vector3f(0.0F, 0.0F, 0.0F), new Vector3f(0.0F, 0.0F, 0.0F), new Vector3f(1.0F, 2.0F, 1.0F)),
                ItemTransformVec3f.DEFAULT
        );
        ItemCameraTransforms canonA = pool.canonicalizeCameraTransformsInternal(modelA);
        ItemCameraTransforms canonB = pool.canonicalizeCameraTransformsInternal(modelB);
        assertNotSame(canonA, canonB);
        canonA.ground.scale.y = 3.0F;
        assertEquals(2.0F, canonB.ground.scale.y, 0.0F);

        // 子类不做替换。
        ItemCameraTransforms subclass = new ItemCameraTransforms(shared1) {};
        assertSame(subclass, pool.canonicalizeCameraTransformsInternal(subclass));

        // 含 null 字段不抛 NPE。
        ItemCameraTransforms withNull = new ItemCameraTransforms(null, null, null, null, null, null, null, null);
        assertSame(withNull, pool.canonicalizeCameraTransformsInternal(withNull));
    }

    @Test
    public void concurrentCanonicalizationReturnsSingleInstance() throws Exception {
        ModelTransformPool pool = new ModelTransformPool(() -> false);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>>> tasks = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                tasks.add(() -> pool.canonicalizeTransformsInternal(ImmutableMap.of(
                        ItemCameraTransforms.TransformType.GUI,
                        new TRSRTransformation(translationMatrix(1.5F, -0.5F, 2.0F))
                )));
            }
            List<Future<ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>>> results = executor.invokeAll(tasks);
            ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> first = results.get(0).get();
            for (Future<ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>> future : results) {
                assertSame(first, future.get());
            }
            assertEquals(1, pool.getTransformMapUniqueCount());
        } finally {
            executor.shutdownNow();
        }
    }

    private static Matrix4f identityMatrix() {
        Matrix4f m = new Matrix4f();
        m.setIdentity();
        return m;
    }

    private static Matrix4f translationMatrix(final float x, final float y, final float z) {
        Matrix4f m = new Matrix4f();
        m.setIdentity();
        m.m03 = x;
        m.m13 = y;
        m.m23 = z;
        return m;
    }
}
