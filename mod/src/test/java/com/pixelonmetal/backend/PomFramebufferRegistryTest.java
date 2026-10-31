package com.pixelonmetal.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PomFramebufferRegistryTest {

    @Test
    void allocateLookupFree() {
        PomFramebufferRegistry reg = new PomFramebufferRegistry();
        int id = reg.allocate();
        assertTrue(id > 0);
        PomFramebuffer fb = reg.lookup(id);
        assertNotNull(fb);
        reg.free(id);
        assertNull(reg.lookup(id));
        reg.free(id); // 重复 free 不炸
        assertNull(reg.lookup(-1));
    }

    @Test
    void idsAreMonotonic() {
        PomFramebufferRegistry reg = new PomFramebufferRegistry();
        int a = reg.allocate();
        int b = reg.allocate();
        assertTrue(b > a);
        reg.free(a);
        int c = reg.allocate();
        assertTrue(c > b); // 不复用 id（GL 语义：gen 返回新名）
    }

    @Test
    void attachmentsAreEditable() {
        PomFramebufferRegistry reg = new PomFramebufferRegistry();
        int id = reg.allocate();
        PomFramebuffer fb = reg.lookup(id);
        fb.setColor(0, 1234L);
        fb.setDepth(99L);
        assertEquals(1234L, fb.colorTex(0));
        assertEquals(99L, fb.depthTex());
        assertEquals(0L, fb.colorTex(1));
    }

    // ---- G4：附件 level/slice 打包 ----

    @Test
    void attachmentLevelSlicePacked() {
        PomFramebufferRegistry reg = new PomFramebufferRegistry();
        PomFramebuffer fb = reg.lookup(reg.allocate());
        fb.setColor(0, 77L, 3, 5);
        fb.setDepth(88L, 1, 2);
        fb.setStencil(99L, 0, 4);
        assertEquals(77L, fb.colorTex(0));
        assertEquals(3, fb.colorLevel(0));
        assertEquals(5, fb.colorSlice(0));
        assertEquals(88L, fb.depthTex());
        assertEquals(1, fb.depthLevel());
        assertEquals(2, fb.depthSlice());
        assertEquals(99L, fb.stencilTex());
        assertEquals(0, fb.stencilLevel());
        assertEquals(4, fb.stencilSlice());
    }

    @Test
    void legacySettersDefaultLevelSliceZero() {
        PomFramebufferRegistry reg = new PomFramebufferRegistry();
        PomFramebuffer fb = reg.lookup(reg.allocate());
        fb.setColor(0, 55L);
        fb.setDepth(66L);
        fb.setStencil(44L);
        assertEquals(0, fb.colorLevel(0));
        assertEquals(0, fb.colorSlice(0));
        assertEquals(0, fb.depthLevel());
        assertEquals(0, fb.depthSlice());
        assertEquals(0, fb.stencilLevel());
        assertEquals(0, fb.stencilSlice());
    }
}
