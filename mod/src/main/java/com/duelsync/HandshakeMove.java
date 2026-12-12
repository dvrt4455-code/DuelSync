package com.duelsync;

import com.duelsync.core.Handshake;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.World;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import java.util.HashMap;
import java.util.Map;

/**
 * Performs the handshake move (jump + shift taps + arm swings in one burst) and
 * reads the same move from the other players in our world.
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
        boolean swinging;
        int swingProgress;
    }

    private HandshakeMove() {}

    /** Start (or keep) doing the move with this code; null stops and gives the keys back. */
    public static void set(String newCode) {
        if (newCode == null ? code == null : newCode.equals(code)) return;
        code = newCode;
        startedAt = System.currentTimeMillis();
        lastElapsed = -1;
        if (newCode == null) release();
    }

    /** Did any other player in our world just do the move with this code? */
    public static boolean saw(String wanted) {
        for (Watch w : watched.values()) {
            if (w.reader.saw(wanted)) return true;
        }
        return false;
    }

    /** Call every client tick. */
    public static void tick() {
        long now = System.currentTimeMillis();

        // ---- perform
        if (code != null && mc.thePlayer != null) {
            long elapsed = now - startedAt;
            Handshake.Action a = Handshake.at(code, elapsed, lastElapsed < 0 ? elapsed - 1 : lastElapsed);
            lastElapsed = elapsed;
            KeyBinding.setKeyBindState(mc.gameSettings.keyBindSneak.getKeyCode(), a.sneak);
            KeyBinding.setKeyBindState(mc.gameSettings.keyBindJump.getKeyCode(), a.jump);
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
            w.reader.update(player.isSneaking(), swungNow, now);
        }
    }

    /** Give the keys back (pressed only if the player is physically holding them). */
    private static void release() {
        holding = false;
        if (mc.gameSettings == null) return;
        restore(mc.gameSettings.keyBindSneak.getKeyCode());
        restore(mc.gameSettings.keyBindJump.getKeyCode());
    }

    private static void restore(int key) {
        boolean down;
        try {
            down = key < 0 ? Mouse.isButtonDown(key + 100) : key > 0 && Keyboard.isKeyDown(key);
        } catch (Exception e) {
            down = false;
        }
        KeyBinding.setKeyBindState(key, down);
    }
}
