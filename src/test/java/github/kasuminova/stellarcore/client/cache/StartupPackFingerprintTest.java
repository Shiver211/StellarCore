package github.kasuminova.stellarcore.client.cache;

import net.minecraft.client.resources.DefaultResourcePack;
import net.minecraft.client.resources.FolderResourcePack;
import net.minecraft.client.resources.LegacyV2Adapter;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.client.FMLFileResourcePack;
import net.minecraftforge.fml.common.DummyModContainer;
import net.minecraftforge.fml.common.ModMetadata;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import vazkii.quark.vanity.client.emotes.CustomEmoteIconResourcePack;
import vazkii.quark.vanity.feature.EmoteSystem;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class StartupPackFingerprintTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void legacyAdapterUsesUnderlyingPackAndRejectsUnknownDelegates() throws Exception {
        Path root = tmp.newFolder("legacy").toPath();
        DefaultResourcePack pack = new DefaultResourcePack(null);
        String original = StartupPackFingerprint.stampResourcePack(pack, root, new HashMap<>());
        assertNotNull(original);
        LegacyV2Adapter wrapped = new LegacyV2Adapter(new LegacyV2Adapter(pack));
        assertEquals(original, StartupPackFingerprint.stampResourcePack(wrapped, root, new HashMap<>()));
        LegacyV2Adapter unknown = new LegacyV2Adapter(new GeneratedPack(root));
        assertNull(StartupPackFingerprint.stampResourcePack(unknown, root, new HashMap<>()));
    }

    @Test
    public void quarkUsesLiveEmoteDirectoryEvenWhenConstructedBeforeInitialization() throws Exception {
        Path root = tmp.newFolder("quark").toPath();
        Path fallback = Files.createDirectories(root.resolve("config/quark_emotes"));
        CustomEmoteIconResourcePack pack = new CustomEmoteIconResourcePack();
        LegacyV2Adapter wrapped = new LegacyV2Adapter(pack);
        String empty = StartupPackFingerprint.stampResourcePack(pack, root, new HashMap<>());
        assertNotNull(empty);
        Files.write(fallback.resolve("test.png"), new byte[]{1});
        assertNotEquals(empty, StartupPackFingerprint.stampResourcePack(pack, root, new HashMap<>()));
        try {
            EmoteSystem.emotesDir = tmp.newFolder("custom_emotes");
            assertEquals(empty, StartupPackFingerprint.stampResourcePack(wrapped, root, new HashMap<>()));
            Files.write(EmoteSystem.emotesDir.toPath().resolve("icon.png"), new byte[]{2});
            assertNotEquals(empty, StartupPackFingerprint.stampResourcePack(wrapped, root, new HashMap<>()));
        } finally {
            EmoteSystem.emotesDir = null;
        }
    }

    @Test
    public void hammerAndSolarTrackGeneratedAssetsInStableOrder() throws Exception {
        Path root = tmp.newFolder("generated").toPath();
        GeneratedPack pack = new GeneratedPack(root);
        ResourceLocation first = new ResourceLocation("demo:blockstates/a.json");
        ResourceLocation second = new ResourceLocation("demo:blockstates/b.json");
        Path a = root.resolve("assets/demo/blockstates/a.json");
        Files.createDirectories(a.getParent());
        Files.write(a, new byte[]{1});
        Files.write(a.resolveSibling("b.json"), new byte[]{2});
        String hammer = "com.zeitheron.hammercore.api.inconnect.EmptyModelPack";
        String solar = "tk.zeitheron.solarflux.client.SolarFluxResourcePack";
        pack.resources.add(first);
        pack.resources.add(second);
        String original = StartupPackFingerprint.modPackStamp(hammer, pack, new HashMap<>());
        assertNotNull(original);
        pack.resources.remove(first);
        assertNotEquals(original, StartupPackFingerprint.modPackStamp(hammer, pack, new HashMap<>()));
        pack.resources.add(first);
        assertEquals(original, StartupPackFingerprint.modPackStamp(hammer, pack, new HashMap<>()));

        pack.resourceMap.put(first, true);
        pack.resourceMap.put(second, true);
        pack.resourceMap.put(new ResourceLocation("demo:textures/optional.png.mcmeta"), false);
        assertEquals(original, StartupPackFingerprint.modPackStamp(solar, pack, new HashMap<>()));
        Files.write(a, new byte[]{3});
        assertNotEquals(original, StartupPackFingerprint.modPackStamp(solar, pack, new HashMap<>()));
        assertNull(StartupPackFingerprint.stampResourcePack(pack, root, new HashMap<>()));
    }

    @Test
    public void generatedTierAssetsIgnoreTimestampsButTrackSameSizeEdits() throws Exception {
        Path root = tmp.newFolder("game").toPath();
        GeneratedPack pack = new GeneratedPack(root);
        String tiers = "com.jerry.mekextras.client.resource.TierResourcePack";
        Path file = pack.assetsRootPath.resolve("models/item/tier.json");
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[]{1});
        String models = StartupPackFingerprint.modPackStamp(tiers, pack, new HashMap<>());
        assertNotNull(models);
        FileTime changed = FileTime.fromMillis(1234567890000L);
        Files.setLastModifiedTime(file, changed);
        assertEquals(models, StartupPackFingerprint.modPackStamp(tiers, pack, new HashMap<>()));

        Files.write(file, new byte[]{3});
        Files.setLastModifiedTime(file, changed);
        assertNotEquals(models, StartupPackFingerprint.modPackStamp(tiers, pack, new HashMap<>()));
    }

    @Test
    public void skinBootstrapRepackDoesNotInvalidateEngineOrWrappedResourcePack() throws Exception {
        Path root = tmp.newFolder("skin").toPath();
        Path jar = root.resolve("CustomSkinLoader/Core/CustomSkinLoader-Common.jar");
        Files.createDirectories(jar.getParent());
        ModMetadata metadata = new ModMetadata();
        metadata.modId = "customskinloader";
        metadata.name = "CustomSkinLoader";
        DummyModContainer mod = new DummyModContainer(metadata) {
            @Override public java.io.File getSource() { return jar.toFile(); }
        };
        try (FMLFileResourcePack pack = new FMLFileResourcePack(mod)) {
            LegacyV2Adapter wrapped = new LegacyV2Adapter(pack);
            String engine = StartupPackFingerprint.fastPathStamp(jar, new HashMap<>());
            String resource = StartupPackFingerprint.stampResourcePack(wrapped, root, new HashMap<>());
            assertNotNull(resource);
            Files.write(jar, new byte[]{1});
            assertEquals(engine, StartupPackFingerprint.fastPathStamp(jar, new HashMap<>()));
            Files.write(jar, new byte[]{2, 3});
            assertEquals(engine, StartupPackFingerprint.fastPathStamp(jar, new HashMap<>()));
            assertEquals(resource, StartupPackFingerprint.stampResourcePack(pack, root, new HashMap<>()));
        }
        Path other = root.resolve(jar.getFileName());
        Files.write(other, new byte[]{1});
        String stamp = StartupPackFingerprint.fastPathStamp(other, new HashMap<>());
        Files.write(other, new byte[]{2, 3});
        assertNotEquals(stamp, StartupPackFingerprint.fastPathStamp(other, new HashMap<>()));
    }

    private static final class GeneratedPack extends FolderResourcePack {
        private final Set<ResourceLocation> resources = new LinkedHashSet<>();
        private final Map<ResourceLocation, Boolean> resourceMap = new HashMap<>();
        private final Path assetsRootPath;

        GeneratedPack(Path root) {
            super(root.toFile());
            assetsRootPath = root.resolve("assets/mekanism_extras");
        }
    }

    @Test
    public void directoryHashIgnoresLangAndPackMcmetaButTracksModelsAndTextures() throws Exception {
        Path root = tmp.newFolder("resources").toPath();
        Files.write(root.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":3}}".getBytes(StandardCharsets.UTF_8));
        Path langFile = root.resolve("thaumcraft/lang/zh_cn.lang");
        Files.createDirectories(langFile.getParent());
        Files.write(langFile, "a=b\n".getBytes(StandardCharsets.UTF_8));

        Path modelFile = root.resolve("modid/models/item/test.json");
        Files.createDirectories(modelFile.getParent());
        Files.write(modelFile, "{}".getBytes(StandardCharsets.UTF_8));

        String h1 = StartupPackFingerprint.hashDirectoryTree(root);

        // Rewriting pack.mcmeta and lang files must NOT invalidate the model/texture fingerprint
        Files.write(root.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":3,\"description\":\"changed\"}}".getBytes(StandardCharsets.UTF_8));
        Files.write(langFile, "a=changed_value\n".getBytes(StandardCharsets.UTF_8));
        String h2 = StartupPackFingerprint.hashDirectoryTree(root);
        assertEquals(h1, h2);

        // Changing a model JSON or adding a texture PNG MUST invalidate the fingerprint
        Files.write(modelFile, "{\"parent\":\"item/generated\"}".getBytes(StandardCharsets.UTF_8));
        String h3 = StartupPackFingerprint.hashDirectoryTree(root);
        assertNotEquals(h1, h3);

        Path texFile = root.resolve("modid/textures/blocks/stone.png");
        Files.createDirectories(texFile.getParent());
        Files.write(texFile, new byte[]{1, 2, 3, 4});
        String h4 = StartupPackFingerprint.hashDirectoryTree(root);
        assertNotEquals(h3, h4);
    }
}
