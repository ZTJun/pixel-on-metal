package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomL3;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * L3b worldGen：RenderSectionManager 的 needsUpdate=true 写点 FIELD
 * 注入 bump——onSectionAdded/onSectionRemoved/uploadChunks/
 * markGraphDirty/scheduleRebuild（b0d5bb2e 证明的全量写点清单）。
 * <init> 初始化写点不打——Mixin FIELD 注入不支持构造器，且首帧前
 * 无缓存条目天然脏、无需 bump。update():143 的 =false 是清除点——
 * 方法白名单天然排除，勿加。
 * require=5：五处 PUTFIELD 必须全中——漏一处=漏一次代际翻转=
 * 可能的假净判（宁崩勿哑）。Embeddium 自有成员，remap=false。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager")
public abstract class RenderSectionManagerL3Mixin {

    @Inject(method = {"onSectionAdded", "onSectionRemoved",
                      "uploadChunks", "markGraphDirty", "scheduleRebuild"},
            at = @At(value = "FIELD",
                     target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSectionManager;needsUpdate:Z",
                     opcode = Opcodes.PUTFIELD),
            remap = false, require = 5)
    private void pom$l3WorldGen(CallbackInfo ci) {
        PomL3.bumpWorld();
    }
}
