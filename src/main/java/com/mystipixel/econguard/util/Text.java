package com.mystipixel.econguard.util;

import org.bukkit.ChatColor;

import java.text.DecimalFormat;

public final class Text {
    // DecimalFormat is not thread-safe; give each thread its own instance.
    private static final ThreadLocal<DecimalFormat> MONEY = ThreadLocal.withInitial(() -> new DecimalFormat("#,##0.00"));

    // stands in for a literal & until the colour codes of the template around it are translated
    private static final char LITERAL_AMPERSAND = '\uE026';

    private Text() {
    }

    public static String color(String text) {
        return ChatColor.translateAlternateColorCodes('&', text == null ? "" : text)
                .replace(LITERAL_AMPERSAND, '&');
    }

    /**
     * A name or text that came from a player or another plugin, made safe to put in a message: it shows
     * as typed and cannot colour the line or start a new one.
     */
    public static String literal(String text) {
        if (text == null) {
            return "";
        }
        return ChatColor.stripColor(text).replace('\u00A7', ' ').replace('\n', ' ').replace('\r', ' ')
                .replace('&', LITERAL_AMPERSAND);
    }

    public static String strip(String text) {
        return ChatColor.stripColor(color(text));
    }

    public static String money(double amount, String symbol) {
        return symbol + MONEY.get().format(amount);
    }
}
