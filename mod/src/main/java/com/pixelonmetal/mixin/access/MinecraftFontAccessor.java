package com.pixelonmetal.mixin.access;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Minecraft.font 字段访问桥：prod 字段名 f_91087_，
 * handler 体内直读 Mojmap 名不走 refmap——@Accessor 走重映射通道。
 */
@Mixin(Minecraft.class)
public interface MinecraftFontAccessor {

    @Accessor("font")
    Font pom$font();
}
