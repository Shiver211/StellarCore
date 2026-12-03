package github.kasuminova.stellarcore.common.util;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import javax.annotation.Nullable;
import java.util.List;

public class NonNullList<E> extends net.minecraft.util.NonNullList<E> {

    @Nullable
    private final List<E> clearableDelegate;

    public NonNullList() {
        this(new ObjectArrayList<>(), null);
    }

    public NonNullList(final List<E> delegateIn, @Nullable final E listType) {
        super(delegateIn, listType);
        this.clearableDelegate = listType == null ? delegateIn : null;
    }

    @Override
    public void clear() {
        if (clearableDelegate != null) {
            // 直接清空底层数组，避免 AbstractList 逐项删除并反复搬移剩余元素。
            clearableDelegate.clear();
        } else {
            // 带默认值的列表必须保留长度，并把每个槽位恢复为默认值。
            super.clear();
        }
    }

}
