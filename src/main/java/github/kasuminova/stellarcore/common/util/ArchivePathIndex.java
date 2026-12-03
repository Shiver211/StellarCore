package github.kasuminova.stellarcore.common.util;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 模组归档的只读资产路径索引。
 * 用于在调用 {@code FileSystems.newFileSystem} 之前快速排除不含目标目录或文件的模组 JAR，
 * 避免多线程同时创建并关闭大量 {@code ZipFileSystem} 而在 {@code ZipFileSystemProvider.removeFileSystem} 上产生全局锁争抢。
 */
public final class ArchivePathIndex {

    private static final ArchivePathIndex FAILED = new ArchivePathIndex(Collections.emptySet(), new LongOpenHashSet(0), true);
    private static final Map<File, ArchivePathIndex> CACHE = new ConcurrentHashMap<>();

    private final Set<String> directories;
    private final LongOpenHashSet fileHashes;
    private final boolean failed;

    private ArchivePathIndex(final Set<String> directories, final LongOpenHashSet fileHashes, final boolean failed) {
        this.directories = directories;
        this.fileHashes = fileHashes;
        this.failed = failed;
    }

    /**
     * 判断归档是否可能存在指定目录或文件条目；非文件或读取异常时保守放行。
     */
    public static boolean mayContainPath(final File archive, final String path) {
        ArchivePathIndex index = getIndex(archive);
        if (index == null || index.failed) {
            return true;
        }
        String normalized = normalize(path);
        if (normalized.isEmpty()) {
            return true;
        }
        return index.directories.contains(normalized) || index.fileHashes.contains(hash64(normalized));
    }

    public static void clear() {
        CACHE.clear();
    }

    private static ArchivePathIndex getIndex(final File archive) {
        if (archive == null || !archive.isFile()) {
            return null;
        }
        return CACHE.computeIfAbsent(archive, ArchivePathIndex::scanArchive);
    }

    private static ArchivePathIndex scanArchive(final File archive) {
        Set<String> dirs = new HashSet<>();
        LongOpenHashSet files = new LongOpenHashSet();
        try (ZipFile zip = new ZipFile(archive)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = normalize(entry.getName());
                if (name.isEmpty() || name.endsWith(".class")) {
                    continue;
                }
                if (entry.isDirectory()) {
                    addDirectoryChain(dirs, name);
                } else {
                    files.add(hash64(name));
                    int lastSlash = name.lastIndexOf('/');
                    if (lastSlash > 0) {
                        addDirectoryChain(dirs, name.substring(0, lastSlash));
                    }
                }
            }
            return new ArchivePathIndex(dirs, files, false);
        } catch (IOException | SecurityException e) {
            return FAILED;
        }
    }

    private static void addDirectoryChain(final Set<String> dirs, final String dirPath) {
        String current = dirPath;
        while (!current.isEmpty() && dirs.add(current)) {
            int slash = current.lastIndexOf('/');
            if (slash <= 0) {
                break;
            }
            current = current.substring(0, slash);
        }
    }

    private static long hash64(final String value) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0, len = value.length(); i < len; i++) {
            h ^= value.charAt(i);
            h *= 0x100000001b3L;
        }
        return h;
    }

    private static String normalize(final String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String s = raw.indexOf('\\') >= 0 ? raw.replace('\\', '/') : raw;
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == '/') {
            start++;
        }
        while (end > start && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(start, end);
    }
}
