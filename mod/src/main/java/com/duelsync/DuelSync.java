package com.duelsync;

import com.duelsync.core.DuelCore;
import com.duelsync.core.MqttClient;
import net.minecraft.client.Minecraft;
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
    public static final String VERSION = "2.0.0";
    public static final Logger LOG = LogManager.getLogger("DuelSync");

    public static DuelConfig config;
    public static DuelCore core;
    public static MqttClient relay;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        config = new DuelConfig(event.getSuggestedConfigurationFile());
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        String name = Minecraft.getMinecraft().getSession().getUsername();

        relay = new MqttClient(config.relayHost, config.relayPort, new MqttClient.Listener() {
            @Override
            public void onMessage(String topic, String payload) {
                core.receive(payload);
            }

            @Override
            public void onConnectionChanged(boolean connected) {
                LOG.info(connected ? "Relay connected" : "Relay disconnected");
            }

            @Override
            public void onLog(String message) {
                LOG.info("[relay] {}", message);
            }
        });

        DuelCore.Transport transport = new DuelCore.Transport() {
            @Override
            public boolean isConnected() {
                return relay.isConnected();
            }

            @Override
            public void send(String toName, String payload) {
                relay.publish(DuelCore.topicFor(config.channel, toName), payload);
            }
        };

        core = new DuelCore(name, new McPlatform(), transport, config.core);
        relay.subscribe(DuelCore.topicFor(config.channel, name));
        relay.start();

        ClientEvents events = new ClientEvents();
        MinecraftForge.EVENT_BUS.register(events);
        // On 1.8.9 the FML bus and the Forge bus are normally the same object; register on both only if they differ.
        if (FMLCommonHandler.instance().bus() != MinecraftForge.EVENT_BUS) {
            FMLCommonHandler.instance().bus().register(events);
        }
        ClientCommandHandler.instance.registerCommand(new DuelSyncCommand());
    }
}
