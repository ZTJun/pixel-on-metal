package com.pixelonmetal.mixin;

import com.pixelonmetal.compat.PomL3;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * L3b 视锥分量：calculateFrustum HEAD 采样两矩阵 32f——全量视锥内容
 * （aspect/roll/zoom/proj 改写全覆盖）。offsetFrustum 只平移相机，
 * 已由 transform 三 double 覆盖不需另采。MC 类走 refmap 常规 remap。
 */
@Mixin(Frustum.class)
public abstract class FrustumL3Mixin {

    @Inject(method = "calculateFrustum", at = @At("HEAD"))
    private void pom$l3Frustum(Matrix4f proj, Matrix4f mv, CallbackInfo ci) {
        PomL3.captureFrustum(proj, mv);
    }
}
