package github.kasuminova.stellarcore.client.resource;

import net.minecraft.client.Minecraft;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

public final class ResourceLoaderIndexSupport {

    private ResourceLoaderIndexSupport() {}

    public static File resolveGameSubdir(String dirName) {
        File gameDir = Minecraft.getMinecraft().gameDir;
        return gameDir == null ? null : new File(gameDir, dirName);
    }

    public static void handleResourceExists(File root, ResourceLocation location, CallbackInfoReturnable<Boolean> cir) {
        if (root == null || location == null) {
            return;
        }
        DirectoryResourceIndex.Entry entry = DirectoryResourceIndex.resolveDomainPath(
                root, location.getNamespace(), location.getPath(), true);
        if (entry != null) {
            cir.setReturnValue(entry.isPresent());
        }
    }

    public static void handleGetInputStream(File root, ResourceLocation location, CallbackInfoReturnable<InputStream> cir) {
        if (root == null || location == null) {
            return;
        }
        String path = location.getPath();
        DirectoryResourceIndex.Entry entry = DirectoryResourceIndex.resolveDomainPath(
                root, location.getNamespace(), path, true);
        if (entry == null) {
            return;
        }
        if (!entry.isPresent()) {
            cir.setReturnValue(null);
            return;
        }
        // 仅当末尾文件名规范大小写一致时跳过 getCanonicalFile()；大小写不匹配时保留原方法告警输出。
        if (!entry.matchesLeafName(path)) {
            return;
        }
        try {
            cir.setReturnValue(new FileInputStream(new File(root, entry.getExactRelativePath())));
        } catch (IOException ignored) {
            // 文件在快照后变更等异常交回原方法处理。
        }
    }
}
