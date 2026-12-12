package github.kasuminova.stellarcore.mixin.minecraft.forge.parallelmodelloader;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import github.kasuminova.stellarcore.client.model.ModelProgress;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.ProgressManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 将 ProgressBar.step(String) 中的 stripSpecialChars + GLFW.glfwPollEvents() 节流至 ~60 FPS（每 16ms 一次），
 * 始终保留首步、末步与 timeEachStep 完整刷新，避免 46k+ 精灵 / 221k+ 模型循环中产生几十万次无意义的窗口事件轮询。
 */
@Mixin(value = ProgressManager.ProgressBar.class, remap = false)
public abstract class MixinProgressBar implements ModelProgress {

    @Unique
    private static final long STELLAR_CORE_PUMP_INTERVAL_NS = 16_000_000L;

    @Unique
    private long stellar_core$lastPumpNanos;

    @Shadow public abstract void step(String message);

    @Override
    public void stellar_core$stepModel(Object location) {
        // 调用方已持有进度条锁；只有真正刷新时才构造位置字符串。
        if (!timeEachStep && step > 0 && step + 1 < steps
                && System.nanoTime() - stellar_core$lastPumpNanos < STELLAR_CORE_PUMP_INTERVAL_NS) {
            step++;
            return;
        }
        step(location.toString());
    }

    @Shadow
    @Final
    private int steps;

    @Shadow
    private volatile int step;

    @Shadow
    private volatile String message;

    @Shadow
    private boolean timeEachStep;

    @Unique
    private boolean stellar_core$pumpThisStep;

    @WrapOperation(
            method = "step(Ljava/lang/String;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/fml/common/FMLCommonHandler;stripSpecialChars(Ljava/lang/String;)Ljava/lang/String;"
            )
    )
    private String stellar_core$throttleStripSpecialChars(FMLCommonHandler handler, String msg, Operation<String> original) {
        int cur = this.step;
        long now = System.nanoTime();
        boolean pump = this.timeEachStep || cur <= 1 || cur >= this.steps || (now - stellar_core$lastPumpNanos) >= STELLAR_CORE_PUMP_INTERVAL_NS;
        this.stellar_core$pumpThisStep = pump;
        if (!pump) {
            return this.message;
        }
        stellar_core$lastPumpNanos = now;
        return original.call(handler, msg);
    }

    @WrapOperation(
            method = "step(Ljava/lang/String;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/fml/common/FMLCommonHandler;processWindowMessages()V"
            )
    )
    private void stellar_core$throttleProcessWindowMessages(FMLCommonHandler handler, Operation<Void> original) {
        if (this.stellar_core$pumpThisStep) {
            original.call(handler);
        }
    }
}
