package com.pixelonmetal.bridge;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Java 侧对象钉住表：long id → Object。
 * 用途：把 Java 对象（ByteBuffer 持有者、回调等）钉住并以 id 传给 native，
 * 防 GC；本阶段句柄本身是 ObjC 指针位，此表仅钉 Java 侧对象。
 */
public final class PomHandles {
    private static final AtomicLong NEXT = new AtomicLong(1);
    private static final ConcurrentHashMap<Long, Object> TABLE = new ConcurrentHashMap<>();

    private PomHandles() {}

    public static long pin(Object o) {
        long id = NEXT.getAndIncrement();
        TABLE.put(id, o);
        return id;
    }

    public static Object lookup(long id) {
        return TABLE.get(id);
    }

    public static void unpin(long id) {
        TABLE.remove(id);
    }
}
