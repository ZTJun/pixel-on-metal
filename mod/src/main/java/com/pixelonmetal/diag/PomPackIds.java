package com.pixelonmetal.diag;

import net.minecraft.server.packs.PackResources;

import java.lang.reflect.Method;

/**
 * packId 运行时解析：prod srg jar 中 PackResources 的 packId 实名为
 * m_5542_（javap 实证），mixin 合并代码内的 Mojmap 直调曾触发
 * NoSuchMethodError。反射按运行时类解析、双名兜底（prod=SRG /
 * dev=Mojmap），对 remap 改写零依赖。每轮 reload 仅调 ≤24 次，
 * 反射开销可忽略。
 */
public final class PomPackIds {

    private static final Method PACK_ID = find();

    private static Method find() {
        for (String name : new String[]{"m_5542_", "packId"}) {
            try {
                return PackResources.class.getMethod(name);
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    public static String of(PackResources p) {
        if (PACK_ID == null) return String.valueOf(p);
        try {
            return (String) PACK_ID.invoke(p);
        } catch (ReflectiveOperationException e) {
            return p.getClass().getSimpleName();
        }
    }

    private PomPackIds() { }
}
