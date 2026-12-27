package com.mystipixel.econguard.api;

/** The RoyalSkyblock profile ids that come with a report. */
final class Profiles {

    private Profiles() {
    }

    static String known(String profile) {
        return profile == null || profile.isBlank() ? null : profile;
    }

    /** Whether both are known and not the same one. */
    static boolean differ(String one, String other) {
        return one != null && other != null && !one.equalsIgnoreCase(other);
    }
}
