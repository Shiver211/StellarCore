package github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache;

import net.minecraft.client.renderer.block.model.WeightedBakedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(WeightedBakedModel.class)
public interface AccessorWeightedBakedModel {
    @Accessor("models")
    List<?> stellar_core$getModels();
}
