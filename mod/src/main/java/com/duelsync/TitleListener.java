package com.duelsync;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.client.Minecraft;
import net.minecraft.network.play.server.S01PacketJoinGame;
import net.minecraft.network.play.server.S02PacketChat;
import net.minecraft.network.play.server.S07PacketRespawn;
import net.minecraft.network.play.server.S08PacketPlayerPosLook;
import net.minecraft.network.play.server.S0CPacketSpawnPlayer;
import net.minecraft.network.play.server.S13PacketDestroyEntities;
import net.minecraft.network.play.server.S14PacketEntity;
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
                LookSignal.clear();
                Minecraft.getMinecraft().addScheduledTask((Runnable) () -> DuelSync.core.onServerWorldSwitch(arrivedAt));
            } else if (msg instanceof S08PacketPlayerPosLook) {
                // where the server put us: answer it now with our head-angle signal if the game is still loading
                double[] pos = doublesOf(msg, 3);
                java.util.Set<?> relative = (java.util.Set<?>) firstOfType(msg, java.util.Set.class);
                if (pos != null && (relative == null || relative.isEmpty())) EarlyLook.onSpawnPosition(pos[0], pos[1], pos[2]);
            } else if (msg instanceof S13PacketDestroyEntities) {
                int[] ids = (int[]) firstOfType(msg, int[].class);
                if (ids != null) LookSignal.forget(ids);
            } else if (msg instanceof S0CPacketSpawnPlayer) {
                // fields in order: entity id, uuid, x, y, z, yaw, pitch, ...
                int[] ints = valuesOf(msg, int.class, 1);
                int[] bytes = valuesOf(msg, byte.class, 2);
                if (ints != null && bytes != null) LookSignal.observe(ints[0], bytes[0] & 255, bytes[1], arrivedAt);
            } else if (msg instanceof S14PacketEntity.S16PacketEntityLook || msg instanceof S14PacketEntity.S17PacketEntityLookMove) {
                // fields in order: entity id, x, y, z, yaw, pitch (bytes), ...
                int[] ints = valuesOf(msg, int.class, 1);
                int[] bytes = valuesOf(msg, byte.class, 5);
                if (ints != null && bytes != null) LookSignal.observe(ints[0], bytes[3] & 255, bytes[4], arrivedAt);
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

    private static final java.util.Map<String, java.lang.reflect.Field[]> FIELDS = new java.util.concurrent.ConcurrentHashMap<>();

    /** The first n fields of this primitive type (class first, then parents), by declaration order. */
    private static int[] valuesOf(Object obj, Class<?> type, int n) throws IllegalAccessException {
        String key = obj.getClass().getName() + "/" + type.getName();
        java.lang.reflect.Field[] fields = FIELDS.get(key);
        if (fields == null) {
            java.util.List<java.lang.reflect.Field> found = new java.util.ArrayList<>();
            java.util.List<Class<?>> chain = new java.util.ArrayList<>();
            for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) chain.add(0, c);
            for (Class<?> c : chain) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (f.getType() == type && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        found.add(f);
                    }
                }
            }
            fields = found.toArray(new java.lang.reflect.Field[0]);
            FIELDS.put(key, fields);
        }
        if (fields.length < n) return null;
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = ((Number) fields[i].get(obj)).intValue();
        return out;
    }

    private static double[] doublesOf(Object obj, int n) throws IllegalAccessException {
        java.util.List<Double> found = new java.util.ArrayList<>();
        for (java.lang.reflect.Field f : obj.getClass().getDeclaredFields()) {
            if (f.getType() == double.class && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                f.setAccessible(true);
                found.add(f.getDouble(obj));
                if (found.size() == n) break;
            }
        }
        if (found.size() < n) return null;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = found.get(i);
        return out;
    }

    private static Object firstOfType(Object obj, Class<?> type) throws IllegalAccessException {
        for (java.lang.reflect.Field f : obj.getClass().getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && type.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f.get(obj);
            }
        }
        return null;
    }
}
