package github.kasuminova.stellarcore.mixin.minecraft.forge.chunkmanager;

import com.google.common.collect.ImmutableSetMultimap;
import net.minecraft.util.math.ChunkPos;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;

public class ForcedChunkIterationTest {
    @Test
    public void repeatedTicketsLoadOnceAndOverlapTicksOnce() throws Exception {
        final TestChunk loaded = new TestChunk(-3, 7);
        final TestChunk unloaded = new TestChunk(8, -2);
        final TestChunk ordinary = new TestChunk(2, 9);
        final TestWorld world = new TestWorld(ImmutableSetMultimap.<ChunkPos, Object>builder()
                .put(new ChunkPos(loaded.x, loaded.z), "first")
                .put(new ChunkPos(loaded.x, loaded.z), "second")
                .put(new ChunkPos(unloaded.x, unloaded.z), "third")
                .put(new ChunkPos(unloaded.x, unloaded.z), "fourth").build());
        world.provider.loaded.put(new ChunkPos(loaded.x, loaded.z), loaded);
        world.provider.supplied.put(new ChunkPos(unloaded.x, unloaded.z), unloaded);
        // 用另一个同坐标对象验证按位置过滤，而非只比较引用身份。
        final CountingIterator regular = new CountingIterator(Arrays.asList(
                new TestChunk(loaded.x, loaded.z), ordinary, unloaded));
        final Iterator<TestChunk> result = apply(world, regular);
        assertEquals(Arrays.asList(new ChunkPos(-3, 7), new ChunkPos(8, -2)), world.provider.queries);
        assertEquals(Arrays.asList(new ChunkPos(8, -2)), world.provider.loads);
        assertEquals(0, regular.consumed);
        assertSame(loaded, result.next());
        assertSame(unloaded, result.next());
        assertEquals(0, regular.consumed);
        assertSame(ordinary, result.next());
        assertFalse(result.hasNext());
        assertEquals(3, regular.consumed);
        assertEquals(Arrays.asList("forcedChunkLoading"), world.profiler.sections);
        assertEquals(1, world.profiler.depth);
    }

    @Test
    public void noForcedChunksPreservesLazyRegularIteration() throws Exception {
        final TestWorld world = new TestWorld(ImmutableSetMultimap.of());
        final TestChunk first = new TestChunk(0, 0);
        final TestChunk second = new TestChunk(1, 1);
        final CountingIterator regular = new CountingIterator(Arrays.asList(first, second));
        final Iterator<TestChunk> result = apply(world, regular);
        assertEquals(0, regular.consumed);
        assertSame(first, result.next());
        assertSame(second, result.next());
        assertFalse(result.hasNext());
        assertEquals(0, world.provider.queries.size());
        assertEquals(0, world.provider.loads.size());
        assertEquals(1, world.profiler.depth);
    }

    @Test
    public void signedCoordinatesRemainDistinct() throws Exception {
        final TestChunk first = new TestChunk(-1, 0);
        final TestChunk second = new TestChunk(0, -1);
        final TestChunk third = new TestChunk(Integer.MIN_VALUE, Integer.MAX_VALUE);
        final ImmutableSetMultimap.Builder<ChunkPos, Object> tickets = ImmutableSetMultimap.builder();
        final TestWorld world = new TestWorld(ImmutableSetMultimap.of());
        for (final TestChunk chunk : Arrays.asList(first, second, third)) {
            final ChunkPos position = new ChunkPos(chunk.x, chunk.z);
            tickets.put(position, "ticket");
            world.provider.loaded.put(position, chunk);
        }
        world.tickets = tickets.build();
        final Iterator<TestChunk> result = apply(world, Arrays.asList(first, second, third).iterator());
        assertSame(first, result.next());
        assertSame(second, result.next());
        assertSame(third, result.next());
        assertFalse(result.hasNext());
        assertEquals(3, world.provider.queries.size());
    }

    @SuppressWarnings("unchecked")
    private static Iterator<TestChunk> apply(final TestWorld world, final Iterator<TestChunk> regular) throws Exception {
        final String sourceName = Type.getInternalName(MixinForgeChunkManager.class);
        final ClassNode source = new ClassNode();
        try (InputStream input = ForcedChunkIterationTest.class.getClassLoader().getResourceAsStream(sourceName + ".class")) {
            assertNotNull(input);
            new ClassReader(input).accept(source, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        }
        // 运行实际 Mixin 及其 lambda，仅替换游戏全局对象和 shadow 的票据来源。
        for (final MethodNode method : source.methods) {
            if (!method.name.equals("getPersistentChunksFor")) continue;
            method.instructions.clear();
            method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            method.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, "net/minecraft/world/World", "tickets",
                    "Lcom/google/common/collect/ImmutableSetMultimap;"));
            method.instructions.add(new InsnNode(Opcodes.ARETURN));
        }
        final Map<String, String> mappings = new HashMap<>();
        final String target = "github/kasuminova/stellarcore/replay/ForcedChunkIteration";
        mappings.put(sourceName, target);
        mappings.put("net/minecraft/world/World", Type.getInternalName(TestWorld.class));
        mappings.put("net/minecraft/world/chunk/Chunk", Type.getInternalName(TestChunk.class));
        mappings.put("net/minecraft/world/chunk/IChunkProvider", Type.getInternalName(TestProvider.class));
        mappings.put("net/minecraft/profiler/Profiler", Type.getInternalName(TestProfiler.class));
        source.access = Opcodes.ACC_PUBLIC;
        source.visibleAnnotations = null;
        source.invisibleAnnotations = null;
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        source.accept(new ClassRemapper(writer, new SimpleRemapper(mappings)));
        final byte[] bytes = writer.toByteArray();
        final Class<?> isolated = new ClassLoader(ForcedChunkIterationTest.class.getClassLoader()) {
            Class<?> define() { return defineClass(target.replace('/', '.'), bytes, 0, bytes.length); }
        }.define();
        final Method apply = isolated.getMethod("getPersistentChunksIterableFor", TestWorld.class, Iterator.class);
        return (Iterator<TestChunk>) apply.invoke(null, world, regular);
    }

    public static final class TestChunk {
        public final int x;
        public final int z;
        TestChunk(final int x, final int z) { this.x = x; this.z = z; }
    }

    public interface TestProvider {
        TestChunk getLoadedChunk(int x, int z);
        TestChunk provideChunk(int x, int z);
    }

    public static final class RecordingProvider implements TestProvider {
        final Map<ChunkPos, TestChunk> loaded = new HashMap<>();
        final Map<ChunkPos, TestChunk> supplied = new HashMap<>();
        final List<ChunkPos> queries = new ArrayList<>();
        final List<ChunkPos> loads = new ArrayList<>();
        final Thread caller = Thread.currentThread();

        public TestChunk getLoadedChunk(final int x, final int z) {
            assertSame(caller, Thread.currentThread());
            final ChunkPos position = new ChunkPos(x, z);
            queries.add(position);
            return loaded.get(position);
        }

        public TestChunk provideChunk(final int x, final int z) {
            assertSame(caller, Thread.currentThread());
            final ChunkPos position = new ChunkPos(x, z);
            loads.add(position);
            return supplied.get(position);
        }
    }

    public static final class TestWorld {
        public ImmutableSetMultimap<ChunkPos, Object> tickets;
        public final TestProfiler profiler = new TestProfiler();
        final RecordingProvider provider = new RecordingProvider();
        TestWorld(final ImmutableSetMultimap<ChunkPos, Object> tickets) { this.tickets = tickets; }
        public TestProvider getChunkProvider() { return provider; }
    }

    public static final class TestProfiler {
        final List<String> sections = new ArrayList<>();
        int depth = 1;
        public void startSection(final String name) { sections.add(name); depth++; }
        public void endSection() { depth--; }
    }

    private static final class CountingIterator implements Iterator<TestChunk> {
        private final Iterator<TestChunk> delegate;
        int consumed;
        CountingIterator(final List<TestChunk> chunks) { delegate = chunks.iterator(); }
        public boolean hasNext() { return delegate.hasNext(); }
        public TestChunk next() { consumed++; return delegate.next(); }
    }
}
