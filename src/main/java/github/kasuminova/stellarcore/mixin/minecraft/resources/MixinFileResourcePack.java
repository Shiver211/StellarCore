package github.kasuminova.stellarcore.mixin.minecraft.resources;

import github.kasuminova.stellarcore.client.resource.ZipAssetIndex;
import net.minecraft.client.resources.AbstractResourcePack;
import net.minecraft.client.resources.FileResourcePack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;
import java.io.IOException;
import java.util.Set;
import java.util.zip.ZipFile;

@Mixin(FileResourcePack.class)
public abstract class MixinFileResourcePack extends AbstractResourcePack implements ZipAssetIndex.Provider {
    @Unique private volatile ZipAssetIndex stellar_core$zipIndex;
    @Shadow private ZipFile getResourcePackZipFile() throws IOException { throw new AssertionError(); }

    protected MixinFileResourcePack(File file) { super(file); }

    @Override
    public ZipAssetIndex stellar_core$index(ZipFile zip) {
        ZipAssetIndex cached = stellar_core$zipIndex;
        return cached != null && cached.matches(zip) ? cached : null;
    }

    @Inject(method = "getResourceDomains", at = @At("HEAD"), cancellable = true)
    private void stellar_core$domains(CallbackInfoReturnable<Set<String>> cir) {
        try {
            ZipFile zip = getResourcePackZipFile();
            ZipAssetIndex index = stellar_core$index(zip);
            if (index == null) {
                index = new ZipAssetIndex(zip, this::logNameNotLowercase);
                stellar_core$zipIndex = index;
            }
            cir.setReturnValue(index.domains());
        } catch (IOException ignored) {
            // Let vanilla handle packs that cannot be opened.
        }
    }

    @Inject(method = "close", at = @At("HEAD"), remap = false)
    private void stellar_core$dropIndex(CallbackInfo ci) {
        stellar_core$zipIndex = null;
    }
}
