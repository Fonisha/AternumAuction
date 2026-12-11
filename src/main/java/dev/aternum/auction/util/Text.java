package dev.aternum.auction.util;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Colour and placeholder helpers.
 *
 * <p>Minecraft 1.16+ understands the {@code §x§R§R§G§G§B§B} hex sequence.
 * Older clients do not, so on 1.13-1.15 hex colours are converted to the
 * closest legacy colour instead of showing a broken formatting sequence.</p>
 *
 * @author Fonisha (https://github.com/Fonisha)
 */
public final class Text {
    private static final Pattern HEX = Pattern.compile("&#([A-Fa-f0-9]{6})");
    private static final boolean HEX_SUPPORTED = detectHex();
    private static final char[] LEGACY_CODES = {
            '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    };
    private static final int[][] LEGACY_RGB = {
            {0, 0, 0}, {0, 0, 170}, {0, 170, 0}, {0, 170, 170},
            {170, 0, 0}, {170, 0, 170}, {255, 170, 0}, {170, 170, 170},
            {85, 85, 85}, {85, 85, 255}, {85, 255, 85}, {85, 255, 255},
            {255, 85, 85}, {255, 85, 255}, {255, 255, 85}, {255, 255, 255}
    };

    private Text() {
    }

    private static boolean detectHex() {
        try {
            String version = Bukkit.getBukkitVersion();
            if (version == null) return false;
            String[] parts = version.split("-", 2)[0].split("\\.");
            if (parts.length < 2) return false;
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            return major > 1 || (major == 1 && minor >= 16);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean supportsHex() {
        return HEX_SUPPORTED;
    }

    public static String color(String value) {
        if (value == null) return "";
        Matcher matcher = HEX.matcher(value);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String hex = matcher.group(1);
            String replacement;
            if (HEX_SUPPORTED) {
                StringBuilder sequence = new StringBuilder("\u00a7x");
                for (char character : hex.toCharArray()) sequence.append('\u00a7').append(character);
                replacement = sequence.toString();
            } else {
                replacement = "\u00a7" + nearestLegacy(hex);
            }
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(buffer);
        return ChatColor.translateAlternateColorCodes('&', buffer.toString());
    }

    private static char nearestLegacy(String hex) {
        int red = Integer.parseInt(hex.substring(0, 2), 16);
        int green = Integer.parseInt(hex.substring(2, 4), 16);
        int blue = Integer.parseInt(hex.substring(4, 6), 16);
        int best = 15;
        long bestDistance = Long.MAX_VALUE;
        for (int index = 0; index < LEGACY_RGB.length; index++) {
            int[] color = LEGACY_RGB[index];
            long distance = square(red - color[0]) + square(green - color[1]) + square(blue - color[2]);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = index;
            }
        }
        return LEGACY_CODES[best];
    }

    private static long square(int value) {
        return (long) value * value;
    }

    public static String strip(String value) {
        return ChatColor.stripColor(color(value));
    }

    public static String replace(String value, Map<String, String> placeholders) {
        if (value == null) return "";
        String result = value;
        if (placeholders != null) for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            result = result.replace("%" + entry.getKey() + "%", entry.getValue() == null ? "" : entry.getValue());
        }
        return result;
    }

    /** Replaces {@code %key%} placeholders ignoring case. */
    public static String replaceIgnoreCase(String value, Map<String, String> placeholders) {
        if (value == null) return "";
        String result = value;
        if (placeholders != null) for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            result = result.replaceAll("(?i)%" + Pattern.quote(entry.getKey()) + "%",
                    Matcher.quoteReplacement(entry.getValue() == null ? "" : entry.getValue()));
        }
        return result;
    }

    public static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ENGLISH);
    }
}
