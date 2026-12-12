package github.kasuminova.stellarcore.mixin.minecraft.modelstartup;

import net.minecraft.client.resources.FallbackResourceManager;
import net.minecraft.client.resources.IResourcePack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(FallbackResourceManager.class)
public interface AccessorFallbackResourceManager {
    @Accessor("resourcePacks")
    List<IResourcePack> stellar_core$getResourcePacks();
}
