package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomL3;
import me.jellysquid.mods.sodium.client.render.chunk.occlusion.OcclusionCuller;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import org.embeddedt.embeddium.render.ShaderModBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * L3b viewGen：OcclusionCuller.findVisible HEAD 采样遍历输入有效值
 * （update() 有 needsUpdate() 门——本方法只在真重收集时被调，采样
 *  成本天然按帧计）。
 * shaderpack 在场 → bumpView 每调强制失效（阴影 pass 会用阴影相机
 * 视锥再跑本方法+强制 useBlockFaceCulling=false——签名面外，整门
 * 停用是最简可证安全方案）。
 * remap=false：Embeddium 自有成员。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.render.chunk.occlusion.OcclusionCuller")
public abstract class OcclusionCullerL3Mixin {

    @Inject(method = "findVisible", at = @At("HEAD"), remap = false)
    private void pom$l3ViewSig(OcclusionCuller.Visitor visitor, Viewport viewport,
                               float searchDistance, boolean useOcclusionCulling,
                               int frame, CallbackInfo ci) {
        if (ShaderModBridge.areShadersEnabled()) { PomL3.bumpView(); return; }
        var tr = viewport.getTransform();
        PomL3.sampleViewSig(tr.x, tr.y, tr.z, searchDistance, useOcclusionCulling);
    }
}
