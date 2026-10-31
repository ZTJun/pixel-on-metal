package com.pixelonmetal.mixin;

import com.pixelonmetal.diag.PomHot;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.entity.Entity;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * I-30 瓶颈外延量测：LevelRenderer.renderLevel 整段（首轮实测
 * 世界内 ≈6.9ms/帧，占帧时大头）再拆四段归因：
 *   setR = setupRender   相机/视锥剔除 + Embeddium 区块段迭代
 *   entR = renderEntity  逐实体累计（每实体一调，te 自然求和）
 *   layR = renderChunkLayer 六层 chunk pass（含我方 BVN 批路径）
 *   lvlR = renderLevel 整段（父站，残差=天空/云/粒子/outline 等）
 *   skyR = renderSky / cldR = renderClouds / snoR = renderSnowAndRain
 *   cmpR = compileChunks（mesh 编译/上传调度）——p95 残差四分，
 *   require=0 防天空/天气类 mod @Overwrite 致 hard-fail。
 * flush 侧由 BufferSourceMixin 的 endB 站在 MultiBufferSource 上测。
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {

    private long pom$lr0;
    private long pom$s0;
    private long pom$e0;
    private long pom$l0;
    private long pom$k0;
    private long pom$c0;
    private long pom$w0;
    private long pom$m0;

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void pom$lrHead(PoseStack ps, float pt, long nano, boolean rbe,
                            Camera cam, GameRenderer gr, LightTexture lt,
                            Matrix4f proj, CallbackInfo ci) {
        pom$lr0 = PomHot.t();
    }

    @Inject(method = "renderLevel", at = @At("TAIL"))
    private void pom$lrTail(PoseStack ps, float pt, long nano, boolean rbe,
                            Camera cam, GameRenderer gr, LightTexture lt,
                            Matrix4f proj, CallbackInfo ci) {
        PomHot.te("lvlR", pom$lr0);
    }

    @Inject(method = "setupRender", at = @At("HEAD"))
    private void pom$sHead(Camera cam, Frustum fr, boolean captured,
                           boolean spectator, CallbackInfo ci) {
        pom$s0 = PomHot.t();
    }

    @Inject(method = "setupRender", at = @At("TAIL"))
    private void pom$sTail(Camera cam, Frustum fr, boolean captured,
                           boolean spectator, CallbackInfo ci) {
        PomHot.te("setR", pom$s0);
    }

    @Inject(method = "renderEntity", at = @At("HEAD"))
    private void pom$eHead(Entity e, double x, double y, double z,
                           float pt, PoseStack ps, MultiBufferSource buf,
                           CallbackInfo ci) {
        pom$e0 = PomHot.t();
    }

    @Inject(method = "renderEntity", at = @At("TAIL"))
    private void pom$eTail(Entity e, double x, double y, double z,
                           float pt, PoseStack ps, MultiBufferSource buf,
                           CallbackInfo ci) {
        PomHot.te("entR", pom$e0);
    }

    @Inject(method = "renderChunkLayer", at = @At("HEAD"))
    private void pom$lHead(RenderType rt, PoseStack ps, double x,
                           double y, double z, Matrix4f proj,
                           CallbackInfo ci) {
        pom$l0 = PomHot.t();
    }

    @Inject(method = "renderChunkLayer", at = @At("TAIL"))
    private void pom$lTail(RenderType rt, PoseStack ps, double x,
                           double y, double z, Matrix4f proj,
                           CallbackInfo ci) {
        PomHot.te("layR", pom$l0);
    }

    @Inject(method = "renderSky", at = @At("HEAD"), require = 0)
    private void pom$kHead(PoseStack ps, Matrix4f proj, float pt,
                           Camera cam, boolean fog, Runnable fogSetup,
                           CallbackInfo ci) {
        pom$k0 = PomHot.t();
    }

    @Inject(method = "renderSky", at = @At("TAIL"), require = 0)
    private void pom$kTail(PoseStack ps, Matrix4f proj, float pt,
                           Camera cam, boolean fog, Runnable fogSetup,
                           CallbackInfo ci) {
        PomHot.te("skyR", pom$k0);
    }

    @Inject(method = "renderClouds", at = @At("HEAD"), require = 0)
    private void pom$cHead(PoseStack ps, Matrix4f proj, float pt,
                           double x, double y, double z, CallbackInfo ci) {
        pom$c0 = PomHot.t();
    }

    @Inject(method = "renderClouds", at = @At("TAIL"), require = 0)
    private void pom$cTail(PoseStack ps, Matrix4f proj, float pt,
                           double x, double y, double z, CallbackInfo ci) {
        PomHot.te("cldR", pom$c0);
    }

    @Inject(method = "renderSnowAndRain", at = @At("HEAD"), require = 0)
    private void pom$wHead(LightTexture lt, float pt, double x,
                           double y, double z, CallbackInfo ci) {
        pom$w0 = PomHot.t();
    }

    @Inject(method = "renderSnowAndRain", at = @At("TAIL"), require = 0)
    private void pom$wTail(LightTexture lt, float pt, double x,
                           double y, double z, CallbackInfo ci) {
        PomHot.te("snoR", pom$w0);
    }

    @Inject(method = "compileChunks", at = @At("HEAD"), require = 0)
    private void pom$mHead(Camera cam, CallbackInfo ci) {
        pom$m0 = PomHot.t();
    }

    @Inject(method = "compileChunks", at = @At("TAIL"), require = 0)
    private void pom$mTail(Camera cam, CallbackInfo ci) {
        PomHot.te("cmpR", pom$m0);
    }
}
