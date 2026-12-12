package github.kasuminova.stellarcore.client.resource;

import github.kasuminova.stellarcore.common.util.StellarLog;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

/** 仅在一次模型加载期间共享目录快照；资源重载和加载结束都释放。 */
public final class DirectoryResourceIndex {
    static final boolean CASE_INSENSITIVE_FS = new File("a").equals(new File("A"));

    private static volatile Session session;

    private DirectoryResourceIndex() {}

    public static void enable() {
        session = new Session(Boolean.getBoolean("stellarcore.verifyDirectoryResourceIndex"));
    }

    public static void preload(File root) {
        Session current = session;
        if (current != null && root != null && !current.verify) {
            current.snapshotFuture(root.toPath().toAbsolutePath().normalize(), true);
        }
    }

    public static void disable() {
        Session previous = session;
        session = null;
        if (previous != null && previous.verify) {
            StellarLog.LOG.info("[StellarCore-DirectoryResourceIndex] Verified {} queries, {} mismatches.",
                    previous.queries.get(), previous.mismatches.get());
        }
    }

    /** null 表示使用原文件查询。fileOnly 区分 ResourceLoader.isFile 和 BASE.exists。 */
    public static Boolean query(File root, String name, boolean fileOnly) {
        Session current = session;
        if (current == null || root == null || !isSimplePath(name)) return null;
        Snapshot snapshot = current.getSnapshot(root);
        if (snapshot.exactEntries == null) return null;

        Entry entry = lookup(snapshot, name, fileOnly, false);
        if (entry == null) return null;
        boolean found = entry.isPresent();
        if (current.verify) {
            File original = new File(root, name);
            boolean actual = fileOnly ? original.isFile() : original.exists();
            recordVerify(current, original, found, actual);
            // 诊断运行使用原结果，避免诊断本身改变资源选择。
            return actual;
        }
        return found;
    }

    /**
     * 按域 + 路径快速查询目录条目（用于 ResourceLoader 跳过域不存在时的字符串拼接与磁盘探测）。
     * 返回 null 表示索引未启用、路径特殊或诊断模式需要走原查询；返回 Entry.MISSING 表示确定不存在。
     */
    public static Entry resolveDomainPath(File root, String domain, String path, boolean fileOnly) {
        Session current = session;
        if (current == null || root == null || !isSimpleSegment(domain) || !isSimplePath(path)) {
            return null;
        }
        if (!isPureAscii(domain) || !isPureAscii(path)) {
            return null;
        }
        Snapshot snapshot = current.getSnapshot(root);
        if (snapshot.exactEntries == null) {
            return null;
        }

        String domainKey = CASE_INSENSITIVE_FS ? asciiLowerIfNeeded(domain) : domain;
        Entry entry;
        if (!snapshot.topLevelDirs.contains(domainKey)) {
            entry = Entry.MISSING;
        } else {
            entry = lookup(snapshot, domain + "/" + path, fileOnly, false);
            if (entry == null) {
                return null;
            }
        }

        if (current.verify) {
            File original = new File(new File(root, domain), path);
            boolean actual = fileOnly ? original.isFile() : original.exists();
            recordVerify(current, original, entry.isPresent(), actual);
            return null;
        }
        return entry;
    }

    /**
     * 用于 Vanilla FolderResourcePack.getFile 的大小写敏感查询：
     * 命中时要求相对路径的磁盘大小写与请求完全一致（与 FolderResourcePack.validatePath 语义一致）。
     * 返回 null 表示交还给原逻辑；返回 Entry.MISSING 表示确定不存在或大小写不匹配。
     */
    public static Entry resolveExactFile(File root, String name) {
        Session current = session;
        if (current == null || root == null || !isSimplePath(name)) {
            return null;
        }
        Snapshot snapshot = current.getSnapshot(root);
        if (snapshot.exactEntries == null) {
            return null;
        }

        Entry entry = lookup(snapshot, name, true, true);
        if (entry == null) {
            return null;
        }

        if (current.verify) {
            File original = new File(root, name);
            boolean actual = original.isFile();
            if (actual) {
                try {
                    String canonical = original.getCanonicalPath();
                    if (File.separatorChar == '\\') {
                        canonical = canonical.replace('\\', '/');
                    }
                    actual = canonical.endsWith(name);
                } catch (IOException e) {
                    actual = false;
                }
            }
            recordVerify(current, original, entry.isPresent(), actual);
            return null;
        }
        return entry;
    }

    private static Entry lookup(Snapshot snapshot, String name, boolean fileOnly, boolean caseSensitive) {
        Entry entry = snapshot.exactEntries.get(name);
        if (entry == null && CASE_INSENSITIVE_FS && !caseSensitive) {
            if (!isPureAscii(name)) {
                return null;
            }
            entry = snapshot.lowerAsciiEntries.get(asciiLowerIfNeeded(name));
        }
        if (entry == null) {
            return Entry.MISSING;
        }
        if (fileOnly && !entry.isFile) {
            return Entry.MISSING;
        }
        return entry;
    }

    private static void recordVerify(Session current, File original, boolean indexed, boolean actual) {
        current.queries.incrementAndGet();
        if (actual != indexed && current.mismatches.incrementAndGet() <= 10) {
            StellarLog.LOG.warn("[StellarCore-DirectoryResourceIndex] Mismatch: {}, indexed={}, actual={}",
                    original, indexed, actual);
        }
    }

    private static boolean isSimpleSegment(String seg) {
        if (seg == null || seg.isEmpty()) return false;
        int len = seg.length();
        for (int i = 0; i < len; i++) {
            char c = seg.charAt(i);
            if (c == '/' || c == '\\' || c == ':') return false;
        }
        char last = seg.charAt(len - 1);
        return last != '.' && last != ' ';
    }

    private static boolean isSimplePath(String name) {
        if (name == null || name.isEmpty()) return false;
        int len = name.length();
        if (name.charAt(0) == '/' || name.charAt(len - 1) == '/') return false;
        int segStart = 0;
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (c == '\\' || c == ':') return false;
            if (c == '/') {
                if (i == segStart) return false;
                char prev = name.charAt(i - 1);
                if (prev == '.' || prev == ' ') return false;
                segStart = i + 1;
            }
        }
        char last = name.charAt(len - 1);
        return last != '.' && last != ' ';
    }

    static boolean isPureAscii(String s) {
        for (int i = 0, len = s.length(); i < len; i++) {
            if (s.charAt(i) >= 128) return false;
        }
        return true;
    }

    static String asciiLowerIfNeeded(String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                char[] chars = s.toCharArray();
                chars[i] = (char) (c + 32);
                for (int j = i + 1; j < len; j++) {
                    char cj = chars[j];
                    if (cj >= 'A' && cj <= 'Z') {
                        chars[j] = (char) (cj + 32);
                    }
                }
                return new String(chars);
            }
        }
        return s;
    }

    private static Snapshot scan(Path root) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            StellarLog.LOG.info("[StellarCore-DirectoryResourceIndex] Using original queries for {}: not a plain directory", root);
            return Snapshot.UNINDEXED;
        }
        long start = System.nanoTime();
        Map<String, Entry> exactEntries = new HashMap<>();
        Map<String, Entry> lowerAsciiEntries = CASE_INSENSITIVE_FS ? new HashMap<>() : null;
        Set<String> topLevelDirs = new HashSet<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    checkAttributes(attrs);
                    if (!dir.equals(root)) {
                        String rel = toSlashString(root.relativize(dir));
                        recordEntry(rel, false);
                        if (dir.getParent().equals(root)) {
                            topLevelDirs.add(CASE_INSENSITIVE_FS && isPureAscii(rel) ? asciiLowerIfNeeded(rel) : rel);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    checkAttributes(attrs);
                    recordEntry(toSlashString(root.relativize(file)), true);
                    return FileVisitResult.CONTINUE;
                }

                private void recordEntry(String rel, boolean isFile) {
                    int slash = rel.lastIndexOf('/');
                    String leaf = slash >= 0 ? rel.substring(slash + 1) : rel;
                    Entry entry = new Entry(true, isFile, rel, leaf);
                    exactEntries.put(rel, entry);
                    if (lowerAsciiEntries != null && isPureAscii(rel)) {
                        lowerAsciiEntries.put(asciiLowerIfNeeded(rel), entry);
                    }
                }

                private void checkAttributes(BasicFileAttributes attrs) throws IOException {
                    if (attrs.isSymbolicLink() || attrs.isOther() || (!attrs.isDirectory() && !attrs.isRegularFile())) {
                        throw new IOException("unsupported directory entry");
                    }
                }
            });
            StellarLog.LOG.info("[StellarCore-DirectoryResourceIndex] Indexed {} entries in {}ms: {}",
                    exactEntries.size(), (System.nanoTime() - start) / 1_000_000, root);
            return new Snapshot(exactEntries, lowerAsciiEntries, topLevelDirs);
        } catch (IOException | SecurityException e) {
            StellarLog.LOG.info("[StellarCore-DirectoryResourceIndex] Using original queries for {}: {}", root, e.toString());
            return Snapshot.UNINDEXED;
        }
    }

    private static String toSlashString(Path path) {
        String s = path.toString();
        return File.separatorChar == '\\' ? s.replace('\\', '/') : s;
    }

    public static final class Entry {
        public static final Entry MISSING = new Entry(false, false, null, null);

        private final boolean present;
        private final boolean isFile;
        private final String exactRelativePath;
        private final String exactFileName;

        Entry(boolean present, boolean isFile, String exactRelativePath, String exactFileName) {
            this.present = present;
            this.isFile = isFile;
            this.exactRelativePath = exactRelativePath;
            this.exactFileName = exactFileName;
        }

        public boolean isPresent() { return present; }
        public boolean isFile() { return isFile; }
        public String getExactRelativePath() { return exactRelativePath; }
        public String getExactFileName() { return exactFileName; }

        /** 检查请求路径的末尾文件名（不含父目录）是否与磁盘规范文件名完全一致。 */
        public boolean matchesLeafName(String relativePath) {
            if (!present || relativePath == null) return false;
            int slash = relativePath.lastIndexOf('/');
            int leafStart = slash + 1;
            int len = relativePath.length() - leafStart;
            return len == exactFileName.length() && relativePath.regionMatches(leafStart, exactFileName, 0, len);
        }
    }

    private static final class Snapshot {
        static final Snapshot UNINDEXED = new Snapshot(null, null, null);

        final Map<String, Entry> exactEntries;
        final Map<String, Entry> lowerAsciiEntries;
        final Set<String> topLevelDirs;

        Snapshot(Map<String, Entry> exactEntries, Map<String, Entry> lowerAsciiEntries, Set<String> topLevelDirs) {
            this.exactEntries = exactEntries;
            this.lowerAsciiEntries = lowerAsciiEntries;
            this.topLevelDirs = topLevelDirs;
        }
    }

    private static final class Session {
        final ConcurrentHashMap<String, Snapshot> byRawPath = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Path, CompletableFuture<Snapshot>> byRealPath = new ConcurrentHashMap<>();
        final boolean verify;
        final AtomicLong queries = new AtomicLong();
        final AtomicLong mismatches = new AtomicLong();

        Session(boolean verify) { this.verify = verify; }

        Snapshot getSnapshot(File root) {
            String rawKey = root.getPath();
            Snapshot cached = byRawPath.get(rawKey);
            if (cached != null) return cached;
            Path realRoot = root.toPath().toAbsolutePath().normalize();
            Snapshot resolved = snapshotFuture(realRoot, false).join();
            byRawPath.putIfAbsent(rawKey, resolved);
            return resolved;
        }

        CompletableFuture<Snapshot> snapshotFuture(Path root, boolean background) {
            // Publish before doing any I/O: scans of unrelated roots must not contend on a map bin.
            CompletableFuture<Snapshot> future = new CompletableFuture<>();
            CompletableFuture<Snapshot> existing = byRealPath.putIfAbsent(root, future);
            if (existing != null) return existing;
            Runnable task = () -> {
                try {
                    future.complete(scan(root));
                } catch (Throwable failure) {
                    future.completeExceptionally(failure);
                }
            };
            if (background) CompletableFuture.runAsync(task);
            else task.run();
            return future;
        }
    }
}
