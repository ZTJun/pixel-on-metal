package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.PomConfig;
import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.compat.PomGl;
import com.pixelonmetal.facade.PomDrawEngine;
import com.pixelonmetal.facade.PomStats;
import org.lwjgl.opengl.GL32C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * P2/m2a：Embeddium MinecraftClientMixin 帧围栏三调用 → A1 事件。
 * 目标=合并进 Minecraft 的 handler$zoh000$*（zoh000=embeddium MCM 的 mixin 哈希，
 * 0.3.31 钉版下稳定）：mixin-into-mixin 在 ModLauncher 不可行——donor 类按原始
 * 字节流读入（getClassNode 绕开 transformer），target 其 mixin 类永不转换。
 * glFenceSync → 下一提交序号；glClientWaitSync → event wait（cpuRenderAheadLimit
 * 真语义）；glDeleteSync → noop。NO_API 下任何路径都不得回落真 GL（无上下文必炸）。
 */
@Mixin(value = net.minecraft.client.Minecraft.class, priority = 1500)
public abstract class MinecraftClientFenceMixin {

    private static boolean pom$glAlive() {
        return PomConfig.current().glContext() != PomConfig.GlContext.NOAPI;
    }

    @Redirect(method = "handler$zoh000$postRender", remap = false, require = 0,
            at = @At(value = "INVOKE", remap = false,
                target = "Lorg/lwjgl/opengl/GL32C;glFenceSync(II)J"))
    private long pom$fence(int condition, int flags) {
        if (!PomGl.ready() && pom$glAlive()) return GL32C.glFenceSync(condition, flags);
        PomStats.hit("compat.frameFence");
        return PomDrawEngine.nextSignalSeq();   // LongArrayFIFOQueue 承载序号语义
    }

    @Redirect(method = "handler$zoh000$preRender", remap = false, require = 0,
            at = @At(value = "INVOKE", remap = false,
                target = "Lorg/lwjgl/opengl/GL32C;glClientWaitSync(JIJ)I"))
    private int pom$waitSync(long sync, int waitFlags, long timeoutNanos) {
        if (!PomGl.ready() && pom$glAlive())
            return GL32C.glClientWaitSync(sync, waitFlags, timeoutNanos);
        // I-29：seq 未提交时先强制提交本帧 cb，防阻塞等死锁窗口。
        PomDrawEngine.flushForWait(sync);
        long evt = PomDrawEngine.inflightEvent();
        if (evt == 0) return GL32C.GL_ALREADY_SIGNALED;
        boolean ok = PomBridge.pomEventWait(evt, sync,
                timeoutNanos == Long.MAX_VALUE ? 5000
                        : Math.max(1, timeoutNanos / 1_000_000)) == 1;
        if (!ok) PomStats.hit("compat.fenceTimeout");
        return ok ? GL32C.GL_ALREADY_SIGNALED : GL32C.GL_TIMEOUT_EXPIRED;
    }

    @Redirect(method = "handler$zoh000$preRender", remap = false, require = 0,
            at = @At(value = "INVOKE", remap = false,
                target = "Lorg/lwjgl/opengl/GL32C;glDeleteSync(J)V"))
    private void pom$delSync(long sync) {
        if (!PomGl.ready() && pom$glAlive()) GL32C.glDeleteSync(sync);   // 序号无资源
    }
}
