package com.pixelonmetal.compat;

/**
 * L3b 双代际计数器——(region,pass) 批内容代际签名（docs/research/
 * l3-generation-key.md，b0d5bb2e 证明修订版）。
 *
 * worldGen = Embeddium 结构变更（RenderSectionManager 的 needsUpdate=true
 *   六个写点 FIELD 注入 bump；update():143 的 =false 清除点不在表内）。
 * viewGen  = findVisible 遍历输入签名（相机 3-double 含分数位 +
 *   视锥两矩阵 + searchDist + 有效 occl 布尔；shaderpack 在场时由
 *   mixin 侧直接 bumpView 强制每调失效——阴影通道签名面外覆盖）。
 *
 * 键消费方：PomMergeCache.prepare 的 cleanGen 快径（genPair 全同 ⇒
 * 批字节逐字节不变，跳过 3×n 内容哈希+pendingSpans 解算）。
 * 签名面故意只用原生/JOML 类型——PomL3 类在 Embeddium 缺席时也可加载。
 * 开关：-Dpom.l3b（默认关）。
 */
public final class PomL3 {
    public static final boolean ON;
    static {
        String v = System.getProperty("pom.l3b");
        ON = v != null && !v.equals("0")
                && !v.equalsIgnoreCase("false") && !v.equalsIgnoreCase("no");
    }
    private PomL3() {}

    public static volatile long worldGen, viewGen;
    /** 遍历代际快照（findVisible HEAD 时刻的 gen 对）——烘焙/判净
     *  一律以快照为准：帧内 traversal 后 bump（updateChunksImmediately
     *  二次 uploadChunks 等）会与快照错开、下帧必然 miss（审计 BUG-B）。 */
    public static volatile long snapWorld, snapView;
    private static long lastViewSig = Long.MIN_VALUE;
    private static long lastDrawSig = Long.MIN_VALUE;
    private static volatile long frustumSig;

    /** needsUpdate=true 写点（ctor/onSectionAdded/onSectionRemoved/
     *  uploadChunks/markGraphDirty/scheduleRebuild）。 */
    public static void bumpWorld() { if (ON) worldGen++; }

    /** 签名面外强制失效（shaderpack/阴影通道）——每调翻转保证永不 clean。 */
    public static void bumpView() { if (ON) viewGen++; }

    /** Frustum.calculateFrustum(HEAD)：两矩阵 32f = 全量视锥内容
     *  （aspect/roll/zoom/投影改写全覆盖；offsetFrustum 只移相机，
     *   相机分量已由 transform 三 double 采入）。 */
    public static void captureFrustum(org.joml.Matrix4f proj, org.joml.Matrix4f mv) {
        if (!ON) return;
        frustumSig = mhash(proj) * 0x9E3779B97F4A7C15L + mhash(mv);
    }

    /** OcclusionCuller.findVisible(HEAD)：遍历输入有效值采样。
     *  ≠prev 即 bump——只在 update() 真跑时被调（needsUpdate 门内）。 */
    public static void sampleViewSig(double cx, double cy, double cz,
                                     float searchDist, boolean occl) {
        if (!ON) return;
        long h = mix(Double.doubleToLongBits(cx))
               ^ mix(Double.doubleToLongBits(cy) * 31L)
               ^ mix(Double.doubleToLongBits(cz) * 961L)
               ^ mix(frustumSig)
               ^ mix(Double.doubleToLongBits(searchDist) * 0x85EBCA6BL)
               ^ (occl ? 0xFF51AFD7ED558CCDL : 0L);
        if (h != lastViewSig) { lastViewSig = h; viewGen++; }
        snapWorld = worldGen; snapView = viewGen;   // 遍历代际快照
    }

    /** DefaultChunkRenderer.fillCommandBuffer(HEAD)：draw 侧相机 int
     *  三元组 + 有效 faceCulling——capturedFrustum 冻结时遍历相机与
     *  draw 相机分叉，面剔除掩码属 draw 相机签名面（审计 BUG-C）。
     *  变即 bumpView 全局失效（下一帧 miss→hash 兜底重烘）。 */
    public static void sampleDrawCam(int x, int y, int z, boolean cull) {
        if (!ON) return;
        long h = mix(x) ^ mix(y * 31L) ^ mix(z * 961L)
               ^ (cull ? 0x9E3779B97F4A7C15L : 0L);
        if (h != lastDrawSig) { lastDrawSig = h; viewGen++; }
    }

    private static long mhash(org.joml.Matrix4f m) {
        long h = 0xCBF29CE484222325L;
        h = f(h, m.m00()); h = f(h, m.m01()); h = f(h, m.m02()); h = f(h, m.m03());
        h = f(h, m.m10()); h = f(h, m.m11()); h = f(h, m.m12()); h = f(h, m.m13());
        h = f(h, m.m20()); h = f(h, m.m21()); h = f(h, m.m22()); h = f(h, m.m23());
        h = f(h, m.m30()); h = f(h, m.m31()); h = f(h, m.m32()); h = f(h, m.m33());
        return h;
    }
    private static long f(long h, float v) {
        return (h ^ Float.floatToRawIntBits(v)) * 0x100000001B3L;
    }
    private static long mix(long z) {
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return z ^ (z >>> 33);
    }
}
