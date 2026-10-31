package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomL3;
import me.jellysquid.mods.sodium.client.gl.device.MultiDrawBatch;
import me.jellysquid.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import me.jellysquid.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import me.jellysquid.mods.sodium.client.render.chunk.region.RenderRegion;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import me.jellysquid.mods.sodium.client.render.viewport.CameraTransform;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * L3b draw 侧相机采样（审计 BUG-C）：capturedFrustum 视锥冻结调试下，
 * 遍历用的冻结 Viewport.transform 与 fillCommandBuffer 里喂
 * getVisibleFaces 的实时 camera.intX/Y/Z 分叉——面剔除掩码属 draw
 * 相机签名面，采进 viewGen（变即全局失效一帧，hash 兜底重烘）。
 * 顺带覆盖「draw 相机 ≠ 遍历相机」的一切未知分叉路径。
 * 目标是 Embeddium 私有静态方法——handler 亦须 static；remap=false。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.render.chunk.DefaultChunkRenderer")
public abstract class DefaultChunkRendererL3Mixin {

    @Inject(method = "fillCommandBuffer", at = @At("HEAD"), remap = false)
    private static void pom$l3DrawCam(MultiDrawBatch batch, RenderRegion region,
            SectionRenderDataStorage storage, ChunkRenderList renderList,
            CameraTransform camera, TerrainRenderPass pass,
            boolean useBlockFaceCulling, CallbackInfo ci) {
        PomL3.sampleDrawCam(camera.intX, camera.intY, camera.intZ, useBlockFaceCulling);
    }
}
