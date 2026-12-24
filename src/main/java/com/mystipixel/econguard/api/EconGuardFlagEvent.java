package com.mystipixel.econguard.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * An anti-abuse flag was raised or cleared. Fired on the main thread after the change was saved, and only on
 * the server that made it when several share a database.
 */
public final class EconGuardFlagEvent extends Event {

    public enum Change { RAISED, CLEARED }

    private static final HandlerList HANDLERS = new HandlerList();

    private final Change change;
    private final Flag flag;
    private final String staff;
    private final String note;

    public EconGuardFlagEvent(Change change, Flag flag, String staff, String note) {
        this.change = change;
        this.flag = flag;
        this.staff = staff;
        this.note = note;
    }

    public Change getChange() {
        return change;
    }

    public Flag getFlag() {
        return flag;
    }

    /** Who cleared the flag; null for a raised flag, or when a plugin cleared it without saying. */
    public String getStaff() {
        return staff;
    }

    /** The note staff left with the flag; null without one. */
    public String getNote() {
        return note;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
