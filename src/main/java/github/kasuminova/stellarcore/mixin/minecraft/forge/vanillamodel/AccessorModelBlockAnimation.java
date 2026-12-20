package github.kasuminova.stellarcore.mixin.minecraft.forge.vanillamodel;

import com.google.common.collect.ImmutableMap;
import net.minecraftforge.client.model.animation.ModelBlockAnimation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ModelBlockAnimation.class, remap = false)
public interface AccessorModelBlockAnimation {

    @Accessor("joints")
    ImmutableMap<String, ImmutableMap<String, float[]>> stellar_core$getJoints();
}
