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
    public static final String VERSION = "2.14.0";
    public static final Logger LOG = LogManager.getLogger("DuelSync");

    public static DuelConfig config;
    public static DuelCore core;
    public static final java.util.List<MqttClient> relays = new java.util.ArrayList<>();
    public static String playerName;
    /** Last relay problem, shown to the player if it can't connect. */
    public static volatile String lastRelayProblem = "still connecting";

    /**
     * For other mods (e.g. a duels bot): true while a DuelSync duel is finding a match or playing one.
     * During that time DuelSync handles queueing, dodging and reconnecting; the bot should only fight.
     */
    public static boolean isBusy() {
        return core != null && core.isBusy();
    }

    /** Follow account switches: listen for challenges under the new name. */
    public static void switchName(String newName) {
        if (newName == null || newName.isEmpty() || newName.equals(playerName)) return;
        String oldTopic = DuelCore.topicFor(config.channel, playerName);
        String newTopic = DuelCore.topicFor(config.channel, newName);
        LOG.info("Account changed: {} -> {}", playerName, newName);
        DebugLog.write("Account changed: " + playerName + " -> " + newName);
        for (MqttClient r : relays) {
            r.unsubscribe(oldTopic);
            r.subscribe(newTopic);
        }
        core.setName(newName);
        playerName = newName;
    }

    public static int connectedRelays() {
        int n = 0;
        for (MqttClient r : relays) if (r.isConnected()) n++;
        return n;
    }

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        config = new DuelConfig(event.getSuggestedConfigurationFile());
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        String name = Minecraft.getMinecraft().getSession().getUsername();
        playerName = name;
        DebugLog.write("===== DuelSync " + VERSION + " started as " + name + " | channel " + config.channel
                + " | relays " + config.relays + " | strategy " + config.core.strategy + " | followerWait "
                + config.core.followerWait + " | leave " + config.core.leaveAtSeconds + "s before start =====");

        for (String hostPort : config.relays) {
            String host = hostPort.substring(0, hostPort.lastIndexOf(':'));
            int port = Integer.parseInt(hostPort.substring(hostPort.lastIndexOf(':') + 1));
            relays.add(new MqttClient(host, port, new MqttClient.Listener() {
                @Override
                public void onMessage(String topic, String payload) {
                    core.receive(payload);
                }

                @Override
                public void onConnectionChanged(boolean connected) {
                    LOG.info("Relay {} {}", hostPort, connected ? "connected" : "disconnected");
                    DebugLog.write("Relay " + hostPort + (connected ? " connected" : " disconnected"));
                }

                @Override
                public void onLog(String message) {
                    LOG.info("[relay {}] {}", hostPort, message);
                    if (message.startsWith("Connection problem")) lastRelayProblem = hostPort + ": " + message;
                }
            }));
        }

        DuelCore.Transport transport = new DuelCore.Transport() {
            @Override
            public boolean isConnected() {
                return connectedRelays() > 0;
            }

            @Override
            public void send(String toName, String payload) {
                String topic = DuelCore.topicFor(config.channel, toName);
                for (MqttClient r : relays) r.publish(topic, payload);
            }
        };

        core = new DuelCore(name, new McPlatform(), transport, config.core);
        for (MqttClient r : relays) {
            r.subscribe(DuelCore.topicFor(config.channel, name));
            r.start();
        }

        ClientEvents events = new ClientEvents();
        MinecraftForge.EVENT_BUS.register(events);
        // On 1.8.9 the FML bus and the Forge bus are normally the same object; register on both only if they differ.
        if (FMLCommonHandler.instance().bus() != MinecraftForge.EVENT_BUS) {
            FMLCommonHandler.instance().bus().register(events);
        }
        ClientCommandHandler.instance.registerCommand(new DuelSyncCommand());
    }
}
