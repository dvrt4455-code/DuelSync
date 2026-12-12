package com.duelsync;

import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.client.C03PacketPlayer;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Shows the head-angle signal while our game is still frozen loading the new world.
 *
 * The server only takes our angle once we answer its spawn-position packet, which the game does only
 * after loading (seconds on a slow PC), so until then the partner can't see the signal. Here the packet
 * reader answers it straight away with exactly the position the server gave (the same packet the game
 * sends later), then keeps sending our angle from its own thread until the game's main thread takes over.
 */
public final class EarlyLook {
    private static final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "DuelSync-EarlyLook");
        t.setDaemon(true);
        return t;
    });
    private static volatile ScheduledFuture<?> task;
    private static float lastYaw = Float.NaN, lastPitch = Float.NaN;
    private static long lastSentAt;
    private static long startedAt;

    private EarlyLook() {}

    /** The server placed us (network thread). Answer it with our signal angle, if we're signalling. */
    public static synchronized void onSpawnPosition(double x, double y, double z) {
        float[] a = HandshakeMove.currentAngles();
        if (a == null) return; // not signalling
        NetworkManager net = network();
        if (net == null) return;
        net.sendPacket(new C03PacketPlayer.C06PacketPlayerPosLook(x, y, z, a[0], a[1], false));
        lastYaw = a[0];
        lastPitch = a[1];
        lastSentAt = System.currentTimeMillis();
        startedAt = lastSentAt;
        DebugLog.write("Answered the spawn position with our head angle (before the game finished loading)");
        if (task == null) task = timer.scheduleAtFixedRate(EarlyLook::step, 50, 50, TimeUnit.MILLISECONDS);
    }

    /** Not synchronized: called from HandshakeMove while it holds its own lock. */
    public static void stop() {
        ScheduledFuture<?> t = task;
        task = null;
        if (t != null) t.cancel(false);
    }

    private static synchronized void step() {
        long now = System.currentTimeMillis();
        float[] a = HandshakeMove.currentAngles();
        // stop once the game is back (it sends the angle itself), the signal ended, or after 10s anyway
        if (a == null || now - startedAt > 10_000 || (HandshakeMove.mainThreadApplying() && now - startedAt > 1500)) {
            stop();
            return;
        }
        if (HandshakeMove.mainThreadApplying()) return; // not frozen (yet): the game sends it
        if (a[0] == lastYaw && a[1] == lastPitch && now - lastSentAt < 1000) return;
        NetworkManager net = network();
        if (net == null) return;
        net.sendPacket(new C03PacketPlayer.C05PacketPlayerLook(a[0], a[1], false));
        lastYaw = a[0];
        lastPitch = a[1];
        lastSentAt = now;
    }

    private static NetworkManager network() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc.getNetHandler() == null ? null : mc.getNetHandler().getNetworkManager();
    }
}
