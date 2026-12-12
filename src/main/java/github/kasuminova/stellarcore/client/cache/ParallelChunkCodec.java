package github.kasuminova.stellarcore.client.cache;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ForkJoinPool;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * 并行分块压缩编解码器（纯 JDK Deflater/Inflater，无额外三方依赖）。
 * 将大块二进制负载切分为独立 2 MiB 分块并在 ForkJoinPool 上并行压缩/解压，
 * 同时通过临时文件原子替换防止后台写盘中断导致缓存损坏。
 */
public final class ParallelChunkCodec {

    private static final int DEFAULT_CHUNK_SIZE = 2 * 1024 * 1024;
    private static final int MAX_UNCOMPRESSED_SIZE = 1536 * 1024 * 1024;
    private static final int MAX_CHUNKS = MAX_UNCOMPRESSED_SIZE / DEFAULT_CHUNK_SIZE;
    private static final int WINDOW = Math.max(2, Math.min(8, ForkJoinPool.getCommonPoolParallelism()));

    private ParallelChunkCodec() {}

    public static void writeAtomic(Path target, int magic, int version, String headerKey, byte[] payload) throws IOException {
        writeAtomic(target, magic, version, headerKey, payload, payload.length);
    }

    public static void writeAtomic(Path target, int magic, int version, String headerKey, byte[] payload, int payloadLength) throws IOException {
        if (payloadLength < 0 || payloadLength > payload.length) {
            throw new IllegalArgumentException("Invalid payloadLength: " + payloadLength);
        }
        writeStream(target, magic, version, headerKey, stream -> stream.write(payload, 0, payloadLength));
    }

    @FunctionalInterface
    public interface Encoder {
        void write(DataOutputStream stream) throws IOException;
    }

    public static int writeStream(Path target, int magic, int version, String headerKey, Encoder encoder) throws IOException {
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.toAbsolutePath().getParent(), "stellarcore-", ".tmp");
        boolean moved = false;
        int length;
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE);
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel), 65536))) {
                out.writeInt(magic);
                out.writeInt(version);
                out.writeUTF(headerKey);
                int sizeOffset = out.size();
                out.writeLong(0L);
                ChunkOutput chunks = new ChunkOutput(out);
                DataOutputStream stream = new DataOutputStream(new BufferedOutputStream(chunks, 65536));
                encoder.write(stream);
                stream.flush();
                chunks.finish();
                length = stream.size();
                out.flush();
                channel.position(sizeOffset);
                out.writeInt(length);
                out.writeInt(chunks.count);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            return length;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 预加载只校验文件头；打开流时重新核对，防止期间被另一份快照替换。 */
    public static CompressedBlob readCompressed(Path file, int magic, int version) throws IOException {
        return readCompressed(file, magic, version, "");
    }

    public static CompressedBlob readCompressed(Path file, int magic, int version, String keyPrefix) throws IOException {
        if (!Files.isRegularFile(file)) return null;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(file), 1024))) {
            if (in.readInt() != magic || in.readInt() != version) return null;
            String key = in.readUTF();
            if (!key.startsWith(keyPrefix)) return null;
            int length = in.readInt();
            int count = in.readInt();
            if (length < 0 || length > MAX_UNCOMPRESSED_SIZE || count != (length + DEFAULT_CHUNK_SIZE - 1) / DEFAULT_CHUNK_SIZE) return null;
            return new CompressedBlob(file, magic, version, key, length, count);
        } catch (EOFException e) {
            return null;
        }
    }

    public static final class CompressedBlob {
        private final Path file;
        private final int magic, version, totalLength, chunkCount;
        private final String headerKey;

        private CompressedBlob(Path file, int magic, int version, String key, int length, int count) {
            this.file = file;
            this.magic = magic;
            this.version = version;
            this.headerKey = key;
            this.totalLength = length;
            this.chunkCount = count;
        }

        public String headerKey() { return headerKey; }
        public int totalLength() { return totalLength; }

        public DataInputStream openStream() throws IOException {
            DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(file), 65536));
            try {
                if (in.readInt() != magic || in.readInt() != version || !headerKey.equals(in.readUTF())
                        || in.readInt() != totalLength || in.readInt() != chunkCount) {
                    throw new IOException("Cache changed after preload");
                }
                return new DataInputStream(new java.io.BufferedInputStream(new ChunkInput(in, totalLength), 65536));
            } catch (IOException | RuntimeException e) {
                in.close();
                throw e;
            }
        }

        public byte[] decompress() throws IOException {
            try (DataInputStream in = openStream()) {
                byte[] output = new byte[totalLength];
                in.readFully(output);
                return output;
            }
        }
    }

    // 按提交顺序写盘，仅在窗口满时等待并复用最老任务的输入缓冲。
    private static final class ChunkOutput extends OutputStream {
        private final DataOutputStream out;
        private final ArrayDeque<CompletableFuture<byte[]>> jobs = new ArrayDeque<>();
        private final ArrayDeque<byte[]> buffers = new ArrayDeque<>();
        private byte[] buffer;
        private int used, count;

        ChunkOutput(DataOutputStream out) { this.out = out; }

        @Override public void write(int value) throws IOException {
            ensureBuffer();
            buffer[used++] = (byte) value;
        }

        @Override public void write(byte[] src, int off, int len) throws IOException {
            while (len > 0) {
                ensureBuffer();
                int n = Math.min(len, buffer.length - used);
                System.arraycopy(src, off, buffer, used, n);
                off += n;
                used += n;
                len -= n;
            }
        }

        private void ensureBuffer() throws IOException {
            if (buffer != null && used < buffer.length) return;
            if (used != 0) submit();
            if (count == MAX_CHUNKS) throw new IOException("Cache payload too large");
            buffer = jobs.size() == WINDOW ? drain(DEFAULT_CHUNK_SIZE) : new byte[DEFAULT_CHUNK_SIZE];
        }

        private void submit() {
            byte[] data = buffer;
            int size = used;
            buffers.add(data);
            jobs.add(CompletableFuture.supplyAsync(() -> deflateChunk(data, 0, size)));
            used = 0;
            count++;
        }

        private byte[] drain(int size) throws IOException {
            byte[] compressed = await(jobs.remove());
            out.writeInt(size);
            out.writeInt(compressed.length);
            out.write(compressed);
            return buffers.remove();
        }

        void finish() throws IOException {
            int tail = used;
            if (tail > 0) submit();
            while (!jobs.isEmpty()) drain(jobs.size() == 1 ? tail : DEFAULT_CHUNK_SIZE);
        }
    }

    private static final class ChunkInput extends InputStream {
        private final DataInputStream in;
        private final ArrayDeque<CompletableFuture<byte[]>> jobs = new ArrayDeque<>();
        private int remaining, unread, pos, limit;
        private byte[] current;

        ChunkInput(DataInputStream in, int length) throws IOException {
            this.in = in;
            remaining = unread = length;
            while (unread > 0 && jobs.size() < WINDOW) submit(null);
        }

        private void submit(byte[] reusable) throws IOException {
            int n = in.readInt();
            int encoded = in.readInt();
            if (n != Math.min(DEFAULT_CHUNK_SIZE, unread) || encoded <= 0 || encoded > n + 65536) {
                throw new IOException("Invalid cache chunk length");
            }
            byte[] compressed = new byte[encoded];
            in.readFully(compressed);
            unread -= n;
            jobs.add(CompletableFuture.supplyAsync(() -> {
                byte[] dst = reusable != null ? reusable : new byte[n];
                try {
                    inflateChunk(compressed, dst, 0, n);
                    return dst;
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }));
        }

        private boolean ready() throws IOException {
            if (pos < limit) return true;
            if (remaining == 0) return false;
            if (current != null && unread > 0) submit(current);
            current = await(jobs.remove());
            limit = Math.min(DEFAULT_CHUNK_SIZE, remaining);
            remaining -= limit;
            pos = 0;
            return true;
        }

        @Override public void close() throws IOException {
            jobs.clear();
            in.close();
        }

        @Override public int read() throws IOException {
            return ready() ? current[pos++] & 255 : -1;
        }

        @Override public int read(byte[] dest, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (!ready()) return -1;
            int n = Math.min(len, limit - pos);
            System.arraycopy(current, pos, dest, off, n);
            pos += n;
            return n;
        }
    }

    private static byte[] await(CompletableFuture<byte[]> job) throws IOException {
        try {
            return job.join();
        } catch (CompletionException e) {
            throw new IOException("Cache chunk failed", e.getCause());
        }
    }

    private static byte[] deflateChunk(byte[] src, int offset, int length) {
        Deflater deflater = new Deflater(Deflater.BEST_SPEED, true);
        try {
            deflater.setInput(src, offset, length);
            deflater.finish();
            byte[] buf = new byte[Math.max(1024, Math.min(length + 128, length / 2 + 1024))];
            int pos = 0;
            while (!deflater.finished()) {
                if (pos == buf.length) {
                    byte[] grown = new byte[buf.length + Math.max(4096, buf.length >> 1)];
                    System.arraycopy(buf, 0, grown, 0, pos);
                    buf = grown;
                }
                int n = deflater.deflate(buf, pos, buf.length - pos);
                if (n == 0 && deflater.needsInput()) {
                    break;
                }
                pos += n;
            }
            if (pos == buf.length) {
                return buf;
            }
            byte[] exact = new byte[pos];
            System.arraycopy(buf, 0, exact, 0, pos);
            return exact;
        } finally {
            deflater.end();
        }
    }

    private static void inflateChunk(byte[] compressed, byte[] dest, int destOffset, int expectedLength) throws IOException {
        Inflater inflater = new Inflater(true);
        try {
            inflater.setInput(compressed);
            int written = 0;
            while (written < expectedLength) {
                int n = inflater.inflate(dest, destOffset + written, expectedLength - written);
                if (n == 0) {
                    if (inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                }
                written += n;
            }
            if (written != expectedLength || !inflater.finished() || inflater.getRemaining() != 0) {
                throw new IOException("Corrupted compressed chunk: expected " + expectedLength + " bytes, got " + written);
            }
        } catch (DataFormatException e) {
            throw new IOException("Corrupted compressed chunk", e);
        } finally {
            inflater.end();
        }
    }

}
