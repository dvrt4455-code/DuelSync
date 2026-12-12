package com.duelsync;

import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.client.Minecraft;
import net.minecraft.network.play.server.S01PacketJoinGame;
import net.minecraft.network.play.server.S02PacketChat;
import net.minecraft.network.play.server.S07PacketRespawn;
import net.minecraft.network.play.server.S0CPacketSpawnPlayer;
import net.minecraft.network.play.server.S38PacketPlayerListItem;
import net.minecraft.network.play.server.S45PacketTitle;

import java.lang.reflect.Field;
import java.util.List;
import java.util.UUID;

/**
 * Reads packets (without changing them) as they arrive: chat, titles, the switch to a new server's
 * world, and who is in the game (tab list / player spawns).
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
            } else if (msg instanceof S38PacketPlayerListItem) {
                onTabList(msg, arrivedAt);
            } else if (msg instanceof S0CPacketSpawnPlayer) {
                UUID id = (UUID) firstOfType(msg, UUID.class);
                String uid = PartnerId.norm(id);
                String how = PartnerId.matches(uid, null);
                if (how != null) found("spawned in by " + how, arrivedAt);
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

    /** Tab list additions: check each new entry's account id and skin against the partner's. */
    private static void onTabList(Object packet, long arrivedAt) throws Exception {
        Object action = firstOfType(packet, Enum.class);
        if (action == null || !"ADD_PLAYER".equals(((Enum<?>) action).name())) return;
        List<?> entries = (List<?>) firstOfType(packet, List.class);
        if (entries == null) return;
        boolean inGame = DuelSync.core.isInGame();
        String me = PartnerId.myUid(), mySkin = PartnerId.mySkin();
        StringBuilder diag = inGame ? new StringBuilder() : null;
        for (Object entry : entries) {
            GameProfile profile = (GameProfile) firstOfType(entry, GameProfile.class);
            if (profile == null) continue;
            String uid = PartnerId.norm(profile.getId());
            String skin = PartnerId.skinHash(profile);
            if (diag != null && entries.size() <= 16) {
                diag.append(' ').append(profile.getName()).append('[')
                        .append(uid == null ? "?" : uid.substring(0, 8))
                        .append(uid != null && uid.equals(me) ? "=me" : "")
                        .append(skin == null ? " noskin" : skin.equals(mySkin) ? " myskin" : " skin")
                        .append(']');
            }
            String how = PartnerId.matches(uid, skin);
            if (how != null) found("in the tab list by " + how, arrivedAt);
        }
        if (diag != null && diag.length() > 0) DebugLog.write("Tab list +" + entries.size() + ":" + diag);
    }

    private static void found(String how, long arrivedAt) {
        Minecraft.getMinecraft().addScheduledTask((Runnable) () -> DuelSync.core.onPartnerPacket(how, arrivedAt));
    }

    /** The first field of this type (searching the class and its parents), mapping-name independent. */
    private static Object firstOfType(Object obj, Class<?> type) throws IllegalAccessException {
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (type.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f.get(obj);
                }
            }
        }
        return null;
    }
}
