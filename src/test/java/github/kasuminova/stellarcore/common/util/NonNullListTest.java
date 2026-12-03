package github.kasuminova.stellarcore.common.util;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class NonNullListTest {

    @Test
    public void 普通列表清空后可以再次使用() {
        NonNullList<String> list = new NonNullList<>();
        list.addAll(Arrays.asList("stone", "dirt"));
        list.clear();
        assertTrue(list.isEmpty());
        list.clear();
        list.add("wood");
        assertEquals(Collections.singletonList("wood"), list);
    }

    @Test
    public void 大列表清空不会逐项删除和搬移数组() {
        ObjectArrayList<Integer> backing = new ObjectArrayList<Integer>() {
            @Override
            public Integer remove(int index) {
                throw new AssertionError("清空不应逐项删除");
            }
        };
        for (int i = 0; i < 100000; i++) {
            backing.add(i);
        }
        NonNullList<Integer> list = new NonNullList<>(backing, null);
        list.clear();
        assertEquals(0, backing.size());
        assertEquals(0, list.size());
        list.add(7);
        assertEquals(Integer.valueOf(7), backing.get(0));
    }

    @Test
    public void 有默认值的列表清空保留槽位并回填同一默认对象() {
        Object fill = new Object();
        ObjectArrayList<Object> backing = new ObjectArrayList<>(Arrays.asList(new Object(), fill, new Object()));
        NonNullList<Object> list = new NonNullList<>(backing, fill);
        list.clear();
        assertEquals(3, list.size());
        for (Object value : backing) {
            assertSame(fill, value);
        }
        list.set(1, new Object());
        list.clear();
        assertSame(fill, list.get(1));
    }

    @Test
    public void 固定长度底层列表仍支持默认值回填() {
        String[] values = {"stone", "dirt"};
        NonNullList<String> list = new NonNullList<>(Arrays.asList(values), "empty");
        list.clear();
        assertArrayEquals(new String[]{"empty", "empty"}, values);
        assertEquals(2, list.size());
    }

    @Test(expected = NullPointerException.class)
    public void 清空优化仍拒绝空元素() {
        NonNullList<String> list = new NonNullList<>();
        list.clear();
        list.add(null);
    }
}
