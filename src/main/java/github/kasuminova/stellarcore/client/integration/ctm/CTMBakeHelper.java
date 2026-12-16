package github.kasuminova.stellarcore.client.integration.ctm;

import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.model.IModel;
import team.chisel.ctm.api.model.IModelCTM;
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
 * <p>
 * 仅当 {@link CTMModelTextureCollector} 确认模型树全部由受支持的静态模型类型组成时
 * 才跳过重烘焙；其余自定义 {@link IModel} 统一返回 {@code null} 回退到原版 CTM {@code wrap()}。
 */
public final class CTMBakeHelper {

    private CTMBakeHelper() {}

    private static final class CtmFields {
        static final Field TEXTURES;
        static final Field LAYERS;
        static final Field SPRITE_OVERRIDES;
        static final Field TEXTURE_OVERRIDES;
        static final boolean AVAILABLE;

        static {
            Field fTex = null;
            Field fLayers = null;
            Field fSpr = null;
            Field fTexOv = null;
            boolean ok = false;
            try {
                fTex = ModelCTM.class.getDeclaredField("textures");
                fLayers = ModelCTM.class.getDeclaredField("layers");
                fSpr = ModelCTM.class.getDeclaredField("spriteOverrides");
                fTexOv = ModelCTM.class.getDeclaredField("textureOverrides");
                fTex.setAccessible(true);
                fLayers.setAccessible(true);
                fSpr.setAccessible(true);
                fTexOv.setAccessible(true);
                ok = true;
            } catch (Throwable ignored) {
            }
            TEXTURES = fTex;
            LAYERS = fLayers;
            SPRITE_OVERRIDES = fSpr;
            TEXTURE_OVERRIDES = fTexOv;
            AVAILABLE = ok;
        }
    }

    @SuppressWarnings("unchecked")
    public static ModelCTM tryBuildFastModelCtm(
            IModel rootModel,
            Function<ResourceLocation, TextureAtlasSprite> spriteGetter,
            Class<?> vanillaModelWrapperClass,
            Field modelWrapperModel,
            Class<?> multipartModelClass,
            Field multipartPartModels
    ) {
        if (!CtmFields.AVAILABLE || rootModel == null || spriteGetter == null) {
            return null;
        }
        try {
            Set<ResourceLocation> textureLocations = new LinkedHashSet<>();
            boolean exact = CTMModelTextureCollector.collectExactBakeTextures(
                    rootModel,
                    textureLocations,
                    vanillaModelWrapperClass,
                    modelWrapperModel,
                    multipartModelClass,
                    multipartPartModels
            );
            if (!exact || textureLocations.isEmpty()) {
                return null;
            }

            List<TextureAtlasSprite> sprites = new ArrayList<>(textureLocations.size());
            for (ResourceLocation rl : textureLocations) {
                TextureAtlasSprite sprite = spriteGetter.apply(rl);
                if (sprite == null) {
                    return null;
                }
                sprites.add(sprite);
            }

            ModelCTM ctm = new ModelCTM(null, rootModel, Int2ObjectMaps.emptyMap());
            Map<String, ICTMTexture<?>> texMap = (Map<String, ICTMTexture<?>>) CtmFields.TEXTURES.get(ctm);
            byte layers = 0;
            for (TextureAtlasSprite sprite : sprites) {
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
            CtmFields.LAYERS.setByte(ctm, layers);
            CtmFields.SPRITE_OVERRIDES.set(ctm, Int2ObjectMaps.emptyMap());
            CtmFields.TEXTURE_OVERRIDES.set(ctm, Collections.emptyMap());
            return ctm;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static final class CachedCtm {
        private static final CachedCtm UNSHARED = new CachedCtm(null, false);
        private static final CachedCtm FAILED = new CachedCtm(null, true);

        public final IModelCTM model;
        public final boolean failed;

        private CachedCtm(IModelCTM model, boolean failed) {
            this.model = model;
            this.failed = failed;
        }

        public static CachedCtm of(IModelCTM model) {
            return model == null ? UNSHARED : new CachedCtm(model, false);
        }

        public static CachedCtm unshared() {
            return UNSHARED;
        }

        public static CachedCtm failed() {
            return FAILED;
        }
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
