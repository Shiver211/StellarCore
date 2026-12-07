package github.kasuminova.stellarcore.mixin.forge.memory;

import org.junit.Test;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.IntBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class SplashUploadBufferLifecycleTest {
    @Test
    public void retainsLiveThreadStorageAndRestoresReleasedBufferOnRestart() throws Exception {
        Field buffer = field("buf");
        Field thread = field("thread");
        Object previousBuffer = buffer.get(null);
        Object previousThread = thread.get(null);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stop = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            started.countDown();
            try {
                stop.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            IntBuffer original = IntBuffer.allocate(16);
            buffer.set(null, original);
            thread.set(null, worker);
            worker.start();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            invoke("stellar_core$releaseFinishedUploadBuffer");
            assertSame(original, buffer.get(null));

            stop.countDown();
            worker.join(5000);
            assertFalse(worker.isAlive());
            invoke("stellar_core$releaseFinishedUploadBuffer");
            assertNull(buffer.get(null));
            invoke("stellar_core$restoreUploadBuffer");
            IntBuffer restored = (IntBuffer) buffer.get(null);
            assertTrue(restored.isDirect());
            assertEquals(4 * 1024 * 1024, restored.capacity());
            invoke("stellar_core$restoreUploadBuffer");
            assertSame(restored, buffer.get(null));
        } finally {
            stop.countDown();
            worker.join(5000);
            buffer.set(null, previousBuffer);
            thread.set(null, previousThread);
        }
    }

    private static Field field(String name) throws Exception {
        Field field = MixinSplashUploadBufferLifecycle.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void invoke(String name) throws Exception {
        Method method = MixinSplashUploadBufferLifecycle.class.getDeclaredMethod(name, CallbackInfo.class);
        method.setAccessible(true);
        method.invoke(null, new CallbackInfo(name, false));
    }
}
