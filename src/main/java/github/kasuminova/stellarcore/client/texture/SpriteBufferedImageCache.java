package github.kasuminova.stellarcore.client.texture;

import github.kasuminova.stellarcore.shaded.org.jctools.maps.NonBlockingIdentityHashMap;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.IResource;
import org.apache.commons.io.IOUtils;

import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferInt;
import java.awt.image.Raster;
import java.awt.image.SinglePixelPackedSampleModel;
import java.awt.image.WritableRaster;
import java.util.Map;

public class SpriteBufferedImageCache {

    public static final SpriteBufferedImageCache INSTANCE = new SpriteBufferedImageCache();

    private final Map<TextureAtlasSprite, CachedImage> cache = new NonBlockingIdentityHashMap<>();
    private final Map<TextureAtlasSprite, IResource> resourceCache = new NonBlockingIdentityHashMap<>();

    public BufferedImage getImage(TextureAtlasSprite sprite) {
        CachedImage image = cache.get(sprite);
        return image == null ? null : image.createView();
    }

    public int[] getRGBAndRemove(TextureAtlasSprite sprite) {
        CachedImage image = cache.remove(sprite);
        return image == null ? null : image.rgb;
    }

    public IResource getResourceAndRemove(TextureAtlasSprite sprite) {
        return resourceCache.remove(sprite);
    }

    public void put(TextureAtlasSprite sprite, IResource resource) {
        resourceCache.put(sprite, resource);
    }

    public void put(TextureAtlasSprite sprite, int width, int height, int[] rgb) {
        cache.put(sprite, new CachedImage(width, height, rgb));
    }

    public void clear() {
        cache.clear();
        resourceCache.values().forEach(IOUtils::closeQuietly);
        resourceCache.clear();
    }

    public void remove(TextureAtlasSprite sprite) {
        cache.remove(sprite);
        IOUtils.closeQuietly(resourceCache.remove(sprite));
    }

    private static final class CachedImage {
        private static final int[] RGB_MASKS = {0x00FF0000, 0x0000FF00, 0x000000FF, 0xFF000000};
        private final int width;
        private final int height;
        private final int[] rgb;

        private CachedImage(int width, int height, int[] rgb) {
            this.width = width;
            this.height = height;
            this.rgb = rgb;
        }

        private BufferedImage createView() {
            // 只创建图像视图，像素与后续帧加载共用同一数组。
            DataBuffer dataBuffer = new DataBufferInt(rgb, rgb.length);
            SinglePixelPackedSampleModel sampleModel = new SinglePixelPackedSampleModel(DataBuffer.TYPE_INT, width, height, RGB_MASKS);
            WritableRaster raster = Raster.createWritableRaster(sampleModel, dataBuffer, null);
            return new BufferedImage(ColorModel.getRGBdefault(), raster, false, null);
        }
    }

}
