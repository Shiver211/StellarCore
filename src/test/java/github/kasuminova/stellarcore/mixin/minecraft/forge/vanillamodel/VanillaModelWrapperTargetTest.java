package github.kasuminova.stellarcore.mixin.minecraft.forge.vanillamodel;

import com.google.common.collect.ImmutableMap;
import net.minecraftforge.client.model.animation.ModelBlockAnimation;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.io.InputStream;
import java.lang.reflect.Field;

import static org.junit.Assert.*;

public class VanillaModelWrapperTargetTest {

    @Test
    public void forgeVanillaModelWrapperMatchesMixinTargetAssumptions() throws Exception {
        ClassNode wrapper = readClass("net/minecraftforge/client/model/ModelLoader$VanillaModelWrapper.class");

        FieldNode animationField = wrapper.fields.stream()
                .filter(f -> "animation".equals(f.name))
                .findFirst()
                .orElse(null);
        assertNotNull("Expected animation field on ModelLoader$VanillaModelWrapper", animationField);
        assertEquals("Lnet/minecraftforge/client/model/animation/ModelBlockAnimation;", animationField.desc);

        MethodNode bakeNormal = wrapper.methods.stream()
                .filter(m -> "bakeNormal".equals(m.name))
                .findFirst()
                .orElse(null);
        assertNotNull("Expected bakeNormal method on ModelLoader$VanillaModelWrapper", bakeNormal);

        int newAnonCount = 0;
        for (AbstractInsnNode insn = bakeNormal.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.NEW && insn instanceof TypeInsnNode) {
                if ("net/minecraftforge/client/model/ModelLoader$VanillaModelWrapper$1".equals(((TypeInsnNode) insn).desc)) {
                    newAnonCount++;
                }
            }
        }
        assertEquals("Expected single NEW ModelLoader$VanillaModelWrapper$1 injection point in bakeNormal", 1, newAnonCount);

        // 核对 ModelBlockAnimation.joints 字段存在且类型匹配 AccessorModelBlockAnimation。
        Field jointsField = ModelBlockAnimation.class.getDeclaredField("joints");
        assertEquals(ImmutableMap.class, jointsField.getType());
    }

    private static ClassNode readClass(final String resourcePath) throws Exception {
        try (InputStream in = VanillaModelWrapperTargetTest.class.getClassLoader().getResourceAsStream(resourcePath)) {
            assertNotNull("Missing class resource: " + resourcePath, in);
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, 0);
            return node;
        }
    }
}
