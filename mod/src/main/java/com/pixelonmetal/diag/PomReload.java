package com.pixelonmetal.diag;

import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ReloadInstance;

import java.lang.reflect.Method;

/**
 * ReloadInstance/PreparableReloadListener 运行时解析（PomPackIds 同款）。
 * 两者均为接口——mixin @Invoker 在接口目标上生成的调用体用 invokevirtual，
 * prod 实证 IncompatibleClassChangeError；反射双名兜底对 remap 零依赖。
 * 仅加载期按帧调用（≤每秒数次），反射开销可忽略。
 */
public final class PomReload {

    private static final Method ACTUAL_PROGRESS =
            find(ReloadInstance.class, "m_7750_", "getActualProgress");
    private static final Method IS_DONE =
            find(ReloadInstance.class, "m_7746_", "isDone");
    private static final Method LISTENER_NAME =
            find(PreparableReloadListener.class, "m_7812_", "getName");

    private static Method find(Class<?> cls, String... names) {
        for (String n : names) {
            try {
                return cls.getMethod(n);
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    public static float actualProgress(ReloadInstance r) {
        if (r == null || ACTUAL_PROGRESS == null) return 0f;
        try {
            return (Float) ACTUAL_PROGRESS.invoke(r);
        } catch (ReflectiveOperationException e) {
            return 0f;
        }
    }

    public static boolean isDone(ReloadInstance r) {
        if (r == null || IS_DONE == null) return true;
        try {
            return (Boolean) IS_DONE.invoke(r);
        } catch (ReflectiveOperationException e) {
            return true;
        }
    }

    public static String listenerName(PreparableReloadListener l) {
        if (l == null || LISTENER_NAME == null) return "?";
        try {
            Object v = LISTENER_NAME.invoke(l);
            return v == null ? "?" : v.toString();
        } catch (ReflectiveOperationException e) {
            return l.getClass().getSimpleName();
        }
    }

    private PomReload() { }
}
