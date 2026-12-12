package github.kasuminova.stellarcore.client.cache;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.Assert.*;

public class ParallelChunkCodecTest {

    @Test(expected = IOException.class)
    public void replacedFileCannotReusePreloadedHeader() throws Exception {
        Path file = tmp.newFile().toPath();
        ParallelChunkCodec.writeAtomic(file, 1, 1, "old", new byte[]{1});
        ParallelChunkCodec.CompressedBlob old = ParallelChunkCodec.readCompressed(file, 1, 1);
        ParallelChunkCodec.writeAtomic(file, 1, 1, "new", new byte[]{2});
        old.decompress();
    }

    @Test(expected = IOException.class)
    public void truncatedLastChunkFailsDuringRead() throws Exception {
        Path file = tmp.newFile().toPath();
        ParallelChunkCodec.writeAtomic(file, 1, 1, "fp", new byte[2 * 1024 * 1024 + 1]);
        ParallelChunkCodec.CompressedBlob blob = ParallelChunkCodec.readCompressed(file, 1, 1);
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
            channel.truncate(Files.size(file) - 1);
        }
        blob.decompress();
    }

    @Test
    public void streamingWindowWrapsAndKeepsExactChunkBoundary() throws Exception {
        Path file = tmp.newFolder().toPath().resolve("window.dat");
        byte[] input = new byte[2 * 1024 * 1024];
        new Random(42L).nextBytes(input);
        int size = ParallelChunkCodec.writeStream(file, 1, 2, "engine:pack", out -> {
            for (int i = 0; i < 11; i++) {
                input[0] = (byte) i;
                out.write(input, 0, 37);
                out.write(input, 37, input.length - 37);
            }
        });
        assertEquals(input.length * 11, size);
        assertNull(ParallelChunkCodec.readCompressed(file, 1, 2, "old:"));
        ParallelChunkCodec.CompressedBlob blob = ParallelChunkCodec.readCompressed(file, 1, 2, "engine:");
        assertNotNull(blob);
        byte[] actual = new byte[input.length];
        try (DataInputStream stream = blob.openStream()) {
            for (int i = 0; i < 11; i++) {
                stream.readFully(actual);
                input[0] = (byte) i;
                assertArrayEquals(input, actual);
            }
            assertEquals(-1, stream.read());
        }
    }

    @Test
    public void failedWritePreservesPreviousSnapshot() throws Exception {
        Path file = tmp.newFolder().toPath().resolve("atomic.dat");
        byte[] original = {1, 2, 3};
        ParallelChunkCodec.writeAtomic(file, 1, 1, "before", original);
        try {
            ParallelChunkCodec.writeStream(file, 1, 1, "after", out -> {
                out.write(new byte[3 * 1024 * 1024]);
                throw new IOException("interrupted capture");
            });
            fail("Expected write failure");
        } catch (IOException expected) {
            assertEquals("interrupted capture", expected.getMessage());
        }
        ParallelChunkCodec.CompressedBlob kept = ParallelChunkCodec.readCompressed(file, 1, 1);
        assertEquals("before", kept.headerKey());
        assertArrayEquals(original, kept.decompress());
        assertEquals(1, file.getParent().toFile().list().length);
    }

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void roundTripMultiChunkAndInvalidHeader() throws Exception {
        Path file = tmp.newFolder().toPath().resolve("multi.dat");
        // > 2 chunks (5 MiB) to exercise ForkJoinPool parallel deflate & inflate
        byte[] payload = new byte[5 * 1024 * 1024 + 123];
        Random rng = new Random(42L);
        for (int i = 0; i < payload.length; i += 4) {
            int val = (i % 1024 < 512) ? (i & 0xFF) : rng.nextInt();
            payload[i] = (byte) val;
            if (i + 1 < payload.length) payload[i + 1] = (byte) (val >> 8);
            if (i + 2 < payload.length) payload[i + 2] = (byte) (val >> 16);
            if (i + 3 < payload.length) payload[i + 3] = (byte) (val >> 24);
        }

        ParallelChunkCodec.writeAtomic(file, 0x5343424D, 1, "fp-test-123", payload);

        ParallelChunkCodec.CompressedBlob blob = ParallelChunkCodec.readCompressed(file, 0x5343424D, 1);
        assertNotNull(blob);
        assertEquals("fp-test-123", blob.headerKey());
        assertEquals(payload.length, blob.totalLength());
        assertArrayEquals(payload, blob.decompress());

        // Magic or version mismatch returns null cleanly
        assertNull(ParallelChunkCodec.readCompressed(file, 0x11223344, 1));
        assertNull(ParallelChunkCodec.readCompressed(file, 0x5343424D, 2));
    }

    @Test
    public void emptyPayloadRoundTrip() throws Exception {
        Path file = tmp.newFolder().toPath().resolve("empty.dat");
        ParallelChunkCodec.writeAtomic(file, 0x53434150, 1, "empty", new byte[0]);
        ParallelChunkCodec.CompressedBlob blob = ParallelChunkCodec.readCompressed(file, 0x53434150, 1);
        assertNotNull(blob);
        assertEquals(0, blob.decompress().length);
    }
}
