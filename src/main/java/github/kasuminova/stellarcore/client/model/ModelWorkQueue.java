package github.kasuminova.stellarcore.client.model;

import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/** Mod registration order groups expensive models together. Let idle workers claim the next small batch. */
public final class ModelWorkQueue {
    private ModelWorkQueue() {}

    public static <T> void forEach(List<T> entries, Consumer<T> action) {
        int size = entries.size();
        int workers = Math.min(size, ForkJoinPool.getCommonPoolParallelism() + 1);
        int batch = Math.max(1, Math.min(8, size / (Math.max(workers, 1) * 64)));
        AtomicInteger next = new AtomicInteger();
        IntStream.range(0, workers).parallel().forEach(worker -> {
            int from;
            while ((from = next.getAndAdd(batch)) < size) {
                int end = Math.min(from + batch, size);
                for (int i = from; i < end; i++) action.accept(entries.get(i));
            }
        });
    }
}
