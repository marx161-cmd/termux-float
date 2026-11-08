package com.termux.window;

/**
 * Which of the two sessions (local player, comrade card) is active. The last one to START playing owns it; a local
 * file that ended (eof / idle) or was stopped gives it up. The other session stays inactive; its card and buttons
 * keep working through the token.
 * Limit (measured 2026-11-08): Android sends headset/BT keys to the session of the app that last played AUDIO and
 * only re-picks when audio starts or the key session is destroyed. The comrade card plays no audio on the phone, so
 * keys keep going to the local session while one exists (destroying it to force a re-pick left the key session
 * null and keys went astray - reverted). Comrade is controlled through its card buttons.
 * Main thread only.
 */
public final class MediaKeys {
    public enum Owner { NONE, LOCAL, COMRADE }

    public interface Listener {
        void onOwnerChanged(Owner owner);
        /** Local only: win the key session back (called before the comrade change is applied; post the work). */
        default void onReassert() {}
    }

    private static Owner owner = Owner.NONE;
    private static boolean localLive, localPlaying, comradePresent, comradePlaying;
    private static Listener local, comrade;

    private MediaKeys() {}

    public static Owner owner() { return owner; }

    public static void setLocalListener(Listener l) { local = l; }
    public static void setComradeListener(Listener l) { comrade = l; }

    /** live = a file is loaded and not ended; playing = live and not paused. */
    public static void local(boolean live, boolean playing) {
        boolean started = playing && !localPlaying;
        localLive = live; localPlaying = live && playing;
        if (started) set(Owner.LOCAL);
        else if (!localLive && owner == Owner.LOCAL) set(comradePresent ? Owner.COMRADE : Owner.NONE);
        else if (owner == Owner.NONE) set(localLive ? Owner.LOCAL : comradePresent ? Owner.COMRADE : Owner.NONE);
    }

    public static void comrade(boolean present, boolean playing) {
        boolean started = present && playing && !comradePlaying;
        boolean changed = started || present != comradePresent;
        // the comrade card going PLAYING / appearing / disappearing moves Android's key session to it (or to null)
        // even when inactive (measured 2026-11-08): while local plays, local re-asserts itself afterwards
        if (changed && localPlaying && local != null) local.onReassert();
        comradePresent = present; comradePlaying = present && playing;
        if (started && !localPlaying) set(Owner.COMRADE);
        else if (!present && owner == Owner.COMRADE) set(localLive ? Owner.LOCAL : Owner.NONE);
        else if (owner == Owner.NONE && present && !localLive) set(Owner.COMRADE);
    }

    private static void set(Owner o) {
        if (o == owner) return;
        owner = o;
        if (local != null) local.onOwnerChanged(o);
        if (comrade != null) comrade.onOwnerChanged(o);
    }
}
