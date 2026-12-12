package github.kasuminova.stellarcore.mixin.ctm;

import com.google.common.cache.LoadingCache;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import github.kasuminova.stellarcore.client.model.ModelStartupCache;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import team.chisel.ctm.client.model.parsing.ModelLoaderCTM;

@Mixin(value = ModelLoaderCTM.class, remap = false)
public abstract class MixinCtmModelDiskCache {
    @Shadow private IResourceManager manager;

    @WrapOperation(method = "accepts", at = @At(value = "INVOKE",
            target = "Lcom/google/common/cache/LoadingCache;getUnchecked(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object stellar_core$lookup(LoadingCache<?, ?> cache, Object key, Operation<Object> original) {
        ModelStartupCache.Rejections rejections = ModelStartupCache.active(ModelStartupCache.Kind.CTM, manager);
        if (rejections == null || cache.asMap().containsKey(key)) return original.call(cache, key);

        ResourceLocation file = ModelStartupCache.modelFile((ResourceLocation) key);
        // 只短路 accepts() 的判定；不把占位结果放进 CTM 自己的 JSON 缓存。
        if (rejections.tryReject(file)) return JsonNull.INSTANCE;

        Object json = original.call(cache, key);
        if (json instanceof JsonElement && ((JsonElement) json).isJsonObject()
                && !((JsonElement) json).getAsJsonObject().has("ctm_version")) {
            rejections.record(file);
        }
        return json;
    }
}
