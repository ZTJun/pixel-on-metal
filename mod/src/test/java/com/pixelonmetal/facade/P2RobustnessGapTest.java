package com.pixelonmetal.facade;

import com.pixelonmetal.backend.PomVertexArray;
import com.pixelonmetal.diag.PomState;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2 robustness 高优项中 *尚未实现* 子项的现状钉档（tripwire + 禁用规约）。
 * p2-robustness-guide §C2/§R2/§R3/§T1-T2 的实现空位：
 *
 *  tripwire 断言描述 *现状*——实现落地时它们会变红，强迫修复者回头
 *  更新本类（与对应 @Disabled 规约测试一并转正）。
 *  @Disabled 断言描述 *目标语义*——实现后去掉注解即启用。
 */
class P2RobustnessGapTest {

    // ==================== P2-C2：sentTex 键未升维（ABA 窗口敞开）====================

    @Test
    void c2_sentTexKey_remainsHandleOnly_tripwire() throws Exception {
        // P2-C2 已实现：sentTex 键 = PomTexture 记录引用（分配唯一，天然
        // 免 ABA——handle 是 ObjC 裸指针，对象释放后地址可被复用）。
        Field f = PomDrawEngine.class.getDeclaredField("sentTex");
        assertEquals(com.pixelonmetal.backend.PomTexture[].class, f.getType(),
                "P2-C2：sentTex 键应为记录引用而非 handle 裸值");
        f.setAccessible(true);
        assertEquals(PomFacade.MAX_TEX_UNITS,
                ((com.pixelonmetal.backend.PomTexture[]) f.get(null)).length);
    }

    // ==================== P2-R2/C3：GL stride=0 未展开 ====================

    @Test
    void r2_strideZero_passthrough_tripwire() {
        // P2-R2 已实现（PomVertexArray.buildDesc 归一 effStride=size*typeSize）。
        // GL「stride=0 = 紧密打包」语义现在正确展开，不再透传 Metal 常量取数。
        PomVertexArray v = new PomVertexArray(1);
        v.attribPointer(0, 3, 5126, false, 0, 0, 42);   // FLOAT3, stride=0
        v.enableAttrib(0, true);
        PomVertexArray.Desc d = v.buildDesc();
        assertEquals(0, d.badFmt);
        assertEquals(12, d.layouts[1],
                "P2-R2：stride=0 应展开为 size*elemSize=12");
    }

    @Test
    void r2_strideZero_shouldExpandToTightlyPacked() {
        // 多类型校验：UBYTE4=4B、USHORT3=6B、FLOAT4=16B
        PomVertexArray v = new PomVertexArray(1);
        v.attribPointer(0, 4, 5121, true, 0, 0, 42);    // UBYTE4 n → 4B
        v.attribPointer(1, 3, 5123, false, 0, 0, 43);   // USHORT3 → 6B
        v.attribPointer(2, 4, 5126, false, 0, 0, 44);   // FLOAT4 → 16B
        v.enableAttrib(0, true);
        v.enableAttrib(1, true);
        v.enableAttrib(2, true);
        PomVertexArray.Desc d = v.buildDesc();
        assertEquals(4, d.layouts[1]);
        assertEquals(6, d.layouts[4]);
        assertEquals(16, d.layouts[7]);
    }

    // ==================== P2-T1：渲染线程哨兵缺位 ====================

    @Test
    void t1_renderThreadGuard_present() throws Exception {
        // P2-T1 已实现：PomFacade.onRenderThread/markRenderThread +
        // active() 咽喉哨兵（noapi 吞并计数、keep 拒传复现 vanilla 断言路径）。
        // 未标定时放行；标定后异线程判定为 false。
        assertTrue(PomFacade.onRenderThread(), "未标定应放行");
        PomFacade.markRenderThread(); // 幂等：首标定线程即哨兵线
        if (Thread.currentThread() == getGlThread()) {
            java.util.concurrent.atomic.AtomicBoolean other = new java.util.concurrent.atomic.AtomicBoolean(true);
            Thread w = new Thread(() -> other.set(PomFacade.onRenderThread()));
            w.start(); w.join();
            assertTrue(!other.get(), "worker 线程应判为非渲染线程");
        }
    }

    private static Thread getGlThread() throws Exception {
        Field f = PomFacade.class.getDeclaredField("glThread");
        f.setAccessible(true);
        return (Thread) f.get(null);
    }

    // ==================== P2-E2：markKV(*_FAIL, lastError) 惯例冒烟 ====================

    @Test
    void e2_failMarkConvention_smoke() {
        // E2 惯例的运行侧可测面：markKV 存在且不炸（错误槽转储的落点）。
        assertDoesNotThrow(() -> PomState.markKV("P2_TEST_FAIL",
                "err=synthetic-check"));
        // 计数前缀段（HB 行内嵌同款）可用——*Fail 计数惯例的另一半。
        PomStats.hit("p2test.fail");
        assertTrue(PomStats.segment("p2test.").contains("fail="),
                "PomStats.segment 应能取出 *Fail 计数");
    }
}
