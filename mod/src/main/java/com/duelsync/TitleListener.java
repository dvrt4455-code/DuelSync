package com.duelsync;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.client.Minecraft;
import net.minecraft.network.play.server.S02PacketChat;
import net.minecraft.network.play.server.S45PacketTitle;

/**
 * Reads chat, action bar and title packets (without changing them) as they arrive.
 * It sits right after the packet decoder, so it sees every line before any other mod
 * (a duels bot, for example) can hide or cancel it.
 */
public class TitleListener extends ChannelInboundHandlerAdapter {
    public static final String NAME = "duelsync_reader";

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        try {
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
            }
            if (text != null) {
                final String clean = ClientEvents.clean(text);
                final long arrivedAt = System.currentTimeMillis(); // before the game gets to it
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
