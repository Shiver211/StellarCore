package github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache;

import com.google.common.base.Predicate;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.MultipartBakedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(MultipartBakedModel.class)
public interface AccessorMultipartBakedModel {

    @Accessor("selectors")
    Map<Predicate<IBlockState>, IBakedModel> stellar_core$getSelectors();
}
