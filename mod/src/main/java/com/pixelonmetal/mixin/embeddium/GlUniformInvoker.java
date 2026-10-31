package com.pixelonmetal.mixin.embeddium;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** P2/m3：GlUniform.index（伪 location）读取通道——各 GlUniform*Mixin 记录值时定位槽位。 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.uniform.GlUniform")
public interface GlUniformInvoker {
    @Accessor("index")
    int pom$index();
}
