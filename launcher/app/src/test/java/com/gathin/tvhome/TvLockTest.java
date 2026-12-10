package com.gathin.tvhome;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class TvLockTest {

    @Test public void pinValidationRequiresFourAsciiDigits() {
        assertTrue(TvLock.isValidPin("0000"));
        assertTrue(TvLock.isValidPin("4829"));
        assertFalse(TvLock.isValidPin(null));
        assertFalse(TvLock.isValidPin(""));
        assertFalse(TvLock.isValidPin("123"));
        assertFalse(TvLock.isValidPin("12345"));
        assertFalse(TvLock.isValidPin("12a4"));
        assertFalse(TvLock.isValidPin("12 4"));
    }

    @Test public void weakPinDetectionCatchesRepeatsAndRuns() {
        assertTrue(TvLock.isWeakPin("0000"));
        assertTrue(TvLock.isWeakPin("7777"));
        assertTrue(TvLock.isWeakPin("1234"));
        assertTrue(TvLock.isWeakPin("4321"));
        assertTrue(TvLock.isWeakPin("8901"));
        assertTrue(TvLock.isWeakPin("1098"));
        assertFalse(TvLock.isWeakPin("4829"));
        assertFalse(TvLock.isWeakPin("7390"));
        assertFalse(TvLock.isWeakPin("5058"));
    }

    @Test public void randomPinGeneratorProducesValidNonWeakPins() {
        Random rng = new Random(20261210L);
        for (int i = 0; i < 200; i++) {
            String pin = TvLock.generateRandomPin(rng);
            assertTrue(TvLock.isValidPin(pin));
            assertFalse("weak pin generated: " + pin, TvLock.isWeakPin(pin));
        }
    }

    @Test public void saltedHashVerifiesMatchingPinAndRejectsOthers() {
        String salt1 = "0123456789abcdef0123456789abcdef";
        String salt2 = "fedcba9876543210fedcba9876543210";
        String hash1 = TvLock.hashPin(salt1, "4829");
        String hash2 = TvLock.hashPin(salt2, "4829");
        assertEquals(64, hash1.length());
        assertNotEquals(hash1, hash2);
        assertTrue(TvLock.verifyHash(salt1, hash1, "4829"));
        assertFalse(TvLock.verifyHash(salt1, hash1, "4828"));
        assertFalse(TvLock.verifyHash(salt2, hash1, "4829"));
        assertFalse(TvLock.verifyHash("", hash1, "4829"));
        assertFalse(TvLock.verifyHash(salt1, "", "4829"));
        assertFalse(TvLock.verifyHash(salt1, hash1, "abc"));
    }

    @Test public void constantTimeEqualsMatchesIdenticalStringsOnly() {
        assertTrue(TvLock.constantTimeEquals("abc", "abc"));
        assertFalse(TvLock.constantTimeEquals("abc", "abd"));
        assertFalse(TvLock.constantTimeEquals("abc", "ab"));
        assertFalse(TvLock.constantTimeEquals(null, "abc"));
        assertFalse(TvLock.constantTimeEquals("abc", null));
    }

    @Test public void progressiveCooldownEscalatesAndCaps() {
        assertEquals(0L, TvLock.cooldownDurationMs(0));
        assertEquals(0L, TvLock.cooldownDurationMs(4));
        assertEquals(30_000L, TvLock.cooldownDurationMs(5));
        assertEquals(30_000L, TvLock.cooldownDurationMs(9));
        assertEquals(60_000L, TvLock.cooldownDurationMs(10));
        assertEquals(120_000L, TvLock.cooldownDurationMs(15));
        assertEquals(240_000L, TvLock.cooldownDurationMs(20));
        assertEquals(TvLock.MAX_COOLDOWN_MS, TvLock.cooldownDurationMs(25));
        assertEquals(TvLock.MAX_COOLDOWN_MS, TvLock.cooldownDurationMs(100));
    }

    @Test public void remainingCooldownUsesMonotonicInSameBootAndWallAcrossReboot() {
        // Same boot: monotonic elapsedRealtime wins even if wall clock changed.
        assertEquals(15_000L, TvLock.remainingCooldownMs(7, 7, 115_000L, 100_000L, 0L, 500_000L));
        assertEquals(0L, TvLock.remainingCooldownMs(7, 7, 90_000L, 100_000L, 999_999L, 500_000L));
        // Across reboot: boot count changed, so wall clock preserves remaining lockout, clamped to MAX.
        assertEquals(20_000L, TvLock.remainingCooldownMs(7, 8, 999_999L, 5_000L, 520_000L, 500_000L));
        assertEquals(TvLock.MAX_COOLDOWN_MS,
                TvLock.remainingCooldownMs(7, 8, 999_999L, 5_000L, 2_000_000L, 500_000L));
        assertEquals(0L, TvLock.remainingCooldownMs(7, 8, 999_999L, 5_000L, 400_000L, 500_000L));
    }

    @Test public void lockOnBootFiresOncePerNewBootWhenEnabled() {
        assertTrue(TvLock.shouldLockForBoot(true, true, 12, 11));
        assertTrue(TvLock.shouldLockForBoot(true, true, 1, -1));
        assertFalse(TvLock.shouldLockForBoot(true, true, 12, 12));
        assertFalse(TvLock.shouldLockForBoot(false, true, 12, 11));
        assertFalse(TvLock.shouldLockForBoot(true, false, 12, 11));
        assertFalse(TvLock.shouldLockForBoot(true, true, -1, -1));
    }

    @Test public void windowBlockingCoversAllForeignAppsWhileAllowingVolumeAndPower() {
        String own = "com.nosabecom.auroratv";
        // Own app and benign overlays are allowed.
        assertFalse(TvLock.shouldBlockWindow(own, own, "com.gathin.tvhome.PinLockActivity"));
        assertFalse(TvLock.shouldBlockWindow(own, null, null));
        assertFalse(TvLock.shouldBlockWindow(own, "", ""));
        assertFalse(TvLock.shouldBlockWindow(own, "android", "android.widget.Toast$TN"));
        assertFalse(TvLock.shouldBlockWindow(own, "com.android.systemui", "com.android.systemui.volume.VolumeDialogImpl"));
        assertFalse(TvLock.shouldBlockWindow(own, "android", "com.android.server.policy.GlobalActionsDialog"));
        assertFalse(TvLock.shouldBlockWindow(own, "com.android.systemui", "com.android.systemui.globalactions.GlobalActionsDialogLite"));

        // Foreign apps, launchers, settings, assistant, inputs, and recents are blocked.
        assertTrue(TvLock.shouldBlockWindow(own, "com.netflix.ninja", "com.netflix.ninja.MainActivity"));
        assertTrue(TvLock.shouldBlockWindow(own, "com.google.android.youtube.tv", "com.google.android.apps.youtube.tv.activity.ShellActivity"));
        assertTrue(TvLock.shouldBlockWindow(own, "com.google.android.apps.tv.launcherx", "com.google.android.apps.tv.launcherx.home.HomeActivity"));
        assertTrue(TvLock.shouldBlockWindow(own, "com.android.tv.settings", "com.android.tv.settings.MainSettings"));
        assertTrue(TvLock.shouldBlockWindow(own, "com.google.android.katniss", "com.google.android.katniss.search.SearchActivity"));
        assertTrue(TvLock.shouldBlockWindow(own, "com.mediatek.wwtv.tvcenter", "com.mediatek.wwtv.tvcenter.nav.TurnkeyUiMainActivity"));
        assertTrue(TvLock.shouldBlockWindow(own, "com.gathin.tvhome", "com.gathin.tvhome.MainActivity"));
        assertTrue(TvLock.shouldBlockWindow(own, "com.android.systemui", "com.android.systemui.recents.RecentsActivity"));
    }

    @Test public void dialRowsWrapAndMapDigitsCorrectly() {
        assertEquals(3, TvLock.wrapDialRow(0, -1));
        assertEquals(1, TvLock.wrapDialRow(0, 1));
        assertEquals(0, TvLock.wrapDialRow(3, 1));
        assertEquals(2, TvLock.wrapDialRow(3, -1));

        assertEquals('1', TvLock.dialDigit(0, TvLock.DIAL_COL_LEFT));
        assertEquals('2', TvLock.dialDigit(0, TvLock.DIAL_COL_CENTER));
        assertEquals('3', TvLock.dialDigit(0, TvLock.DIAL_COL_RIGHT));
        assertEquals('4', TvLock.dialDigit(1, TvLock.DIAL_COL_LEFT));
        assertEquals('5', TvLock.dialDigit(1, TvLock.DIAL_COL_CENTER));
        assertEquals('6', TvLock.dialDigit(1, TvLock.DIAL_COL_RIGHT));
        assertEquals('7', TvLock.dialDigit(2, TvLock.DIAL_COL_LEFT));
        assertEquals('8', TvLock.dialDigit(2, TvLock.DIAL_COL_CENTER));
        assertEquals('9', TvLock.dialDigit(2, TvLock.DIAL_COL_RIGHT));
        assertEquals(0, TvLock.dialDigit(3, TvLock.DIAL_COL_LEFT));
        assertEquals('0', TvLock.dialDigit(3, TvLock.DIAL_COL_CENTER));
        assertEquals(0, TvLock.dialDigit(3, TvLock.DIAL_COL_RIGHT));

        assertTrue(TvLock.isDialBackspace(3, TvLock.DIAL_COL_RIGHT));
        assertFalse(TvLock.isDialBackspace(3, TvLock.DIAL_COL_CENTER));
        assertFalse(TvLock.isDialBackspace(0, TvLock.DIAL_COL_RIGHT));
    }
}
