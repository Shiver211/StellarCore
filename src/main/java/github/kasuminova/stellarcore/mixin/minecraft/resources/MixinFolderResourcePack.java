package github.kasuminova.stellarcore.mixin.minecraft.resources;

import github.kasuminova.stellarcore.client.resource.DirectoryResourceIndex;
import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import net.minecraft.client.resources.AbstractResourcePack;
import net.minecraft.client.resources.FolderResourcePack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;

@Mixin(FolderResourcePack.class)
public abstract class MixinFolderResourcePack extends AbstractResourcePack {

    protected MixinFolderResourcePack(File resourcePackFileIn) {
        super(resourcePackFileIn);
    }

    @Inject(method = "getFile", at = @At("HEAD"), cancellable = true, require = 1)
    private void stellar_core$getFile(final String resourceName, final CallbackInfoReturnable<File> cir) {
        if (!StellarCoreConfig.PERFORMANCE.vanilla.directoryResourcePackIndex) {
            return;
        }
        DirectoryResourceIndex.Entry entry = DirectoryResourceIndex.resolveExactFile(this.resourcePackFile, resourceName);
        if (entry == null) {
            return;
        }
        cir.setReturnValue(entry.isPresent() ? new File(this.resourcePackFile, entry.getExactRelativePath()) : null);
    }

}
