package com.duelsync;

import io.netty.channel.ChannelPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.util.EnumChatFormatting;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;

public class ClientEvents {
    @SubscribeEvent
    public void onChat(ClientChatReceivedEvent event) {
        if (event.message == null) return;
        String text = clean(event.message.getUnformattedText());
        DuelSync.core.onGameText(text);
        if (DuelSync.core.shouldHide(text)) event.setCanceled(true); // handshake line: don't show it
    }

    private boolean wasInWorld;
    private Boolean shownConnected; // what we last told the player about the relay
    private long relayDownSince = System.currentTimeMillis();

    @SubscribeEvent
    public void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getMinecraft();
        boolean inWorld = mc.theWorld != null && mc.thePlayer != null;

        // Use the account we're actually playing as (account switcher mods change it after startup).
        String current = inWorld ? mc.thePlayer.getGameProfile().getName() : mc.getSession().getUsername();
        if (current != null && !current.equals(DuelSync.playerName)) {
            String old = DuelSync.playerName;
            DuelSync.switchName(current);
            if (inWorld) new McPlatform().note("Now using account " + current + " (was " + old + ").");
        }

        if (inWorld && !wasInWorld) DuelSync.core.onJoinedServer();
        wasInWorld = inWorld;
        DuelSync.core.tick();
        HandshakeMove.tick();
        if (inWorld) showRelayStatus();
    }

    /** Tell the player (once per change) whether the mod can reach the relay. */
    private void showRelayStatus() {
        long now = System.currentTimeMillis();
        boolean connected = DuelSync.connectedRelays() > 0;
        McPlatform out = new McPlatform();
        if (connected) {
            relayDownSince = 0;
            if (shownConnected != Boolean.TRUE) {
                out.note("Connected to DuelSync (" + DuelSync.connectedRelays() + "/" + DuelSync.relays.size()
                        + " relays) as " + DuelSync.playerName + ".");
                shownConnected = Boolean.TRUE;
            }
        } else {
            if (relayDownSince == 0) relayDownSince = now;
            if (shownConnected != Boolean.FALSE && now - relayDownSince > 10_000) {
                out.error("Can't reach any DuelSync relay (" + String.join(", ", DuelSync.config.relays) + "). "
                        + DuelSync.lastRelayProblem + ". Your network (or a firewall/antivirus) may be blocking port 1883. "
                        + "Duels won't work until this connects.");
                shownConnected = Boolean.FALSE;
            }
        }
    }

    /** Forge 1.8.9 has no event for on-screen titles, so peek at title packets as they arrive. */
    @SubscribeEvent
    public void onConnect(FMLNetworkEvent.ClientConnectedToServerEvent event) {
        ChannelPipeline pipeline = event.manager.channel().pipeline();
        if (pipeline.get(TitleListener.NAME) == null && pipeline.get("packet_handler") != null) {
            pipeline.addBefore("packet_handler", TitleListener.NAME, new TitleListener());
        }
    }

    public static String clean(String s) {
        String c = EnumChatFormatting.getTextWithoutFormattingCodes(s);
        return c == null ? "" : c.trim();
    }
}
