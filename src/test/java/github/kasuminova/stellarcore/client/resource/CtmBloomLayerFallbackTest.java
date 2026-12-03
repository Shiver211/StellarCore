package github.kasuminova.stellarcore.client.resource;

import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.ResourceLocation;
import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class CtmBloomLayerFallbackTest {

    private static final ResourceLocation TRANSPARENT = new ResourceLocation("example:textures/liquid.png");
    private static final ResourceLocation OPAQUE = new ResourceLocation("example:textures/block.png");
    private static final String[] OVERRIDES = {TRANSPARENT.toString()};

    @Test
    public void preservesExistingLayersAndRejectsUnrelatedInvalidNames() {
        for (BlockRenderLayer layer : BlockRenderLayer.values()) {
            assertSame(layer, CtmBloomLayerFallback.resolve(layer.name(), OVERRIDES));
        }
        assertSame(BlockRenderLayer.CUTOUT, CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES));
        for (String invalid : new String[]{"bloom", "NOT_A_LAYER"}) {
            try {
                CtmBloomLayerFallback.resolve(invalid, OVERRIDES);
                fail("不应掩盖其他无效层名称");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains(invalid));
            }
        }
    }

    @Test
    public void exactResourceOverrideOnlyChangesMissingBloom() throws Exception {
        CtmBloomLayerFallback.read(TRANSPARENT, () -> {
            assertSame(BlockRenderLayer.TRANSLUCENT, CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES));
            assertSame(BlockRenderLayer.SOLID, CtmBloomLayerFallback.resolve("SOLID", OVERRIDES));
            assertSame(BlockRenderLayer.CUTOUT, CtmBloomLayerFallback.resolve("BLOOM", new String[0]));
            return null;
        });
        assertSame(BlockRenderLayer.CUTOUT, CtmBloomLayerFallback.read(
                new ResourceLocation("different:textures/liquid.png"),
                () -> CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES)));
        assertSame(BlockRenderLayer.CUTOUT, CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES));
    }

    @Test
    public void restoresNestedContextAndClearsItAfterFailure() throws Exception {
        IOException failure = new IOException("broken resource");
        try {
            CtmBloomLayerFallback.read(TRANSPARENT, () -> {
                try {
                    CtmBloomLayerFallback.read(OPAQUE, () -> {
                        assertSame(BlockRenderLayer.CUTOUT, CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES));
                        throw failure;
                    });
                    fail("应传递资源读取异常");
                } catch (IOException expected) {
                    assertSame(failure, expected);
                }
                assertSame(BlockRenderLayer.TRANSLUCENT, CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES));
                throw failure;
            });
            fail("应传递外层异常");
        } catch (IOException expected) {
            assertSame(failure, expected);
        }
        assertSame(BlockRenderLayer.CUTOUT, CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES));
    }

    @Test
    public void concurrentParsersKeepTheirOwnResourceContext() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch entered = new CountDownLatch(2);
        try {
            Future<BlockRenderLayer> transparent = workers.submit(() -> CtmBloomLayerFallback.read(TRANSPARENT, () -> {
                awaitBoth(entered);
                return CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES);
            }));
            Future<BlockRenderLayer> opaque = workers.submit(() -> CtmBloomLayerFallback.read(OPAQUE, () -> {
                awaitBoth(entered);
                return CtmBloomLayerFallback.resolve("BLOOM", OVERRIDES);
            }));
            assertSame(BlockRenderLayer.TRANSLUCENT, transparent.get(5, TimeUnit.SECONDS));
            assertSame(BlockRenderLayer.CUTOUT, opaque.get(5, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
    }

    private static void awaitBoth(final CountDownLatch entered) throws IOException {
        entered.countDown();
        try {
            if (!entered.await(5, TimeUnit.SECONDS)) {
                throw new IOException("等待并行解析超时");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }
}
