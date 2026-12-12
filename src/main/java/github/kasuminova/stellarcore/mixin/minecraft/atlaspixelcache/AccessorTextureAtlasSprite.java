package github.kasuminova.stellarcore.mixin.minecraft.atlaspixelcache;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(TextureAtlasSprite.class)
public interface AccessorTextureAtlasSprite {
    @Accessor("rotated")
    boolean stellar_core$isRotated();

    @Accessor("animationMetadata")
    AnimationMetadataSection stellar_core$getAnimationMetadata();

    @Accessor("animationMetadata")
    void stellar_core$setAnimationMetadata(AnimationMetadataSection metadata);
}
