package com.pixelonmetal.mixin.access;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.FontSet;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * P2d 加载进度文本的字体就绪探针：Font.getFontSet 是包私有，
 * invoker 直达——返回 minecraft:missing FontSet = 字体存储尚未
 * apply（此时 drawString 会画 .notdef 豆腐块，不画文本）。
 */
@Mixin(Font.class)
public interface FontInvoker {
    @Invoker("getFontSet")
    FontSet pom$getFontSet(ResourceLocation id);
}
