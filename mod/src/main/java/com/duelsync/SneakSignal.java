package com.duelsync;

import com.duelsync.core.SneakPattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.World;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import java.util.HashMap;
import java.util.Map;

/**
 * The sneak handshake. Each mod sneaks in a secret pattern of short and long sneaks
 * (sent to the opponent through the relay), and watches the other players in its world.
 * If someone does the opponent's pattern, that player really is the opponent, even when
 * the server hides or scrambles names before the match.
 */
public final class SneakSignal {
    private static final Minecraft mc = Minecraft.getMinecraft();

    private static String pattern;
    private static long startedAt;
    private static boolean holding;

    private static World watchedWorld;
    private static final Map<Integer, SneakPattern.Decoder> watchers = new HashMap<>();

    private SneakSignal() {}

    /** Start (or keep) sneaking this pattern; null stops and lets go of sneak. */
    public static void set(String newPattern) {
        if (newPattern == null ? pattern == null : newPattern.equals(pattern)) return;
        pattern = newPattern;
        startedAt = System.currentTimeMillis();
        if (newPattern == null) release();
    }

    /** True if any other player in our world did this pattern recently. */
    public static boolean saw(String wanted) {
        for (SneakPattern.Decoder d : watchers.values()) {
            if (d.saw(wanted)) return true;
        }
        return false;
    }

    /** Call every client tick. */
    public static void tick() {
        long now = System.currentTimeMillis();

        if (pattern != null && mc.thePlayer != null) {
            hold(SneakPattern.shouldSneak(pattern, now - startedAt));
        } else if (holding) {
            release();
        }

        if (mc.theWorld != watchedWorld) {
            watchedWorld = mc.theWorld;
            watchers.clear();
        }
        if (mc.theWorld == null || mc.thePlayer == null) return;
        for (EntityPlayer player : mc.theWorld.playerEntities) {
            if (player == mc.thePlayer) continue;
            SneakPattern.Decoder d = watchers.get(player.getEntityId());
            if (d == null) {
                d = new SneakPattern.Decoder();
                watchers.put(player.getEntityId(), d);
            }
            d.update(player.isSneaking(), now);
        }
    }

    private static void hold(boolean sneak) {
        KeyBinding.setKeyBindState(mc.gameSettings.keyBindSneak.getKeyCode(), sneak);
        holding = true;
    }

    /** Give sneak back to the player (keep it pressed only if they're physically holding the key). */
    private static void release() {
        holding = false;
        if (mc.gameSettings == null) return;
        int key = mc.gameSettings.keyBindSneak.getKeyCode();
        boolean down;
        try {
            down = key < 0 ? Mouse.isButtonDown(key + 100) : key > 0 && Keyboard.isKeyDown(key);
        } catch (Exception e) {
            down = false;
        }
        KeyBinding.setKeyBindState(key, down);
    }
}
