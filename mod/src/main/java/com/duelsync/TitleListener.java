package com.duelsync;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.network.play.server.S45PacketTitle;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;

/**
 * Forge 1.8.9 has no event for on-screen titles, so this peeks at title packets
 * as they arrive (without changing them) to catch a countdown shown as a title.
 */
public class TitleListener {
    private static final String HANDLER_NAME = "duelsync_titles";

    @SubscribeEvent
    public void onConnect(FMLNetworkEvent.ClientConnectedToServerEvent event) {
        ChannelPipeline pipeline = event.manager.channel().pipeline();
        if (pipeline.get(HANDLER_NAME) == null && pipeline.get("packet_handler") != null) {
            pipeline.addBefore("packet_handler", HANDLER_NAME, new Handler());
        }
    }

    private static class Handler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            try {
                if (msg instanceof S45PacketTitle) {
                    S45PacketTitle packet = (S45PacketTitle) msg;
                    S45PacketTitle.Type type = packet.getType();
                    if ((type == S45PacketTitle.Type.TITLE || type == S45PacketTitle.Type.SUBTITLE) && packet.getMessage() != null) {
                        final String text = packet.getMessage().getUnformattedText();
                        Minecraft.getMinecraft().addScheduledTask((Runnable) () -> DuelSync.manager.onScreenText(text));
                    }
                }
            } catch (Throwable t) {
                DuelSync.LOG.warn("Title listener error: {}", t.toString());
            }
            super.channelRead(ctx, msg);
        }
    }
}
