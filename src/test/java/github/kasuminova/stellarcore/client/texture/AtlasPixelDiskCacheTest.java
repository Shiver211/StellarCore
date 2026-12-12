package github.kasuminova.stellarcore.client.texture;

import net.minecraft.client.resources.data.AnimationFrame;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import org.junit.Test;
import github.kasuminova.stellarcore.client.cache.ParallelChunkCodec;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Path;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.Assert.*;

public class AtlasPixelDiskCacheTest {

    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void streamAtlasMatchesReferenceBytesAndMipPixels() throws Exception {
        int[][] levels = AtlasPixelDiskCache.allocateAtlasPyramid(1024, 1024, 4);
        for (int[] level : levels) {
            for (int i = 0; i < level.length; i++) level[i] = 0xff000000 | (i * 31 & 0xffff);
        }
        Path file = tmp.newFolder().toPath().resolve("atlas.dat");
        ParallelChunkCodec.writeStream(file, 23, 1, "fp", out -> AtlasPixelDiskCache.encodeAtlas(
                out, 1024, 1024, 4, levels, Collections.emptyList(), Collections.emptyList()));
        ParallelChunkCodec.CompressedBlob blob = ParallelChunkCodec.readCompressed(file, 23, 1);
        assertArrayEquals(AtlasPixelDiskCache.encodeAtlas(1024, 1024, 4, levels,
                Collections.emptyList(), Collections.emptyList()), blob.decompress());
        try (java.io.DataInputStream in = blob.openStream()) {
            AtlasPixelDiskCache.DecodedAtlas decoded = AtlasPixelDiskCache.decodeAtlas(in);
            for (int i = 0; i < levels.length; i++) assertArrayEquals(levels[i], decoded.atlasMipLevels[i]);
        }
    }

    @Test
    public void blitSliceAndCodecRoundTrip() throws Exception {
        int atlasW = 64;
        int atlasH = 32;
        int mips = 3;
        int[][] atlas = AtlasPixelDiskCache.allocateAtlasPyramid(atlasW, atlasH, mips);

        // Create synthetic 16x16 sprite placed at (16, 16) with 4 mip levels
        int[][] frame0 = new int[mips + 1][];
        for (int lvl = 0; lvl <= mips; lvl++) {
            int w = 16 >> lvl;
            int h = 16 >> lvl;
            frame0[lvl] = new int[w * h];
            for (int i = 0; i < frame0[lvl].length; i++) {
                frame0[lvl][i] = (0xFF << 24) | (lvl << 16) | i;
            }
        }
        AtlasPixelDiskCache.blitSpriteToAtlas(frame0, 16, 16, 16, 16, atlas, atlasW, atlasH, mips);

        // Verify slicing recovers bit-identical mipmap levels
        int[][] sliced = AtlasPixelDiskCache.sliceSpriteFromAtlas(atlas, atlasW, atlasH, mips, 16, 16, 16, 16);
        for (int lvl = 0; lvl <= mips; lvl++) {
            assertArrayEquals("Mip level " + lvl, frame0[lvl], sliced[lvl]);
        }

        // Verify binary encode/decode including animated sprite metadata + extra frame + missing sprites
        AnimationMetadataSection anim = new AnimationMetadataSection(
                Arrays.asList(new AnimationFrame(0, 5), new AnimationFrame(1)),
                16, 16, 2, true
        );
        int[][][] extra = new int[][][]{frame0};
        List<AtlasPixelDiskCache.SpriteCapture> captures = Collections.singletonList(
                new AtlasPixelDiskCache.SpriteCapture("minecraft:blocks/water", 16, 16, 16, 16, (byte) 2, anim, 2, extra)
        );
        byte[] encoded = AtlasPixelDiskCache.encodeAtlas(atlasW, atlasH, mips, atlas, captures, Collections.singletonList("mod:missing_tex"));
        AtlasPixelDiskCache.DecodedAtlas decoded = AtlasPixelDiskCache.decodeAtlas(encoded);

        assertEquals(atlasW, decoded.atlasWidth);
        assertEquals(atlasH, decoded.atlasHeight);
        assertEquals(mips, decoded.mipmapLevels);
        assertArrayEquals(new String[]{"mod:missing_tex"}, decoded.missingNames);
        assertEquals(1, decoded.metaByName.size());

        AtlasPixelDiskCache.SpriteMeta meta = decoded.metaByName.get("minecraft:blocks/water");
        assertNotNull(meta);
        assertEquals((byte) 2, meta.transparencyOrdinal);
        assertEquals(2, meta.frameCount);
        assertNotNull(meta.animation);
        assertTrue(meta.animation.isInterpolate());
        assertEquals(5, meta.animation.getFrameTimeSingle(0));
        assertEquals(2, meta.animation.getFrameTimeSingle(1));
        assertNotNull(meta.extraFrames);
        assertEquals(1, meta.extraFrames.length);
        assertArrayEquals(frame0[0], meta.extraFrames[0][0]);

        for (int lvl = 0; lvl <= mips; lvl++) {
            assertArrayEquals(atlas[lvl], decoded.atlasMipLevels[lvl]);
        }

        // Verify header key changes when sprite set or mip levels change
        String h1 = AtlasPixelDiskCache.hashSpriteNames(new HashSet<>(Arrays.asList("a", "b")));
        String h2 = AtlasPixelDiskCache.hashSpriteNames(new HashSet<>(Arrays.asList("b", "a")));
        String h3 = AtlasPixelDiskCache.hashSpriteNames(new HashSet<>(Arrays.asList("a", "b", "c")));
        assertEquals(h1, h2);
        assertNotEquals(h1, h3);
    }
}
