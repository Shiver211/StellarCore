package github.kasuminova.stellarcore.client.integration.ctm;

import net.minecraft.client.renderer.block.model.BlockPart;
import net.minecraft.client.renderer.block.model.BlockPartFace;
import net.minecraft.client.renderer.block.model.ModelBakery;
import net.minecraft.client.renderer.block.model.ModelBlock;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.model.IModel;
import net.minecraftforge.client.model.ItemLayerModel;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 静态提取已知 Forge 内置 {@link IModel} 在 {@code bake(TRSRTransformation.identity(), DefaultVertexFormats.ITEM, getter)}
 * 过程中会向 {@code getter} 请求的完整贴图集合。
 * <p>
 * 仅接受结构完全静态可知的白名单模型类型（{@code VanillaModelWrapper}、{@code WeightedRandomModel}、
 * {@code MultipartModel}、{@code ItemLayerModel}）。对于任何自定义 {@link IModel}（如 AE2 {@code DriveModel}、
 * CrazyAE {@code ImprovedDriveModel} 等依赖子模型或动态烘焙贴图的模型），返回 {@code false} 以触发安全回退。
 */
final class CTMModelTextureCollector {

    private static final ResourceLocation MISSING_TEXTURE = new ResourceLocation("missingno");
    private static final int MAX_MODEL_DEPTH = 16;

    private CTMModelTextureCollector() {}

    private static final class ModelBakeryMarkers extends ModelBakery {
        static final ModelBlock GENERATED = MODEL_GENERATED;
        static final ModelBlock ENTITY = MODEL_ENTITY;

        private ModelBakeryMarkers() {
            super(null, null, null);
            throw new AssertionError();
        }
    }

    private static final class WeightedModelFields {
        static final Class<?> CLASS;
        static final Field MODELS;
        static final Field VARIANTS;
        static final boolean AVAILABLE;

        static {
            Class<?> cls = null;
            Field fModels = null;
            Field fVariants = null;
            boolean ok = false;
            try {
                cls = Class.forName("net.minecraftforge.client.model.ModelLoader$WeightedRandomModel");
                fModels = cls.getDeclaredField("models");
                fVariants = cls.getDeclaredField("variants");
                fModels.setAccessible(true);
                fVariants.setAccessible(true);
                ok = true;
            } catch (Throwable ignored) {
            }
            CLASS = cls;
            MODELS = fModels;
            VARIANTS = fVariants;
            AVAILABLE = ok;
        }
    }

    static boolean collectExactBakeTextures(
            IModel model,
            Set<ResourceLocation> out,
            Class<?> vanillaModelWrapperClass,
            Field modelWrapperModel,
            Class<?> multipartModelClass,
            Field multipartPartModels
    ) throws IllegalAccessException {
        return collectExactBakeTextures(
                model,
                out,
                vanillaModelWrapperClass,
                modelWrapperModel,
                multipartModelClass,
                multipartPartModels,
                WeightedModelFields.AVAILABLE ? WeightedModelFields.CLASS : null,
                WeightedModelFields.AVAILABLE ? WeightedModelFields.MODELS : null,
                WeightedModelFields.AVAILABLE ? WeightedModelFields.VARIANTS : null,
                0
        );
    }

    @SuppressWarnings("unchecked")
    static boolean collectExactBakeTextures(
            IModel model,
            Set<ResourceLocation> out,
            Class<?> vanillaModelWrapperClass,
            Field modelWrapperModel,
            Class<?> multipartModelClass,
            Field multipartPartModels,
            Class<?> weightedRandomModelClass,
            Field weightedModelsField,
            Field weightedVariantsField,
            int depth
    ) throws IllegalAccessException {
        if (model == null || depth > MAX_MODEL_DEPTH) {
            return false;
        }
        Class<?> modelClass = model.getClass();

        if (vanillaModelWrapperClass != null && modelWrapperModel != null && modelClass == vanillaModelWrapperClass) {
            ModelBlock mb = (ModelBlock) modelWrapperModel.get(model);
            if (mb == null || !mb.isResolved()) {
                return false;
            }
            ModelBlock root = mb.getRootModel();
            if (root == ModelBakeryMarkers.ENTITY) {
                return false;
            }
            if (root == ModelBakeryMarkers.GENERATED) {
                boolean foundLayer = false;
                for (int i = 0; mb.isTexturePresent("layer" + i); i++) {
                    out.add(new ResourceLocation(mb.resolveTextureName("layer" + i)));
                    foundLayer = true;
                }
                if (!foundLayer) {
                    out.add(MISSING_TEXTURE);
                }
                return true;
            }

            out.add(new ResourceLocation(mb.resolveTextureName("particle")));
            List<BlockPart> elements = mb.getElements();
            if (elements == null) {
                return false;
            }
            for (int i = 0; i < elements.size(); i++) {
                BlockPart part = elements.get(i);
                if (part == null || part.mapFaces == null) {
                    return false;
                }
                for (BlockPartFace face : part.mapFaces.values()) {
                    if (face == null || face.texture == null || face.texture.isEmpty()) {
                        return false;
                    }
                    out.add(new ResourceLocation(mb.resolveTextureName(face.texture)));
                }
            }
            return true;
        }

        if (weightedRandomModelClass != null && weightedModelsField != null && weightedVariantsField != null
                && modelClass == weightedRandomModelClass) {
            List<IModel> models = (List<IModel>) weightedModelsField.get(model);
            List<?> variants = (List<?>) weightedVariantsField.get(model);
            if (models == null || variants == null || models.isEmpty() || models.size() != variants.size()) {
                return false;
            }
            for (int i = 0; i < models.size(); i++) {
                if (!collectExactBakeTextures(
                        models.get(i), out,
                        vanillaModelWrapperClass, modelWrapperModel,
                        multipartModelClass, multipartPartModels,
                        weightedRandomModelClass, weightedModelsField, weightedVariantsField,
                        depth + 1
                )) {
                    return false;
                }
            }
            return true;
        }

        if (multipartModelClass != null && multipartPartModels != null && modelClass == multipartModelClass) {
            Map<?, IModel> partModels = (Map<?, IModel>) multipartPartModels.get(model);
            if (partModels == null) {
                return false;
            }
            for (IModel part : partModels.values()) {
                if (!collectExactBakeTextures(
                        part, out,
                        vanillaModelWrapperClass, modelWrapperModel,
                        multipartModelClass, multipartPartModels,
                        weightedRandomModelClass, weightedModelsField, weightedVariantsField,
                        depth + 1
                )) {
                    return false;
                }
            }
            return true;
        }

        if (modelClass == ItemLayerModel.class) {
            Collection<ResourceLocation> textures = model.getTextures();
            if (textures == null) {
                return false;
            }
            if (textures.isEmpty()) {
                out.add(MISSING_TEXTURE);
            } else {
                for (ResourceLocation rl : textures) {
                    if (rl == null) {
                        return false;
                    }
                    out.add(rl);
                }
            }
            return true;
        }

        return false;
    }
}
