package com.pixelonmetal.mixin.access;

import net.minecraft.client.gui.font.FontSet;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * FontSet.name（私有字段）只读访问——与 FontInvoker 配套判定
 * 「当前 FontSet 是否为 missing 兜底集」。
 */
@Mixin(FontSet.class)
public interface FontSetAccessor {
    @Accessor("name")
    ResourceLocation pom$getName();
}
