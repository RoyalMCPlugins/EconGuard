package com.mystipixel.econguard.data;

import java.util.List;
import java.util.UUID;

/**
 * Which of a player's ledger rows to read; null or 0 leaves a condition out.
 *
 * @param since epoch second
 * @param profiles how the id of the profile starts, any of them; empty for rows without a known profile
 * @param offset rows to skip, newest first
 */
public record HistoryFilter(String source, long since, double min, UUID with, List<String> profiles, int offset) {

    public static final HistoryFilter ALL = new HistoryFilter(null, 0L, 0.0, null, null, 0);
}
