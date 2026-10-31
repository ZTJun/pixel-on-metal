package com.pixelonmetal.bridge;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PomHandlesTest {

    @Test
    void pinLookupUnpin() {
        Object o = new Object();
        long h = PomHandles.pin(o);
        assertNotEquals(0L, h);
        assertSame(o, PomHandles.lookup(h));
        PomHandles.unpin(h);
        assertNull(PomHandles.lookup(h));
    }

    @Test
    void pinsAreUnique() {
        long a = PomHandles.pin(new Object());
        long b = PomHandles.pin(new Object());
        assertNotEquals(a, b);
        PomHandles.unpin(a);
        PomHandles.unpin(b);
    }
}
