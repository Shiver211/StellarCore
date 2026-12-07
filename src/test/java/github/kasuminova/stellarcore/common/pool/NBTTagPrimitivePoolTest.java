package github.kasuminova.stellarcore.common.pool;

import net.minecraft.nbt.*;
import org.apache.commons.io.IOUtils;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.junit.Assert.*;

public class NBTTagPrimitivePoolTest {
    @Test
    public void initializesOnlyRequestedConstants() throws Exception {
        // 隔离静态池，验证首次初始化，而不依赖其他测试的执行顺序。
        final Class<?> pool = new ClassLoader(getClass().getClassLoader()) {
            Class<?> freshPool() throws IOException {
                final String name = NBTTagPrimitivePool.class.getName();
                final byte[] bytes = IOUtils.toByteArray(getResourceAsStream(name.replace('.', '/') + ".class"));
                return defineClass(name, bytes, 0, bytes.length);
            }
        }.freshPool();
        final String[] fields = {"TAG_SHORTS", "TAG_INTS", "TAG_LONGS", "TAG_FLOATS", "TAG_DOUBLES"};
        final Class<?>[] types = {short.class, int.class, long.class, float.class, double.class};
        final Object[] values = {(short) 12, 12, 12L, 12F, 12D};
        final String[] methods = {"getTagShort", "getTagInt", "getTagLong", "getTagFloat", "getTagDouble"};
        for (int i = 0; i < fields.length; i++) {
            final Field field = pool.getDeclaredField(fields[i]);
            field.setAccessible(true);
            final AtomicReferenceArray<?> entries = (AtomicReferenceArray<?>) field.get(null);
            assertEquals(65536, entries.length());
            for (int j = 0; j < entries.length(); j++) assertNull(entries.get(j));
            final Object tag = pool.getMethod(methods[i], types[i]).invoke(null, values[i]);
            assertSame(tag, entries.get(12 + NBTTagPrimitivePool.SHORT_OFFSET));
            int populated = 0;
            for (int j = 0; j < entries.length(); j++) if (entries.get(j) != null) populated++;
            assertEquals(1, populated);
        }
    }

    @Test
    public void preservesNumericValuesAndPoolingRange() {
        for (int i = -128; i <= 127; i++) {
            final byte value = (byte) i;
            assertEquals(value, NBTTagPrimitivePool.getTagByte(value).getByte());
            assertSame(NBTTagPrimitivePool.getTagByte(value), NBTTagPrimitivePool.getTagByte(new NBTTagByte(value)));
        }
        for (int value : new int[]{-32768, -1, 0, 1, 32767}) {
            assertEquals(value, NBTTagPrimitivePool.getTagShort((short) value).getShort());
            assertSame(NBTTagPrimitivePool.getTagShort((short) value), NBTTagPrimitivePool.getTagShort(new NBTTagShort((short) value)));
            assertEquals(value, NBTTagPrimitivePool.getTagInt(value).getInt());
            assertSame(NBTTagPrimitivePool.getTagInt(value), NBTTagPrimitivePool.getTagInt(new NBTTagInt(value)));
            assertEquals(value, NBTTagPrimitivePool.getTagLong(value).getLong());
            assertSame(NBTTagPrimitivePool.getTagLong(value), NBTTagPrimitivePool.getTagLong(new NBTTagLong(value)));
            assertEquals(value, NBTTagPrimitivePool.getTagFloat(value).getFloat(), 0);
            assertSame(NBTTagPrimitivePool.getTagFloat(value), NBTTagPrimitivePool.getTagFloat(new NBTTagFloat(value)));
            assertEquals(value, NBTTagPrimitivePool.getTagDouble(value).getDouble(), 0);
            assertSame(NBTTagPrimitivePool.getTagDouble(value), NBTTagPrimitivePool.getTagDouble(new NBTTagDouble(value)));
        }
        for (int value : new int[]{Integer.MIN_VALUE, -32769, 32768, Integer.MAX_VALUE}) {
            final NBTTagInt tag = new NBTTagInt(value);
            assertSame(tag, NBTTagPrimitivePool.getTagInt(tag));
            assertEquals(value, NBTTagPrimitivePool.getTagInt(value).getInt());
        }
        for (long value : new long[]{Long.MIN_VALUE, -32769, 32768, Long.MAX_VALUE}) {
            final NBTTagLong tag = new NBTTagLong(value);
            assertSame(tag, NBTTagPrimitivePool.getTagLong(tag));
            assertEquals(value, NBTTagPrimitivePool.getTagLong(value).getLong());
        }
        for (float value : new float[]{-32769, 32768, 0.5F, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY}) {
            final NBTTagFloat tag = new NBTTagFloat(value);
            assertSame(tag, NBTTagPrimitivePool.getTagFloat(tag));
            assertEquals(Float.floatToIntBits(value), Float.floatToIntBits(NBTTagPrimitivePool.getTagFloat(value).getFloat()));
        }
        for (double value : new double[]{-32769, 32768, 0.5, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY}) {
            final NBTTagDouble tag = new NBTTagDouble(value);
            assertSame(tag, NBTTagPrimitivePool.getTagDouble(tag));
            assertEquals(Double.doubleToLongBits(value), Double.doubleToLongBits(NBTTagPrimitivePool.getTagDouble(value).getDouble()));
        }
        // 沿用旧池的整数归一化规则，包括负零和接近整数的浮点数。
        assertEquals(0, Float.floatToIntBits(NBTTagPrimitivePool.getTagFloat(-0F).getFloat()));
        assertEquals(0L, Double.doubleToLongBits(NBTTagPrimitivePool.getTagDouble(-0D).getDouble()));
        assertEquals(1D, NBTTagPrimitivePool.getTagDouble(1.00000004D).getDouble(), 0);
    }

    @Test
    public void concurrentlyPublishesOneInstancePerValue() throws Exception {
        final ExecutorService workers = Executors.newFixedThreadPool(8);
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<NBTBase[]>> requests = new ArrayList<>();
        try {
            for (int i = 0; i < 64; i++) requests.add(workers.submit(() -> {
                start.await();
                return new NBTBase[]{NBTTagPrimitivePool.getTagShort((short) 25000), NBTTagPrimitivePool.getTagInt(25000),
                    NBTTagPrimitivePool.getTagLong(25000), NBTTagPrimitivePool.getTagFloat(25000), NBTTagPrimitivePool.getTagDouble(25000)};
            }));
            start.countDown();
            final NBTBase[] expected = requests.get(0).get();
            for (Future<NBTBase[]> request : requests) {
                final NBTBase[] actual = request.get();
                for (int i = 0; i < expected.length; i++) {
                    assertSame(expected[i], actual[i]);
                    assertEquals(25000, ((NBTPrimitive) actual[i]).getInt());
                }
            }
        } finally {
            workers.shutdownNow();
        }
    }
}
