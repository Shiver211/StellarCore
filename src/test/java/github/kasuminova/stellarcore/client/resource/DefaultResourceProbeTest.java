package github.kasuminova.stellarcore.client.resource;

import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import github.kasuminova.stellarcore.mixin.minecraft.resources.MixinDefaultResourcePack;
import net.minecraft.client.resources.ResourceIndex;
import net.minecraft.util.ResourceLocation;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.*;

public class DefaultResourceProbeTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void locatedUrlIsOpenedDirectlyAndOpenFailureReturnsNull() throws Exception {
        Method open = MixinDefaultResourcePack.class.getDeclaredMethod("stellar_core$openLocatedResource",
                Class.class, String.class, LocalRef.class);
        open.setAccessible(true);
        final int[] opened = {0};
        URL url = new URL(null, "probe:/resource", new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL source) {
                return new URLConnection(source) {
                    @Override public void connect() {}
                    @Override public InputStream getInputStream() throws IOException {
                        if (++opened[0] == 2) throw new IOException("模拟打开失败");
                        return new ByteArrayInputStream(new byte[]{42});
                    }
                };
            }
        });
        LocalRef<URL> locatedResource = new LocalRef<URL>() {
            private URL value = url;
            @Override public URL get() { return value; }
            @Override public void set(URL value) { this.value = value; }
        };
        // 名称故意不存在：必须使用传入的 URL，不能重新按名称查找。
        try (InputStream stream = (InputStream) open.invoke(new Probe(), getClass(), "/absent", locatedResource)) {
            assertNotNull(stream);
            assertEquals(42, stream.read());
        }
        assertNull(open.invoke(new Probe(), getClass(), "/absent", locatedResource));
        assertEquals(2, opened[0]);
    }

    @Test
    public void existenceProbeClosesTheStreamEvenWhenCachingIsDisabled() {
        Probe probe = new Probe();
        assertTrue(query(probe, new ResourceLocation("test", "present.png")));
        assertEquals(1, probe.opened);
        assertEquals(1, probe.closed);
    }

    @Test
    public void missingClasspathResourceStillChecksTheVanillaAssetIndex() throws Exception {
        Probe probe = new Probe();
        probe.present = false;
        Field index = MixinDefaultResourcePack.class.getDeclaredField("resourceIndex");
        index.setAccessible(true);
        index.set(probe, new ResourceIndex() {
            @Override
            public boolean isFileExisting(ResourceLocation location) {
                return location.getPath().equals("indexed.ogg");
            }
        });
        assertTrue(query(probe, new ResourceLocation("test", "indexed.ogg")));
        assertFalse(query(probe, new ResourceLocation("test", "absent.ogg")));
    }

    @Test
    public void reloadDropsCachedResultsAndDynamicPathsBypassTheCache() throws Exception {
        Probe probe = new Probe();
        Field enabled = MixinDefaultResourcePack.class.getDeclaredField("stellar_core$cacheEnabled");
        enabled.setAccessible(true);
        enabled.setBoolean(probe, true);
        ResourceLocation location = new ResourceLocation("test", "present.png");
        query(probe, location);
        query(probe, location);
        assertEquals(1, probe.opened);
        probe.stellar_core$onReload();
        query(probe, location);
        assertEquals(2, probe.opened);
        ResourceLocation dynamic = new ResourceLocation("test", "present.png") {
            @Override
            public String getPath() {
                return "dynamic.png";
            }
        };
        query(probe, dynamic);
        query(probe, dynamic);
        assertEquals(4, probe.opened);
        assertEquals(probe.opened, probe.closed);
    }

    @Test
    public void indexedJarHitSkipsStreamOpeningWhileValidatePathOnlyRunsForFileUrls() throws Exception {
        File jar = new File(temporary.getRoot(), "indexed.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar.toPath()))) {
            output.putNextEntry(new JarEntry("assets/test/indexed.png"));
            output.write("img".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        Probe probe = new Probe();
        probe.present = false;
        Field assetIndexField = MixinDefaultResourcePack.class.getDeclaredField("stellar_core$assetIndex");
        assetIndexField.setAccessible(true);
        try (URLClassLoader loader = new URLClassLoader(new URL[]{jar.toURI().toURL()}, null);
             ClasspathAssetIndex index = ClasspathAssetIndex.create(loader)) {
            assetIndexField.set(probe, index);
            assertTrue(query(probe, new ResourceLocation("test", "indexed.png")));
            assertEquals(0, probe.opened);
        }

        Method validate = MixinDefaultResourcePack.class.getDeclaredMethod("stellar_core$validateClasspathPath",
                File.class, String.class, LocalRef.class);
        validate.setAccessible(true);
        LocalRef<URL> jarRef = new LocalRef<URL>() {
            private URL value = new URL("jar:" + jar.toURI().toURL() + "!/assets/test/indexed.png");
            @Override public URL get() { return value; }
            @Override public void set(URL value) { this.value = value; }
        };
        assertTrue((Boolean) validate.invoke(probe, new File("file:/invalid!/assets/test/indexed.png"), "/assets/test/indexed.png", jarRef));

        File diskRoot = temporary.newFolder("disk");
        File diskAsset = new File(diskRoot, "assets/test/Exact.png");
        Files.createDirectories(diskAsset.toPath().getParent());
        Files.write(diskAsset.toPath(), "disk".getBytes(StandardCharsets.UTF_8));
        LocalRef<URL> fileRef = new LocalRef<URL>() {
            private URL value = diskAsset.toURI().toURL();
            @Override public URL get() { return value; }
            @Override public void set(URL value) { this.value = value; }
        };
        assertTrue((Boolean) validate.invoke(probe, diskAsset, "/assets/test/Exact.png", fileRef));
        assertFalse((Boolean) validate.invoke(probe, diskAsset, "/assets/test/exact.png", fileRef));
    }

    private static boolean query(Probe probe, ResourceLocation location) {
        CallbackInfoReturnable<Boolean> result = new CallbackInfoReturnable<>("resourceExists", true);
        probe.resourceExists(location, result);
        return result.getReturnValueZ();
    }

    private static class Probe extends MixinDefaultResourcePack {
        private int opened;
        private int closed;
        private boolean present = true;

        @Override
        protected InputStream getResourceStream(ResourceLocation location) {
            opened++;
            if (!present) {
                return null;
            }
            return new ByteArrayInputStream(new byte[]{1}) {
                @Override
                public void close() throws IOException {
                    closed++;
                    super.close();
                }
            };
        }
    }
}
