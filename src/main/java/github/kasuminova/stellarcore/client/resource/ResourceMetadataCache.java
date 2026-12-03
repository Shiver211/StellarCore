package github.kasuminova.stellarcore.client.resource;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

/** 同一资源只加载一次；缺失与读取失败也保留到下一次资源重载。 */
public final class ResourceMetadataCache<K, V> {

    private volatile ConcurrentHashMap<K, Result<V>> entries = new ConcurrentHashMap<>();

    public V get(final K key, final Loader<K, V> loader) throws IOException {
        final Result<V> result = entries.computeIfAbsent(key, location -> {
            try {
                return new Result<>(loader.load(location), null);
            } catch (IOException failure) {
                return new Result<>(null, failure);
            }
        });
        if (result.failure != null) {
            // 保持失败语义，不能将无效的 CTM 定义当成普通纹理。
            throw result.failure;
        }
        return result.value;
    }

    public void clear() {
        // 换代使仍在完成的旧加载无法把旧结果写回新一轮缓存。
        entries = new ConcurrentHashMap<>();
    }

    @FunctionalInterface
    public interface Loader<K, V> {
        V load(K key) throws IOException;
    }

    private static final class Result<V> {
        private final V value;
        private final IOException failure;

        private Result(final V value, final IOException failure) {
            this.value = value;
            this.failure = failure;
        }
    }
}
