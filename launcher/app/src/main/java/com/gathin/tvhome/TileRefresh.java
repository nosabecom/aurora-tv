package com.gathin.tvhome;

/**
 * Whether Home rebuilds its tiles when it comes back to the front. A rebuild asks PackageManager for every app again
 * and reloads every banner, icon and label (about 30 ms on a TCL C755, on every Home press), so it happens only when
 * an app was installed, removed, updated, enabled or disabled in the meantime. Otherwise Home only puts the focus
 * back, as before.
 */
final class TileRefresh {

    enum Action { NOTHING, REFOCUS, ENTER, REBUILD }

    private boolean started;
    /** The tiles may not match the installed apps: true until the first build. */
    private boolean stale = true;
    private boolean refocus;
    /** The tiles were built in onStart and have not had their entrance yet. */
    private boolean entering;

    /**
     * Home is about to be visible, which can last without a resume: under a see-through window (a panel, a system
     * dialog) only onStart runs, and tiles dropped for memory left the screen without a single app until then.
     *
     * @param locked the PIN screen is about to cover Home: leave the tiles for the unlock.
     * @return true when the caller must build the tiles now.
     */
    boolean onStart(boolean locked) {
        started = true;
        if (locked || !stale) return false;
        stale = false;
        entering = true;
        return true;
    }

    /** Another app took the screen: its tiles stay, and focus goes back to them on the way in. */
    void onStop() {
        started = false;
        refocus = true;
    }

    /** Home pressed while Home is in front: back to the first tile. */
    void onHomeAgain() {
        refocus = true;
    }

    /** The tiles were dropped (onTrimMemory): build them again on the way back. */
    void invalidate() {
        stale = true;
    }

    /**
     * A package broadcast. True when Home is on screen and should rebuild now; while it is in the background the
     * rebuild waits for {@link #onResume}, so a run of app updates costs one rebuild instead of one each.
     */
    boolean onPackagesChanged() {
        if (started) return true;
        stale = true;
        return false;
    }

    /** @param changedMeanwhile PackageManager reports changed packages since the last build (a missed broadcast). */
    Action onResume(boolean changedMeanwhile) {
        Action action = stale || changedMeanwhile ? Action.REBUILD
                : entering ? Action.ENTER : refocus ? Action.REFOCUS : Action.NOTHING;
        stale = false;
        entering = false;
        refocus = false;
        return action;
    }
}
