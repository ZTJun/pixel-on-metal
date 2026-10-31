package com.pixelonmetal;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;

@Mod(PixelOnMetal.MODID)
public class PixelOnMetal {
    public static final String MODID = "pixelonmetal";
    public static final Logger LOGGER = LogUtils.getLogger();
    private static boolean attached = false;

    public PixelOnMetal() {
        PomBridge.load();
        LOGGER.info("[pixelonmetal] spike loaded, bridge state={}", PomBridge.state());
        if (FMLEnvironment.dist == Dist.CLIENT) {
            FMLJavaModLoadingContext.get().getModEventBus()
                .addListener(PixelOnMetal::onClientSetup);
        }
    }

    private static void onClientSetup(FMLClientSetupEvent e) {
        e.enqueueWork(() -> MinecraftForge.EVENT_BUS.addListener(PixelOnMetal::onRenderTick));
    }

    private static void onRenderTick(TickEvent.RenderTickEvent e) {
        if (e.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.getWindow() == null) return;
        if (!attached) {
            attached = true;
            long layer = PomBridge.attachToWindow(mc.getWindow().getWindow());
            LOGGER.info("[pixelonmetal] attach layer={} window={}",
                    layer, mc.getWindow().getWindow());
        }
        PomBridge.presentSolid(0.2f, 0.0f, 0.35f);
    }
}
