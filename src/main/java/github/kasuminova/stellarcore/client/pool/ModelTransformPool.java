package github.kasuminova.stellarcore.client.pool;

import com.google.common.collect.ImmutableMap;
import github.kasuminova.stellarcore.common.util.StellarLog;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemTransformVec3f;
import net.minecraftforge.common.model.TRSRTransformation;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * 轻量无锁读快速路径的模型变换去重池。
 * 在模型加载期间去重 PerspectiveMapWrapper 的 TRSR 变换表和 SimpleBakedModel 的 ItemCameraTransforms，
 * 加载完成后随 {@link QuadPoolLifecycle} 清空并冻结，避免运行期重新占用内存。
 */
public final class ModelTransformPool {

    public static final ModelTransformPool INSTANCE = new ModelTransformPool(QuadPoolLifecycle::isFrozen);

    private final BooleanSupplier frozenCheck;
    private final ConcurrentHashMap<ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>, ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation>> transformMaps =
            new ConcurrentHashMap<>(512);
    private final ConcurrentHashMap<TRSRTransformation, TRSRTransformation> trsrPool =
            new ConcurrentHashMap<>(512);
    private final ConcurrentHashMap<CameraTransformsKey, ItemCameraTransforms> cameraTransforms =
            new ConcurrentHashMap<>(512);

    private final AtomicLong transformMapProcessed = new AtomicLong();
    private final AtomicLong cameraTransformsProcessed = new AtomicLong();

    ModelTransformPool(final BooleanSupplier frozenCheck) {
        this.frozenCheck = frozenCheck;
    }

    public static ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> canonicalizeTransforms(
            final ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> transforms
    ) {
        return INSTANCE.canonicalizeTransformsInternal(transforms);
    }

    public static ItemCameraTransforms canonicalizeCameraTransforms(final ItemCameraTransforms transforms) {
        return INSTANCE.canonicalizeCameraTransformsInternal(transforms);
    }

    public static void clear() {
        INSTANCE.clearInternal();
    }

    ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> canonicalizeTransformsInternal(
            final ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> transforms
    ) {
        if (transforms == null) {
            return null;
        }
        if (transforms.isEmpty()) {
            return ImmutableMap.of();
        }
        if (frozenCheck.getAsBoolean()) {
            return transforms;
        }
        transformMapProcessed.incrementAndGet();

        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> existing = transformMaps.get(transforms);
        if (existing != null) {
            return existing;
        }

        // 仅在未命中时（整个启动期通常仅数百次）对内部 TRSRTransformation 去重，让不同 Map 也能共享同一矩阵对象。
        boolean changed = false;
        ImmutableMap.Builder<ItemCameraTransforms.TransformType, TRSRTransformation> builder = null;
        for (Map.Entry<ItemCameraTransforms.TransformType, TRSRTransformation> entry : transforms.entrySet()) {
            TRSRTransformation value = entry.getValue();
            TRSRTransformation canonicalValue = canonicalizeTrsr(value);
            if (!changed && canonicalValue != value) {
                changed = true;
                builder = ImmutableMap.builder();
                for (Map.Entry<ItemCameraTransforms.TransformType, TRSRTransformation> prev : transforms.entrySet()) {
                    if (prev.getKey() == entry.getKey()) {
                        break;
                    }
                    builder.put(prev.getKey(), prev.getValue());
                }
            }
            if (changed) {
                builder.put(entry.getKey(), canonicalValue);
            }
        }

        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> candidate =
                changed ? builder.build() : transforms;
        ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> raced =
                transformMaps.putIfAbsent(candidate, candidate);
        return raced != null ? raced : candidate;
    }

    private TRSRTransformation canonicalizeTrsr(final TRSRTransformation trsr) {
        if (trsr == null) {
            return null;
        }
        if (trsr.isIdentity()) {
            return TRSRTransformation.identity();
        }
        TRSRTransformation existing = trsrPool.get(trsr);
        if (existing != null) {
            return existing;
        }
        TRSRTransformation raced = trsrPool.putIfAbsent(trsr, trsr);
        return raced != null ? raced : trsr;
    }

    ItemCameraTransforms canonicalizeCameraTransformsInternal(final ItemCameraTransforms transforms) {
        if (transforms == null || transforms == ItemCameraTransforms.DEFAULT) {
            return transforms;
        }
        if (transforms.getClass() != ItemCameraTransforms.class) {
            return transforms;
        }
        if (isAllDefault(transforms)) {
            return ItemCameraTransforms.DEFAULT;
        }
        if (frozenCheck.getAsBoolean()) {
            return transforms;
        }
        cameraTransformsProcessed.incrementAndGet();

        CameraTransformsKey key = new CameraTransformsKey(transforms);
        ItemCameraTransforms existing = cameraTransforms.get(key);
        if (existing != null) {
            return existing;
        }
        ItemCameraTransforms raced = cameraTransforms.putIfAbsent(key, transforms);
        return raced != null ? raced : transforms;
    }

    void clearInternal() {
        long mapProcessed = transformMapProcessed.getAndSet(0);
        long ictProcessed = cameraTransformsProcessed.getAndSet(0);
        int mapUnique = transformMaps.size();
        int trsrUnique = trsrPool.size();
        int ictUnique = cameraTransforms.size();

        transformMaps.clear();
        trsrPool.clear();
        cameraTransforms.clear();

        if (mapProcessed > 0 || ictProcessed > 0) {
            StellarLog.LOG.info(
                    "[StellarCore-ModelTransformPool] TransformMaps: {} processed ({} unique, {} trsr); ItemCameraTransforms: {} processed ({} unique). Pool cleared.",
                    mapProcessed, mapUnique, trsrUnique, ictProcessed, ictUnique
            );
        }
    }

    int getTransformMapUniqueCount() {
        return transformMaps.size();
    }

    int getTrsrUniqueCount() {
        return trsrPool.size();
    }

    int getCameraTransformsUniqueCount() {
        return cameraTransforms.size();
    }

    private static boolean isAllDefault(final ItemCameraTransforms t) {
        final ItemTransformVec3f def = ItemTransformVec3f.DEFAULT;
        return t.thirdperson_left == def
                && t.thirdperson_right == def
                && t.firstperson_left == def
                && t.firstperson_right == def
                && t.head == def
                && t.gui == def
                && t.ground == def
                && t.fixed == def;
    }

    /**
     * ItemTransformVec3f 内部的 Vector3f 可变，按数值跨模型合并会导致修改互相污染。
     * 因此仅合并 8 个 ItemTransformVec3f 字段引用本就完全相同的包装实例（如父模型继承或拷贝构造），
     * 既不引入新的可变对象别名，也自然保持 == ItemTransformVec3f.DEFAULT 语义。
     */
    private static final class CameraTransformsKey {
        private final ItemCameraTransforms value;
        private final int hash;

        private CameraTransformsKey(final ItemCameraTransforms value) {
            this.value = value;
            this.hash = computeHash(value);
        }

        private static int computeHash(final ItemCameraTransforms t) {
            int h = 1;
            h = 31 * h + System.identityHashCode(t.thirdperson_left);
            h = 31 * h + System.identityHashCode(t.thirdperson_right);
            h = 31 * h + System.identityHashCode(t.firstperson_left);
            h = 31 * h + System.identityHashCode(t.firstperson_right);
            h = 31 * h + System.identityHashCode(t.head);
            h = 31 * h + System.identityHashCode(t.gui);
            h = 31 * h + System.identityHashCode(t.ground);
            h = 31 * h + System.identityHashCode(t.fixed);
            return h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof CameraTransformsKey)) {
                return false;
            }
            CameraTransformsKey other = (CameraTransformsKey) obj;
            if (this.hash != other.hash) {
                return false;
            }
            ItemCameraTransforms a = this.value;
            ItemCameraTransforms b = other.value;
            return a.thirdperson_left == b.thirdperson_left
                    && a.thirdperson_right == b.thirdperson_right
                    && a.firstperson_left == b.firstperson_left
                    && a.firstperson_right == b.firstperson_right
                    && a.head == b.head
                    && a.gui == b.gui
                    && a.ground == b.ground
                    && a.fixed == b.fixed;
        }
    }
}
