package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Settings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Random;

/**
 * Full-TV PIN lock state and enforcement rules.
 *
 * Stored in its own SharedPreferences file ("tv_lock") so theme pushes and Launcher settings resets
 * never clear the owner's PIN or unlock the TV. Lock writes use {@code commit()} so pulling the
 * power cord immediately after locking cannot lose the locked state.
 */
final class TvLock {
    static final int PIN_LENGTH = 4;
    static final int MAX_ATTEMPTS = 5;
    static final int DIAL_ROWS = 4;
    static final int DIAL_COL_LEFT = 0;
    static final int DIAL_COL_CENTER = 1;
    static final int DIAL_COL_RIGHT = 2;
    static final long BASE_COOLDOWN_MS = 30_000L;
    static final long MAX_COOLDOWN_MS = 300_000L;
    static final int MAX_AUTO_LOCK_MINUTES = 1440;
    static final int DEFAULT_LOCK_SCREENSAVER_MINUTES = 2;
    static final int[] AUTO_LOCK_PRESETS = {0, 15, 30, 60, 120, 180};
    static final int[] SCREENSAVER_PRESETS = {0, 1, 2, 5, 10, 15, 30};

    static final String PREFS_NAME = "tv_lock";
    private static final String KEY_SALT = "pin_salt";
    private static final String KEY_HASH = "pin_hash";
    private static final String KEY_LOCKED = "locked";
    private static final String KEY_LOCK_ON_BOOT = "lock_on_boot";
    private static final String KEY_BOOT_HANDLED = "lock_boot_handled";
    private static final String KEY_AUTO_LOCK_MINUTES = "auto_lock_minutes";
    private static final String KEY_LOCK_SCREENSAVER = "lock_screensaver";
    private static final String KEY_FAILED_ATTEMPTS = "failed_attempts";
    private static final String KEY_COOLDOWN_ELAPSED = "cooldown_until_elapsed";
    private static final String KEY_COOLDOWN_WALL = "cooldown_until_wall";
    private static final String KEY_COOLDOWN_BOOT = "cooldown_boot";

    /** Monotonic timestamp (elapsedRealtime) of the last observed user interaction or active media playback. */
    private static volatile long lastActivityElapsedMs = -1L;

    enum VerifyResult {
        OK,
        WRONG,
        COOLDOWN
    }

    private TvLock() {
    }

    // ---- pure helpers (unit-tested on the JVM) --------------------------------------------------

    static boolean isValidPin(String pin) {
        if (pin == null || pin.length() != PIN_LENGTH) return false;
        for (int i = 0; i < PIN_LENGTH; i++) {
            char c = pin.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /** Avoids trivial codes (all-same digits, simple runs like 1234/4321) when generating a random PIN. */
    static boolean isWeakPin(String pin) {
        if (!isValidPin(pin)) return true;
        boolean allSame = true;
        boolean ascending = true;
        boolean descending = true;
        for (int i = 1; i < PIN_LENGTH; i++) {
            int prev = pin.charAt(i - 1) - '0';
            int curr = pin.charAt(i) - '0';
            if (curr != prev) allSame = false;
            if (curr != (prev + 1) % 10) ascending = false;
            if (curr != (prev + 9) % 10) descending = false;
        }
        return allSame || ascending || descending;
    }

    /** Picks a random non-trivial 4-digit PIN. */
    static String generateRandomPin(Random rng) {
        for (int i = 0; i < 64; i++) {
            int value = rng.nextInt(10_000);
            String candidate = String.format(Locale.US, "%04d", value);
            if (!isWeakPin(candidate)) return candidate;
        }
        return String.format(Locale.US, "%04d", rng.nextInt(10_000));
    }

    static String hashPin(String salt, String pin) {
        if (salt == null || salt.isEmpty() || !isValidPin(pin)) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((salt + ":" + pin).getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    static boolean verifyHash(String salt, String expectedHash, String candidatePin) {
        if (salt == null || salt.isEmpty() || expectedHash == null || expectedHash.isEmpty()) return false;
        if (!isValidPin(candidatePin)) return false;
        return constantTimeEquals(expectedHash, hashPin(salt, candidatePin));
    }

    /** Progressive lockout after repeated failed attempts: 30s at 5, 60s at 10, 120s at 15, 300s at 20+. */
    static long cooldownDurationMs(int failedAttempts) {
        if (failedAttempts < MAX_ATTEMPTS) return 0L;
        int tier = (failedAttempts - MAX_ATTEMPTS) / MAX_ATTEMPTS;
        long ms = BASE_COOLDOWN_MS;
        for (int i = 0; i < tier && ms < MAX_COOLDOWN_MS; i++) {
            ms = Math.min(MAX_COOLDOWN_MS, ms * 2L);
        }
        return ms;
    }

    /**
     * Remaining cooldown in milliseconds. Uses monotonic elapsed time within the same boot, and falls
     * back to wall-clock time across reboots (clamped to MAX_COOLDOWN_MS) so rebooting cannot skip a lockout.
     */
    static long remainingCooldownMs(int cooldownBoot, int currentBoot,
                                    long untilElapsed, long nowElapsed,
                                    long untilWall, long nowWall) {
        if (cooldownBoot >= 0 && cooldownBoot == currentBoot) {
            if (untilElapsed <= nowElapsed) return 0L;
            return Math.min(MAX_COOLDOWN_MS, untilElapsed - nowElapsed);
        }
        if (untilWall <= nowWall) return 0L;
        return Math.min(MAX_COOLDOWN_MS, untilWall - nowWall);
    }

    static boolean shouldLockForBoot(boolean hasPin, boolean lockOnBoot, int boot, int handledBoot) {
        return hasPin && lockOnBoot && boot >= 0 && boot != handledBoot;
    }

    static int clampAutoLockMinutes(int minutes) {
        return Math.max(0, Math.min(MAX_AUTO_LOCK_MINUTES, minutes));
    }

    /**
     * Whether the TV has exceeded its configured inactivity auto-lock window.
     * Active media playback pauses the inactivity countdown so a movie is not interrupted mid-watch.
     */
    static boolean isInactivityExceeded(boolean hasPin, boolean alreadyLocked, int autoLockMinutes,
                                        long lastActivityElapsed, long nowElapsed, boolean mediaPlaying) {
        if (!hasPin || alreadyLocked || autoLockMinutes <= 0 || mediaPlaying) return false;
        long idleMs = nowElapsed - lastActivityElapsed;
        return idleMs >= autoLockMinutes * 60_000L;
    }

    /** True when changing auto-lock from {@code currentMinutes} to {@code targetMinutes} weakens protection. */
    static boolean isWeakeningAutoLock(int currentMinutes, int targetMinutes) {
        if (currentMinutes <= 0) return false;
        if (targetMinutes <= 0) return true;
        return targetMinutes > currentMinutes;
    }

    /**
     * Delay before showing the clock screensaver over the PIN lock screen. Uses the user's configured
     * screensaver delay when set, or {@link #DEFAULT_LOCK_SCREENSAVER_MINUTES} when Home's idle clock is off.
     */
    static long lockScreensaverDelayMs(boolean enabled, int homeIdleClockMinutes) {
        if (!enabled) return 0L;
        int minutes = homeIdleClockMinutes > 0 ? homeIdleClockMinutes : DEFAULT_LOCK_SCREENSAVER_MINUTES;
        return minutes * 60_000L;
    }

    /**
     * Whether {@code eventPackage}/{@code eventClass} belongs to the TV's system screensaver
     * (Google TV Ambient Mode / Backdrop / AOSP DreamService / Somnambulator launcher). Settings
     * screens inside those packages remain blocked while locked.
     */
    static boolean isAllowedScreensaverWindow(String eventPackage, String eventClass) {
        if (eventPackage == null || eventPackage.isEmpty()) return false;
        if ("com.android.systemui".equals(eventPackage)) {
            return "com.android.systemui.Somnambulator".equals(eventClass);
        }
        boolean dreamPkg = "com.google.android.apps.tv.dreamx".equals(eventPackage)
                || "com.google.android.backdrop".equals(eventPackage)
                || eventPackage.startsWith("com.android.dreams.");
        if (!dreamPkg) return false;
        if (eventClass != null && (eventClass.contains("Settings") || eventClass.contains("Preference"))) {
            return false;
        }
        return true;
    }

    /**
     * Whether a foreground window event from {@code eventPackage} / {@code eventClass} must be covered
     * by the lock screen while the TV is locked. Allows Aurora TV itself plus benign volume and power
     * dialogs (and, when enabled, the TV's system screensaver) while blocking every app, launcher, input
     * picker, voice assistant and settings screen.
     */
    static boolean shouldBlockWindow(String ownPackage, String eventPackage, String eventClass) {
        return shouldBlockWindow(ownPackage, eventPackage, eventClass, true);
    }

    static boolean shouldBlockWindow(String ownPackage, String eventPackage, String eventClass,
                                     boolean allowScreensaver) {
        if (eventPackage == null || eventPackage.isEmpty()) return false;
        if (eventPackage.equals(ownPackage)) return false;
        if (allowScreensaver && isAllowedScreensaverWindow(eventPackage, eventClass)) return false;
        if (eventClass != null) {
            if ("android.widget.Toast$TN".equals(eventClass)) return false;
            if ("com.android.systemui".equals(eventPackage) || "android".equals(eventPackage)) {
                if (eventClass.contains("VolumeDialog") || eventClass.contains("VolumePanel")) return false;
                if (eventClass.contains("GlobalActions") || eventClass.contains("Shutdown")) return false;
            }
        }
        return true;
    }

    static int wrapDialRow(int row, int delta) {
        int r = (row + delta) % DIAL_ROWS;
        return r < 0 ? r + DIAL_ROWS : r;
    }

    /**
     * Digit mapped to a position on the Google TV D-pad dial:
     * row 0 = 1/2/3, row 1 = 4/5/6, row 2 = 7/8/9, row 3 = _/0/_.
     * Returns {@code 0} (NUL) when that direction has no digit on the current row.
     */
    static char dialDigit(int row, int col) {
        if (row >= 0 && row <= 2 && col >= DIAL_COL_LEFT && col <= DIAL_COL_RIGHT) {
            return (char) ('1' + row * 3 + col);
        }
        if (row == 3 && col == DIAL_COL_CENTER) return '0';
        return 0;
    }

    static boolean isDialBackspace(int row, int col) {
        return row == 3 && col == DIAL_COL_RIGHT;
    }

    static String toHex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }

    // ---- Android persistence --------------------------------------------------------------------

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static int bootCount(Context ctx) {
        return Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
    }

    static boolean hasPin(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String salt = p.getString(KEY_SALT, "");
        String hash = p.getString(KEY_HASH, "");
        return salt != null && !salt.isEmpty() && hash != null && !hash.isEmpty();
    }

    static boolean isLocked(Context ctx) {
        return hasPin(ctx) && prefs(ctx).getBoolean(KEY_LOCKED, false);
    }

    static boolean isLockOnBoot(Context ctx) {
        return hasPin(ctx) && prefs(ctx).getBoolean(KEY_LOCK_ON_BOOT, false);
    }

    static void setLockOnBoot(Context ctx, boolean enabled) {
        SharedPreferences.Editor editor = prefs(ctx).edit().putBoolean(KEY_LOCK_ON_BOOT, enabled);
        if (enabled) editor.putInt(KEY_BOOT_HANDLED, bootCount(ctx));
        editor.commit();
    }

    static int autoLockMinutes(Context ctx) {
        if (!hasPin(ctx)) return 0;
        return clampAutoLockMinutes(prefs(ctx).getInt(KEY_AUTO_LOCK_MINUTES, 0));
    }

    static void setAutoLockMinutes(Context ctx, int minutes) {
        prefs(ctx).edit().putInt(KEY_AUTO_LOCK_MINUTES, clampAutoLockMinutes(minutes)).commit();
        recordActivity();
    }

    static boolean isLockScreensaverEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LOCK_SCREENSAVER, true);
    }

    static void setLockScreensaverEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_LOCK_SCREENSAVER, enabled).commit();
    }

    static long lockScreensaverDelayMs(Context ctx, int homeIdleClockMinutes) {
        return lockScreensaverDelayMs(isLockScreensaverEnabled(ctx), homeIdleClockMinutes);
    }

    static void recordActivity() {
        lastActivityElapsedMs = SystemClock.elapsedRealtime();
    }

    static long lastActivityElapsedMs() {
        long seen = lastActivityElapsedMs;
        if (seen < 0L) {
            seen = SystemClock.elapsedRealtime();
            lastActivityElapsedMs = seen;
        }
        return seen;
    }

    static boolean setPin(Context ctx, String pin) {
        if (!isValidPin(pin)) return false;
        byte[] saltBytes = new byte[16];
        new SecureRandom().nextBytes(saltBytes);
        String salt = toHex(saltBytes);
        String hash = hashPin(salt, pin);
        return prefs(ctx).edit()
                .putString(KEY_SALT, salt)
                .putString(KEY_HASH, hash)
                .putInt(KEY_FAILED_ATTEMPTS, 0)
                .remove(KEY_COOLDOWN_ELAPSED)
                .remove(KEY_COOLDOWN_WALL)
                .remove(KEY_COOLDOWN_BOOT)
                .commit();
    }

    static void clearPin(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_SALT)
                .remove(KEY_HASH)
                .putBoolean(KEY_LOCKED, false)
                .putBoolean(KEY_LOCK_ON_BOOT, false)
                .putInt(KEY_AUTO_LOCK_MINUTES, 0)
                .putInt(KEY_FAILED_ATTEMPTS, 0)
                .remove(KEY_COOLDOWN_ELAPSED)
                .remove(KEY_COOLDOWN_WALL)
                .remove(KEY_COOLDOWN_BOOT)
                .commit();
        LockBridgeReceiver.broadcastState(ctx);
    }

    static boolean lock(Context ctx) {
        return lock(ctx, true);
    }

    static boolean lock(Context ctx, boolean broadcast) {
        if (!hasPin(ctx)) return false;
        prefs(ctx).edit().putBoolean(KEY_LOCKED, true).commit();
        if (broadcast) LockBridgeReceiver.broadcastState(ctx);
        return true;
    }

    static void unlock(Context ctx) {
        unlock(ctx, true);
    }

    static void unlock(Context ctx, boolean broadcast) {
        prefs(ctx).edit()
                .putBoolean(KEY_LOCKED, false)
                .putInt(KEY_FAILED_ATTEMPTS, 0)
                .remove(KEY_COOLDOWN_ELAPSED)
                .remove(KEY_COOLDOWN_WALL)
                .remove(KEY_COOLDOWN_BOOT)
                .commit();
        recordActivity();
        if (broadcast) LockBridgeReceiver.broadcastState(ctx);
    }

    static long remainingCooldownMs(Context ctx) {
        SharedPreferences p = prefs(ctx);
        int savedBoot = p.getInt(KEY_COOLDOWN_BOOT, -1);
        long untilElapsed = p.getLong(KEY_COOLDOWN_ELAPSED, 0L);
        long untilWall = p.getLong(KEY_COOLDOWN_WALL, 0L);
        return remainingCooldownMs(savedBoot, bootCount(ctx),
                untilElapsed, SystemClock.elapsedRealtime(),
                untilWall, System.currentTimeMillis());
    }

    static VerifyResult verifyPin(Context ctx, String candidate) {
        if (remainingCooldownMs(ctx) > 0L) return VerifyResult.COOLDOWN;
        SharedPreferences p = prefs(ctx);
        String salt = p.getString(KEY_SALT, "");
        String hash = p.getString(KEY_HASH, "");
        if (verifyHash(salt, hash, candidate)) {
            p.edit()
                    .putInt(KEY_FAILED_ATTEMPTS, 0)
                    .remove(KEY_COOLDOWN_ELAPSED)
                    .remove(KEY_COOLDOWN_WALL)
                    .remove(KEY_COOLDOWN_BOOT)
                    .commit();
            return VerifyResult.OK;
        }
        int attempts = p.getInt(KEY_FAILED_ATTEMPTS, 0) + 1;
        long cooldown = cooldownDurationMs(attempts);
        SharedPreferences.Editor editor = p.edit().putInt(KEY_FAILED_ATTEMPTS, attempts);
        if (cooldown > 0L) {
            editor.putInt(KEY_COOLDOWN_BOOT, bootCount(ctx))
                    .putLong(KEY_COOLDOWN_ELAPSED, SystemClock.elapsedRealtime() + cooldown)
                    .putLong(KEY_COOLDOWN_WALL, System.currentTimeMillis() + cooldown);
        }
        editor.commit();
        return cooldown > 0L ? VerifyResult.COOLDOWN : VerifyResult.WRONG;
    }

    /** Locks the TV once per reboot when {@code lock_on_boot} is enabled. Returns true if now locked. */
    static boolean applyLockOnBoot(Context ctx) {
        SharedPreferences p = prefs(ctx);
        int boot = bootCount(ctx);
        int handled = p.getInt(KEY_BOOT_HANDLED, -1);
        if (shouldLockForBoot(hasPin(ctx), p.getBoolean(KEY_LOCK_ON_BOOT, false), boot, handled)) {
            p.edit().putInt(KEY_BOOT_HANDLED, boot).putBoolean(KEY_LOCKED, true).commit();
            LockBridgeReceiver.broadcastState(ctx);
        }
        return isLocked(ctx);
    }
}
