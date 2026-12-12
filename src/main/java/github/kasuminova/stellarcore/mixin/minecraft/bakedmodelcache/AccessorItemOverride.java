package github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache;

import net.minecraft.client.renderer.block.model.ItemOverride;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(ItemOverride.class)
public interface AccessorItemOverride {
    @Accessor("mapResourceValues")
    Map<ResourceLocation, Float> stellar_core$getMapResourceValues();
}
