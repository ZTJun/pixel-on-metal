package com.pixelonmetal;

import com.mojang.logging.LogUtils;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

@Mod(PixelOnMetal.MODID)
public class PixelOnMetal {
    public static final String MODID = "pixelonmetal";
    public static final Logger LOGGER = LogUtils.getLogger();

    public PixelOnMetal() {
        LOGGER.info("[pixelonmetal] mod loaded");
    }
}
