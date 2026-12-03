package github.kasuminova.stellarcore.client.resource;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ResourceMetadataCacheTest {

    @Test
    public void cachesSuccessAndAbsenceUntilReload() throws Exception {
        ResourceMetadataCache<String, String> cache = new ResourceMetadataCache<>();
        AtomicInteger reads = new AtomicInteger();
        ResourceMetadataCache.Loader<String, String> loader = key -> {
            reads.incrementAndGet();
            return key.equals("missing") ? null : "metadata";
        };
        for (int i = 0; i < 4; i++) {
            assertEquals("metadata", cache.get("present", loader));
            assertNull(cache.get("missing", loader));
        }
        assertEquals(2, reads.get());
        cache.clear();
        assertEquals("updated", cache.get("present", key -> "updated"));
        assertEquals("new-file", cache.get("missing", key -> "new-file"));
    }

    @Test
    public void cachesFailureWithoutTreatingItAsMissingAndRetriesAfterReload() throws Exception {
        ResourceMetadataCache<String, String> cache = new ResourceMetadataCache<>();
        AtomicInteger reads = new AtomicInteger();
        IOException failure = new IOException("Invalid block layer given: BLOOM");
        for (int i = 0; i < 4; i++) {
            try {
                cache.get("broken", key -> {
                    reads.incrementAndGet();
                    throw failure;
                });
                fail("解析失败不应返回空元数据");
            } catch (IOException actual) {
                assertSame(failure, actual);
            }
        }
        assertEquals(1, reads.get());
        cache.clear();
        assertEquals("fixed", cache.get("broken", key -> "fixed"));
    }

    @Test
    public void concurrentRequestsShareOneLoad() throws Exception {
        ResourceMetadataCache<String, Object> cache = new ResourceMetadataCache<>();
        ExecutorService workers = Executors.newFixedThreadPool(8);
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        Object metadata = new Object();
        try {
            List<Future<Object>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(workers.submit(() -> {
                    ready.countDown();
                    await(start);
                    return cache.get("same-texture", key -> {
                        reads.incrementAndGet();
                        return metadata;
                    });
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Object> result : results) {
                assertSame(metadata, result.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, reads.get());
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void independentResourcesLoadInParallel() throws Exception {
        ResourceMetadataCache<String, String> cache = new ResourceMetadataCache<>();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        try {
            Future<String> first = workers.submit(() -> cache.get("first", key -> {
                firstEntered.countDown();
                await(releaseFirst);
                return "first";
            }));
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
            Future<String> second = workers.submit(() -> cache.get("second", key -> "second"));
            assertEquals("second", second.get(5, TimeUnit.SECONDS));
            releaseFirst.countDown();
            assertEquals("first", first.get(5, TimeUnit.SECONDS));
        } finally {
            releaseFirst.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void loadFinishingAfterReloadCannotRepopulateNewCache() throws Exception {
        ResourceMetadataCache<String, String> cache = new ResourceMetadataCache<>();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<String> old = worker.submit(() -> cache.get("texture", key -> {
                entered.countDown();
                await(release);
                return "old";
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            cache.clear();
            assertEquals("new", cache.get("texture", key -> "new"));
            release.countDown();
            assertEquals("old", old.get(5, TimeUnit.SECONDS));
            assertEquals("new", cache.get("texture", key -> {
                throw new AssertionError("新一轮缓存不应被旧加载覆盖");
            }));
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IOException("等待并发测试条件超时");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }
}
