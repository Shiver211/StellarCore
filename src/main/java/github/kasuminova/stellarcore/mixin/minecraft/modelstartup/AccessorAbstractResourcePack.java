package github.kasuminova.stellarcore.mixin.minecraft.modelstartup;

import net.minecraft.client.resources.AbstractResourcePack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.io.File;

@Mixin(AbstractResourcePack.class)
public interface AccessorAbstractResourcePack {
    @Accessor("resourcePackFile")
    File stellar_core$getResourcePackFile();
}
