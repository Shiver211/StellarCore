package github.kasuminova.stellarcore.client.model;

import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.common.config.category.Performance;
import github.kasuminova.stellarcore.common.util.StellarLog;
import github.kasuminova.stellarcore.mixin.minecraft.modelstartup.AccessorSimpleReloadableResourceManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.SimpleReloadableResourceManager;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.ModContainer;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;

public final class ModelStartupCache {
    private static final String LOG_PREFIX = "[StellarCore-ModelStartup] ";
    // 只在客户端启动线程上排队和取回；归档签名、磁盘读写在后台进行。
    private static final Map<Kind, CompletableFuture<Store>> PENDING_READS = new EnumMap<>(Kind.class);
    private static volatile Phase active;

    private ModelStartupCache() {}

    public enum Kind {
        CTM("ctm", "ctm"),
        LIB_NINE("libnine", "libnine");

        private final String modId;
        private final String id;

        Kind(String modId, String id) {
            this.modId = modId;
            this.id = id;
        }

        boolean enabled() {
            Performance config = StellarCoreConfig.PERFORMANCE;
            if (this == CTM) return config.ctm.modelLoaderDiskCache;
            if (!config.vanilla.additionalModelLoaderDiskCache) return false;
            return config.vanilla.parallelModelLoader
                    && config.vanilla.resourceExistStateCache && config.libNine.l9ModelsIsOfTypeCache;
        }

        Path file(Path gameDir) {
            return gameDir.resolve("cache/stellarcore-" + id + "-model-rejections.dat");
        }

        String version(Path source) {
            String stamp = ModelPackStamp.archiveStamp(source);
            if (stamp.isEmpty()) return "";
            // CTM 沿用 gc2.20 的版本头；其他加载器即使来自同一归档也不共享判定。
            return (this == CTM ? "" : id + '\n') + stamp + '\n' + Charset.defaultCharset().name();
        }
    }

    public static void preload(Path gameDir) {
        for (Kind kind : Kind.values()) {
            if (!kind.enabled()) continue;
            ModContainer mod = Loader.instance().getIndexedModList().get(kind.modId);
            if (mod == null) continue;
            Path source = mod.getSource().toPath();
            PENDING_READS.computeIfAbsent(kind, key -> CompletableFuture.supplyAsync(() -> {
                String version = key.version(source);
                return version.isEmpty() ? null : new Store(key, key.file(gameDir), version);
            }));
        }
    }

    public static Session open(IResourceManager manager) {
        if (PENDING_READS.isEmpty() || manager.getClass() != SimpleReloadableResourceManager.class) return null;
        Map<Kind, Store> stores = new EnumMap<>(Kind.class);
        PENDING_READS.forEach((kind, pending) -> {
            long start = System.nanoTime();
            Store store = pending.join();
            if (store != null) {
                stores.put(kind, store);
                StellarLog.LOG.info(LOG_PREFIX + "{} startup cache ready: {} entries (wait {}ms).",
                        kind.id, store.entries.size(), elapsed(start));
            }
        });
        PENDING_READS.clear();
        if (stores.isEmpty()) return null;
        ModelPackStamp packs = new ModelPackStamp(((AccessorSimpleReloadableResourceManager) manager).stellar_core$getDomainResourceManagers());
        return new Session(manager, stores, packs::resolve);
    }

    public static Rejections active(Kind kind, IResourceManager manager) {
        Phase phase = active;
        return phase != null && phase.manager == manager ? phase.rejections.get(kind) : null;
    }

    public static Rejections activeForClient(Kind kind) {
        Phase phase = active;
        if (phase == null) return null;
        Rejections cache = phase.rejections.get(kind);
        return cache != null && phase.manager == Minecraft.getMinecraft().getResourceManager() ? cache : null;
    }

    public static ResourceLocation modelFile(ResourceLocation location) {
        String path = location.getPath();
        return new ResourceLocation(location.getNamespace(), (path.startsWith("models/") ? path : "models/" + path) + ".json");
    }

    public static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    public static final class Session {
        private final IResourceManager manager;
        private final Map<Kind, Store> stores;
        private final Function<ResourceLocation, String> stamp;

        Session(IResourceManager manager, Map<Kind, Store> stores, Function<ResourceLocation, String> stamp) {
            this.manager = manager;
            this.stores = stores;
            this.stamp = stamp;
        }

        public Phase beginPhase() {
            Phase phase = new Phase(manager);
            stores.forEach((kind, store) -> phase.rejections.put(kind, new Rejections(store, stamp)));
            active = phase;
            return phase;
        }

        public CompletableFuture<Void> save() {
            return CompletableFuture.runAsync(() -> stores.values().forEach(Store::save));
        }
    }

    public static final class Phase {
        private final IResourceManager manager;
        private final Map<Kind, Rejections> rejections = new EnumMap<>(Kind.class);

        private Phase(IResourceManager manager) {
            this.manager = manager;
        }

        public String finish() {
            active = null;
            StringJoiner stats = new StringJoiner("; ");
            rejections.forEach((kind, cache) -> stats.add(kind.id + "{" + cache.stats() + "}"));
            return stats.toString();
        }
    }

    public static final class Rejections {
        private final Store store;
        private final Function<ResourceLocation, String> stamp;
        private final LongAdder hits = new LongAdder();
        private final LongAdder misses = new LongAdder();

        private Rejections(Store store, Function<ResourceLocation, String> stamp) {
            this.store = store;
            this.stamp = stamp;
        }

        public boolean tryReject(ResourceLocation file) {
            String key = file.toString();
            String saved = store.entries.get(key);
            if (saved != null && saved.equals(stamp.apply(file))) {
                store.observed.put(key, saved);
                hits.increment();
                return true;
            }
            misses.increment();
            return false;
        }

        public void record(ResourceLocation file) {
            store.observed.computeIfAbsent(file.toString(), key -> {
                String resolved = stamp.apply(file);
                return resolved == null ? "" : resolved;
            });
        }

        private String stats() {
            long hitCount = hits.sum();
            long missCount = misses.sum();
            return "hits=" + hitCount + ", misses=" + missCount + ", hitRate="
                    + (hitCount + missCount == 0 ? 0 : 100 * hitCount / (hitCount + missCount)) + "%";
        }
    }

    static final class Store {
        private final Kind kind;
        private final Path file;
        private final String version;
        private final Map<String, String> entries;
        private final Map<String, String> observed = new ConcurrentHashMap<>();

        Store(Kind kind, Path file, String version) {
            this.kind = kind;
            this.file = file;
            this.version = version;
            long start = System.nanoTime();
            this.entries = read();
            StellarLog.LOG.info(LOG_PREFIX + "{} read {} entries in {}ms.", kind.id, entries.size(), elapsed(start));
        }

        private Map<String, String> read() {
            try {
                return ModelRejectionCacheFile.read(file, version);
            } catch (NoSuchFileException e) {
                return Collections.emptyMap();
            } catch (IOException e) {
                StellarLog.LOG.warn(LOG_PREFIX + "{} ignoring unreadable cache: {}", kind.id, e.toString());
                return Collections.emptyMap();
            }
        }

        private void save() {
            Map<String, String> next = new HashMap<>(observed);
            next.values().removeIf(String::isEmpty);
            if (next.equals(entries)) return;
            try {
                long start = System.nanoTime();
                ModelRejectionCacheFile.write(file, version, next);
                StellarLog.LOG.info(LOG_PREFIX + "{} saved {} entries in {}ms.", kind.id, next.size(), elapsed(start));
            } catch (IOException e) {
                StellarLog.LOG.warn(LOG_PREFIX + "{} could not save cache: {}", kind.id, e.toString());
            }
        }
    }
}
