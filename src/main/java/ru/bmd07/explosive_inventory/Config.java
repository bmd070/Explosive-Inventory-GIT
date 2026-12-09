package ru.bmd07.explosive_inventory;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.common.ModConfigSpec;

@EventBusSubscriber(modid = Explosive_inventory.MODID)
public class Config
{
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    private static final ModConfigSpec.IntValue MAX_RADIUS = BUILDER
            .comment("Write there explosion max  (don't write very big value pls)")
            .defineInRange("max_radius", 500, 1, Integer.MAX_VALUE);

    private static final ModConfigSpec.DoubleValue MIN_G_POWER = BUILDER
            .comment("Write minimum value of G power to explode inventories")
            .defineInRange("minG", 1.0, 0.0, Double.MAX_VALUE);

    static final ModConfigSpec SPEC = BUILDER.build();

    public static int maxRadius;
    public static double minG;

    @SubscribeEvent
    static void onLoad(final ModConfigEvent event)
    {
        maxRadius = MAX_RADIUS.get();
        minG = MIN_G_POWER.get();
    }
}
