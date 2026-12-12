package github.kasuminova.stellarcore.client.cache;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.common.io.ByteStreams;
import github.kasuminova.stellarcore.Tags;
import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.common.util.StellarLog;
import github.kasuminova.stellarcore.mixin.minecraft.modelstartup.AccessorAbstractResourcePack;
import github.kasuminova.stellarcore.mixin.minecraft.modelstartup.AccessorFallbackResourceManager;
import github.kasuminova.stellarcore.mixin.minecraft.modelstartup.AccessorSimpleReloadableResourceManager;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.DefaultResourcePack;
import net.minecraft.client.resources.FallbackResourceManager;
import net.minecraft.client.resources.FileResourcePack;
import net.minecraft.client.resources.FolderResourcePack;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.IResourcePack;
import net.minecraft.client.resources.LegacyV2Adapter;
import net.minecraft.client.resources.SimpleReloadableResourceManager;
import net.minecraft.item.Item;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.model.ModelLoader;
import net.minecraftforge.fml.client.FMLFileResourcePack;
import net.minecraftforge.fml.client.FMLFolderResourcePack;
import net.minecraftforge.fml.common.FMLContainerHolder;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.ModContainer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * 全局启动环境指纹：在客户端启动时一次性以 O(Pack + Registry) 成本计算，
 * 取代逐文件 ModelPackStamp.toRealPath() 校验，同时为 BakedModelDiskCache 与 AtlasPixelDiskCache 共享。
 */
public final class StartupPackFingerprint {

    private static final String CUSTOM_SKIN_LOADER = "customskinloader";
    private static volatile CompletableFuture<EngineStamp> pendingEngine;
    private static volatile String resolvedGlobalFingerprint;
    private static volatile IResourceManager resolvedForManager;
    private static volatile Path resolvedGameDir;
    private static final Queue<Runnable> DEFERRED_SAVES = new ConcurrentLinkedQueue<>();

    private StartupPackFingerprint() {}

    public static void preload(Path gameDir) {
        if (pendingEngine != null) {
            return;
        }
        resolvedGameDir = gameDir;
        Set<Path> archives = new TreeSet<>();
        for (ModContainer mod : Loader.instance().getActiveModList()) {
            if (CUSTOM_SKIN_LOADER.equals(mod.getModId())) continue;
            File source = mod.getSource();
            if (source != null) archives.add(source.toPath());
        }
        try {
            archives.add(Paths.get(ModelLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI()));
        } catch (Exception ignored) {
        }
        pendingEngine = CompletableFuture.supplyAsync(() -> buildEngineStamp(gameDir, archives));
    }

    public static Path gameDir() {
        Path dir = resolvedGameDir;
        if (dir != null) {
            return dir;
        }
        Minecraft mc = Minecraft.getMinecraft();
        return mc != null && mc.gameDir != null ? mc.gameDir.toPath() : Paths.get(".");
    }

    /**
     * 获取当前启动周期的全局指纹（同一 IResourceManager 下仅计算一次并缓存）。
     */
    public static String resolve(IResourceManager manager) {
        if (manager == null || manager.getClass() != SimpleReloadableResourceManager.class) {
            return null;
        }
        if (resolvedForManager == manager) {
            return resolvedGlobalFingerprint;
        }
        long start = System.nanoTime();
        Path gameDir = gameDir();
        if (pendingEngine == null) {
            preload(gameDir);
        }
        String computed = null;
        try {
            EngineStamp engine = pendingEngine.join();
            computed = computeGlobal(engine, gameDir, (SimpleReloadableResourceManager) manager);
        } catch (RuntimeException e) {
            StellarLog.LOG.warn("[StellarCore-StartupCache] Unable to verify resources, using normal loading.", e);
        }
        resolvedGlobalFingerprint = computed;
        resolvedForManager = manager;
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        if (computed != null) {
            int split = computed.indexOf(':');
            StellarLog.LOG.info("[StellarCore-StartupCache] Global pack+registry fingerprint resolved in {}ms (engine={}, resources={}).",
                    ms, computed.substring(0, 12), computed.substring(split + 1, split + 13));
        } else {
            StellarLog.LOG.info("[StellarCore-StartupCache] Global fingerprint unavailable after {}ms.", ms);
        }
        return computed;
    }

    public static String enginePrefix() {
        return pendingEngine.join().hash + ":";
    }

    /**
     * 将后台缓存压缩/落盘任务延迟到 ModelManager.onResourceManagerReload 结束后执行，
     * 避免冷启动写盘与烘焙 / onModelBake 争夺 CPU。
     */
    public static void deferSave(Runnable saveTask) {
        DEFERRED_SAVES.add(saveTask);
    }

    public static void flushDeferredSaves() {
        Runnable task;
        while ((task = DEFERRED_SAVES.poll()) != null) {
            CompletableFuture.runAsync(task);
        }
    }

    public static void resetForTests() {
        pendingEngine = null;
        resolvedGlobalFingerprint = null;
        resolvedForManager = null;
        resolvedGameDir = null;
        DEFERRED_SAVES.clear();
    }

    private static EngineStamp buildEngineStamp(Path gameDir, Set<Path> archives) {
        Hasher hasher = Hashing.sha256().newHasher();
        putStr(hasher, "stellarcore-startup-fp-v1");
        putStr(hasher, Tags.VERSION);
        putStr(hasher, System.getProperty("java.version", ""));

        // 预先并行哈希静态目录包（resources / oresources），利用启动前期空余时间。
        Map<Path, String> directoryStamps = new ConcurrentHashMap<>();
        Path resourcesDir = gameDir.resolve("resources").toAbsolutePath().normalize();
        Path oresourcesDir = gameDir.resolve("oresources").toAbsolutePath().normalize();
        if (Files.isDirectory(resourcesDir)) {
            directoryStamps.put(resourcesDir, hashDirectoryTree(resourcesDir));
        }
        if (Files.isDirectory(oresourcesDir)) {
            directoryStamps.put(oresourcesDir, hashDirectoryTree(oresourcesDir));
        }

        // 记录可能影响模型/贴图形态的关键配置（不直接哈希整个 stellar_core.cfg 文本，避免 Forge 重写配置导致首轮失效）
        hashOptionalFile(hasher, gameDir.resolve("config/foamfix.cfg"));
        hashOptionalFile(hasher, gameDir.resolve("config/ctm.cfg"));
        hasher.putBoolean(StellarCoreConfig.PERFORMANCE.vanilla.parallelModelLoader);
        hasher.putBoolean(StellarCoreConfig.PERFORMANCE.vanilla.stitcherCache);
        hasher.putBoolean(StellarCoreConfig.PERFORMANCE.vanilla.parallelTextureLoad);
        hasher.putBoolean(StellarCoreConfig.PERFORMANCE.vanilla.singleReadAtlasPng);
        hasher.putBoolean(StellarCoreConfig.PERFORMANCE.ctm.textureMetadataHandler);
        hasher.putBoolean(StellarCoreConfig.PERFORMANCE.forestry.parallelArboricultureModelBake);

        for (Path archive : archives) {
            Path norm = archive.toAbsolutePath().normalize();
            putStr(hasher, norm.toString());
            putStr(hasher, fastPathStamp(norm, directoryStamps));
        }
        return new EngineStamp(hasher.hash().toString(), directoryStamps);
    }

    private static String computeGlobal(EngineStamp engine, Path gameDir, SimpleReloadableResourceManager manager) {
        Hasher hasher = Hashing.sha256().newHasher();
        putStr(hasher, engine.hash);

        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.gameSettings != null) {
            hasher.putInt(mc.gameSettings.mipmapLevels);
            hasher.putBoolean(mc.gameSettings.anaglyph);
        }

        // 1. 活跃资源包顺序与内容指纹
        Map<String, FallbackResourceManager> domains = ((AccessorSimpleReloadableResourceManager) manager).stellar_core$getDomainResourceManagers();
        TreeMap<String, FallbackResourceManager> sortedDomains = new TreeMap<>(domains);
        Map<IResourcePack, String> packStamps = new IdentityHashMap<>();
        Set<String> unverified = new TreeSet<>();

        for (Map.Entry<String, FallbackResourceManager> entry : sortedDomains.entrySet()) {
            putStr(hasher, "D:" + entry.getKey());
            FallbackResourceManager fb = entry.getValue();
            if (fb == null || fb.getClass() != FallbackResourceManager.class) {
                return null;
            }
            List<IResourcePack> packs = ((AccessorFallbackResourceManager) fb).stellar_core$getResourcePacks();
            hasher.putInt(packs.size());
            for (IResourcePack pack : packs) {
                String stamp = packStamps.get(pack);
                if (stamp == null && !packStamps.containsKey(pack)) {
                    try {
                        stamp = stampResourcePack(pack, gameDir, engine.directoryStamps);
                    } catch (ReflectiveOperationException | IOException | RuntimeException e) {
                        StellarLog.LOG.warn("[StellarCore-StartupCache] Failed to verify " + pack.getClass().getName(), e);
                    }
                    packStamps.put(pack, stamp);
                    if (stamp == null) unverified.add(pack.getClass().getName());
                }
                putStr(hasher, stamp);
            }
        }
        if (!unverified.isEmpty()) {
            StellarLog.LOG.info("[StellarCore-StartupCache] Unverified pack types: {}; using normal loading.", unverified);
            return null;
        }

        // 2. 方块与物品注册表指纹（顺序、ID 及状态数变化即失效）
        List<Block> blocks = new ArrayList<>();
        for (Block b : Block.REGISTRY) {
            if (b.getRegistryName() != null) {
                blocks.add(b);
            }
        }
        blocks.sort(Comparator.comparing(Block::getRegistryName));
        hasher.putInt(blocks.size());
        for (Block b : blocks) {
            putStr(hasher, b.getRegistryName().toString());
            hasher.putInt(b.getBlockState().getValidStates().size());
        }

        List<Item> items = new ArrayList<>();
        for (Item item : Item.REGISTRY) {
            if (item.getRegistryName() != null) {
                items.add(item);
            }
        }
        items.sort(Comparator.comparing(Item::getRegistryName));
        hasher.putInt(items.size());
        for (Item item : items) {
            putStr(hasher, item.getRegistryName().toString());
            hasher.putBoolean(item.getHasSubtypes());
        }

        return engine.hash + ":" + hasher.hash();
    }

    static String stampResourcePack(IResourcePack pack, Path gameDir, Map<Path, String> directoryStamps)
            throws ReflectiveOperationException, IOException {
        // Forge 用此适配器包装格式 2 的模组包。只有 lang 路径被改写，模型和纹理来自原包。
        while (pack.getClass() == LegacyV2Adapter.class) {
            pack = legacyDelegate(pack);
        }
        // 皮肤包每次启动都会重打包。保留它在资源栈中的位置，不读取其归档。
        if (pack instanceof FMLContainerHolder
                && CUSTOM_SKIN_LOADER.equals(((FMLContainerHolder) pack).getFMLContainer().getModId())) {
            return CUSTOM_SKIN_LOADER;
        }
        Class<?> type = pack.getClass();
        String base = type.getName() + "|" + pack.getPackName();
        if (type == DefaultResourcePack.class) return base;
        if (type == FileResourcePack.class || type == FMLFileResourcePack.class) {
            File file = ((AccessorAbstractResourcePack) pack).stellar_core$getResourcePackFile();
            if (file != null) {
                return base + "|" + fastPathStamp(file.toPath().toAbsolutePath().normalize(), directoryStamps);
            }
        } else if ("com.teamacronymcoders.base.util.files.DirectoryResourcePack".equals(type.getName())) {
            Path root = ((AccessorAbstractResourcePack) pack).stellar_core$getResourcePackFile().toPath().toAbsolutePath().normalize();
            return base + "|" + directoryStamps.computeIfAbsent(root, StartupPackFingerprint::hashDirectoryTree);
        } else if ("vazkii.quark.vanity.client.emotes.CustomEmoteIconResourcePack".equals(type.getName())) {
            // Quark 构造包时父类目录可能仍为空，实际 getFile 使用稍后初始化的 EmoteSystem.emotesDir。
            Class<?> system = Class.forName("vazkii.quark.vanity.feature.EmoteSystem", false, type.getClassLoader());
            File dir = (File) system.getField("emotesDir").get(null);
            Path root = (dir == null ? gameDir.resolve("config/quark_emotes") : dir.toPath()).toAbsolutePath().normalize();
            return base + "|" + directoryStamps.computeIfAbsent(root, StartupPackFingerprint::hashDirectoryTree);
        } else if (type == FolderResourcePack.class || type == FMLFolderResourcePack.class
                || "com.cleanroommc.groovyscript.compat.content.GroovyResourcePack".equals(type.getName())) {
            File dir = ((AccessorAbstractResourcePack) pack).stellar_core$getResourcePackFile();
            if (dir != null) {
                Path assets = dir.toPath().resolve("assets").toAbsolutePath().normalize();
                Path root = Files.isDirectory(assets) ? assets : dir.toPath().toAbsolutePath().normalize();
                return base + "|" + directoryStamps.computeIfAbsent(root, StartupPackFingerprint::hashDirectoryTree);
            }
        } else if ("lumien.resourceloader.loader.NormalResourceLoader".equals(type.getName())) {
            Path dir = gameDir.resolve("resources").toAbsolutePath().normalize();
            return base + "|" + directoryStamps.computeIfAbsent(dir, StartupPackFingerprint::hashDirectoryTree);
        } else if ("lumien.resourceloader.loader.OverridingResourceLoader".equals(type.getName())) {
            Path dir = gameDir.resolve("oresources").toAbsolutePath().normalize();
            return base + "|" + directoryStamps.computeIfAbsent(dir, StartupPackFingerprint::hashDirectoryTree);
        }
        String stamp = modPackStamp(type.getName(), pack, directoryStamps);
        return stamp == null ? null : base + "|" + stamp;
    }

    private static IResourcePack legacyDelegate(IResourcePack adapter) throws ReflectiveOperationException {
        try {
            return (IResourcePack) field(adapter, "field_191383_a");
        } catch (NoSuchFieldException devEnvironment) {
            return (IResourcePack) field(adapter, "pack");
        }
    }

    // 只读取已知实现的资源来源；可选模组升级后字段变化时，交由上层回退到常规加载。
    @SuppressWarnings("unchecked")
    static String modPackStamp(String type, IResourcePack pack, Map<Path, String> directoryStamps)
            throws ReflectiveOperationException, IOException {
        switch (type) {
            case "com.zeitheron.hammercore.api.inconnect.EmptyModelPack":
                return hashGeneratedResources(pack, (Set<ResourceLocation>) field(pack, "resources"));
            case "tk.zeitheron.solarflux.client.SolarFluxResourcePack":
                return hashGeneratedResources(pack, ((Map<ResourceLocation, ?>) field(pack, "resourceMap")).keySet());
            case "io.github.phantamanta44.libnine.client.model.ParameterizedItemModelLoader$ResourceInjector":
                return hashStringMap((Map<String, String>) field(pack, "resources"));
            case "vazkii.quark.base.client.ResourceProxy":
            case "soot.util.ResourceProxy":
                return hashStringMap((Map<String, String>) field(pack, "overrides"));
            case "com.rwtema.extrautils2.resources.RedirectResourcePack":
                return (String) field(pack, "prefix");
            case "com.sumirelabs.celeritasextra.client.render.cloud.ModernCloudAssets":
                return Hashing.sha256().hashBytes((byte[]) field(pack, "texture")).toString();
            case "com.blakebr0.mysticalagriculture.util.resources.FlattenedResourcePack":
                Path root = ((File) field(pack, "base")).toPath().toAbsolutePath().normalize();
                return directoryStamps.computeIfAbsent(root, StartupPackFingerprint::hashDirectoryTree);
            case "com.jerry.mekextras.client.resource.TierResourcePack":
                // resolvePath 首次查找才初始化根目录。生成器每次启动都会重写相同的 JSON。
                pack.resourceExists(new ResourceLocation("mekanism_extras", "models/"));
                Path assets = (Path) field(pack, "assetsRootPath");
                return assets == null ? null : hashDirectoryTree(assets, true);
            case "com.wdcftgg.witherstormmod.common.resource.BundledResourcePack":
            case "xy177.farmersfuturedelight.client.ModernWaterResourcePack":
                // 只读取模组 JAR 内的固定资源，已计入 engine 指纹。
                return "bundled";
            default:
                return null;
        }
    }

    private static Object field(IResourcePack pack, String name) throws ReflectiveOperationException {
        Field field = pack.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(pack);
    }

    private static String hashStringMap(Map<String, String> entries) {
        Hasher hasher = Hashing.sha256().newHasher();
        new TreeMap<>(entries).forEach((key, value) -> {
            putStr(hasher, key);
            putStr(hasher, value);
        });
        return hasher.hash().toString();
    }

    private static String hashGeneratedResources(IResourcePack pack, Collection<ResourceLocation> names) throws IOException {
        Hasher hasher = Hashing.sha256().newHasher();
        for (ResourceLocation location : new TreeSet<>(names)) {
            if (!isModelOrTextureAsset(location.getPath()) || !pack.resourceExists(location)) continue;
            putStr(hasher, location.toString());
            try (InputStream stream = pack.getInputStream(location)) {
                byte[] bytes = ByteStreams.toByteArray(stream);
                hasher.putInt(bytes.length).putBytes(bytes);
            }
        }
        return hasher.hash().toString();
    }

    public static boolean isGeneratedSkinJar(Path path) {
        return path.endsWith("CustomSkinLoader/Core/CustomSkinLoader-Common.jar");
    }

    static String fastPathStamp(Path path, Map<Path, String> directoryStamps) {
        if (isGeneratedSkinJar(path)) return CUSTOM_SKIN_LOADER;
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            if (attrs.isRegularFile()) {
                return "F:" + attrs.size() + ":" + attrs.lastModifiedTime().toMillis();
            }
            if (attrs.isDirectory()) {
                return "D:" + directoryStamps.computeIfAbsent(path, StartupPackFingerprint::hashDirectoryTree);
            }
        } catch (IOException ignored) {
        }
        return "MISSING";
    }

    private static String contentHash(Path path) {
        try {
            return com.google.common.io.Files.asByteSource(path.toFile()).hash(Hashing.sha256()).toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String hashDirectoryTree(Path root) {
        return hashDirectoryTree(root, false);
    }

    private static String hashDirectoryTree(Path root, boolean byContent) {
        if (!Files.isDirectory(root)) {
            return "NODIR";
        }
        List<String> entries = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        String rel = root.relativize(file).toString().replace('\\', '/');
                        if (isModelOrTextureAsset(rel)) {
                            String stamp = byContent ? contentHash(file) : attrs.size() + "\t" + attrs.lastModifiedTime().toMillis();
                            entries.add(rel + '\t' + stamp);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    if (byContent) throw new UncheckedIOException(exc);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            if (byContent) throw new UncheckedIOException(e);
            return "ERR:" + e.getClass().getSimpleName();
        }
        Collections.sort(entries);
        Hasher hasher = Hashing.sha256().newHasher();
        hasher.putInt(entries.size());
        for (String line : entries) {
            putStr(hasher, line);
        }
        return hasher.hash().toString();
    }

    /**
     * 仅对会影响方块/物品模型与贴图图集的资产计入目录指纹，
     * 忽略启动时常被翻译/整合包工具重写的 lang 文件及根 pack.mcmeta。
     */
    static boolean isModelOrTextureAsset(String relativePath) {
        String lower = relativePath.toLowerCase(java.util.Locale.ROOT);
        if ("pack.mcmeta".equals(lower)) {
            return false;
        }
        if (lower.startsWith("lang/") || lower.contains("/lang/")) {
            return false;
        }
        return lower.endsWith(".json")
                || lower.endsWith(".png")
                || lower.endsWith(".mcmeta")
                || lower.endsWith(".obj")
                || lower.endsWith(".mtl")
                || lower.endsWith(".b3d")
                || lower.endsWith(".properties")
                || lower.endsWith(".tcn")
                || lower.endsWith(".tbl");
    }

    private static void hashOptionalFile(Hasher hasher, Path file) {
        putStr(hasher, file.getFileName().toString());
        try {
            if (Files.isRegularFile(file)) {
                byte[] bytes = Files.readAllBytes(file);
                hasher.putInt(bytes.length);
                hasher.putBytes(bytes);
                return;
            }
        } catch (IOException ignored) {
        }
        hasher.putInt(-1);
    }

    private static void putStr(Hasher hasher, String s) {
        if (s == null) {
            hasher.putInt(-1);
            return;
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        hasher.putInt(bytes.length);
        hasher.putBytes(bytes);
    }

    private static final class EngineStamp {
        final String hash;
        final Map<Path, String> directoryStamps;

        EngineStamp(String hash, Map<Path, String> directoryStamps) {
            this.hash = hash;
            this.directoryStamps = directoryStamps;
        }
    }
}
