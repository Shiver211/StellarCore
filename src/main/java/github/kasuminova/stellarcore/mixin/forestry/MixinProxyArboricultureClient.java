package github.kasuminova.stellarcore.mixin.forestry;

import github.kasuminova.stellarcore.client.integration.forestry.ForestryParallelArboricultureBake;
import net.minecraftforge.client.event.ModelBakeEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "forestry.arboriculture.proxy.ProxyArboricultureClient", remap = false)
public abstract class MixinProxyArboricultureClient {

    @Inject(method = "onModelBake", at = @At("HEAD"), cancellable = true, remap = false)
    private void stellar_core$parallelWoodModelBake(ModelBakeEvent event, CallbackInfo ci) {
        if (ForestryParallelArboricultureBake.run(event)) {
            ci.cancel();
        }
    }
}
