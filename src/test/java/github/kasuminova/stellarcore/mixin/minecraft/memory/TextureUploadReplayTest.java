package github.kasuminova.stellarcore.mixin.minecraft.memory;

import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class TextureUploadReplayTest {
    private static final String TEXTURE = "net/minecraft/client/renderer/texture/TextureUtil";
    private static final int SMALL = 64 * 1024;

    @Test
    public void arraySlicesPreservePixelsOffsetsAndLastPartialRowGroup() throws Exception {
        final Runner original = new Runner(false);
        final Runner candidate = new Runner(true);
        assertEquals(4194304, original.buffer().capacity());
        assertEquals(SMALL, candidate.buffer().capacity());
        assertTrue(candidate.buffer().isDirect());
        for (final int[] size : new int[][]{{16, 16}, {256, 256}, {257, 256}, {512, 257}, {65536, 2}, {65537, 2}}) {
            final int width = size[0], height = size[1];
            final int[] pixels = pixels(width * height);
            final int[] saved = pixels.clone();
            for (final boolean anaglyph : new boolean[]{false, true}) {
                final Outcome expected = original.run("uploadTextureSub", anaglyph, 0, pixels, width, height, 11, 23,
                        true, false, false);
                final Outcome actual = candidate.run("uploadTextureSub", anaglyph, 0, pixels, width, height, 11, 23,
                        true, false, false);
                compare(expected, actual, width, height, 11, 23, 1);
                assertEquals((height + Math.max(SMALL, width) / width - 1) / (Math.max(SMALL, width) / width),
                        actual.uploads.size());
                assertEquals(anaglyph ? pixels.length : 0, actual.conversions);
                assertArrayEquals(saved, pixels);
            }
        }
    }

    @Test
    public void bufferedImagesPreserveAlphaAndPartialSlices() throws Exception {
        final Runner original = new Runner(false);
        final Runner candidate = new Runner(true);
        for (final int type : new int[]{BufferedImage.TYPE_INT_ARGB, BufferedImage.TYPE_3BYTE_BGR}) {
            for (final int[] size : new int[][]{{257, 256}, {513, 259}, {65537, 2}}) {
                final int width = size[0], height = size[1];
                final BufferedImage image = new BufferedImage(width, height, type);
                image.setRGB(0, 0, width, height, pixels(width * height), 0, width);
                final int[] saved = image.getRGB(0, 0, width, height, null, 0, width);
                for (final boolean anaglyph : new boolean[]{false, true}) {
                    final Outcome expected = original.run("uploadTextureImageSubImpl", anaglyph, image, 5, 9, false, true);
                    final Outcome actual = candidate.run("uploadTextureImageSubImpl", anaglyph, image, 5, 9, false, true);
                    compare(expected, actual, width, height, 5, 9, 1);
                    assertEquals(anaglyph ? width * height : 0, actual.conversions);
                    assertArrayEquals(saved, image.getRGB(0, 0, width, height, null, 0, width));
                }
            }
        }
    }

    @Test
    public void mipmapLevelsKeepCoordinatesFilteringAndClampSettings() throws Exception {
        final Runner original = new Runner(false);
        final Runner candidate = new Runner(true);
        for (final int[] size : new int[][]{{513, 259}, {3, 2}}) {
            final int width = size[0], height = size[1];
            final int[][] mipmaps = new int[5][];
            int levels = 0;
            for (int level = 0; level < mipmaps.length; level++) {
                mipmaps[level] = pixels((width >> level) * (height >> level));
                if ((width >> level) > 0 && (height >> level) > 0) levels++;
            }
            for (final boolean anaglyph : new boolean[]{false, true}) {
                for (final boolean blur : new boolean[]{false, true}) {
                    for (final boolean clamp : new boolean[]{false, true}) {
                        final Outcome expected = original.run("uploadTextureMipmap", anaglyph, mipmaps, width, height,
                                29, 43, blur, clamp);
                        final Outcome actual = candidate.run("uploadTextureMipmap", anaglyph, mipmaps, width, height,
                                29, 43, blur, clamp);
                        compare(expected, actual, width, height, 29, 43, levels);
                    }
                }
            }
        }
    }

    @Test
    public void segmentConversionLeavesSourceUntouchedAndWideBufferIsReused() throws Exception {
        final Runner original = new Runner(false);
        final Runner candidate = new Runner(true);
        final int[] pixels = pixels(200);
        final int[] saved = pixels.clone();
        for (final boolean anaglyph : new boolean[]{false, true}) {
            original.run("copyToBufferPos", anaglyph, pixels, 17, 100);
            final Outcome actual = candidate.run("copyToBufferPos", anaglyph, pixels, 17, 100);
            assertArrayEquals(contents(original.buffer()), contents(candidate.buffer()));
            assertEquals(anaglyph ? 100 : 0, actual.conversions);
            assertArrayEquals(saved, pixels);
        }
        candidate.call("stellar_core$ensureUploadCapacity", 131073);
        final IntBuffer grown = candidate.buffer();
        assertEquals(131073, grown.capacity());
        assertEquals(SMALL, candidate.call("stellar_core$ensureUploadCapacity", 16));
        assertSame(grown, candidate.buffer());
        final int[] next = pixels(256 * 257);
        final Outcome expected = original.run("uploadTextureSub", false, 0, next, 256, 257, 0, 0, false, false, false);
        final Outcome actual = candidate.run("uploadTextureSub", false, 0, next, 256, 257, 0, 0, false, false, false);
        compare(expected, actual, 256, 257, 0, 0, 1);
        assertEquals(2, actual.uploads.size());
        assertSame(grown, candidate.buffer());
    }

    private static int[] pixels(final int count) {
        final Random random = new Random(7226);
        final int[] pixels = new int[count];
        for (int i = 0; i < count; i++) pixels[i] = random.nextInt();
        return pixels;
    }

    private static int[] contents(final IntBuffer buffer) {
        final IntBuffer view = buffer.duplicate();
        final int[] pixels = new int[view.remaining()];
        view.get(pixels);
        return pixels;
    }

    private static void compare(final Outcome expected, final Outcome actual, final int width, final int height,
                                final int x, final int y, final int levels) {
        final int[][] baseline = flatten(expected, width, height, x, y, levels);
        final int[][] optimized = flatten(actual, width, height, x, y, levels);
        for (int level = 0; level < levels; level++) {
            assertArrayEquals("mipmap " + level, baseline[level], optimized[level]);
            Map<Integer, Integer> settings = null;
            for (final Upload upload : expected.uploads) if (upload.level == level) settings = upload.settings;
            for (final Upload upload : actual.uploads) if (upload.level == level) assertEquals(settings, upload.settings);
        }
    }

    private static int[][] flatten(final Outcome outcome, final int width, final int height,
                                   final int x, final int y, final int levels) {
        final int[][] pixels = new int[levels][];
        final int[] rows = new int[levels];
        for (int level = 0; level < levels; level++) pixels[level] = new int[(width >> level) * (height >> level)];
        for (final Upload upload : outcome.uploads) {
            final int level = upload.level;
            assertTrue(level >= 0 && level < levels);
            assertEquals(width >> level, upload.width);
            assertEquals(x >> level, upload.x);
            assertEquals((y >> level) + rows[level], upload.y);
            assertTrue(upload.height > 0);
            System.arraycopy(upload.pixels, 0, pixels[level], rows[level] * upload.width, upload.pixels.length);
            rows[level] += upload.height;
        }
        for (int level = 0; level < levels; level++) assertEquals(height >> level, rows[level]);
        return pixels;
    }

    private static ClassNode read(final String name) throws Exception {
        final ClassNode source = new ClassNode();
        try (InputStream input = TextureUploadReplayTest.class.getClassLoader().getResourceAsStream(name + ".class")) {
            assertNotNull(name, input);
            new ClassReader(input).accept(source, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        }
        return source;
    }

    private static MethodNode method(final ClassNode source, final String name) {
        for (final MethodNode method : source.methods) if (method.name.equals(name)) return method;
        throw new AssertionError("缺少方法：" + source.name + '.' + name);
    }

    private static final class Runner {
        private final Class<?> isolated;

        Runner(final boolean optimized) throws Exception {
            final ClassNode vanilla = read(TEXTURE);
            final ClassNode mixin = read(Type.getInternalName(MixinTextureUploadCapacity.class));
            final ClassNode target = new ClassNode();
            target.version = Opcodes.V1_8;
            target.access = Opcodes.ACC_PUBLIC;
            target.name = "github/kasuminova/stellarcore/replay/Texture" + (optimized ? "Candidate" : "Original");
            target.superName = "java/lang/Object";
            target.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "DATA_BUFFER",
                    "Ljava/nio/IntBuffer;", null, null));
            final MethodNode initializer = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            // 只保留真实缓冲分配，隔离缺失纹理初始化中的 GL 上下文依赖。
            for (AbstractInsnNode instruction = method(vanilla, "<clinit>").instructions.getFirst(); instruction != null;
                 instruction = instruction.getNext()) {
                if (!(instruction instanceof LdcInsnNode) || !Integer.valueOf(4194304).equals(((LdcInsnNode) instruction).cst)) continue;
                initializer.instructions.add(instruction.clone(new HashMap<>()));
                initializer.instructions.add(instruction.getNext().clone(new HashMap<>()));
                final FieldInsnNode store = (FieldInsnNode) instruction.getNext().getNext();
                assertEquals("DATA_BUFFER", store.name);
                initializer.instructions.add(store.clone(new HashMap<>()));
                break;
            }
            initializer.instructions.add(new InsnNode(Opcodes.RETURN));
            target.methods.add(initializer);
            final List<String> selected = Arrays.asList("uploadTextureMipmap", "uploadTextureSub", "uploadTextureImageSubImpl",
                    "copyToBuffer", "copyToBufferPos", "anaglyphColor", "updateAnaglyph", "setTextureBlurred",
                    "setTextureBlurMipmap", "setTextureClamped");
            for (final String name : selected) {
                final MethodNode method = method(optimized && name.equals("copyToBufferPos") ? mixin : vanilla, name);
                if (name.equals("anaglyphColor")) method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC,
                        Type.getInternalName(RecordingGl.class), "converted", "()V", false));
                target.methods.add(method);
            }
            if (optimized) {
                for (final MethodNode handler : mixin.methods) {
                    if (!handler.name.startsWith("stellar_core$")) continue;
                    target.methods.add(handler);
                    if (handler.name.equals("stellar_core$ensureUploadCapacity")) continue;
                    String injectionTarget = null;
                    Integer constant = null;
                    for (final AnnotationNode annotation : handler.visibleAnnotations) {
                        if (!annotation.desc.endsWith("/ModifyConstant;")) continue;
                        final Map<String, Object> values = new HashMap<>();
                        for (int i = 0; i < annotation.values.size(); i += 2)
                            values.put((String) annotation.values.get(i), annotation.values.get(i + 1));
                        assertEquals(1, values.get("require"));
                        injectionTarget = (String) ((List<?>) values.get("method")).get(0);
                        final AnnotationNode selector = (AnnotationNode) ((List<?>) values.get("constant")).get(0);
                        for (int i = 0; i < selector.values.size(); i += 2)
                            if (selector.values.get(i).equals("intValue")) constant = (Integer) selector.values.get(i + 1);
                    }
                    assertNotNull(handler.name, injectionTarget);
                    assertNotNull(handler.name, constant);
                    injectConstant(method(target, injectionTarget), handler, target.name, constant);
                }
            }
            for (final MethodNode method : target.methods) {
                if (!method.name.equals("<clinit>")) method.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
                method.visibleAnnotations = null;
                method.invisibleAnnotations = null;
            }
            final Map<String, String> mappings = new HashMap<>();
            mappings.put(TEXTURE, target.name);
            mappings.put(mixin.name, target.name);
            mappings.put("net/minecraft/client/Minecraft", Type.getInternalName(TestMinecraft.class));
            mappings.put("net/minecraft/client/settings/GameSettings", Type.getInternalName(TestSettings.class));
            mappings.put("net/minecraft/client/renderer/GlStateManager", Type.getInternalName(RecordingGl.class));
            final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            target.accept(new ClassRemapper(writer, new SimpleRemapper(mappings)));
            final byte[] bytes = writer.toByteArray();
            isolated = new ClassLoader(TextureUploadReplayTest.class.getClassLoader()) {
                Class<?> define() { return defineClass(target.name.replace('/', '.'), bytes, 0, bytes.length); }
            }.define();
        }

        private static void injectConstant(final MethodNode method, final MethodNode handler, final String owner,
                                           final int constant) {
            int matches = 0;
            for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null;
                 instruction = instruction.getNext()) {
                if (!(instruction instanceof LdcInsnNode) || !Integer.valueOf(constant).equals(((LdcInsnNode) instruction).cst)) continue;
                final InsnList call = new InsnList();
                int local = 0;
                for (final Type argument : Type.getArgumentTypes(method.desc)) {
                    call.add(new VarInsnNode(argument.getOpcode(Opcodes.ILOAD), local));
                    local += argument.getSize();
                }
                assertEquals("(I" + method.desc.substring(1, method.desc.length() - 1) + "I", handler.desc);
                call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, handler.name, handler.desc, false));
                method.instructions.insert(instruction, call);
                matches++;
            }
            assertEquals("真实方法中的容量常量：" + method.name, 1, matches);
        }

        Object call(final String name, final Object... arguments) throws Exception {
            for (final Method method : isolated.getMethods())
                if (method.getName().equals(name)) return method.invoke(null, arguments);
            throw new AssertionError(name);
        }

        Outcome run(final String name, final boolean anaglyph, final Object... arguments) throws Exception {
            TestMinecraft.INSTANCE.gameSettings.anaglyph = anaglyph;
            RecordingGl.uploads.clear();
            RecordingGl.settings.clear();
            RecordingGl.conversions = 0;
            call(name, arguments);
            return new Outcome(new ArrayList<>(RecordingGl.uploads), RecordingGl.conversions);
        }

        IntBuffer buffer() throws Exception { return (IntBuffer) isolated.getField("DATA_BUFFER").get(null); }
    }

    public static final class TestSettings { public boolean anaglyph; }

    public static final class TestMinecraft {
        static final TestMinecraft INSTANCE = new TestMinecraft();
        public final TestSettings gameSettings = new TestSettings();
        public static TestMinecraft getMinecraft() { return INSTANCE; }
    }

    public static final class RecordingGl {
        static final List<Upload> uploads = new ArrayList<>();
        static final Map<Integer, Integer> settings = new HashMap<>();
        static int conversions;
        public static void converted() { conversions++; }
        public static void glTexParameteri(final int target, final int parameter, final int value) {
            assertEquals(3553, target);
            settings.put(parameter, value);
        }
        public static void glTexSubImage2D(final int target, final int level, final int x, final int y,
                                           final int width, final int height, final int format, final int type,
                                           final IntBuffer buffer) {
            assertEquals(3553, target);
            assertEquals(32993, format);
            assertEquals(33639, type);
            assertEquals(0, buffer.position());
            assertEquals(width * height, buffer.remaining());
            uploads.add(new Upload(level, x, y, width, height, contents(buffer), new HashMap<>(settings)));
        }
    }

    private static final class Upload {
        final int level, x, y, width, height;
        final int[] pixels;
        final Map<Integer, Integer> settings;
        Upload(final int level, final int x, final int y, final int width, final int height,
               final int[] pixels, final Map<Integer, Integer> settings) {
            this.level = level; this.x = x; this.y = y; this.width = width; this.height = height;
            this.pixels = pixels; this.settings = settings;
        }
    }

    private static final class Outcome {
        final List<Upload> uploads;
        final int conversions;
        Outcome(final List<Upload> uploads, final int conversions) { this.uploads = uploads; this.conversions = conversions; }
    }
}
