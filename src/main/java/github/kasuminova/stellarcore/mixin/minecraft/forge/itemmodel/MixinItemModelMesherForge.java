package github.kasuminova.stellarcore.mixin.minecraft.forge.itemmodel;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraftforge.client.ItemModelMesherForge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = ItemModelMesherForge.class, priority = 1100)
public abstract class MixinItemModelMesherForge {

    // 在 VintageFix 的 priority 1000 重写之后应用，保留其延迟查询逻辑。
    // 它的 rebuildCache 不创建哈希表，所以允许该目标没有匹配点。
    @Redirect(
        method = {"register", "rebuildCache"},
        at = @At(value = "NEW", target = "()Lit/unimi/dsi/fastutil/ints/Int2ObjectOpenHashMap;", remap = false),
        require = 0
    )
    private <V> Int2ObjectOpenHashMap<V> stellar_core$createMetadataMap() {
        return new Int2ObjectOpenHashMap<>(1);
    }
}
