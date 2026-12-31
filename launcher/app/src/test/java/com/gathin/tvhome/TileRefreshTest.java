package com.gathin.tvhome;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** When Home rebuilds its tiles and when it only puts the focus back. */
public class TileRefreshTest {

    @Test
    public void firstStartBuildsTheTilesAndTheResumeOnlyShowsThem() {
        TileRefresh r = new TileRefresh();
        assertTrue(r.onStart(false));
        assertEquals(TileRefresh.Action.ENTER, r.onResume(false));
        assertEquals(TileRefresh.Action.NOTHING, r.onResume(false));
    }

    @Test
    public void backFromAnAppWithNothingChangedOnlyRefocuses() {
        TileRefresh r = shown();
        r.onStop();
        r.onStart(false);
        assertEquals(TileRefresh.Action.REFOCUS, r.onResume(false));
    }

    @Test
    public void anAppChangedInTheBackgroundRebuildsOnceOnReturn() {
        TileRefresh r = shown();
        r.onStop();
        assertFalse(r.onPackagesChanged());
        assertFalse(r.onPackagesChanged());
        assertTrue(r.onStart(false));
        assertEquals(TileRefresh.Action.ENTER, r.onResume(false));
        r.onStop();
        assertFalse(r.onStart(false));
        assertEquals(TileRefresh.Action.REFOCUS, r.onResume(false));
    }

    @Test
    public void aMissedBroadcastStillRebuilds() {
        TileRefresh r = shown();
        r.onStop();
        r.onStart(false);
        assertEquals(TileRefresh.Action.REBUILD, r.onResume(true));
    }

    @Test
    public void anAppChangedWhileHomeIsShownRebuildsAtOnce() {
        TileRefresh r = shown();
        assertTrue(r.onPackagesChanged());
        assertEquals(TileRefresh.Action.NOTHING, r.onResume(false));
    }

    @Test
    public void homeOnHomeGoesBackToTheFirstTileWithoutRebuilding() {
        TileRefresh r = shown();
        r.onHomeAgain();
        assertEquals(TileRefresh.Action.REFOCUS, r.onResume(false));
    }

    @Test
    public void homePressedInAnAppRefocusesWithoutRebuilding() {
        // onNewIntent calls onHomeAgain only while Home is stopped; on screen (#552) it just focuses the first tile.
        TileRefresh r = shown();
        r.onStop();
        r.onHomeAgain();
        r.onStart(false);
        assertEquals(TileRefresh.Action.REFOCUS, r.onResume(false));
    }

    @Test
    public void tilesDroppedForMemoryAreRebuiltAsSoonAsHomeIsVisible() {
        // Unlocked under a see-through window: onStart runs, onResume does not, and Home had no apps.
        TileRefresh r = shown();
        r.onStop();
        r.invalidate();
        assertTrue(r.onStart(false));
        assertEquals(TileRefresh.Action.ENTER, r.onResume(false));
    }

    @Test
    public void whileLockedTheTilesWaitForTheUnlock() {
        TileRefresh r = shown();
        r.onStop();
        r.invalidate();
        assertFalse(r.onStart(true));
        r.onStop();
        assertTrue(r.onStart(false));
        assertEquals(TileRefresh.Action.ENTER, r.onResume(false));
    }

    @Test
    public void unlockedWithoutANewStartStillBuildsOnResume() {
        TileRefresh r = new TileRefresh();
        assertFalse(r.onStart(true));
        assertEquals(TileRefresh.Action.REBUILD, r.onResume(false));
    }

    @Test
    public void pauseWithoutStopChangesNothing() {
        TileRefresh r = shown();
        assertEquals(TileRefresh.Action.NOTHING, r.onResume(false));
    }

    private static TileRefresh shown() {
        TileRefresh r = new TileRefresh();
        r.onStart(false);
        r.onResume(false);
        return r;
    }
}
