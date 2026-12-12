package com.duelsync;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import net.minecraft.client.Minecraft;
import net.minecraft.client.network.NetworkPlayerInfo;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collection;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognises the partner from packets (tab list and player spawn), which arrive the moment we join a game,
 * long before chunks load or anyone can be seen moving. Uses the account id and the skin, which the
 * server may keep even when it hides names.
 */
public final class PartnerId {
    private static final Pattern SKIN_URL = Pattern.compile("\"SKIN\"\\s*:\\s*\\{\\s*\"url\"\\s*:\\s*\"([^\"]+)\"");

    /** The partner's account id (32 hex chars, no dashes) and skin hash, as they told us. */
    public static volatile String partnerUid;
    public static volatile String partnerSkin;

    private static volatile String mySkin;

    private PartnerId() {}

    public static String norm(UUID id) {
        return id == null ? null : id.toString().replace("-", "").toLowerCase();
    }

    public static String myUid() {
        try {
            String id = Minecraft.getMinecraft().getSession().getPlayerID();
            return id == null ? null : id.replace("-", "").toLowerCase();
        } catch (Exception e) {
            return null;
        }
    }

    public static String mySkin() {
        return mySkin;
    }

    /** Learn our own skin from our tab entry (only where our real name is shown, e.g. the hub). */
    public static void learnMySkin() {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.thePlayer == null || mc.getNetHandler() == null) return;
            NetworkPlayerInfo info = mc.getNetHandler().getPlayerInfo(mc.thePlayer.getUniqueID());
            if (info == null || info.getGameProfile() == null) return;
            GameProfile profile = info.getGameProfile();
            if (!mc.getSession().getUsername().equalsIgnoreCase(profile.getName())) return;
            String skin = skinHash(profile);
            if (skin != null && !skin.equals(mySkin)) {
                mySkin = skin;
                DebugLog.write("Own skin id: " + skin.substring(0, Math.min(12, skin.length())));
            }
        } catch (Exception ignored) {
        }
    }

    /** The texture hash of a profile's skin, or null (default skin / no data). */
    public static String skinHash(GameProfile profile) {
        try {
            if (profile == null) return null;
            Collection<Property> textures = profile.getProperties().get("textures");
            if (textures == null) return null;
            for (Property p : textures) {
                String json = new String(Base64.getDecoder().decode(p.getValue()), StandardCharsets.UTF_8);
                Matcher m = SKIN_URL.matcher(json);
                if (m.find()) {
                    String url = m.group(1);
                    return url.substring(url.lastIndexOf('/') + 1).toLowerCase();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Is this the partner? Returns how we know ("account id" / "skin"), or null. */
    public static String matches(String uid, String skin) {
        String pu = partnerUid, ps = partnerSkin, me = myUid();
        if (uid == null || uid.equals(me)) return null; // never ourselves
        if (pu != null && pu.equals(uid)) return "account id";
        // A skin only counts if it's not also ours (two accounts can share a skin).
        if (ps != null && ps.equals(skin) && !ps.equals(mySkin)) return "skin";
        return null;
    }
}
