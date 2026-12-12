package com.duelsync;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.client.Minecraft;
import net.minecraft.network.play.server.S01PacketJoinGame;
import net.minecraft.network.play.server.S02PacketChat;
import net.minecraft.network.play.server.S07PacketRespawn;
import net.minecraft.network.play.server.S45PacketTitle;


/**
 * Reads packets (without changing them) as they arrive: chat, titles, the switch to a new server's
 * world.
 * It sits right after the packet decoder, so it sees every line before any other mod
 * (a duels bot, for example) can hide or cancel it, and before the busy main thread gets to it.
 */
public class TitleListener extends ChannelInboundHandlerAdapter {
    public static final String NAME = "duelsync_reader";

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        try {
            final long arrivedAt = System.currentTimeMillis(); // before the game gets to it
            String text = null;
            if (msg instanceof S02PacketChat) {
                S02PacketChat chat = (S02PacketChat) msg;
                if (chat.getChatComponent() != null) text = chat.getChatComponent().getUnformattedText();
            } else if (msg instanceof S45PacketTitle) {
                S45PacketTitle packet = (S45PacketTitle) msg;
                S45PacketTitle.Type type = packet.getType();
                if ((type == S45PacketTitle.Type.TITLE || type == S45PacketTitle.Type.SUBTITLE) && packet.getMessage() != null) {
                    text = packet.getMessage().getUnformattedText();
                }
            } else if (msg instanceof S01PacketJoinGame || msg instanceof S07PacketRespawn) {
                // From here on, packets come from the new server: anything before was the old game.
                DebugLog.write("New world from the server (" + msg.getClass().getSimpleName() + ")");
                Minecraft.getMinecraft().addScheduledTask((Runnable) () -> DuelSync.core.onServerWorldSwitch(arrivedAt));
            }
            if (text != null) {
                final String clean = ClientEvents.clean(text);
                if (clean.startsWith("Sending you to") || DuelSync.config.core.countdownPattern.matcher(clean).find()
                        || clean.toLowerCase().contains("slow down") || clean.contains("Map")) {
                    DebugLog.write("server says: " + clean);
                }
                Minecraft.getMinecraft().addScheduledTask((Runnable) () -> DuelSync.core.onGameText(clean, arrivedAt));
            }
        } catch (Throwable t) {
            DuelSync.LOG.warn("Packet reader error: {}", t.toString());
        }
        super.channelRead(ctx, msg);
    }
}
