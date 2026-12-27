package com.mystipixel.econguard.command;

import com.mystipixel.econguard.data.HistoryFilter;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The {@code key:value} filters of {@code /econguard history}.
 *
 * @param since epoch second, or 0
 * @param with  the other player's name, or null
 * @param profile the profile as typed, or null
 * @param text  the filters as typed, without the page
 */
record HistoryQuery(int page, String source, long since, double min, String with, String profile, String text) {

    static final String PROFILE = "profile:";
    static final List<String> KEYS = List.of("page:", "source:", "since:", "min:", "with:", PROFILE);
    private static final int MAX_PAGE = 10_000;

    /** Null when a filter is unknown or its value makes no sense. */
    static HistoryQuery parse(String[] args, int from, long now) {
        int page = 1;
        String source = null;
        long since = 0;
        double min = 0;
        String with = null;
        String profile = null;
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
                    case "profile" -> profile = value;
                    default -> {
                        return null;
                    }
                }
            } catch (NumberFormatException notANumber) {
                return null;
            }
            text.append(' ').append(args[i]);
        }
        return new HistoryQuery(page, source, since, min, with, profile, text.toString());
    }

    HistoryFilter filter(UUID withPlayer, List<String> profiles, int limit) {
        return new HistoryFilter(source, since, min, withPlayer, profiles, (page - 1) * limit);
    }

    /**
     * The profile ids the filter means, for {@link HistoryFilter}: every one of that name (spaces may be typed as _), or
     * the start of an id. Null when it is neither.
     *
     * @param names profile names by id
     */
    static List<String> profiles(String typed, Map<String, String> names) {
        if (typed.equalsIgnoreCase("unknown")) {
            return List.of();
        }
        List<String> named = names.entrySet().stream()
                .filter(entry -> entry.getValue().replace(' ', '_').equalsIgnoreCase(typed.replace(' ', '_')))
                .map(Map.Entry::getKey).toList();
        if (!named.isEmpty()) {
            return named;
        }
        return typed.matches("[0-9a-fA-F]{8}[0-9a-fA-F-]{0,28}") ? List.of(typed.toLowerCase(Locale.ROOT)) : null;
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
