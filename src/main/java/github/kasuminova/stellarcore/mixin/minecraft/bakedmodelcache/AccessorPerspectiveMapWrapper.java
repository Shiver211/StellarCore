package github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache;

import com.google.common.collect.ImmutableMap;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraftforge.client.model.PerspectiveMapWrapper;
import net.minecraftforge.common.model.TRSRTransformation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = PerspectiveMapWrapper.class, remap = false)
public interface AccessorPerspectiveMapWrapper {
    @Accessor("parent")
    IBakedModel stellar_core$getParent();

    @Accessor("transforms")
    ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> stellar_core$getTransforms();
}
