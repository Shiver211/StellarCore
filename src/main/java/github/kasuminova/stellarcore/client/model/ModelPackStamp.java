package github.kasuminova.stellarcore.client.model;

import com.google.common.hash.Hashing;
import github.kasuminova.stellarcore.client.cache.StartupPackFingerprint;
import github.kasuminova.stellarcore.mixin.minecraft.modelstartup.AccessorAbstractResourcePack;
import github.kasuminova.stellarcore.mixin.minecraft.modelstartup.AccessorFallbackResourceManager;
import net.minecraft.client.resources.FallbackResourceManager;
import net.minecraft.client.resources.FileResourcePack;
import net.minecraft.client.resources.FolderResourcePack;
import net.minecraft.client.resources.IResourcePack;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.client.FMLFileResourcePack;
import net.minecraftforge.fml.client.FMLFolderResourcePack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

final class ModelPackStamp {
    private final Map<String, FallbackResourceManager> domains;
    private final Path gameDir;
    private final Map<String, PackOrder> orders = new ConcurrentHashMap<>();
    private final Map<Path, String> archives = new ConcurrentHashMap<>();

    ModelPackStamp(Map<String, FallbackResourceManager> domains) {
        this(domains, null);
    }

    ModelPackStamp(Map<String, FallbackResourceManager> domains, Path gameDir) {
        this.domains = domains;
        this.gameDir = gameDir;
    }

    String resolve(ResourceLocation file) {
        return resolve(file, false);
    }

    String resolveAll(ResourceLocation file) {
        return resolve(file, true);
    }

    private String resolve(ResourceLocation file, boolean all) {
        FallbackResourceManager manager = domains.get(file.getNamespace());
        if (manager == null || manager.getClass() != FallbackResourceManager.class) return null;
        List<IResourcePack> packs = ((AccessorFallbackResourceManager) manager).stellar_core$getResourcePacks();
        try {
            PackOrder order = orders.get(file.getNamespace());
            if (order == null || !order.packs.equals(packs)) {
                order = orders.compute(file.getNamespace(), (domain, previous) ->
                        previous != null && previous.packs.equals(packs) ? previous
                                : new PackOrder(packs, this::archiveStamp, this::directoryRoot));
            }
            return all ? order.resolveAll(file) : order.resolve(file);
        } catch (RuntimeException e) {
            // 缓存探测不能改变正常资源加载的行为。
            return null;
        }
    }

    private String archiveStamp(IResourcePack pack) {
        // CTM / LibNine 判定缓存只使用已有的归档签名。
        Class<?> type = pack.getClass();
        if (type != FileResourcePack.class && type != FMLFileResourcePack.class) return "";
        Path file = ((AccessorAbstractResourcePack) pack).stellar_core$getResourcePackFile().toPath();
        return archives.computeIfAbsent(file, ModelPackStamp::archiveStamp);
    }

    private Path directoryRoot(IResourcePack pack) {
        if (gameDir == null) return null; // 不扩大旧的加载器判定缓存。
        Class<?> type = pack.getClass();
        if (type == FolderResourcePack.class || type == FMLFolderResourcePack.class) {
            return ((AccessorAbstractResourcePack) pack).stellar_core$getResourcePackFile().toPath().resolve("assets");
        }
        // ResourceLoader 1.5.x 直接从实例的 resources / oresources 下按命名空间取文件。
        switch (type.getName()) {
            case "lumien.resourceloader.loader.NormalResourceLoader": return gameDir.resolve("resources");
            case "lumien.resourceloader.loader.OverridingResourceLoader": return gameDir.resolve("oresources");
            default: return null;
        }
    }

    static String archiveStamp(Path file) {
        if (StartupPackFingerprint.isGeneratedSkinJar(file)) return "";
        return fileStamp(file);
    }

    private static String fileStamp(Path file) {
        try {
            Path path = file.toAbsolutePath().normalize();
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            if (attrs.isRegularFile()) {
                return path + "\n" + attrs.size() + "\n" + attrs.lastModifiedTime() + "\n" + attrs.creationTime();
            }
        } catch (IOException e) {
            // 无法确认版本的归档不使用缓存。
        }
        return "";
    }

    static final class PackOrder {
        private final Path[] directories;
        private final String signature;
        private final List<IResourcePack> packs;
        private final String[] stamps;

        PackOrder(List<IResourcePack> packs, Function<IResourcePack, String> archiveStamp) {
            this(packs, archiveStamp, pack -> null);
        }

        PackOrder(List<IResourcePack> packs, Function<IResourcePack, String> archiveStamp,
                  Function<IResourcePack, Path> directoryRoot) {
            this.packs = new ArrayList<>(packs);
            directories = new Path[this.packs.size()];
            this.stamps = new String[this.packs.size()];
            StringBuilder order = new StringBuilder();
            for (int i = 0; i < this.packs.size(); i++) {
                IResourcePack pack = this.packs.get(i);
                String stamp = archiveStamp.apply(pack);
                append(order, pack.getClass().getName());
                append(order, pack.getPackName());
                append(order, stamp);
                directories[i] = directoryRoot.apply(pack);
                if (!stamp.isEmpty()) stamps[i] = stamp;
            }
            signature = Hashing.sha256().hashString(order, StandardCharsets.UTF_8).toString();
            for (int i = 0; i < stamps.length; i++) {
                if (stamps[i] != null) stamps[i] = signature + ':' + i;
            }
        }

        String resolve(ResourceLocation file) {
            if (file.getPath().contains("..")) return null;
            ResourceLocation meta = new ResourceLocation(file.getNamespace(), file.getPath() + ".mcmeta");
            // 与 FallbackResourceManager 一样从高优先级开始；不跳过关联的 .mcmeta。
            for (int i = packs.size() - 1; i >= 0; i--) {
                IResourcePack pack = packs.get(i);
                if (pack.resourceExists(meta)) return null;
                if (pack.resourceExists(file)) return sourceStamp(i, file);
            }
            return null;
        }

        String resolveAll(ResourceLocation file) {
            if (file.getPath().contains("..")) return null;
            ResourceLocation meta = new ResourceLocation(file.getNamespace(), file.getPath() + ".mcmeta");
            StringBuilder providers = new StringBuilder();
            // getAllResources 合并每个实际提供者；不能只验证最后一层。
            for (int i = 0; i < packs.size(); i++) {
                IResourcePack pack = packs.get(i);
                if (!pack.resourceExists(file)) continue;
                if (pack.resourceExists(meta)) return null;
                String stamp = sourceStamp(i, file);
                if (stamp == null) return null;
                append(providers, stamp);
            }
            return providers.length() == 0 ? null : Hashing.sha256().hashString(providers, StandardCharsets.UTF_8).toString();
        }

        private String sourceStamp(int index, ResourceLocation file) {
            if (stamps[index] != null) return stamps[index];
            Path directory = directories[index];
            if (directory == null) return null;
            String stamp = fileStamp(directory.resolve(file.getNamespace()).resolve(file.getPath()));
            return stamp.isEmpty() ? null : signature + ':' + index + '\n' + stamp;
        }

        private static void append(StringBuilder value, String part) {
            value.append(part.length()).append(':').append(part);
        }
    }
}
