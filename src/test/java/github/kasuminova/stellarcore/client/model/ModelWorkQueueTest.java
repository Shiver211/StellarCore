package github.kasuminova.stellarcore.client.model;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;

public class ModelWorkQueueTest {
    @Test public void processesEachEntryOnceAcrossUnevenBatches() {
        for (int count : new int[]{0, 1, 17, 23653}) {
            AtomicIntegerArray visits = new AtomicIntegerArray(count);
            ModelWorkQueue.forEach(IntStream.range(0, count).boxed().collect(Collectors.toList()), visits::incrementAndGet);
            for (int i = 0; i < count; i++) assertEquals(1, visits.get(i));
        }
    }
}
