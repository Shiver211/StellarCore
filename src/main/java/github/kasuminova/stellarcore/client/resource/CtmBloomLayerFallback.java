package github.kasuminova.stellarcore.client.resource;

import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.ResourceLocation;

import java.io.IOException;

/** 为 CTM 解析提供当前纹理路径；并行加载时各线程独立，退出时恢复外层上下文。 */
public final class CtmBloomLayerFallback {

    private static final ThreadLocal<ResourceLocation> CURRENT_RESOURCE = new ThreadLocal<>();

    private CtmBloomLayerFallback() {
    }

    public static <T> T read(final ResourceLocation location, final MetadataReader<T> reader) throws IOException {
        final ResourceLocation previous = CURRENT_RESOURCE.get();
        CURRENT_RESOURCE.set(location);
        try {
            return reader.read();
        } finally {
            if (previous == null) {
                CURRENT_RESOURCE.remove();
            } else {
                CURRENT_RESOURCE.set(previous);
            }
        }
    }

    public static BlockRenderLayer resolve(final String name, final String[] translucentTextures) {
        // 保留原版层及其他模组注册的真实 BLOOM，正常降级不生成异常堆栈。
        for (BlockRenderLayer layer : BlockRenderLayer.values()) {
            if (layer.name().equals(name)) {
                return layer;
            }
        }
        if (!"BLOOM".equals(name)) {
            return BlockRenderLayer.valueOf(name);
        }

        final ResourceLocation resource = CURRENT_RESOURCE.get();
        if (resource != null) {
            final String path = resource.toString();
            for (String translucentTexture : translucentTextures) {
                if (path.equals(translucentTexture)) {
                    return BlockRenderLayer.TRANSLUCENT;
                }
            }
        }
        return BlockRenderLayer.CUTOUT;
    }

    @FunctionalInterface
    public interface MetadataReader<T> {
        T read() throws IOException;
    }
}
