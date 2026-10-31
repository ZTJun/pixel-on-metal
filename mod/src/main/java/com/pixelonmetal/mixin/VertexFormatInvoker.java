package com.pixelonmetal.mixin;

import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * VertexFormat.getElementAttributeNames 跨命名空间调用桥：
 * invoker value 走 refmap——prod→m_166911_、dev 原名直中。
 */
@Mixin(VertexFormat.class)
public interface VertexFormatInvoker {
    @Invoker("getElementAttributeNames")
    ImmutableList<String> pom$getElementAttributeNames();
}
