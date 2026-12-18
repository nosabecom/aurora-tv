package com.gathin.tvhome;

import org.junit.Test;
import java.util.Collections;
import java.util.Set;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HomeKeyServiceTest {
    private static final long SOON = 45_000L;

    @Test public void aTapIsAShortPress() {
        assertTrue(HomeKeyService.isShortPress(1_000, 1_120, 400));
    }

    @Test public void holdingPastTheTimeoutIsALongPress() {
        assertFalse(HomeKeyService.isShortPress(1_000, 1_400, 400));
        assertFalse(HomeKeyService.isShortPress(1_000, 3_000, 400));
    }

    @Test public void firstBindOfANewBootProbes() {
        assertTrue(HomeKeyService.firstBindAfterBoot(12, 11, SOON));
        assertTrue(HomeKeyService.firstBindAfterBoot(1, -1, SOON));
    }

    @Test public void aRebindInTheSameBootDoesNot() {
        assertFalse(HomeKeyService.firstBindAfterBoot(12, 12, SOON));
    }

    @Test public void aBindLongAfterBootDoesNot() {
        assertFalse(HomeKeyService.firstBindAfterBoot(12, 11, HomeKeyService.BOOT_WINDOW_MS));
    }

    @Test public void noBootCountMeansNoProbe() {
        assertFalse(HomeKeyService.firstBindAfterBoot(-1, -1, SOON));
    }

    @Test public void stockHomeMatchingCatchesHomeAndSubActivitiesWhileIgnoringToasts() {
        String stockPkg = "com.google.android.apps.tv.launcherx";
        Set<String> activities = Collections.singleton(stockPkg + ".home.HomeActivity");

        assertTrue(HomeKeyService.isStockHomeActivity(stockPkg, activities, stockPkg, stockPkg + ".home.HomeActivity"));
        assertFalse(HomeKeyService.isStockHomeActivity(stockPkg, activities, stockPkg, stockPkg + ".profile.core.AccountVerificationActivity"));
        assertFalse(HomeKeyService.isStockHomeActivity(stockPkg, activities, "com.netflix.ninja", stockPkg + ".home.HomeActivity"));

        assertTrue(HomeKeyService.isStockPackageWindow(stockPkg, stockPkg, stockPkg + ".profile.core.AccountVerificationActivity"));
        assertTrue(HomeKeyService.isStockPackageWindow(stockPkg, stockPkg, "android.widget.FrameLayout"));
        assertFalse(HomeKeyService.isStockPackageWindow(stockPkg, stockPkg, "android.widget.Toast$TN"));
        assertFalse(HomeKeyService.isStockPackageWindow(stockPkg, "com.netflix.ninja", "com.netflix.ninja.MainActivity"));
        assertFalse(HomeKeyService.isStockPackageWindow("", stockPkg, stockPkg + ".home.HomeActivity"));
    }

    @Test public void passiveWindowEventsDoNotResetInactivity() {
        String own = "com.nosabecom.auroratv";
        assertTrue(HomeKeyService.isPassiveWindowEvent(own, null, null));
        assertTrue(HomeKeyService.isPassiveWindowEvent(own, "android", "android.widget.Toast$TN"));
        assertTrue(HomeKeyService.isPassiveWindowEvent(own, own, "com.gathin.tvhome.ClockActivity"));
        assertTrue(HomeKeyService.isPassiveWindowEvent(own, own, "com.gathin.tvhome.ClockDream"));
        assertTrue(HomeKeyService.isPassiveWindowEvent(own, "com.google.android.apps.tv.dreamx", "com.google.android.apps.tv.dreamx.DreamActivity"));
        assertTrue(HomeKeyService.isPassiveWindowEvent(own, "com.google.android.backdrop", "com.google.android.backdrop.BackdropDream"));
        assertTrue(HomeKeyService.isPassiveWindowEvent(own, "com.android.systemui", "com.android.systemui.Somnambulator"));
        assertFalse(HomeKeyService.isPassiveWindowEvent(own, own, "com.gathin.tvhome.MainActivity"));
        assertFalse(HomeKeyService.isPassiveWindowEvent(own, "com.netflix.ninja", "com.netflix.ninja.MainActivity"));
    }

    @Test public void stockHomeVisitStaysOpenInsideStockLauncherAndRearmsWhenLeaving() {
        String own = "com.nosabecom.auroratv";
        String stock = "com.google.android.apps.tv.launcherx";

        assertFalse(HomeKeyService.shouldEndStockHomeVisit(false, 1_000L, 5_000L, own, stock, "com.netflix.ninja", "Main"));
        // Stays open inside stock launcher and passive overlays.
        assertFalse(HomeKeyService.shouldEndStockHomeVisit(true, 1_000L, 5_000L, own, stock, stock, stock + ".home.HomeActivity"));
        assertFalse(HomeKeyService.shouldEndStockHomeVisit(true, 1_000L, 5_000L, own, stock, "android", "android.widget.Toast$TN"));
        assertFalse(HomeKeyService.shouldEndStockHomeVisit(true, 1_000L, 5_000L, own, stock, "com.google.android.apps.tv.dreamx", "DreamActivity"));
        // Brief grace period ignores Aurora TV's own outgoing transition window.
        assertFalse(HomeKeyService.shouldEndStockHomeVisit(true, 1_000L, 1_500L, own, stock, own, "com.gathin.tvhome.MainActivity"));
        // Returning to Aurora TV after grace period, or opening another app, re-arms redirect.
        assertTrue(HomeKeyService.shouldEndStockHomeVisit(true, 1_000L, 4_000L, own, stock, own, "com.gathin.tvhome.MainActivity"));
        assertTrue(HomeKeyService.shouldEndStockHomeVisit(true, 1_000L, 2_000L, own, stock, "com.netflix.ninja", "com.netflix.ninja.MainActivity"));
    }

    @Test public void settingsKeyPreservesNativeHandlerWhenStockRedirectIsActive() {
        int[] none = new int[0];
        String stock = "com.google.android.apps.tv.launcherx";
        // KeyEvent.KEYCODE_SETTINGS = 176
        assertFalse(HomeKeyService.shouldInterceptSettingsKey(176, 0, none, none, false, stock));
        assertTrue(HomeKeyService.shouldInterceptSettingsKey(176, 0, none, none, true, stock));
        assertTrue(HomeKeyService.shouldInterceptSettingsKey(176, 0, none, none, false, ""));
        assertTrue(HomeKeyService.shouldInterceptSettingsKey(83, 0, none, new int[] {83}, false, stock));
        assertTrue(HomeKeyService.shouldInterceptSettingsKey(0, 384, new int[] {384}, none, false, stock));
    }
}
