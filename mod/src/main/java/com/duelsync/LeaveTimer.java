package com.duelsync;

import net.minecraft.client.Minecraft;
import net.minecraft.network.play.client.C01PacketChatMessage;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Sends the dodge command at an exact time on its own thread, straight to the server, so a game
 * that's busy (loading, lagging) can't make it late and leave after the match has started.
 */
public final class LeaveTimer {
    private static final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "DuelSync-LeaveTimer");
        t.setDaemon(true);
        return t;
    });
    private static ScheduledFuture<?> pending;
    private static int token;

    private LeaveTimer() {}

    public static synchronized void arm(int seq, long atMillis, String command, boolean toLobby) {
        cancelLocked();
        final int my = ++token;
        long delay = Math.max(0, atMillis - System.currentTimeMillis());
        pending = timer.schedule(() -> fire(my, seq, command, toLobby), delay, TimeUnit.MILLISECONDS);
    }

    public static synchronized void disarm() {
        cancelLocked();
        token++;
    }

    private static void cancelLocked() {
        if (pending != null) {
            pending.cancel(false);
            pending = null;
        }
    }

    private static void fire(int my, int seq, String command, boolean toLobby) {
        synchronized (LeaveTimer.class) {
            if (my != token) return; // disarmed or re-armed meanwhile
            pending = null;
        }
        Minecraft mc = Minecraft.getMinecraft();
        final long firedAt = System.currentTimeMillis();
        try {
            net.minecraft.network.NetworkManager net = McPlatform.connection();
            if (net != null && net.isChannelOpen()) {
                // Straight onto the network (thread-safe), not through the busy main thread.
                net.sendPacket(new C01PacketChatMessage(command));
                DebugLog.write("Leave timer sent " + command);
            } else {
                DebugLog.write("Leave timer fired but not connected");
            }
        } catch (Exception e) {
            DebugLog.write("Leave timer error: " + e);
        }
        mc.addScheduledTask((Runnable) () -> DuelSync.core.onLeaveFired(seq, toLobby, firedAt));
    }
}
