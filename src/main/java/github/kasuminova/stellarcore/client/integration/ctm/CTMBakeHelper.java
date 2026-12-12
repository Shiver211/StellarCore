package github.kasuminova.stellarcore.client.integration.ctm;

import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelBlock;
import net.minecraft.client.renderer.block.model.SimpleBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.model.IModel;
import team.chisel.ctm.api.texture.ICTMTexture;
import team.chisel.ctm.api.util.TextureInfo;
import team.chisel.ctm.client.model.ModelCTM;
import team.chisel.ctm.client.texture.IMetadataSectionCTM;
import team.chisel.ctm.client.texture.render.TextureNormal;
import team.chisel.ctm.client.texture.type.TextureTypeNormal;
import team.chisel.ctm.client.util.ResourceUtil;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.*;
import java.util.function.Function;

/**
 * 为 MixinTextureMetadataHandler 提供无内部类依赖的去重键与快速元数据构建工具。
 */
public final class CTMBakeHelper {

    private static volatile Field ctmTexturesField;
    private static volatile Field ctmLayersField;
    private static volatile Field ctmSpriteOverridesField;
    private static volatile Field ctmTextureOverridesField;
    private static volatile boolean ctmFieldsResolved;

    private CTMBakeHelper() {}

    @SuppressWarnings("unchecked")
    public static ModelCTM tryBuildFastModelCtm(
            IModel rootModel,
            IBakedModel existingBaked,
            TextureMap textureMap,
            Function<ResourceLocation, TextureAtlasSprite> spriteGetter,
            Class<?> vanillaModelWrapperClass,
            Field modelWrapperModel,
            Class<?> multipartModelClass,
            Field multipartPartModels
    ) {
        if (!ensureCtmFields()) {
            return null;
        }
        try {
            Set<TextureAtlasSprite> sprites = new LinkedHashSet<>();
            for (ResourceLocation rl : rootModel.getTextures()) {
                if (rl != null) {
                    sprites.add(textureMap.getAtlasSprite(rl.toString()));
                }
            }
            if (vanillaModelWrapperClass != null && modelWrapperModel != null && vanillaModelWrapperClass.isAssignableFrom(rootModel.getClass())) {
                ModelBlock mb = (ModelBlock) modelWrapperModel.get(rootModel);
                while (mb != null) {
                    for (String texStr : mb.textures.values()) {
                        if (texStr != null && !texStr.startsWith("#")) {
                            sprites.add(textureMap.getAtlasSprite(new ResourceLocation(texStr).toString()));
                        }
                    }
                    mb = mb.parent;
                }
            }
            if (multipartModelClass != null && multipartPartModels != null && multipartModelClass.isAssignableFrom(rootModel.getClass())) {
                Map<?, IModel> partModels = (Map<?, IModel>) multipartPartModels.get(rootModel);
                if (partModels != null) {
                    for (IModel part : partModels.values()) {
                        for (ResourceLocation rl : part.getTextures()) {
                            if (rl != null) {
                                sprites.add(textureMap.getAtlasSprite(rl.toString()));
                            }
                        }
                    }
                }
            }
            if (existingBaked != null) {
                TextureAtlasSprite particle = existingBaked.getParticleTexture();
                if (particle != null) {
                    sprites.add(particle);
                }
                if (existingBaked instanceof SimpleBakedModel) {
                    collectQuadSprites(existingBaked.getQuads(null, null, 0L), sprites);
                    for (EnumFacing face : EnumFacing.VALUES) {
                        collectQuadSprites(existingBaked.getQuads(null, face, 0L), sprites);
                    }
                }
            }
            if (sprites.isEmpty()) {
                return null;
            }

            ModelCTM ctm = new ModelCTM(null, rootModel, Int2ObjectMaps.emptyMap());
            Map<String, ICTMTexture<?>> texMap = (Map<String, ICTMTexture<?>>) ctmTexturesField.get(ctm);
            byte layers = 0;
            for (TextureAtlasSprite sprite : sprites) {
                if (sprite == null) {
                    continue;
                }
                String iconName = sprite.getIconName();
                if (texMap.containsKey(iconName)) {
                    continue;
                }
                IMetadataSectionCTM meta = null;
                try {
                    meta = ResourceUtil.getMetadata(sprite);
                } catch (IOException ignored) {
                }
                ICTMTexture<?> ctmTex;
                if (meta == null) {
                    ctmTex = new TextureNormal(
                            TextureTypeNormal.INSTANCE,
                            new TextureInfo(new TextureAtlasSprite[]{sprite}, Optional.empty(), null)
                    );
                } else {
                    ctmTex = meta.makeTexture(sprite, spriteGetter);
                }
                BlockRenderLayer layer = ctmTex.getLayer();
                layers |= (byte) (1 << (layer == null ? 7 : layer.ordinal()));
                texMap.put(iconName, ctmTex);
            }
            ctmLayersField.setByte(ctm, layers);
            ctmSpriteOverridesField.set(ctm, Int2ObjectMaps.emptyMap());
            ctmTextureOverridesField.set(ctm, Collections.emptyMap());
            return ctm;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void collectQuadSprites(List<BakedQuad> quads, Set<TextureAtlasSprite> out) {
        if (quads == null) return;
        for (int i = 0; i < quads.size(); i++) {
            BakedQuad q = quads.get(i);
            if (q != null && q.getSprite() != null) {
                out.add(q.getSprite());
            }
        }
    }

    private static boolean ensureCtmFields() {
        if (!ctmFieldsResolved) {
            try {
                Field fTex = ModelCTM.class.getDeclaredField("textures");
                Field fLayers = ModelCTM.class.getDeclaredField("layers");
                Field fSpr = ModelCTM.class.getDeclaredField("spriteOverrides");
                Field fTexOv = ModelCTM.class.getDeclaredField("textureOverrides");
                fTex.setAccessible(true);
                fLayers.setAccessible(true);
                fSpr.setAccessible(true);
                fTexOv.setAccessible(true);
                ctmTexturesField = fTex;
                ctmLayersField = fLayers;
                ctmSpriteOverridesField = fSpr;
                ctmTextureOverridesField = fTexOv;
            } catch (Throwable ignored) {
                ctmTexturesField = null;
            } finally {
                ctmFieldsResolved = true;
            }
        }
        return ctmTexturesField != null;
    }

    public static final class IdentityKey<T> {
        final T ref;
        final int hash;

        public IdentityKey(T ref) {
            this.ref = ref;
            this.hash = System.identityHashCode(ref);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof IdentityKey && ((IdentityKey<?>) o).ref == this.ref;
        }
    }

    public static final class PairIdentityKey {
        final Object a;
        final Object b;
        final int hash;

        public PairIdentityKey(Object a, Object b) {
            this.a = a;
            this.b = b;
            this.hash = 31 * System.identityHashCode(a) + System.identityHashCode(b);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof PairIdentityKey)) return false;
            PairIdentityKey other = (PairIdentityKey) o;
            return other.a == this.a && other.b == this.b;
        }
    }
}
