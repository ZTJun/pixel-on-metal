package com.pixelonmetal.mixin.access;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * GuiGraphics 跨命名空间调用桥：guiWidth/guiHeight/drawCenteredString
 * 在 prod 为 m_* 名，handler 体内直调不走 refmap。
 */
@Mixin(GuiGraphics.class)
public interface GuiGraphicsInvoker {

    @Invoker("guiWidth")
    int pom$guiWidth();

    @Invoker("guiHeight")
    int pom$guiHeight();

    @Invoker("drawCenteredString(Lnet/minecraft/client/gui/Font;Ljava/lang/String;III)V")
    void pom$drawCentered(Font font, String text, int x, int y, int color);
}
