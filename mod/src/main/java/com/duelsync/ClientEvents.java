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
        DuelSync.core.onGameText(clean(event.message.getUnformattedText()));
    }

    private boolean wasInWorld;

    @SubscribeEvent
    public void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getMinecraft();
        boolean inWorld = mc.theWorld != null && mc.thePlayer != null;
        if (inWorld && !wasInWorld) DuelSync.core.onJoinedServer();
        wasInWorld = inWorld;
        DuelSync.core.tick();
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
