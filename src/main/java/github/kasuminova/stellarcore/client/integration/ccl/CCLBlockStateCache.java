package github.kasuminova.stellarcore.client.integration.ccl;

import github.kasuminova.stellarcore.client.cache.ParallelChunkCodec;
import github.kasuminova.stellarcore.client.cache.StartupPackFingerprint;
import github.kasuminova.stellarcore.client.model.bakedcache.BakedModelDiskCache;
import net.minecraftforge.fml.common.Loader;
import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.common.util.StellarLog;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.client.FMLClientHandler;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * CodeChickenLib CCBlockStateLoader 跨启动非 CCL 方块状态拒绝缓存。
 * CCBlockStateLoader.loadBakery 在 TextureStitchEvent.Pre 中会单线程打开并 Gson 解析全部 14k+ blockstate JSON
 * 只为检查 "ccl_marker": 1；缓存已知非 CCL 的 blockstate 位置后，热启动可直接 O(1) 跳过。
 */
public final class CCLBlockStateCache {

    private static final int MAGIC = 0x5343434C; // 'SCCL'
    private static final int FORMAT_VERSION = 1;
    private static final String CACHE_FILE_NAME = "stellarcore-ccl-blockstates.dat";
    private static final String LOG_PREFIX = "[StellarCore-CCLBlockStateCache] ";

    private static volatile CompletableFuture<Preloaded> pendingRead;
    private static volatile Session active;
    private static volatile boolean startupConsumed;

    private CCLBlockStateCache() {}

    public static boolean isEnabled() {
        return StellarCoreConfig.PERFORMANCE.vanilla.bakedModelDiskCache;
    }

    public static void preload(Path gameDir) {
        if (!isEnabled() || pendingRead != null || !Loader.isModLoaded("codechickenlib")) {
            return;
        }
        StartupPackFingerprint.preload(gameDir);
        Path cacheFile = gameDir.resolve("cache").resolve(CACHE_FILE_NAME);
        pendingRead = CompletableFuture.supplyAsync(() -> loadPreloaded(cacheFile));
    }

    public static void onLoadBakeryStart(IResourceManager manager) {
        if (startupConsumed || !isEnabled() || !FMLClientHandler.instance().isLoading()) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.getResourceManager() != manager) {
            return;
        }
        startupConsumed = true;

        String fingerprint = StartupPackFingerprint.resolve(manager);
        if (fingerprint == null || fingerprint.isEmpty()) {
            pendingRead = null;
            return;
        }
        Path cacheFile = StartupPackFingerprint.gameDir().resolve("cache").resolve(CACHE_FILE_NAME);
        CompletableFuture<Preloaded> future = pendingRead;
        pendingRead = null;
        Preloaded pre = null;
        if (future != null) {
            try {
                pre = future.join();
            } catch (Throwable ignored) {
            }
        } else {
            pre = loadPreloaded(cacheFile);
        }

        if (pre != null && fingerprint.equals(pre.fingerprint)) {
            active = Session.warm(cacheFile, fingerprint, pre.rejected);
            StellarLog.LOG.info(LOG_PREFIX + "Warm HIT: {} non-CCL blockstates cached.", pre.rejected.size());
        } else {
            active = Session.cold(cacheFile, fingerprint);
        }
    }

    public static boolean isKnownNonCcl(ResourceLocation loc) {
        Session s = active;
        if (s == null || !s.warm || loc == null) {
            return false;
        }
        if (s.rejected.contains(normalizeKey(loc))) {
            s.skipped++;
            return true;
        }
        return false;
    }

    public static void recordNonCcl(ResourceLocation loc) {
        Session s = active;
        if (s == null || s.warm || loc == null) {
            return;
        }
        s.rejected.add(normalizeKey(loc));
    }

    public static void onLoadBakeryEnd() {
        Session s = active;
        active = null;
        if (s == null) {
            return;
        }
        if (s.warm) {
            StellarLog.LOG.info(LOG_PREFIX + "Skipped {} non-CCL blockstate scans.", s.skipped);
            return;
        }
        if (s.rejected.isEmpty()) {
            return;
        }
        final Path file = s.cacheFile;
        final String fp = s.fingerprint;
        final Set<String> rejected = s.rejected;
        Runnable save = () -> saveCold(file, fp, rejected);
        if (BakedModelDiskCache.active() != null) StartupPackFingerprint.deferSave(save);
        else CompletableFuture.runAsync(save);
    }

    static String normalizeKey(ResourceLocation loc) {
        String path = loc.getPath();
        if (path.startsWith("blockstates/") && path.endsWith(".json")) {
            path = path.substring("blockstates/".length(), path.length() - ".json".length());
        }
        return loc.getNamespace() + ":" + path;
    }

    private static Preloaded loadPreloaded(Path cacheFile) {
        try {
            ParallelChunkCodec.CompressedBlob blob = ParallelChunkCodec.readCompressed(cacheFile, MAGIC, FORMAT_VERSION, StartupPackFingerprint.enginePrefix());
            if (blob == null) {
                return null;
            }
            byte[] raw = blob.decompress();
            ByteBuffer in = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
            int count = in.getInt();
            ObjectOpenHashSet<String> set = new ObjectOpenHashSet<>(count);
            for (int i = 0; i < count; i++) {
                int len = in.getShort() & 0xFFFF;
                byte[] b = new byte[len];
                in.get(b);
                set.add(new String(b, StandardCharsets.UTF_8));
            }
            return new Preloaded(blob.headerKey(), set);
        } catch (Throwable t) {
            StellarLog.LOG.warn(LOG_PREFIX + "Failed to read cache, will rebuild.", t);
            return null;
        }
    }

    private static void saveCold(Path cacheFile, String fingerprint, Set<String> rejected) {
        long start = System.nanoTime();
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(rejected.size() * 32);
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(rejected.size());
            for (String key : rejected) {
                byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
                out.writeShort(bytes.length);
                out.write(bytes);
            }
            out.flush();
            ParallelChunkCodec.writeAtomic(cacheFile, MAGIC, FORMAT_VERSION, fingerprint, baos.toByteArray());
            StellarLog.LOG.info(LOG_PREFIX + "Saved {} non-CCL blockstates in {}ms.",
                    rejected.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        } catch (IOException t) {
            StellarLog.LOG.warn(LOG_PREFIX + "Failed to save cache.", t);
        }
    }

    private static final class Preloaded {
        final String fingerprint;
        final ObjectOpenHashSet<String> rejected;

        Preloaded(String fingerprint, ObjectOpenHashSet<String> rejected) {
            this.fingerprint = fingerprint;
            this.rejected = rejected;
        }
    }

    private static final class Session {
        final Path cacheFile;
        final String fingerprint;
        final boolean warm;
        final ObjectOpenHashSet<String> rejected;
        int skipped;

        private Session(Path cacheFile, String fingerprint, boolean warm, ObjectOpenHashSet<String> rejected) {
            this.cacheFile = cacheFile;
            this.fingerprint = fingerprint;
            this.warm = warm;
            this.rejected = rejected;
        }

        static Session warm(Path file, String fp, ObjectOpenHashSet<String> rejected) {
            return new Session(file, fp, true, rejected);
        }

        static Session cold(Path file, String fp) {
            return new Session(file, fp, false, new ObjectOpenHashSet<>(16384));
        }
    }
}
