package github.kasuminova.stellarcore.mixin.minecraft.forge;

import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.common.util.ArchivePathIndex;
import net.minecraftforge.common.crafting.CraftingHelper;
import net.minecraftforge.fml.common.ModContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.function.BiFunction;
import java.util.function.Function;

@Mixin(value = CraftingHelper.class, remap = false)
public abstract class MixinCraftingHelper {

    private static final MethodHandle GET_RESOURCE_HANDLE = resolveGetResourceHandle();

    private static MethodHandle resolveGetResourceHandle() {
        try {
            Method m = ModContainer.class.getMethod("getResource");
            return MethodHandles.publicLookup().unreflect(m);
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
            return null;
        }
    }

    private static File getModArchive(final ModContainer mod) {
        if (GET_RESOURCE_HANDLE != null) {
            try {
                return (File) GET_RESOURCE_HANDLE.invoke(mod);
            } catch (Throwable ignored) {
            }
        }
        return mod.getSource();
    }

    @Inject(
            method = "loadFactories(Lnet/minecraftforge/fml/common/ModContainer;Ljava/lang/String;[Lnet/minecraftforge/common/crafting/CraftingHelper$FactoryLoader;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private static void injectLoadFactoriesHead(final ModContainer mod, final String base,
                                               final CraftingHelper.FactoryLoader<?>[] loaders,
                                               final CallbackInfo ci) {
        if (!StellarCoreConfig.PERFORMANCE.forge.fastModAssetLookup) {
            return;
        }
        File source = getModArchive(mod);
        if (source != null && source.isFile() && !ArchivePathIndex.mayContainPath(source, base + "/_factories.json")) {
            ci.cancel();
        }
    }

    @Inject(
            method = "findFiles(Lnet/minecraftforge/fml/common/ModContainer;Ljava/lang/String;Ljava/util/function/Function;Ljava/util/function/BiFunction;ZZ)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private static void injectFindFilesHead(final ModContainer mod, final String base,
                                            final Function<Path, Boolean> preprocessor,
                                            final BiFunction<Path, Path, Boolean> processor,
                                            final boolean defaultUnfoundRoot,
                                            final boolean visitAllFiles,
                                            final CallbackInfoReturnable<Boolean> cir) {
        if (!StellarCoreConfig.PERFORMANCE.forge.fastModAssetLookup || "minecraft".equals(mod.getModId())) {
            return;
        }
        File source = getModArchive(mod);
        if (source != null && source.isFile() && !ArchivePathIndex.mayContainPath(source, base)) {
            cir.setReturnValue(defaultUnfoundRoot);
        }
    }
}
