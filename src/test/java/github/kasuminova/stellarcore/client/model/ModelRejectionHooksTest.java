package github.kasuminova.stellarcore.client.model;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import github.kasuminova.stellarcore.client.model.ModelStartupCache.Kind;
import github.kasuminova.stellarcore.mixin.libnine.MixinL9Models;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.SimpleReloadableResourceManager;
import net.minecraft.client.resources.data.MetadataSerializer;
import net.minecraft.util.ResourceLocation;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.FileNotFoundException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class ModelRejectionHooksTest {
    public static final Object stellar_core$NO_MODEL_TYPE = new Object();
    private static final IResourceManager MANAGER = new SimpleReloadableResourceManager(new MetadataSerializer());
    private static int reads;

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void libNineLearnsOnlySuccessfulObjectsWithoutNineS() throws Exception {
        Method read = replayLibNineHook();
        Path file = Kind.LIB_NINE.file(temporary.getRoot().toPath());
        ResourceLocation plain = model("plain");
        ModelStartupCache.Session cold = session(file);
        ModelStartupCache.Phase blocks = cold.beginPhase();
        try {
            assertSame(stellar_core$NO_MODEL_TYPE, read.invoke(null, plain));
            assertEquals("parameterized", read.invoke(null, model("typed")));
            for (String id : Arrays.asList("missing", "invalid", "array", "invalid-type")) {
                assertSame(stellar_core$NO_MODEL_TYPE, read.invoke(null, model(id)));
            }
        } finally {
            blocks.finish();
        }
        cold.save().join();
        assertEquals(Collections.singletonMap(plain.toString(), "pack"), ModelRejectionCacheFile.read(file, "libnine1"));

        reads = 0;
        ModelStartupCache.Phase items = session(file).beginPhase();
        try {
            assertSame(stellar_core$NO_MODEL_TYPE, read.invoke(null, plain));
            assertEquals(0, reads);
            assertEquals("parameterized", read.invoke(null, model("typed")));
            assertEquals(1, reads);
        } finally {
            items.finish();
        }
        assertSame(stellar_core$NO_MODEL_TYPE, read.invoke(null, plain));
        assertEquals(2, reads);
    }

    public static ModelStartupCache.Rejections activeForClient(Kind kind) {
        return ModelStartupCache.active(kind, MANAGER);
    }

    public static JsonElement getAsJson(ResourceLocation file) throws FileNotFoundException {
        reads++;
        JsonParser parser = new JsonParser();
        switch (file.getPath()) {
            case "models/plain.json": return parser.parse("{}");
            case "models/typed.json": return parser.parse("{\"9s\":\"parameterized\"}");
            case "models/invalid.json": return parser.parse("{");
            case "models/array.json": return parser.parse("[]");
            case "models/invalid-type.json": return parser.parse("{\"9s\":{}}");
            default: throw new FileNotFoundException(file.toString());
        }
    }

    private static ModelStartupCache.Session session(Path file) {
        return new ModelStartupCache.Session(MANAGER, Collections.singletonMap(Kind.LIB_NINE,
                new ModelStartupCache.Store(Kind.LIB_NINE, file, "libnine1")), path -> "pack");
    }

    private static ResourceLocation model(String name) {
        return new ResourceLocation("demo:models/" + name + ".json");
    }

    private static Method replayLibNineHook() throws Exception {
        ClassNode mixin = readClass(Type.getInternalName(MixinL9Models.class));
        MethodNode read = method(mixin, "stellar_core$readModelType");
        // 重放实际 Mixin，只替换全局资源管理器和读取来源，不加载游戏或 LibNine 的注册逻辑。
        String fixture = Type.getInternalName(ModelRejectionHooksTest.class);
        for (AbstractInsnNode insn : read.instructions.toArray()) {
            if (insn instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode) insn;
                if (call.name.equals("getAsJson") || call.name.equals("activeForClient")) call.owner = fixture;
            } else if (insn instanceof FieldInsnNode && ((FieldInsnNode) insn).owner.equals(mixin.name)) {
                ((FieldInsnNode) insn).owner = fixture;
            }
        }
        read.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
        ClassWriter target = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        target.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, fixture + "$LibNineReplay", null, "java/lang/Object", null);
        read.accept(target);
        target.visitEnd();
        return new ClassLoader(ModelRejectionHooksTest.class.getClassLoader()) {
            Class<?> define(byte[] bytes) {
                return defineClass(null, bytes, 0, bytes.length);
            }
        }.define(target.toByteArray()).getDeclaredMethod(read.name, ResourceLocation.class);
    }

    private static ClassNode readClass(String name) throws Exception {
        try (InputStream in = ModelRejectionHooksTest.class.getClassLoader().getResourceAsStream(name + ".class")) {
            assertNotNull(name, in);
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node;
        }
    }

    private static MethodNode method(ClassNode owner, String name) {
        return owner.methods.stream().filter(method -> method.name.equals(name)).findFirst().get();
    }
}
