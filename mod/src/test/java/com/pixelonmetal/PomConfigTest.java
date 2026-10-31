package com.pixelonmetal;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Task 8 门控配置：-Dpom.backend / -Dpom.gl / 自检与验收开关的解析与 mixin 决策矩阵。
 */
class PomConfigTest {

    private static PomConfig cfg(Map<String, String> props) {
        return PomConfig.from(props::get);
    }

    // ---- backend 解析 ----

    @Test
    void defaultBackendIsMetal() {
        assertEquals(PomConfig.Backend.METAL, cfg(Map.of()).backend());
    }

    @Test
    void backendGlParsed() {
        assertEquals(PomConfig.Backend.GL, cfg(Map.of("pom.backend", "gl")).backend());
    }

    @Test
    void backendInvalidFallsBackToMetal() {
        assertEquals(PomConfig.Backend.METAL, cfg(Map.of("pom.backend", "vulkan")).backend());
    }

    // ---- gl 上下文模式 ----

    @Test
    void defaultGlContextIsKeep() {
        assertEquals(PomConfig.GlContext.KEEP, cfg(Map.of()).glContext());
    }

    @Test
    void glContextNoapiParsed() {
        assertEquals(PomConfig.GlContext.NOAPI, cfg(Map.of("pom.gl", "noapi")).glContext());
    }

    // ---- 开关 ----

    @Test
    void selftestFlag() {
        assertFalse(cfg(Map.of()).selftest());
        assertTrue(cfg(Map.of("pom.selftest", "1")).selftest());
        assertTrue(cfg(Map.of("pom.selftest", "true")).selftest());
    }

    @Test
    void watermarkFlag() {
        assertFalse(cfg(Map.of()).watermark());
        assertTrue(cfg(Map.of("pom.watermark", "true")).watermark());
    }

    @Test
    void dumpFramesParsesInt() {
        assertEquals(0, cfg(Map.of()).dumpFrames());
        assertEquals(300, cfg(Map.of("pom.dumpframes", "300")).dumpFrames());
        assertEquals(0, cfg(Map.of("pom.dumpframes", "abc")).dumpFrames());
        assertEquals(0, cfg(Map.of("pom.dumpframes", "-5")).dumpFrames());
    }

    @Test
    void exitAfterParsesInt() {
        assertEquals(0, cfg(Map.of()).exitAfter());
        assertEquals(600, cfg(Map.of("pom.exitafter", "600")).exitAfter());
        assertEquals(0, cfg(Map.of("pom.exitafter", "abc")).exitAfter());
    }

    @Test
    void attachFailFlag() {
        assertFalse(cfg(Map.of()).attachFail());
        assertTrue(cfg(Map.of("pom.attach.fail", "1")).attachFail());
    }

    // ---- mixin 决策矩阵 ----

    private static final String PRESENT = "com.pixelonmetal.mixin.RenderSystemMixin";
    private static final String FACADE = "com.pixelonmetal.mixin.GlStateManagerMixin";
    private static final String NOAPI_WINDOW = "com.pixelonmetal.mixin.WindowNoApiMixin";
    private static final String NOAPI_DEBUG = "com.pixelonmetal.mixin.GlDebugMixin";
    private static final String NOAPI_TQ = "com.pixelonmetal.mixin.TimerQueryMixin";

    @Test
    void backendGlRejectsAll() {
        PomConfig c = cfg(Map.of("pom.backend", "gl"));
        assertFalse(c.applyMixin(PRESENT));
        assertFalse(c.applyMixin(FACADE));
        assertFalse(c.applyMixin(NOAPI_WINDOW));
        assertFalse(c.applyMixin(NOAPI_DEBUG));
        assertFalse(c.applyMixin(NOAPI_TQ));
    }

    @Test
    void metalKeepAppliesCoreNotNoapi() {
        PomConfig c = cfg(Map.of("pom.backend", "metal"));
        assertTrue(c.applyMixin(PRESENT));
        assertTrue(c.applyMixin(FACADE));
        assertFalse(c.applyMixin(NOAPI_WINDOW));
        assertFalse(c.applyMixin(NOAPI_DEBUG));
        assertFalse(c.applyMixin(NOAPI_TQ));
    }

    @Test
    void metalNoapiAppliesEverything() {
        PomConfig c = cfg(Map.of("pom.backend", "metal", "pom.gl", "noapi"));
        assertTrue(c.applyMixin(PRESENT));
        assertTrue(c.applyMixin(FACADE));
        assertTrue(c.applyMixin(NOAPI_WINDOW));
        assertTrue(c.applyMixin(NOAPI_DEBUG));
        assertTrue(c.applyMixin(NOAPI_TQ));
    }

    @Test
    void noapiMixinsNeverApplyWithoutNoapiFlag() {
        // backend=gl + gl=noapi（矛盾输入）仍应全拒——gl 优先级最高
        PomConfig c = cfg(Map.of("pom.backend", "gl", "pom.gl", "noapi"));
        assertFalse(c.applyMixin(NOAPI_WINDOW));
        assertFalse(c.applyMixin(PRESENT));
    }
}
