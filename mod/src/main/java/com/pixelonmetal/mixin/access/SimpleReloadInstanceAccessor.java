package com.pixelonmetal.mixin.access;

import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.SimpleReloadInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Set;

/**
 * SimpleReloadInstance.preparingListeners（包私有 HashSet）只读访问——
 * 「仍在 prepare 阶段的监听器集合」即加载屏上缺失的阶段名数据源
 * （LoadingOverlay 只画聚合百分比，vanilla 不暴露当前在跑谁）。
 * vanilla 下写侧被 marshal 到 apply/主线程执行器——与渲染线程读侧
 * 同线程，CME 实际不可能；HashSet 为 modded off-thread executor
 * 形态的兜底，调用方须吞 RuntimeException 容错（遥测级用途，
 * 错一帧不补偿）。
 */
@Mixin(SimpleReloadInstance.class)
public interface SimpleReloadInstanceAccessor {
    @Accessor("preparingListeners")
    Set<PreparableReloadListener> pom$getPreparing();
}
