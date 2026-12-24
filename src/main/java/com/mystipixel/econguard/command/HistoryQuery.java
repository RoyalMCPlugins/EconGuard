package com.mystipixel.econguard.command;

import com.mystipixel.econguard.data.HistoryFilter;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The {@code key:value} filters of {@code /econguard history}.
 *
 * @param since epoch second, or 0
 * @param with  the other player's name, or null
 * @param text  the filters as typed, without the page
 */
record HistoryQuery(int page, String source, long since, double min, String with, String text) {

    static final List<String> KEYS = List.of("page:", "source:", "since:", "min:", "with:");
    private static final int MAX_PAGE = 10_000;

    /** Null when a filter is unknown or its value makes no sense. */
    static HistoryQuery parse(String[] args, int from, long now) {
        int page = 1;
        String source = null;
        long since = 0;
        double min = 0;
        String with = null;
        StringBuilder text = new StringBuilder();
        for (int i = from; i < args.length; i++) {
            int colon = args[i].indexOf(':');
            if (colon < 1 || colon == args[i].length() - 1) {
                return null;
            }
            String value = args[i].substring(colon + 1);
            try {
                switch (args[i].substring(0, colon).toLowerCase(Locale.ROOT)) {
                    case "page" -> {
                        page = Integer.parseInt(value);
                        if (page < 1 || page > MAX_PAGE) {
                            return null;
                        }
                        continue;
                    }
                    case "source" -> source = value;
                    case "since" -> since = now - seconds(value);
                    case "min" -> {
                        min = Double.parseDouble(value);
                        if (!Double.isFinite(min)) {
                            return null;
                        }
                    }
                    case "with" -> with = value;
                    default -> {
                        return null;
                    }
                }
            } catch (NumberFormatException notANumber) {
                return null;
            }
            text.append(' ').append(args[i]);
        }
        return new HistoryQuery(page, source, since, min, with, text.toString());
    }

    HistoryFilter filter(UUID withPlayer, int limit) {
        return new HistoryFilter(source, since, min, withPlayer, (page - 1) * limit);
    }

    // 30m, 12h, 7d or 2w
    private static long seconds(String value) {
        long number = Long.parseLong(value.substring(0, value.length() - 1));
        if (number < 1 || number > 100_000) {
            throw new NumberFormatException(value);
        }
        return number * switch (Character.toLowerCase(value.charAt(value.length() - 1))) {
            case 'm' -> 60L;
            case 'h' -> 3_600L;
            case 'd' -> 86_400L;
            case 'w' -> 604_800L;
            default -> throw new NumberFormatException(value);
        };
    }
}
