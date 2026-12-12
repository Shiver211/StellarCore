package github.kasuminova.stellarcore.client.model;

import github.kasuminova.stellarcore.client.model.ModelStartupCache.Kind;
import net.minecraft.client.resources.FallbackResourceManager;
import net.minecraft.client.resources.FileResourcePack;
import net.minecraft.client.resources.FolderResourcePack;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.SimpleReloadableResourceManager;
import net.minecraft.client.resources.data.MetadataSerializer;
import net.minecraft.util.ResourceLocation;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class ModelStartupCacheTest {
    private static final ResourceLocation MODEL = new ResourceLocation("demo:models/item/gear.json");
    private static final ResourceLocation MISSING = new ResourceLocation("demo:models/item/missing.json");
    private static final String ENTRY = "assets/demo/models/item/gear.json";

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void normalizesCtmModelLocations() {
        assertEquals(MODEL, ModelStartupCache.modelFile(new ResourceLocation("demo:item/gear")));
        assertEquals(MODEL, ModelStartupCache.modelFile(new ResourceLocation("demo:models/item/gear")));
    }

    @Test public void survivesRestartAndStopsAfterEachPhase() throws Exception {
        Path file = temporary.getRoot().toPath().resolve("cache/models.dat");
        IResourceManager manager = new SimpleReloadableResourceManager(new MetadataSerializer());
        IResourceManager other = new SimpleReloadableResourceManager(new MetadataSerializer());
        ModelStartupCache.Session cold = new ModelStartupCache.Session(manager,
                Collections.singletonMap(Kind.CTM, new ModelStartupCache.Store(Kind.CTM, file, "ctm1")),
                path -> MODEL.equals(path) ? "pack1" : null);
        ModelStartupCache.Phase blocks = cold.beginPhase();
        ModelStartupCache.Rejections ctm = ModelStartupCache.active(Kind.CTM, manager);
        assertNotNull(ctm);
        assertNull(ModelStartupCache.active(Kind.CTM, other));
        assertNull(ModelStartupCache.active(Kind.LIB_NINE, manager));
        assertFalse(ctm.tryReject(MODEL));
        ctm.record(MODEL);
        ctm.record(MISSING);
        assertEquals("ctm{hits=0, misses=1, hitRate=0%}", blocks.finish());
        assertNull(ModelStartupCache.active(Kind.CTM, manager));
        assertNull(ModelStartupCache.activeForClient(Kind.CTM));
        cold.save().join();
        assertEquals(Collections.singletonMap(MODEL.toString(), "pack1"), ModelRejectionCacheFile.read(file, "ctm1"));

        Map<Kind, ModelStartupCache.Store> persisted = Collections.singletonMap(Kind.CTM,
                new ModelStartupCache.Store(Kind.CTM, file, "ctm1"));
        ModelStartupCache.Phase warm = new ModelStartupCache.Session(manager, persisted, path -> "pack1").beginPhase();
        assertTrue(ModelStartupCache.active(Kind.CTM, manager).tryReject(MODEL));
        assertFalse(ModelStartupCache.active(Kind.CTM, manager).tryReject(MISSING));
        assertEquals("ctm{hits=1, misses=1, hitRate=50%}", warm.finish());
        ModelStartupCache.Phase stale = new ModelStartupCache.Session(manager, persisted, path -> "pack2").beginPhase();
        assertFalse(ModelStartupCache.active(Kind.CTM, manager).tryReject(MODEL));
        stale.finish();
        assertNull(ModelStartupCache.active(Kind.CTM, manager));
    }

    @Test public void keepsTheGc220CtmPathHeaderAndResourceStamp() throws Exception {
        Path gameDir = temporary.getRoot().toPath();
        Path archive = createZip("ctm.jar", "{}");
        String oldVersion = ModelPackStamp.archiveStamp(archive) + '\n' + Charset.defaultCharset().name();
        Path oldFile = gameDir.resolve("cache/stellarcore-ctm-model-rejections.dat");
        Files.createDirectories(oldFile.getParent());
        try (FileResourcePack models = new FileResourcePack(archive.toFile())) {
            ModelPackStamp.PackOrder order = new ModelPackStamp.PackOrder(Collections.singletonList(models),
                    p -> ModelPackStamp.archiveStamp(archive));
            // 按 gc2.20 的布局写入，不使用新版本的写入器。
            try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(oldFile)))) {
                out.writeInt(0x43544d52);
                out.writeInt(1);
                out.writeUTF(oldVersion);
                out.writeInt(1);
                out.writeUTF(MODEL.toString());
                out.writeUTF(order.resolve(MODEL));
            }
            assertEquals(oldFile, Kind.CTM.file(gameDir));
            assertEquals(oldVersion, Kind.CTM.version(archive));
            IResourceManager manager = new SimpleReloadableResourceManager(new MetadataSerializer());
            Map<Kind, ModelStartupCache.Store> stores = Collections.singletonMap(Kind.CTM,
                    new ModelStartupCache.Store(Kind.CTM, Kind.CTM.file(gameDir), Kind.CTM.version(archive)));
            ModelStartupCache.Session session = new ModelStartupCache.Session(manager, stores, order::resolve);
            ModelStartupCache.Phase phase = session.beginPhase();
            assertTrue(ModelStartupCache.active(Kind.CTM, manager).tryReject(MODEL));
            phase.finish();
            byte[] before = Files.readAllBytes(oldFile);
            session.save().join();
            assertArrayEquals(before, Files.readAllBytes(oldFile));
        }
    }

    @Test public void keepsLoaderRejectionsAndPhaseCountersIndependent() throws Exception {
        Path gameDir = temporary.getRoot().toPath();
        Path archive = createZip("both-loaders.jar", "{}");
        ModelRejectionCacheFile.write(Kind.CTM.file(gameDir), Kind.CTM.version(archive),
                Collections.singletonMap(MODEL.toString(), "pack"));
        assertTrue(ModelRejectionCacheFile.read(Kind.CTM.file(gameDir), Kind.LIB_NINE.version(archive)).isEmpty());
        IResourceManager manager = new SimpleReloadableResourceManager(new MetadataSerializer());
        Map<Kind, ModelStartupCache.Store> stores = new EnumMap<>(Kind.class);
        for (Kind kind : Arrays.asList(Kind.CTM, Kind.LIB_NINE)) {
            stores.put(kind, new ModelStartupCache.Store(kind, kind.file(gameDir), kind.version(archive)));
        }
        ModelStartupCache.Session session = new ModelStartupCache.Session(manager, stores, path -> "pack");
        ModelStartupCache.Phase blocks = session.beginPhase();
        assertTrue(ModelStartupCache.active(Kind.CTM, manager).tryReject(MODEL));
        assertFalse(ModelStartupCache.active(Kind.LIB_NINE, manager).tryReject(MODEL));
        assertEquals("ctm{hits=1, misses=0, hitRate=100%}; libnine{hits=0, misses=1, hitRate=0%}", blocks.finish());

        ModelStartupCache.Phase items = session.beginPhase();
        ModelStartupCache.active(Kind.LIB_NINE, manager).record(MISSING);
        assertEquals("ctm{hits=0, misses=0, hitRate=0%}; libnine{hits=0, misses=0, hitRate=0%}", items.finish());
        session.save().join();
        assertEquals(Collections.singletonMap(MODEL.toString(), "pack"),
                ModelRejectionCacheFile.read(Kind.CTM.file(gameDir), Kind.CTM.version(archive)));
        assertEquals(Collections.singletonMap(MISSING.toString(), "pack"),
                ModelRejectionCacheFile.read(Kind.LIB_NINE.file(gameDir), Kind.LIB_NINE.version(archive)));

        String previous = Kind.CTM.version(archive);
        Files.setLastModifiedTime(archive, FileTime.fromMillis(Files.getLastModifiedTime(archive).toMillis() - 60_000));
        assertNotEquals(previous, Kind.CTM.version(archive));
        assertTrue(ModelRejectionCacheFile.read(Kind.CTM.file(gameDir), Kind.CTM.version(archive)).isEmpty());
    }

    @Test public void invalidatesChangedArchivesAndPackOrder() throws Exception {
        Path baseFile = createZip("base.zip", "{}");
        Path highFile = createZip("high.zip", "{\"x\":1}");
        try (FileResourcePack base = new FileResourcePack(baseFile.toFile());
             FileResourcePack high = new FileResourcePack(highFile.toFile())) {
            FallbackResourceManager manager = new FallbackResourceManager(new MetadataSerializer());
            manager.addResourcePack(base);
            manager.addResourcePack(high);
            try (IResource resolved = manager.getResource(MODEL)) {
                assertEquals(high.getPackName(), resolved.getResourcePackName());
            }
            String first = new ModelPackStamp.PackOrder(Arrays.asList(base, high),
                    p -> ModelPackStamp.archiveStamp(p == base ? baseFile : highFile)).resolve(MODEL);
            String swapped = new ModelPackStamp.PackOrder(Arrays.asList(high, base),
                    p -> ModelPackStamp.archiveStamp(p == base ? baseFile : highFile)).resolve(MODEL);
            assertNotNull(first);
            assertNotNull(swapped);
            assertNotEquals(first, swapped);

            Files.setLastModifiedTime(highFile, FileTime.fromMillis(Files.getLastModifiedTime(highFile).toMillis() - 60_000));
            String modified = new ModelPackStamp.PackOrder(Arrays.asList(base, high),
                    p -> ModelPackStamp.archiveStamp(p == base ? baseFile : highFile)).resolve(MODEL);
            assertNotNull(modified);
            assertNotEquals(first, modified);
        }
    }

    @Test public void doesNotCacheDirectoryOverridesOrMetadata() throws Exception {
        Path archive = createZip("models.zip", "{}");
        Path directory = temporary.newFolder("override").toPath();
        FolderResourcePack override = new FolderResourcePack(directory.toFile());
        try (FileResourcePack models = new FileResourcePack(archive.toFile())) {
            ModelPackStamp.PackOrder order = new ModelPackStamp.PackOrder(Arrays.asList(models, override),
                    p -> p == models ? ModelPackStamp.archiveStamp(archive) : "");
            String stamp = order.resolve(MODEL);
            assertNotNull(stamp);
            Path overrideFile = directory.resolve(ENTRY);
            Files.createDirectories(overrideFile.getParent());
            Files.write(overrideFile, "{\"ctm_version\":1}".getBytes(StandardCharsets.UTF_8));
            assertNull(order.resolve(MODEL));
            Files.delete(overrideFile);
            assertEquals(stamp, order.resolve(MODEL));
            Files.createFile(directory.resolve(ENTRY + ".mcmeta"));
            assertNull(order.resolve(MODEL));
            assertNull(order.resolve(MISSING));
        }
    }

    @Test public void replacesFileAndIgnoresOlderOrDamagedCaches() throws Exception {
        Path file = temporary.getRoot().toPath().resolve("models.dat");
        Map<String, String> entries = Collections.singletonMap(MODEL.toString(), "pack");
        ModelRejectionCacheFile.write(file, "ctm1", Collections.singletonMap("demo:old", "pack"));
        ModelRejectionCacheFile.write(file, "ctm1", entries);
        assertEquals(entries, ModelRejectionCacheFile.read(file, "ctm1"));
        assertTrue(ModelRejectionCacheFile.read(file, "ctm2").isEmpty());

        byte[] data = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(data, data.length - 4));
        IResourceManager manager = new SimpleReloadableResourceManager(new MetadataSerializer());
        ModelStartupCache.Phase phase = new ModelStartupCache.Session(manager,
                Collections.singletonMap(Kind.CTM, new ModelStartupCache.Store(Kind.CTM, file, "ctm1")), path -> "pack").beginPhase();
        assertFalse(ModelStartupCache.active(Kind.CTM, manager).tryReject(MODEL));
        phase.finish();
    }

    private Path createZip(String name, String json) throws IOException {
        Path file = temporary.getRoot().toPath().resolve(name);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry(ENTRY));
            zip.write(json.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return file;
    }
}
