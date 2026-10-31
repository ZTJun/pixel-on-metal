package com.pixelonmetal.backend;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.diag.PomState;

/**
 * Metal 堆预算门（D33——panic×2 防御层）：分配前查 device.currentAllocatedSize，
 * 超预算 → 返回 false（调用方走既有 0 句柄失败路：渲染坏帧但进程存活），
 * 并打 BUDGET_BLOCK 标记供日志取证。
 *
 * 语义定位：这不是性能优化而是失败模式转换——把「不可见累积→系统级拖死」
 * 换成「显式拒绝→应用层可诊断」。预算用 -Dpom.mtlbudget.mb 设置，0=关闭。
 * 每分配一次 JNI 调用；分配频率远低于 draw，开销可忽略。
 */
public final class PomBudget {
    private static final long BUDGET = Long.getLong("pom.mtlbudget.mb", 0) * 1048576L;
    private static long blocked = 0;

    private PomBudget() {}

    /** @return false = 拒绝本次分配（调用方按 0 句柄失败处理） */
    public static boolean allow(long estBytes) {
        if (BUDGET <= 0) return true;
        long cur = PomBridge.pomDeviceAllocatedSize(PomBridge.device());
        // P2-M4 归因：单笔 ≥256MB 的分配记一条（抓 20G 单步暴涨的申请人）。
        if (estBytes >= (256L << 20)) {
            PomState.markKV("BIGALLOC", "est=" + (estBytes >> 20) + "M cur="
                    + (cur >> 20) + "M");
        }
        if (cur <= 0 || cur + estBytes <= BUDGET) return true;
        blocked++;
        if (blocked <= 8 || (blocked & 0x3f) == 0) {
            PomState.markKV("BUDGET_BLOCK", "cur=" + (cur >> 20) + "M est="
                    + (estBytes >> 20) + "M cap=" + (BUDGET >> 20) + "M n=" + blocked);
        }
        return false;
    }
}
