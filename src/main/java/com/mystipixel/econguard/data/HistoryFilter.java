package com.mystipixel.econguard.data;

import java.util.UUID;

/**
 * Which of a player's ledger rows to read; null or 0 leaves a condition out.
 *
 * @param since epoch second
 * @param offset rows to skip, newest first
 */
public record HistoryFilter(String source, long since, double min, UUID with, int offset) {

    public static final HistoryFilter ALL = new HistoryFilter(null, 0L, 0.0, null, 0);
}
