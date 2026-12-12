package com.duelsync;

import com.duelsync.core.Handshake;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.network.play.client.C0BPacketEntityAction;
import net.minecraft.world.World;

import java.util.HashMap;
import java.util.Map;

/**
 * Performs the handshake move (jump + shift taps + arm swings in one burst) and
 * reads the same move from the other players in our world.
 *
 * The move is sent straight to the server (sneak packets, a jump, arm swings) instead of
 * pressing keys, so other mods that control the keys every tick (like a duels bot) can't
 * cancel it, and the player's own keys are left alone.
 */
public final class HandshakeMove {
    private static final Minecraft mc = Minecraft.getMinecraft();

    private static String code;
    private static long startedAt, lastElapsed;
    private static boolean holding;

    private static World watchedWorld;
    private static final Map<Integer, Watch> watched = new HashMap<>();

    private static final class Watch {
        final Handshake.Reader reader = new Handshake.Reader();
        final long firstSeen = System.currentTimeMillis();
        boolean swinging;
        int swingProgress;
    }

    private HandshakeMove() {}

    // ---- head-angle signal (see LookCode)
    private static volatile int[] look;
    private static int lookPhase;
    private static long lookSwitchAt;
    private static final java.util.Random random = new java.util.Random();
    /** When the game's main thread last applied the angle (it freezes while a new world loads). */
    private static volatile long lastApplyAt;

    /** Show this head-angle code (A, then B, switching at random 0.2-0.6s); null stops. */
    public static synchronized void setLook(String newCode) {
        int[] parsed = com.duelsync.core.LookCode.parse(newCode);
        if (parsed == null ? look == null : look != null && java.util.Arrays.equals(parsed, look)) return;
        DebugLog.write(parsed == null ? "Head-angle signal stopped" : "Head-angle signal started (code " + newCode + ")");
        look = parsed;
        lookPhase = random.nextInt(2);
        lookSwitchAt = System.currentTimeMillis() + com.duelsync.core.LookCode.nextPhase(random);
        if (parsed == null) EarlyLook.stop();
    }

    /** The angle to show right now (switching A/B at random times), or null if not signalling. Any thread. */
    static synchronized float[] currentAngles() {
        int[] l = look;
        if (l == null) return null;
        long now = System.currentTimeMillis();
        if (now >= lookSwitchAt) {
            lookPhase ^= 1;
            lookSwitchAt = now + com.duelsync.core.LookCode.nextPhase(random);
        }
        return new float[]{com.duelsync.core.LookCode.degrees(l[lookPhase * 2]), com.duelsync.core.LookCode.degrees(l[lookPhase * 2 + 1])};
    }

    /** Is the main thread keeping the angle up to date (not frozen loading a world)? */
    static boolean mainThreadApplying() {
        return System.currentTimeMillis() - lastApplyAt < 250;
    }

    /** Call at the start and end of every client tick: keeps our view on the current angle. */
    public static void applyLook() {
        if (look == null || mc.thePlayer == null) return;
        float[] a = currentAngles();
        if (a == null) return;
        lastApplyAt = System.currentTimeMillis();
        float yaw = a[0];
        float pitch = a[1];
        mc.thePlayer.rotationYaw = yaw;
        mc.thePlayer.rotationPitch = pitch;
        mc.thePlayer.prevRotationYaw = yaw;
        mc.thePlayer.prevRotationPitch = pitch;
        mc.thePlayer.rotationYawHead = yaw;
    }

    /** Start (or keep) doing the move with this code; null stops and gives the keys back. */
    public static void set(String newCode) {
        if (newCode == null ? code == null : newCode.equals(code)) return;
        DebugLog.write(newCode == null ? "Handshake move stopped" : "Handshake move started (code " + newCode + ")");
        code = newCode;
        startedAt = System.currentTimeMillis();
        lastElapsed = -1;
        if (newCode == null) release();
    }

    /** Did any other player in our world do a quick shift tap or arm swing since this time? */
    public static boolean sawActivity(long since) {
        for (Watch w : watched.values()) {
            if (w.reader.lastActivityAt >= since) return true;
        }
        return false;
    }

    /** Did any other player in our world do the move with this code since this time? */
    public static boolean saw(String wanted, long since) {
        for (Watch w : watched.values()) {
            if (w.reader.saw(wanted, since)) return true;
        }
        return false;
    }

    /** Call every client tick. */
    public static void tick() {
        long now = System.currentTimeMillis();

        // ---- perform
        if (code != null && mc.thePlayer != null && mc.getNetHandler() != null) {
            long elapsed = now - startedAt;
            Handshake.Action a = Handshake.at(code, elapsed, lastElapsed < 0 ? elapsed - 1 : lastElapsed);
            lastElapsed = elapsed;
            if (a.sneak != sneakSent) {
                sendSneak(a.sneak);
            }
            if (a.jump && mc.thePlayer.onGround) mc.thePlayer.jump();
            if (a.swingNow) mc.thePlayer.swingItem(); // arm swing only, doesn't hit anything
            holding = true;
        } else if (holding) {
            release();
        }

        // ---- read
        if (mc.theWorld != watchedWorld) {
            watchedWorld = mc.theWorld;
            watched.clear();
        }
        if (mc.theWorld == null || mc.thePlayer == null) return;
        for (EntityPlayer player : mc.theWorld.playerEntities) {
            if (player == mc.thePlayer) continue;
            Watch w = watched.get(player.getEntityId());
            if (w == null) {
                w = new Watch();
                watched.put(player.getEntityId(), w);
            }
            // A new swing restarts the swing animation (progress drops back / swinging starts).
            boolean swungNow = player.isSwingInProgress
                    && (!w.swinging || player.swingProgressInt < w.swingProgress);
            w.swinging = player.isSwingInProgress;
            w.swingProgress = player.swingProgressInt;
            int before = w.reader.bursts;
            w.reader.update(player.isSneaking(), swungNow, now);
            if (w.reader.bursts != before) {
                DebugLog.write("Burst seen from " + player.getName() + " (id " + player.getEntityId() + ", "
                        + String.format("%.0f", player.getDistanceToEntity(mc.thePlayer)) + " blocks): " + w.reader.lastBurst);
            }
        }
    }

    private static boolean sneakSent;

    private static void sendSneak(boolean sneak) {
        if (mc.thePlayer == null || mc.getNetHandler() == null) return;
        mc.getNetHandler().addToSendQueue(new C0BPacketEntityAction(mc.thePlayer,
                sneak ? C0BPacketEntityAction.Action.START_SNEAKING : C0BPacketEntityAction.Action.STOP_SNEAKING));
        sneakSent = sneak;
    }

    /** Stop the move; if we left the server thinking we sneak, tell it we stopped. */
    private static void release() {
        holding = false;
        if (sneakSent) {
            if (mc.thePlayer != null && mc.thePlayer.isSneaking()) {
                sneakSent = false; // the player is really sneaking: leave it to the game
            } else {
                sendSneak(false);
            }
        }
    }
}
