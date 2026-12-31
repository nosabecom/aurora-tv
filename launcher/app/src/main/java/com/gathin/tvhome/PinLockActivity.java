package com.gathin.tvhome;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.SoundEffectConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/**
 * Full-screen Google TV-style D-pad dial PIN screen designed to prevent shoulder-surfing:
 * Up/Down moves a pill highlight across the 4 rows (1-2-3, 4-5-6, 7-8-9, 0) while the center circle
 * displays all three digits of the active row. Pressing Left, OK, or Right immediately enters the
 * corresponding digit as a masked dot without highlighting which digit in the row was chosen.
 */
public final class PinLockActivity extends Activity {

    static final String EXTRA_MODE = "com.gathin.tvhome.extra.PIN_MODE";
    static final String EXTRA_AUTO_LOCKED = "com.gathin.tvhome.extra.AUTO_LOCKED";
    static final int MODE_LOCK = 0;
    static final int MODE_SETUP = 1;
    static final int MODE_SETUP_AND_LOCK = 2;
    static final int MODE_CHANGE = 3;
    static final int MODE_VERIFY = 4;

    private static final int STEP_UNLOCK = 0;
    private static final int STEP_VERIFY_CURRENT = 1;
    private static final int STEP_CREATE = 2;
    private static final int STEP_CONFIRM = 3;

    private static final int COLOR_LINE_ACTIVE = 0xFFFFFFFF;
    private static final int COLOR_LINE_FILLED = 0xCCFFFFFF;
    private static final int COLOR_LINE_EMPTY = 0x59FFFFFF;
    private static final int COLOR_LINE_ERROR = 0xFFFF6B6B;
    private static final int COLOR_MINI_ACTIVE = 0xFFFFFFFF;
    private static final int COLOR_MINI_INACTIVE = 0x99FFFFFF;

    private static final long SUBMIT_DELAY_MS = 130L;
    private static final long ERROR_RESET_MS = 650L;
    private static final long AUTO_LOCK_SCREENSAVER_GRACE_MS = 15_000L;

    private static volatile boolean foreground;
    private static WeakReference<PinLockActivity> activeLock = new WeakReference<>(null);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final StringBuilder entered = new StringBuilder(TvLock.PIN_LENGTH);
    private final View[] dots = new View[TvLock.PIN_LENGTH];
    private final View[] lines = new View[TvLock.PIN_LENGTH];
    private final ViewGroup[] miniRows = new ViewGroup[TvLock.DIAL_ROWS];

    private View pinClock;
    private View slotsRow;
    private View pinDial;
    private View miniKeypad;
    private TextView kickerView;
    private TextView titleView;
    private TextView subtitleView;
    private TextView statusView;
    private TextView hintView;
    private TextView dialLeft;
    private TextView dialCenter;
    private TextView dialRight;
    private ImageView dialRightBack;

    private int mode;
    private int step;
    private int selectedRow;
    private String pendingPin;
    private boolean animations;
    private boolean reducedMotion;
    private boolean errorShowing;
    private boolean submitting;
    private boolean cooldownActive;
    private long lockScreensaverDelayMs;
    private boolean autoLockedGrace;

    private final Runnable clearError = () -> {
        errorShowing = false;
        entered.setLength(0);
        renderSlots();
    };

    private final Runnable submitEntered = this::evaluatePin;

    private final Runnable showLockScreensaver = () -> {
        if (mode == MODE_LOCK && foreground && TvLock.isLocked(this) && !isFinishing()) {
            autoLockedGrace = false;
            startLockScreensaver();
        }
    };

    /**
     * Launches the TV's regular system screensaver (Google TV Ambient Mode via Somnambulator),
     * falling back to Aurora's built-in ClockActivity only if the firmware lacks Somnambulator.
     */
    private void startLockScreensaver() {
        Intent systemDream = new Intent(Intent.ACTION_MAIN)
                .setClassName("com.android.systemui", "com.android.systemui.Somnambulator")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(systemDream);
            return;
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
        startActivity(new Intent(this, ClockActivity.class));
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
    }

    private final Runnable cooldownTick = new Runnable() {
        @Override
        public void run() {
            long remaining = TvLock.remainingCooldownMs(PinLockActivity.this);
            if (remaining <= 0L) {
                cooldownActive = false;
                setDialEnabled(true);
                statusView.setText("");
                renderSlots();
                return;
            }
            cooldownActive = true;
            setDialEnabled(false);
            int secs = (int) Math.max(1L, (remaining + 999L) / 1000L);
            statusView.setText(getString(R.string.pin_cooldown, secs));
            handler.postDelayed(this, 500L);
        }
    };

    static Intent lockIntent(Context ctx) {
        return lockIntent(ctx, false);
    }

    static Intent lockIntent(Context ctx, boolean autoLocked) {
        return new Intent(ctx, PinLockActivity.class)
                .putExtra(EXTRA_MODE, MODE_LOCK)
                .putExtra(EXTRA_AUTO_LOCKED, autoLocked)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
    }

    static Intent intentForMode(Context ctx, int mode) {
        return new Intent(ctx, PinLockActivity.class).putExtra(EXTRA_MODE, mode);
    }

    static boolean isForeground() {
        return foreground;
    }

    /** Called by LockControlReceiver if ADB unlocks or clears the PIN while the lock screen is showing. */
    static void dismissIfUnlocked() {
        ClockActivity.dismissIfRunning();
        PinLockActivity current = activeLock.get();
        if (current != null && !current.isFinishing()) {
            current.runOnUiThread(() -> {
                if (current.mode == MODE_LOCK && !TvLock.isLocked(current)) {
                    current.finish();
                }
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pin_lock);
        Config cfg = Config.load(this);
        animations = cfg.animations;
        reducedMotion = cfg.reducedMotion;

        pinClock = findViewById(R.id.pinClock);
        kickerView = findViewById(R.id.pinKicker);
        titleView = findViewById(R.id.pinTitle);
        subtitleView = findViewById(R.id.pinSubtitle);
        statusView = findViewById(R.id.pinStatus);
        hintView = findViewById(R.id.pinHint);
        slotsRow = findViewById(R.id.pinSlotsRow);
        pinDial = findViewById(R.id.pinDial);
        miniKeypad = findViewById(R.id.pinMiniKeypad);
        dialLeft = findViewById(R.id.dialLeft);
        dialCenter = findViewById(R.id.dialCenter);
        dialRight = findViewById(R.id.dialRight);
        dialRightBack = findViewById(R.id.dialRightBack);

        dots[0] = findViewById(R.id.pinDot0);
        dots[1] = findViewById(R.id.pinDot1);
        dots[2] = findViewById(R.id.pinDot2);
        dots[3] = findViewById(R.id.pinDot3);
        lines[0] = findViewById(R.id.pinLine0);
        lines[1] = findViewById(R.id.pinLine1);
        lines[2] = findViewById(R.id.pinLine2);
        lines[3] = findViewById(R.id.pinLine3);

        miniRows[0] = findViewById(R.id.miniRow0);
        miniRows[1] = findViewById(R.id.miniRow1);
        miniRows[2] = findViewById(R.id.miniRow2);
        miniRows[3] = findViewById(R.id.miniRow3);

        applyMode(getIntent());
        pinDial.requestFocus();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyMode(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mode == MODE_LOCK) {
            if (!TvLock.isLocked(this)) {
                finish();
                return;
            }
            foreground = true;
            activeLock = new WeakReference<>(this);
            LockBridgeReceiver.broadcastState(this);
        } else if (TvLock.isLocked(this)) {
            applyMode(lockIntent(this));
            foreground = true;
            activeLock = new WeakReference<>(this);
            LockBridgeReceiver.broadcastState(this);
        }
        lockScreensaverDelayMs = TvLock.lockScreensaverDelayMs(this, Config.load(this).homeIdleClockMinutes);
        syncCooldown();
        scheduleLockScreensaver();
    }

    @Override
    protected void onPause() {
        super.onPause();
        clearForeground();
        handler.removeCallbacks(cooldownTick);
        handler.removeCallbacks(showLockScreensaver);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        clearForeground();   // before activeLock is cleared: it checks who owns the flag
        if (activeLock.get() == this) activeLock = new WeakReference<>(null);
        super.onDestroy();
    }

    /** Only the lock screen that set the flag clears it: an older instance can be destroyed after a newer one resumed. */
    private void clearForeground() {
        if (mode == MODE_LOCK && activeLock.get() == this) foreground = false;
    }

    private void applyMode(Intent intent) {
        handler.removeCallbacks(clearError);
        handler.removeCallbacks(submitEntered);
        handler.removeCallbacks(cooldownTick);
        handler.removeCallbacks(showLockScreensaver);
        entered.setLength(0);
        pendingPin = null;
        selectedRow = 0;
        errorShowing = false;
        submitting = false;
        autoLockedGrace = intent != null && intent.getBooleanExtra(EXTRA_AUTO_LOCKED, false);

        mode = intent != null ? intent.getIntExtra(EXTRA_MODE, MODE_LOCK) : MODE_LOCK;
        if (mode == MODE_LOCK && !TvLock.isLocked(this)) {
            finish();
            return;
        }
        if (mode == MODE_LOCK) {
            step = STEP_UNLOCK;
        } else if (mode == MODE_SETUP || mode == MODE_SETUP_AND_LOCK) {
            step = STEP_CREATE;
        } else if (mode == MODE_CHANGE) {
            step = TvLock.hasPin(this) ? STEP_VERIFY_CURRENT : STEP_CREATE;
        } else {
            step = STEP_VERIFY_CURRENT;
        }
        pinClock.setVisibility(mode == MODE_LOCK ? View.VISIBLE : View.GONE);
        hintView.setText(mode == MODE_LOCK ? R.string.pin_hint_locked : R.string.pin_hint_cancel);
        statusView.setText("");
        updatePromptText();
        renderDial();
        renderSlots();
        syncCooldown();
    }

    private void updatePromptText() {
        switch (step) {
            case STEP_UNLOCK:
                kickerView.setText(R.string.pin_kicker_enter);
                titleView.setText(R.string.pin_locked_title);
                subtitleView.setText(R.string.pin_locked_subtitle);
                break;
            case STEP_VERIFY_CURRENT:
                kickerView.setText(R.string.pin_kicker_enter);
                titleView.setText(R.string.pin_verify_title);
                subtitleView.setText(R.string.pin_verify_subtitle);
                break;
            case STEP_CREATE:
                kickerView.setText(R.string.pin_kicker_create);
                titleView.setText(mode == MODE_CHANGE ? R.string.pin_new_title : R.string.pin_create_title);
                subtitleView.setText(mode == MODE_CHANGE ? R.string.pin_new_subtitle : R.string.pin_create_subtitle);
                break;
            case STEP_CONFIRM:
                kickerView.setText(R.string.pin_kicker_confirm);
                titleView.setText(R.string.pin_confirm_title);
                subtitleView.setText(R.string.pin_confirm_subtitle);
                break;
            default:
                break;
        }
    }

    private void shiftRow(int delta) {
        if (cooldownActive || submitting) return;
        selectedRow = TvLock.wrapDialRow(selectedRow, delta);
        pinDial.playSoundEffect(SoundEffectConstants.CLICK);
        renderDial();
    }

    private void selectColumn(int col) {
        if (cooldownActive || submitting) return;
        if (TvLock.isDialBackspace(selectedRow, col)) {
            if (entered.length() > 0) {
                pulseDial();
                deleteLastDigit();
            }
            return;
        }
        char digit = TvLock.dialDigit(selectedRow, col);
        if (digit == 0) return;
        pulseDial();
        appendDigit(digit);
    }

    /** Subtle whole-disc pulse: gives tactile feedback without revealing which of Left/OK/Right was pressed. */
    private void pulseDial() {
        pinDial.playSoundEffect(SoundEffectConstants.CLICK);
        if (!animations || reducedMotion) return;
        pinDial.animate().cancel();
        pinDial.animate().scaleX(0.97f).scaleY(0.97f).setDuration(60L)
                .withEndAction(() -> pinDial.animate().scaleX(1f).scaleY(1f).setDuration(80L).start())
                .start();
    }

    private void renderDial() {
        char left = TvLock.dialDigit(selectedRow, TvLock.DIAL_COL_LEFT);
        char center = TvLock.dialDigit(selectedRow, TvLock.DIAL_COL_CENTER);
        char right = TvLock.dialDigit(selectedRow, TvLock.DIAL_COL_RIGHT);

        dialLeft.setText(left == 0 ? "" : String.valueOf(left));
        dialCenter.setText(center == 0 ? "" : String.valueOf(center));
        if (TvLock.isDialBackspace(selectedRow, TvLock.DIAL_COL_RIGHT)) {
            dialRight.setVisibility(View.GONE);
            dialRightBack.setVisibility(View.VISIBLE);
        } else {
            dialRight.setVisibility(View.VISIBLE);
            dialRight.setText(right == 0 ? "" : String.valueOf(right));
            dialRightBack.setVisibility(View.GONE);
        }

        for (int r = 0; r < TvLock.DIAL_ROWS; r++) {
            boolean active = r == selectedRow;
            ViewGroup row = miniRows[r];
            row.setBackgroundResource(active ? R.drawable.pin_row_pill : 0);
            int color = active ? COLOR_MINI_ACTIVE : COLOR_MINI_INACTIVE;
            for (int c = 0; c < row.getChildCount(); c++) {
                View child = row.getChildAt(c);
                if (child instanceof TextView) ((TextView) child).setTextColor(color);
            }
        }
    }

    private void appendDigit(char digit) {
        if (cooldownActive || submitting) return;
        if (errorShowing) {
            handler.removeCallbacks(clearError);
            errorShowing = false;
            entered.setLength(0);
        }
        if (entered.length() >= TvLock.PIN_LENGTH) return;
        entered.append(digit);
        statusView.setText("");
        renderSlots();
        if (entered.length() == TvLock.PIN_LENGTH) {
            submitting = true;
            handler.removeCallbacks(submitEntered);
            handler.postDelayed(submitEntered, SUBMIT_DELAY_MS);
        }
    }

    private void deleteLastDigit() {
        if (cooldownActive || submitting) return;
        if (errorShowing) {
            handler.removeCallbacks(clearError);
            errorShowing = false;
            entered.setLength(0);
            statusView.setText("");
            renderSlots();
            return;
        }
        if (entered.length() == 0) return;
        entered.deleteCharAt(entered.length() - 1);
        statusView.setText("");
        renderSlots();
    }

    private void evaluatePin() {
        submitting = false;
        String code = entered.toString();
        if (!TvLock.isValidPin(code)) {
            entered.setLength(0);
            renderSlots();
            return;
        }
        if (step == STEP_UNLOCK) {
            TvLock.VerifyResult result = TvLock.verifyPin(this, code);
            if (result == TvLock.VerifyResult.OK) {
                TvLock.unlock(this);
                foreground = false;
                handler.removeCallbacks(showLockScreensaver);
                Intent home = new Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME)
                        .setPackage(getPackageName())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                startActivity(home);
                setResult(RESULT_OK);
                finish();
                overridePendingTransition(0, 0);
            } else if (result == TvLock.VerifyResult.COOLDOWN) {
                showError(null);
                syncCooldown();
            } else {
                showError(getString(R.string.pin_wrong));
            }
            return;
        }
        if (step == STEP_VERIFY_CURRENT) {
            TvLock.VerifyResult result = TvLock.verifyPin(this, code);
            if (result == TvLock.VerifyResult.OK) {
                if (mode == MODE_VERIFY) {
                    setResult(RESULT_OK);
                    finish();
                } else {
                    step = STEP_CREATE;
                    entered.setLength(0);
                    selectedRow = 0;
                    statusView.setText("");
                    updatePromptText();
                    renderDial();
                    renderSlots();
                }
            } else if (result == TvLock.VerifyResult.COOLDOWN) {
                showError(null);
                syncCooldown();
            } else {
                showError(getString(R.string.pin_wrong));
            }
            return;
        }
        if (step == STEP_CREATE) {
            pendingPin = code;
            step = STEP_CONFIRM;
            entered.setLength(0);
            selectedRow = 0;
            statusView.setText("");
            updatePromptText();
            renderDial();
            renderSlots();
            return;
        }
        if (step == STEP_CONFIRM) {
            if (!code.equals(pendingPin)) {
                pendingPin = null;
                step = STEP_CREATE;
                selectedRow = 0;
                updatePromptText();
                renderDial();
                showError(getString(R.string.pin_mismatch));
                return;
            }
            TvLock.setPin(this, code);
            Toast.makeText(this, R.string.tv_lock_pin_saved, Toast.LENGTH_SHORT).show();
            if (mode == MODE_SETUP_AND_LOCK) {
                TvLock.lock(this);
                applyMode(lockIntent(this));
                foreground = true;
                activeLock = new WeakReference<>(this);
                return;
            }
            setResult(RESULT_OK);
            finish();
        }
    }

    private void showError(String message) {
        handler.removeCallbacks(clearError);
        errorShowing = true;
        if (message != null) statusView.setText(message);
        renderSlots();
        if (animations && !reducedMotion) {
            float d = getResources().getDisplayMetrics().density;
            ObjectAnimator.ofFloat(slotsRow, View.TRANSLATION_X,
                    0f, -12f * d, 12f * d, -9f * d, 9f * d, -4f * d, 0f)
                    .setDuration(360L)
                    .start();
        }
        handler.postDelayed(clearError, ERROR_RESET_MS);
    }

    private void renderSlots() {
        int len = entered.length();
        for (int i = 0; i < TvLock.PIN_LENGTH; i++) {
            boolean filled = i < len;
            dots[i].setVisibility(filled ? View.VISIBLE : View.INVISIBLE);
            if (errorShowing) {
                lines[i].setBackgroundColor(COLOR_LINE_ERROR);
            } else if (filled) {
                lines[i].setBackgroundColor(COLOR_LINE_FILLED);
            } else if (i == len && !cooldownActive) {
                lines[i].setBackgroundColor(COLOR_LINE_ACTIVE);
            } else {
                lines[i].setBackgroundColor(COLOR_LINE_EMPTY);
            }
        }
    }

    private void syncCooldown() {
        handler.removeCallbacks(cooldownTick);
        boolean checkCooldown = step == STEP_UNLOCK || step == STEP_VERIFY_CURRENT;
        if (checkCooldown && TvLock.remainingCooldownMs(this) > 0L) {
            cooldownTick.run();
        } else {
            cooldownActive = false;
            setDialEnabled(true);
        }
    }

    private void scheduleLockScreensaver() {
        handler.removeCallbacks(showLockScreensaver);
        if (mode != MODE_LOCK || !foreground || lockScreensaverDelayMs <= 0L) return;
        long delay = autoLockedGrace
                ? Math.min(lockScreensaverDelayMs, AUTO_LOCK_SCREENSAVER_GRACE_MS)
                : lockScreensaverDelayMs;
        handler.postDelayed(showLockScreensaver, delay);
    }

    private void setDialEnabled(boolean enabled) {
        float alpha = enabled ? 1f : 0.35f;
        pinDial.setAlpha(alpha);
        miniKeypad.setAlpha(alpha);
    }

    private int digitFromKeyCode(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return keyCode - KeyEvent.KEYCODE_0;
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            return keyCode - KeyEvent.KEYCODE_NUMPAD_0;
        }
        return -1;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        // Always let volume and power keys reach the TV normally.
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE || code == KeyEvent.KEYCODE_POWER
                || code == KeyEvent.KEYCODE_SLEEP || code == KeyEvent.KEYCODE_WAKEUP) {
            return super.dispatchKeyEvent(event);
        }
        if (mode == MODE_LOCK) {
            autoLockedGrace = false;
            scheduleLockScreensaver();
        }

        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean firstDown = down && event.getRepeatCount() == 0;

        // Google TV D-pad dial navigation: Up/Down moves row, Left/OK/Right enters without spotlighting the digit.
        if (code == KeyEvent.KEYCODE_DPAD_UP) {
            if (down) shiftRow(-1);
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (down) shiftRow(1);
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (firstDown) selectColumn(TvLock.DIAL_COL_LEFT);
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (firstDown) selectColumn(TvLock.DIAL_COL_CENTER);
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (firstDown) selectColumn(TvLock.DIAL_COL_RIGHT);
            return true;
        }

        // Physical number keys and backspace on remotes that have them.
        int digit = digitFromKeyCode(code);
        if (digit >= 0) {
            if (firstDown) {
                pulseDial();
                appendDigit((char) ('0' + digit));
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_DEL) {
            if (firstDown) {
                pulseDial();
                deleteLastDigit();
            }
            return true;
        }

        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (firstDown) {
                if (entered.length() > 0) {
                    pulseDial();
                    deleteLastDigit();
                } else if (mode != MODE_LOCK) {
                    onBackPressed();
                }
            }
            return true;
        }

        if (mode == MODE_LOCK) {
            // Swallow shortcut/escape keys while locked so the lock screen cannot be bypassed.
            if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SEARCH
                    || code == KeyEvent.KEYCODE_ASSIST || code == KeyEvent.KEYCODE_VOICE_ASSIST
                    || code == KeyEvent.KEYCODE_SETTINGS || code == KeyEvent.KEYCODE_TV
                    || code == KeyEvent.KEYCODE_TV_INPUT || code == KeyEvent.KEYCODE_GUIDE
                    || code == KeyEvent.KEYCODE_APP_SWITCH || code == KeyEvent.KEYCODE_ALL_APPS) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (mode == MODE_LOCK) {
            if (entered.length() > 0) deleteLastDigit();
            return;
        }
        if (step == STEP_CONFIRM) {
            pendingPin = null;
            step = STEP_CREATE;
            entered.setLength(0);
            selectedRow = 0;
            statusView.setText("");
            updatePromptText();
            renderDial();
            renderSlots();
            return;
        }
        setResult(RESULT_CANCELED);
        finish();
    }
}
