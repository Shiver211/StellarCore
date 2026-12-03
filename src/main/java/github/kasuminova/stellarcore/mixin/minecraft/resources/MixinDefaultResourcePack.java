package github.kasuminova.stellarcore.mixin.minecraft.resources;

import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import github.kasuminova.stellarcore.client.resource.ClasspathAssetIndex;
import github.kasuminova.stellarcore.common.util.StellarLog;
import github.kasuminova.stellarcore.mixin.util.StellarCoreResourcePack;
import github.kasuminova.stellarcore.shaded.org.jctools.maps.NonBlockingHashMap;
import net.minecraft.client.resources.DefaultResourcePack;
import net.minecraft.client.resources.FolderResourcePack;
import net.minecraft.client.resources.ResourceIndex;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.annotation.Nullable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.Map;

@Mixin(DefaultResourcePack.class)
public abstract class MixinDefaultResourcePack implements StellarCoreResourcePack {

    @Shadow
    @Nullable
    protected abstract InputStream getResourceStream(final ResourceLocation location);

    @Final
    @Shadow
    private ResourceIndex resourceIndex;

    @Unique
    private final Map<ResourceLocation, Boolean> stellar_core$resourceExistsCache = new NonBlockingHashMap<>();

    @Unique
    private volatile boolean stellar_core$cacheEnabled = false;

    @Unique
    private volatile ClasspathAssetIndex stellar_core$assetIndex;

    /**
     * @author Kasumi_Nova
     * @reason Cache
     */
    @Inject(method = "resourceExists", at = @At("HEAD"), cancellable = true)
    public void resourceExists(final ResourceLocation location, final CallbackInfoReturnable<Boolean> cir) {
        if (stellar_core$cacheEnabled && location.getClass() == ResourceLocation.class) {
            cir.setReturnValue(stellar_core$resourceExistsCache.computeIfAbsent(location, this::stellar_core$probeResource));
        } else {
            // 有些模组的 ResourceLocation 子类会覆盖 getPath，不能复用基类的相等性缓存。
            cir.setReturnValue(stellar_core$probeResource(location));
        }
    }

    @Unique
    private boolean stellar_core$probeResource(final ResourceLocation location) {
        ClasspathAssetIndex index = stellar_core$assetIndex;
        if (index != null && location.getClass() == ResourceLocation.class) {
            int status = index.probe("/assets/" + location.getNamespace() + "/" + location.getPath());
            if (status == ClasspathAssetIndex.PROBE_INDEXED_JAR) {
                return true;
            }
        }
        InputStream stream = this.getResourceStream(location);
        if (stream == null) {
            return this.resourceIndex.isFileExisting(location);
        }
        try {
            stream.close();
        } catch (IOException ignored) {
        }
        return true;
    }

    // 仅拦截实际的类路径查找；命中时 O(1) 返回精确 JAR URL，OptiFine 在此前提供的资源流照常执行。
    @Redirect(method = "getResourceStream", at = @At(value = "INVOKE",
            target = "Ljava/lang/Class;getResource(Ljava/lang/String;)Ljava/net/URL;", remap = false), require = 1)
    private URL stellar_core$findClasspathResource(final Class<?> owner, final String path,
                                                   @Share("locatedResource") final LocalRef<URL> locatedResource) {
        ClasspathAssetIndex index = stellar_core$assetIndex;
        URL url = index != null && owner == DefaultResourcePack.class
                ? index.resolve(path, owner)
                : owner.getResource(path);
        locatedResource.set(url);
        return url;
    }

    @Unique
    private static final MethodHandle STELLAR_CORE$VALIDATE_PATH = stellar_core$resolveValidatePath();

    @Unique
    private static MethodHandle stellar_core$resolveValidatePath() {
        for (String name : new String[]{"func_191384_a", "validatePath"}) {
            try {
                Method m = FolderResourcePack.class.getDeclaredMethod(name, File.class, String.class);
                m.setAccessible(true);
                return MethodHandles.lookup().unreflect(m);
            } catch (NoSuchMethodException ignored) {
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Cannot unreflect FolderResourcePack." + name, e);
            }
        }
        throw new IllegalStateException("Missing FolderResourcePack.validatePath");
    }

    // JAR / 虚拟来源条目不会通过文件系统的路径规范化校验（Windows 每次都会抛 IOException），仅对磁盘 file: 来源保留原校验。
    @Redirect(method = "getResourceStream", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/resources/FolderResourcePack;validatePath(Ljava/io/File;Ljava/lang/String;)Z"), require = 1)
    private boolean stellar_core$validateClasspathPath(final File file, final String filepath,
                                                       @Share("locatedResource") final LocalRef<URL> locatedResource) throws IOException {
        URL url = locatedResource.get();
        if (url != null && !"file".equals(url.getProtocol())) {
            return true;
        }
        try {
            return (boolean) STELLAR_CORE$VALIDATE_PATH.invokeExact(file, filepath);
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException(t);
        }
    }

    // 正常分支与路径校验的 IOException 回退都复用本次调用的 URL，避免重复搜索类路径。
    @Redirect(method = "getResourceStream", at = @At(value = "INVOKE",
            target = "Ljava/lang/Class;getResourceAsStream(Ljava/lang/String;)Ljava/io/InputStream;",
            remap = false), require = 2)
    private InputStream stellar_core$openLocatedResource(final Class<?> owner, final String path,
                                                        @Share("locatedResource") final LocalRef<URL> locatedResource) {
        try {
            return locatedResource.get().openStream();
        } catch (IOException ignored) {
            // Class.getResourceAsStream 打开失败时返回 null，不进入路径校验的回退分支。
            return null;
        }
    }

    @Unique
    @Override
    public void stellar_core$onReload() {
        stellar_core$resourceExistsCache.clear();
        stellar_core$closeAssetIndex();
    }

    @Override
    public void stellar_core$enableCache() {
        if (stellar_core$assetIndex == null) {
            long start = System.nanoTime();
            ClasspathAssetIndex index = ClasspathAssetIndex.create(DefaultResourcePack.class.getClassLoader());
            stellar_core$assetIndex = index;
            StellarLog.LOG.info("[StellarCore-ClasspathAssetIndex] Indexed {} assets in {} jars in {}ms; complete={}; fallbackSources={}.",
                    index.getAssetCount(), index.getJarCount(), (System.nanoTime() - start) / 1_000_000,
                    index.isComplete(), index.getFallbackSources());
            for (String reason : index.getIncompleteReasons()) {
                StellarLog.LOG.warn("[StellarCore-ClasspathAssetIndex] Disabled negative lookup optimization: {}", reason);
            }
        }
        stellar_core$cacheEnabled = true;
    }

    @Override
    public void stellar_core$disableCache() {
        stellar_core$cacheEnabled = false;
        stellar_core$closeAssetIndex();
        stellar_core$resourceExistsCache.clear();
    }

    @Unique
    private void stellar_core$closeAssetIndex() {
        ClasspathAssetIndex index = stellar_core$assetIndex;
        stellar_core$assetIndex = null;
        if (index != null) {
            try {
                index.close();
            } catch (IOException e) {
                StellarLog.LOG.warn("[StellarCore-ClasspathAssetIndex] Failed to close fallback loader.", e);
            }
        }
    }

}
