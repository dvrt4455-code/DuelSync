package com.duelsync;

import io.netty.channel.ChannelPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.util.EnumChatFormatting;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;

public class ClientEvents {
    private boolean wasInWorld;
    private Object lastWorld;
    private Boolean shownConnected; // what we last told the player about the relay
    private long relayDownSince = System.currentTimeMillis();

    @SubscribeEvent
    public void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            HandshakeMove.applyLook(); // before the game sends our position/angle this tick
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        boolean inWorld = mc.theWorld != null && mc.thePlayer != null;

        // Use the account we're actually playing as (account switcher mods change it after startup).
        String current = inWorld ? mc.thePlayer.getGameProfile().getName() : mc.getSession().getUsername();
        if (current != null && !current.equals(DuelSync.playerName)) {
            String old = DuelSync.playerName;
            DuelSync.switchName(current);
            if (inWorld) new McPlatform().note("Now using account " + current + " (was " + old + ").");
        }

        if (mc.currentScreen instanceof net.minecraft.client.gui.GuiDisconnected && mc.currentScreen != lastDisconnectScreen) {
            lastDisconnectScreen = mc.currentScreen;
            String why = disconnectReason(mc.currentScreen);
            DebugLog.write("Disconnected by the server: " + why);
            if (DuelSync.core.isBusy()) new McPlatform().note("Disconnected: " + why);
        }
        if (inWorld) ensureReader(mc);
        if (inWorld && mc.theWorld != lastWorld) DuelSync.core.onWorldLoaded(); // sent to a new game: it's loaded now
        lastWorld = mc.theWorld;
        if (inWorld && !wasInWorld) DuelSync.core.onJoinedServer();
        wasInWorld = inWorld;
        DuelSync.core.tick();
        HandshakeMove.tick();
        HandshakeMove.applyLook();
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

    /** Read chat and title packets as they arrive (see TitleListener). */
    @SubscribeEvent
    public void onConnect(FMLNetworkEvent.ClientConnectedToServerEvent event) {
        ChannelPipeline pipeline = event.manager.channel().pipeline();
        if (pipeline.get(TitleListener.NAME) != null) return;
        // As early as possible (right after packets are decoded), ahead of other mods' handlers.
        if (pipeline.get("decoder") != null) {
            pipeline.addAfter("decoder", TitleListener.NAME, new TitleListener());
        } else if (pipeline.get("packet_handler") != null) {
            pipeline.addBefore("packet_handler", TitleListener.NAME, new TitleListener());
        }
    }

    /** Make sure our packet reader is in the connection (some setups skip the connect event). */
    private void ensureReader(Minecraft mc) {
        try {
            if (mc.getNetHandler() == null || mc.getNetHandler().getNetworkManager() == null) return;
            ChannelPipeline pipeline = mc.getNetHandler().getNetworkManager().channel().pipeline();
            if (pipeline.get(TitleListener.NAME) != null) return;
            if (pipeline.get("decoder") != null) pipeline.addAfter("decoder", TitleListener.NAME, new TitleListener());
            else if (pipeline.get("packet_handler") != null) pipeline.addBefore("packet_handler", TitleListener.NAME, new TitleListener());
            DuelSync.LOG.info("Installed packet reader");
            DebugLog.write("Installed packet reader");
        } catch (Exception e) {
            DuelSync.LOG.warn("Couldn't install packet reader: {}", e.toString());
        }
    }

    private Object lastDisconnectScreen;

    /** The text on the "disconnected" screen (its fields are found by type, so it works with any mappings). */
    private static String disconnectReason(Object screen) {
        try {
            for (java.lang.reflect.Field f : screen.getClass().getDeclaredFields()) {
                if (net.minecraft.util.IChatComponent.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object msg = f.get(screen);
                    if (msg != null) return clean(((net.minecraft.util.IChatComponent) msg).getUnformattedText());
                }
            }
        } catch (Exception ignored) {
        }
        return "(unknown)";
    }

    public static String clean(String s) {
        String c = EnumChatFormatting.getTextWithoutFormattingCodes(s);
        return c == null ? "" : c.trim();
    }
}
