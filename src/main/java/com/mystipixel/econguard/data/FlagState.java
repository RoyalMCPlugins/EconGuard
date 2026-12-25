package com.mystipixel.econguard.data;

import java.util.Locale;

/** Where staff are with a flag that still stands. Marking a player legit clears the flag instead. */
public enum FlagState {
    /** Nobody has looked at it yet. */
    OPEN,
    /** Somebody is looking at it. */
    REVIEWING,
    /** Confirmed. The flag stays on the player until it is cleared. */
    ABUSE;

    /** How the database and the command spell it. */
    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Null when there is no state of that name. */
    public static FlagState of(String id) {
        for (FlagState state : values()) {
            if (state.id().equalsIgnoreCase(id)) {
                return state;
            }
        }
        return null;
    }
}
