package com.duelsync;

import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(modid = DuelSync.MODID, name = "DuelSync", version = DuelSync.VERSION, acceptedMinecraftVersions = "[1.8.9]")
public class DuelSync {
    public static final String MODID = "duelsync";
    public static final String VERSION = "1.0.0";
    public static final Logger LOG = LogManager.getLogger("DuelSync");

    public static DuelConfig config;
    public static DuelManager manager;
    public static BackendClient backend;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        config = new DuelConfig(event.getSuggestedConfigurationFile());
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        manager = new DuelManager();
        backend = new BackendClient(config.host, config.port, manager);

        TitleListener titles = new TitleListener();
        MinecraftForge.EVENT_BUS.register(manager);
        MinecraftForge.EVENT_BUS.register(titles);
        // On 1.8.9 the FML bus and the Forge bus are normally the same object; register on both only if they differ.
        if (FMLCommonHandler.instance().bus() != MinecraftForge.EVENT_BUS) {
            FMLCommonHandler.instance().bus().register(manager);
            FMLCommonHandler.instance().bus().register(titles);
        }

        ClientCommandHandler.instance.registerCommand(new DuelSyncCommand());
        backend.start();
    }
}
