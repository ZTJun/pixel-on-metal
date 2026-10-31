package com.pixelonmetal.mixin;

import com.mojang.blaze3d.shaders.Program;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Program.getName 跨命名空间调用桥：mixin 体内直接 invokevirtual 不走 refmap，
 * invoker 的 value 走 refmap 重映射通道——prod→m_85551_、dev 原名直中。
 */
@Mixin(Program.class)
public interface ProgramInvoker {
    @Invoker("getName")
    String pom$getName();
}
