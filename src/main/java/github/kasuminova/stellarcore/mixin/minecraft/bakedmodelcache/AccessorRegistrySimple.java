package github.kasuminova.stellarcore.mixin.minecraft.bakedmodelcache;

import net.minecraft.util.registry.RegistrySimple;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(RegistrySimple.class)
public interface AccessorRegistrySimple<K, V> {

    @Accessor("registryObjects")
    Map<K, V> stellar_core$getRegistryObjects();

    @Accessor("registryObjects")
    @Mutable
    void stellar_core$setRegistryObjects(Map<K, V> map);
}
