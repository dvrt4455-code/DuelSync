package com.duelsync;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.client.Minecraft;
import net.minecraft.network.play.server.S45PacketTitle;

/** Reads title packets (without changing them) to catch a countdown shown as a title. */
public class TitleListener extends ChannelInboundHandlerAdapter {
    public static final String NAME = "duelsync_titles";

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        try {
            if (msg instanceof S45PacketTitle) {
                S45PacketTitle packet = (S45PacketTitle) msg;
                S45PacketTitle.Type type = packet.getType();
                if ((type == S45PacketTitle.Type.TITLE || type == S45PacketTitle.Type.SUBTITLE) && packet.getMessage() != null) {
                    final String text = ClientEvents.clean(packet.getMessage().getUnformattedText());
                    Minecraft.getMinecraft().addScheduledTask((Runnable) () -> DuelSync.core.onGameText(text));
                }
            }
        } catch (Throwable t) {
            DuelSync.LOG.warn("Title listener error: {}", t.toString());
        }
        super.channelRead(ctx, msg);
    }
}
