package github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemOverrideList;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraftforge.client.model.BakedItemModel;
import net.minecraftforge.common.model.TRSRTransformation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = BakedItemModel.class, remap = false)
public interface AccessorBakedItemModel {
    @Accessor("quads")
    ImmutableList<BakedQuad> stellar_core$getQuads();

    @Accessor("particle")
    TextureAtlasSprite stellar_core$getParticle();

    @Accessor("transforms")
    ImmutableMap<ItemCameraTransforms.TransformType, TRSRTransformation> stellar_core$getTransforms();

    @Accessor("overrides")
    ItemOverrideList stellar_core$getOverrides();

    @Accessor("guiModel")
    IBakedModel stellar_core$getGuiModel();
}
