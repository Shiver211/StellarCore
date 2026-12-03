package github.kasuminova.stellarcore.client.resource;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Pattern;

/**
 * 一次资源加载期间的类路径资源索引。
 * 同时为确定的缺失与已索引 JAR 命中提供 O(1) 解析，避免并发探针与读流反复遍历整个类路径；
 * 目录来源与虚拟协议来源仍按类加载器原始优先级与大小写语义保底处理。
 */
public final class ClasspathAssetIndex implements AutoCloseable {

    public static final int PROBE_FALLBACK = -1;
    public static final int PROBE_MISSING = 0;
    public static final int PROBE_INDEXED_JAR = 1;

    private static final int RUNTIME_JAVA_VERSION = detectJavaVersion();

    private final Map<String, Object> assetTargets = new HashMap<>(4096);
    private final List<DirectorySource> directories = new ArrayList<>();
    private final Set<URL> fallbackSources = new LinkedHashSet<>();
    private final List<FallbackSource> orderedFallbacks = new ArrayList<>();
    private final List<String> incompleteReasons = new ArrayList<>();
    private final ReentrantReadWriteLock fallbackLock = new ReentrantReadWriteLock();
    private int minDirectoryOrder = Integer.MAX_VALUE;
    private int minFallbackOrder = Integer.MAX_VALUE;
    private int nextOrder;
    private int jarCount;
    private volatile boolean complete = true;
    private volatile boolean closed = false;

    private ClasspathAssetIndex() {
    }

    public static ClasspathAssetIndex create(final ClassLoader loader) {
        ClasspathAssetIndex index = new ClasspathAssetIndex();
        List<URL> sources = new ArrayList<>();
        index.collectSources(loader, sources);
        Set<File> visited = new HashSet<>();
        for (URL source : sources) {
            index.scan(source, visited);
        }
        if (!index.fallbackSources.isEmpty()) {
            // 仅在缺失或先于 JAR 命中时查询虚拟来源；保留 URL 自带协议处理器（如 Forge 的 asmgen:/）。
            for (FallbackSource fallback : index.orderedFallbacks) {
                fallback.loader = new URLClassLoader(new URL[]{fallback.url}, null);
            }
        }
        return index;
    }

    private void collectSources(final ClassLoader loader, final List<URL> sources) {
        List<ClassLoader> chain = new ArrayList<>();
        for (ClassLoader current = loader; current != null; current = current.getParent()) {
            chain.add(current);
        }
        // 标准 ClassLoader#getResource 为父加载器优先，反转链条以保持一致的资源覆盖顺序。
        Collections.reverse(chain);
        Set<URL> seen = new LinkedHashSet<>();
        for (ClassLoader current : chain) {
            if (current instanceof URLClassLoader && hasStandardResourceLookup(current.getClass())) {
                for (URL url : ((URLClassLoader) current).getURLs()) {
                    if (seen.add(url)) {
                        sources.add(url);
                    }
                }
            } else if (current.getClass().getName().equals("jdk.internal.loader.ClassLoaders$AppClassLoader")) {
                // Java 9+ 的系统加载器不再继承 URLClassLoader。
                for (String entry : System.getProperty("java.class.path", "").split(Pattern.quote(File.pathSeparator))) {
                    try {
                        URL url = new File(entry.isEmpty() ? "." : entry).toURI().toURL();
                        if (seen.add(url)) {
                            sources.add(url);
                        }
                    } catch (IOException e) {
                        incomplete("Invalid system classpath entry: " + entry + " (" + e + ")");
                    }
                }
            } else if (!current.getClass().getName().equals("jdk.internal.loader.ClassLoaders$PlatformClassLoader")) {
                // 自定义资源来源不可枚举时，不能把索引未命中当作资源不存在。
                incomplete("Unsupported resource loader: " + current.getClass().getName());
            }
        }
    }

    private static boolean hasStandardResourceLookup(final Class<?> loaderClass) {
        try {
            return loaderClass.getMethod("getResource", String.class).getDeclaringClass() == ClassLoader.class
                    && loaderClass.getMethod("findResource", String.class).getDeclaringClass() == URLClassLoader.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private void scan(final URL source, final Set<File> visited) {
        if (!"file".equals(source.getProtocol())) {
            // 只把不能枚举的来源交回 URLClassLoader，普通 jar 的索引仍然有效。
            if (fallbackSources.add(source)) {
                int order = nextOrder++;
                if (order < minFallbackOrder) {
                    minFallbackOrder = order;
                }
                orderedFallbacks.add(new FallbackSource(order, source));
            }
            return;
        }
        final File file;
        try {
            file = new File(source.toURI()).getCanonicalFile();
        } catch (Exception e) {
            incomplete("Invalid file URL: " + source + " (" + e + ")");
            return;
        }
        if (!visited.add(file)) {
            return;
        }
        if (source.getPath().endsWith("/")) {
            // 保留目录根，查询时检查，开发目录新增文件不会得到过期的否定结果。
            int order = nextOrder++;
            if (order < minDirectoryOrder) {
                minDirectoryOrder = order;
            }
            directories.add(new DirectorySource(order, file));
            return;
        }
        // 启动器的 Manifest 常保留发行包中的相对路径；不存在的 jar 同样不会被加载器搜索到。
        if (Files.notExists(file.toPath())) {
            return;
        }
        final URL jarRootUrl;
        try {
            jarRootUrl = new URL("jar", "", -1, source.toExternalForm() + "!/");
        } catch (MalformedURLException e) {
            incomplete("Invalid jar root URL: " + source + " (" + e + ")");
            return;
        }
        final int jarOrder = nextOrder++;
        final JarSource jarSource = new JarSource(jarOrder, jarRootUrl);
        try (JarFile jar = new JarFile(file, false)) {
            jarCount++;
            Manifest manifest = jar.getManifest();
            boolean multiRelease = manifest != null
                    && "true".equalsIgnoreCase(manifest.getMainAttributes().getValue("Multi-Release"));
            if (multiRelease) {
                scanMultiReleaseJar(jar, jarSource);
            } else {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith("assets/")) {
                        assetTargets.putIfAbsent(name, jarSource);
                    }
                }
            }
            // URLClassLoader 也会搜索 Manifest 中的附加类路径。
            if (manifest != null) {
                String classPath = manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
                if (classPath != null && !classPath.trim().isEmpty()) {
                    for (String entry : classPath.trim().split("\\s+")) {
                        scan(new URL(source, entry), visited);
                    }
                }
            }
            JarEntry jarIndex = jar.getJarEntry("META-INF/INDEX.LIST");
            if (jarIndex != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(jar.getInputStream(jarIndex), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.equals("assets") || line.startsWith("assets/")) {
                            // 只有覆盖 assets 的旧式 JarIndex 才可能从其他 jar 补充资源。
                            incomplete("Asset JarIndex: " + source);
                            break;
                        }
                    }
                }
            }
        } catch (IOException e) {
            incomplete("Unreadable jar: " + source + " (" + e + ")");
        }
    }

    private void scanMultiReleaseJar(final JarFile jar, final JarSource jarSource) {
        Map<String, Integer> bestVersion = new HashMap<>();
        Map<String, String> resolvedEntryNames = new HashMap<>();
        Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName();
            if (name.startsWith("assets/")) {
                Integer current = bestVersion.get(name);
                if (current == null) {
                    bestVersion.put(name, 0);
                    resolvedEntryNames.put(name, name);
                }
            } else if (name.startsWith("META-INF/versions/")) {
                int slash = name.indexOf('/', "META-INF/versions/".length());
                if (slash < 0) {
                    continue;
                }
                try {
                    int version = Integer.parseInt(name.substring("META-INF/versions/".length(), slash));
                    String logical = name.substring(slash + 1);
                    if (version >= 9 && version <= RUNTIME_JAVA_VERSION && logical.startsWith("assets/")) {
                        Integer current = bestVersion.get(logical);
                        if (current == null || version > current) {
                            bestVersion.put(logical, version);
                            resolvedEntryNames.put(logical, name);
                        }
                    }
                } catch (NumberFormatException ignored) {
                    // 非版本目录不会被多版本 jar 查找机制采用。
                }
            }
        }
        for (Map.Entry<String, String> entry : resolvedEntryNames.entrySet()) {
            String logical = entry.getKey();
            String actualEntry = entry.getValue();
            Object target = actualEntry.equals(logical) ? jarSource : new VersionedAsset(jarSource, actualEntry);
            assetTargets.putIfAbsent(logical, target);
        }
    }

    public boolean definitelyMissing(final String absolutePath) {
        return probe(absolutePath) == PROBE_MISSING;
    }

    /**
     * 快速判定类路径资产状态，供布尔探针跳过 URL 构造与解压缩。
     */
    public int probe(final String absolutePath) {
        if (!isCanonicalAssetPath(absolutePath)) {
            return PROBE_FALLBACK;
        }
        String path = absolutePath.substring(1);
        Object target = assetTargets.get(path);
        int matchOrder = target != null ? sourceOrder(target) : Integer.MAX_VALUE;
        if (minDirectoryOrder < matchOrder && directoryExistsBefore(path, matchOrder)) {
            return PROBE_FALLBACK;
        }
        if (minFallbackOrder < matchOrder && findFallbackBefore(path, matchOrder) != null) {
            return PROBE_FALLBACK;
        }
        if (target != null) {
            return PROBE_INDEXED_JAR;
        }
        return closed ? PROBE_FALLBACK : PROBE_MISSING;
    }

    /**
     * 直接返回精确的 jar:/ URL 或 null；目录覆盖、异常路径及虚拟来源仍回退原加载器以保持完整语义。
     */
    public URL resolve(final String absolutePath, final Class<?> owner) {
        if (!isCanonicalAssetPath(absolutePath)) {
            return owner.getResource(absolutePath);
        }
        String path = absolutePath.substring(1);
        Object target = assetTargets.get(path);
        int matchOrder = target != null ? sourceOrder(target) : Integer.MAX_VALUE;
        if (minDirectoryOrder < matchOrder && directoryExistsBefore(path, matchOrder)) {
            return owner.getResource(absolutePath);
        }
        if (minFallbackOrder < matchOrder) {
            URL fallbackUrl = findFallbackBefore(path, matchOrder);
            if (fallbackUrl != null) {
                return fallbackUrl;
            }
        }
        if (target != null) {
            URL resolved = toEntryUrl(target, path);
            return resolved != null ? resolved : owner.getResource(absolutePath);
        }
        return closed ? owner.getResource(absolutePath) : null;
    }

    private boolean isCanonicalAssetPath(final String absolutePath) {
        // 不规范的路径交给原加载器解释，避免索引自行归一化改变原有行为。
        return complete && absolutePath.startsWith("/assets/") && absolutePath.indexOf('\\') < 0
                && !absolutePath.contains("//") && !absolutePath.contains("/./")
                && !absolutePath.contains("/../") && !absolutePath.endsWith("/..") && !absolutePath.endsWith("/.");
    }

    private boolean directoryExistsBefore(final String path, final int maxOrder) {
        for (int i = 0, size = directories.size(); i < size; i++) {
            DirectorySource dir = directories.get(i);
            if (dir.order >= maxOrder) {
                break;
            }
            if (new File(dir.file, path).exists()) {
                return true;
            }
        }
        return false;
    }

    private URL findFallbackBefore(final String path, final int maxOrder) {
        fallbackLock.readLock().lock();
        try {
            if (closed || !complete) {
                return null;
            }
            for (int i = 0, size = orderedFallbacks.size(); i < size; i++) {
                FallbackSource fallback = orderedFallbacks.get(i);
                if (fallback.order >= maxOrder) {
                    break;
                }
                URLClassLoader loader = fallback.loader;
                if (loader != null) {
                    URL hit = loader.findResource(path);
                    if (hit != null) {
                        return hit;
                    }
                }
            }
            return null;
        } finally {
            fallbackLock.readLock().unlock();
        }
    }

    private static int sourceOrder(final Object target) {
        if (target instanceof JarSource) {
            return ((JarSource) target).order;
        }
        return ((VersionedAsset) target).source.order;
    }

    private static URL toEntryUrl(final Object target, final String logicalPath) {
        final JarSource source;
        final String entryName;
        if (target instanceof JarSource) {
            source = (JarSource) target;
            entryName = logicalPath;
        } else {
            VersionedAsset versioned = (VersionedAsset) target;
            source = versioned.source;
            entryName = versioned.actualEntryName;
        }
        try {
            return new URL(source.rootUrl, encodeEntryPath(entryName));
        } catch (MalformedURLException e) {
            return null;
        }
    }

    private static String encodeEntryPath(final String path) {
        StringBuilder sb = null;
        for (int i = 0, len = path.length(); i < len; i++) {
            char c = path.charAt(i);
            if (needsUrlEncode(c)) {
                if (sb == null) {
                    sb = new StringBuilder(len + 8);
                    sb.append(path, 0, i);
                }
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                for (byte b : utf8) {
                    sb.append('%');
                    sb.append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)));
                    sb.append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
                }
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb != null ? sb.toString() : path;
    }

    private static boolean needsUrlEncode(final char c) {
        return c <= ' ' || c == '%' || c == '#' || c == '?' || c == '"' || c == '<' || c == '>'
                || c == '[' || c == ']' || c == '\\' || c == '^' || c == '`' || c == '{' || c == '}'
                || c == '|' || c >= 0x7F;
    }

    private static int detectJavaVersion() {
        String runtime = System.getProperty("java.specification.version", "8");
        try {
            return Integer.parseInt(runtime.startsWith("1.") ? runtime.substring(2) : runtime);
        } catch (NumberFormatException ignored) {
            return 8;
        }
    }

    private void incomplete(final String reason) {
        complete = false;
        incompleteReasons.add(reason);
    }

    @Override
    public void close() throws IOException {
        fallbackLock.writeLock().lock();
        try {
            complete = false;
            closed = true;
            IOException failure = null;
            for (int i = 0, size = orderedFallbacks.size(); i < size; i++) {
                FallbackSource fallback = orderedFallbacks.get(i);
                if (fallback.loader != null) {
                    try {
                        fallback.loader.close();
                    } catch (IOException e) {
                        if (failure == null) {
                            failure = e;
                        } else {
                            failure.addSuppressed(e);
                        }
                    } finally {
                        fallback.loader = null;
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        } finally {
            fallbackLock.writeLock().unlock();
        }
    }

    public Set<URL> getFallbackSources() {
        return Collections.unmodifiableSet(fallbackSources);
    }

    public List<String> getIncompleteReasons() {
        return Collections.unmodifiableList(incompleteReasons);
    }

    public boolean isComplete() {
        return complete;
    }

    public int getAssetCount() {
        return assetTargets.size();
    }

    public int getJarCount() {
        return jarCount;
    }

    private static final class JarSource {
        final int order;
        final URL rootUrl;

        JarSource(final int order, final URL rootUrl) {
            this.order = order;
            this.rootUrl = rootUrl;
        }
    }

    private static final class VersionedAsset {
        final JarSource source;
        final String actualEntryName;

        VersionedAsset(final JarSource source, final String actualEntryName) {
            this.source = source;
            this.actualEntryName = actualEntryName;
        }
    }

    private static final class DirectorySource {
        final int order;
        final File file;

        DirectorySource(final int order, final File file) {
            this.order = order;
            this.file = file;
        }
    }

    private static final class FallbackSource {
        final int order;
        final URL url;
        URLClassLoader loader;

        FallbackSource(final int order, final URL url) {
            this.order = order;
            this.url = url;
        }
    }
}
