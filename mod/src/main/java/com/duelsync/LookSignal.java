package com.duelsync;

import com.duelsync.core.LookCode;
import net.minecraft.client.Minecraft;

/** Matches other players' head angles (from packets, on the network thread) against the partner's code. */
public final class LookSignal {
    private static final LookCode.Watcher watcher = new LookCode.Watcher();

    private LookSignal() {}

    /** The partner's current code (client thread). Checks angles already seen, as the code may arrive late. */
    public static void setPartner(String code) {
        int found;
        String which;
        synchronized (watcher) {
            found = watcher.setWanted(code, System.currentTimeMillis());
            which = watcher.matchedCode;
        }
        if (code != null) DebugLog.write("Partner's head-angle code: " + code);
        if (found >= 0) DuelSync.core.onPartnerLook(found, System.currentTimeMillis(), which);
    }

    /** New world (network thread). */
    public static void clear() {
        synchronized (watcher) {
            watcher.clear();
        }
    }

    /** Players removed from our world (network thread). */
    public static void forget(int[] entityIds) {
        synchronized (watcher) {
            for (int id : entityIds) watcher.forget(id);
        }
    }

    /** A player's angle as sent by the server (network thread). */
    public static void observe(int entityId, int yaw, int pitch, long at) {
        boolean match;
        String which;
        synchronized (watcher) {
            match = watcher.update(entityId, yaw, pitch, at);
            which = watcher.matchedCode;
        }
        if (match) {
            Minecraft.getMinecraft().addScheduledTask((Runnable) () -> DuelSync.core.onPartnerLook(entityId, at, which));
        }
    }
}
