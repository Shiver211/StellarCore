package github.kasuminova.stellarcore.client.model;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class ModelRejectionCacheFile {
    private static final int MAGIC = 0x43544d52; // CTMR，兼容 gc2.20 写出的 CTM 文件。
    private static final int VERSION = 1;
    private static final int MAX_ENTRIES = 1_000_000;

    private ModelRejectionCacheFile() {}

    static Map<String, String> read(Path file, String loaderVersion) throws IOException {
        try (InputStream raw = Files.newInputStream(file);
             DataInputStream input = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw)))) {
            if (input.readInt() != MAGIC || input.readInt() != VERSION || !loaderVersion.equals(input.readUTF())) {
                return Collections.emptyMap();
            }
            int count = input.readInt();
            if (count < 0 || count > MAX_ENTRIES) throw new IOException("Invalid model cache entry count: " + count);
            Map<String, String> entries = new HashMap<>();
            for (int i = 0; i < count; i++) entries.put(input.readUTF(), input.readUTF());
            if (input.read() != -1) throw new IOException("Unexpected data at the end of the model cache");
            return entries;
        }
    }

    static void write(Path file, String loaderVersion, Map<String, String> entries) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "stellarcore-model-", ".tmp");
        try {
            try (OutputStream raw = Files.newOutputStream(temporary);
                 DataOutputStream output = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(raw)))) {
                output.writeInt(MAGIC);
                output.writeInt(VERSION);
                output.writeUTF(loaderVersion);
                output.writeInt(entries.size());
                for (Map.Entry<String, String> entry : entries.entrySet()) {
                    output.writeUTF(entry.getKey());
                    output.writeUTF(entry.getValue());
                }
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
