package dev.aternum.auction.util;

import dev.aternum.auction.AternumAuctionPlugin;
import org.bukkit.Sound;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Sound helper with a fallback chain so old and new server versions keep working.
 *
 * @author Fonisha (https://github.com/Fonisha)
 */
public final class SoundUtil {
    private SoundUtil() {
    }

    public static void play(AternumAuctionPlugin plugin, Player player, String key) {
        if (player == null) return;
        String name = plugin.getConfig().getString("sounds." + key);
        if (name == null || name.trim().isEmpty()) return;
        String configured = name.trim();
        Sound sound = find(configured);
        try {
            if (sound != null) {
                player.playSound(player.getLocation(), sound, 0.7f, 1.0f);
                return;
            }
            if (playString(player, configured)) return;
            String fallback = fallbackName(configured);
            if (fallback != null) {
                Sound fallbackSound = resolve(fallback);
                if (fallbackSound != null) player.playSound(player.getLocation(), fallbackSound, 0.7f, 1.0f);
            }
        } catch (Throwable ignored) {
            // Sound is cosmetic; never break a transaction because of it.
        }
    }

    private static boolean playString(Player player, String name) {
        try {
            Method method = player.getClass().getMethod("playSound", org.bukkit.Location.class,
                    String.class, float.class, float.class);
            method.invoke(player, player.getLocation(), name, 0.7f, 1.0f);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Sound find(String name) {
        Sound sound = resolve(name);
        if (sound != null) return sound;
        String fallback = fallbackName(name);
        return fallback == null ? null : resolve(fallback);
    }

    private static String fallbackName(String name) {
        String upper = name.toUpperCase(Locale.ENGLISH);
        if (upper.startsWith("UI_")) return "CLICK";
        if ("BLOCK_ENDER_CHEST_OPEN".equals(upper)) return "CHEST_OPEN";
        if ("ENTITY_PLAYER_LEVELUP".equals(upper)) return "LEVEL_UP";
        if ("ENTITY_VILLAGER_NO".equals(upper)) return "VILLAGER_NO";
        if ("ENTITY_VILLAGER_TRADE".equals(upper)) return "VILLAGER_YES";
        if ("ITEM_BOOK_PAGE_TURN".equals(upper)) return "BOOK_PAGE_TURN";
        if ("BLOCK_CHEST_OPEN".equals(upper)) return "CHEST_OPEN";
        return "ORB_PICKUP";
    }

    private static Sound resolve(String name) {
        if (name == null) return null;
        String value = name.trim();
        if (value.isEmpty()) return null;
        int colon = value.indexOf(':');
        if (colon >= 0) value = value.substring(colon + 1);
        try {
            return Sound.valueOf(value.toUpperCase(Locale.ENGLISH).replace('.', '_'));
        } catch (Throwable ignored) {
            return null;
        }
    }
}
