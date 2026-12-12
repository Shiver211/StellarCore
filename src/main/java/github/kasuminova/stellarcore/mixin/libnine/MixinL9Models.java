package github.kasuminova.stellarcore.mixin.libnine;

import com.google.gson.JsonObject;
import github.kasuminova.stellarcore.client.model.ModelStartupCache;
import github.kasuminova.stellarcore.client.resource.ResourceExistingCache;
import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.mixin.util.StellarCoreResourcePack;
import github.kasuminova.stellarcore.shaded.org.jctools.maps.NonBlockingHashMap;
import io.github.phantamanta44.libnine.client.model.L9Models;
import io.github.phantamanta44.libnine.util.helper.ResourceUtils;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

@Mixin(value = L9Models.class, remap = false)
public class MixinL9Models implements StellarCoreResourcePack {

    // 保留 1.5.22 的实例注册路径，资源重载时仍会清理类型缓存。
    @Unique
    private static final L9Models stellar_core$INSTANCE = new L9Models();

    @Unique
    private static final Object stellar_core$NO_MODEL_TYPE = new Object();

    @Unique
    private static volatile Map<ResourceLocation, Object> stellar_core$validTypeCache = null;

    @SuppressWarnings("RedundantCast")
    @Inject(method = "<init>", at = @At("RETURN"))
    private void injectInit(final CallbackInfo ci) {
        if (!StellarCoreConfig.PERFORMANCE.vanilla.resourceExistStateCache) {
            return;
        }
        ResourceExistingCache.addResourcePack((StellarCoreResourcePack) (Object) this);
    }

    @Inject(method = "isOfType", at = @At("HEAD"), cancellable = true)
    private static void injectIsOfType(final ResourceLocation resource, final String type, final CallbackInfoReturnable<Boolean> cir) {
        if (!StellarCoreConfig.PERFORMANCE.vanilla.resourceExistStateCache) {
            return;
        }
        if (!StellarCoreConfig.PERFORMANCE.libNine.l9ModelsIsOfTypeCache) {
            return;
        }

        // 保留原版的实际识别行为：资源包也可以提供来自其他命名空间的 LibNine 模型。
        final Object modelType = stellar_core$getValidTypeCache().computeIfAbsent(
                resource, MixinL9Models::stellar_core$readModelType);
        cir.setReturnValue(modelType != stellar_core$NO_MODEL_TYPE && modelType.equals(type));
    }

    @Unique
    private static Object stellar_core$readModelType(final ResourceLocation resource) {
        // LibNine 传来的是完整的 models/...json 路径。
        final ModelStartupCache.Rejections rejections = ModelStartupCache.activeForClient(ModelStartupCache.Kind.LIB_NINE);
        if (rejections != null && rejections.tryReject(resource)) return stellar_core$NO_MODEL_TYPE;
        try {
            final JsonObject model = ResourceUtils.getAsJson(resource).getAsJsonObject();
            if (model.has("9s")) return model.get("9s").getAsString();
            if (rejections != null) rejections.record(resource);
        } catch (Exception ignored) {
            // 维持原有内存缓存行为，但不把缺文件或读取失败写入磁盘。
        }
        return stellar_core$NO_MODEL_TYPE;
    }

    @Override
    public void stellar_core$onReload() {
        stellar_core$getValidTypeCache().clear();
    }

    @Override
    public void stellar_core$disableCache() {
        stellar_core$getValidTypeCache().clear();
    }

    @Override
    public void stellar_core$enableCache() {
        stellar_core$getValidTypeCache().clear();
    }

    @Override
    public boolean stellar_core$isPersistent() {
        return true;
    }

    @Unique
    private static Map<ResourceLocation, Object> stellar_core$getValidTypeCache() {
        if (stellar_core$validTypeCache == null) {
            synchronized (L9Models.class) {
                if (stellar_core$validTypeCache == null) {
                    stellar_core$validTypeCache = new NonBlockingHashMap<>();
                }
            }
        }
        return stellar_core$validTypeCache;
    }

}
