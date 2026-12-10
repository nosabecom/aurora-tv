package com.gathin.tvhome;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.SoundEffectConstants;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/**
 * Full-screen Google TV-style PIN keypad used both to lock the TV completely and to set, change, or
 * verify the 4-digit PIN. Supports D-pad navigation across a 3x4 circular keypad as well as physical
 * number keys on remotes that carry them.
 */
public final class PinLockActivity extends Activity {

    static final String EXTRA_MODE = "com.gathin.tvhome.extra.PIN_MODE";
    static final int MODE_LOCK = 0;
    static final int MODE_SETUP = 1;
    static final int MODE_SETUP_AND_LOCK = 2;
    static final int MODE_CHANGE = 3;
    static final int MODE_VERIFY = 4;

    private static final int STEP_UNLOCK = 0;
    private static final int STEP_VERIFY_CURRENT = 1;
    private static final int STEP_CREATE = 2;
    private static final int STEP_CONFIRM = 3;

    private static final String BULLET = "\u2022";
    private static final long SUBMIT_DELAY_MS = 130L;
    private static final long MASK_DELAY_MS = 220L;
    private static final long ERROR_RESET_MS = 650L;

    private static volatile boolean foreground;
    private static WeakReference<PinLockActivity> activeLock = new WeakReference<>(null);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final StringBuilder entered = new StringBuilder(TvLock.PIN_LENGTH);
    private final TextView[] slots = new TextView[TvLock.PIN_LENGTH];
    private final View[] digitKeys = new View[10];
    private View keyClear;
    private View keyBack;
    private View slotsRow;
    private View pinClock;
    private TextView titleView;
    private TextView subtitleView;
    private TextView statusView;
    private TextView hintView;

    private int mode;
    private int step;
    private String pendingPin;
    private boolean animations;
    private boolean reducedMotion;
    private boolean errorShowing;
    private boolean submitting;
    private boolean cooldownActive;
    private int revealIndex = -1;

    private final Runnable maskReveal = () -> {
        revealIndex = -1;
        renderSlots();
    };

    private final Runnable clearError = () -> {
        errorShowing = false;
        entered.setLength(0);
        revealIndex = -1;
        renderSlots();
    };

    private final Runnable submitEntered = this::evaluatePin;

    private final Runnable cooldownTick = new Runnable() {
        @Override
        public void run() {
            long remaining = TvLock.remainingCooldownMs(PinLockActivity.this);
            if (remaining <= 0L) {
                cooldownActive = false;
                setKeypadEnabled(true);
                statusView.setText("");
                renderSlots();
                return;
            }
            cooldownActive = true;
            setKeypadEnabled(false);
            int secs = (int) Math.max(1L, (remaining + 999L) / 1000L);
            statusView.setText(getString(R.string.pin_cooldown, secs));
            handler.postDelayed(this, 500L);
        }
    };

    static Intent lockIntent(Context ctx) {
        return new Intent(ctx, PinLockActivity.class)
                .putExtra(EXTRA_MODE, MODE_LOCK)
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
        titleView = findViewById(R.id.pinTitle);
        subtitleView = findViewById(R.id.pinSubtitle);
        statusView = findViewById(R.id.pinStatus);
        hintView = findViewById(R.id.pinHint);
        slotsRow = findViewById(R.id.pinSlotsRow);
        slots[0] = findViewById(R.id.pinSlot0);
        slots[1] = findViewById(R.id.pinSlot1);
        slots[2] = findViewById(R.id.pinSlot2);
        slots[3] = findViewById(R.id.pinSlot3);

        int[] keyIds = {
                R.id.key0, R.id.key1, R.id.key2, R.id.key3, R.id.key4,
                R.id.key5, R.id.key6, R.id.key7, R.id.key8, R.id.key9
        };
        for (int i = 0; i < keyIds.length; i++) {
            final char digit = (char) ('0' + i);
            View key = findViewById(keyIds[i]);
            digitKeys[i] = key;
            key.setOnClickListener(v -> appendDigit(digit));
            attachFocusMotion(key);
        }
        keyClear = findViewById(R.id.keyClear);
        keyClear.setOnClickListener(v -> clearDigits());
        attachFocusMotion(keyClear);

        keyBack = findViewById(R.id.keyBack);
        keyBack.setOnClickListener(v -> deleteLastDigit());
        attachFocusMotion(keyBack);

        applyMode(getIntent());
        digitKeys[1].requestFocus();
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
        } else if (TvLock.isLocked(this)) {
            applyMode(lockIntent(this));
            foreground = true;
            activeLock = new WeakReference<>(this);
        }
        syncCooldown();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (mode == MODE_LOCK) foreground = false;
        handler.removeCallbacks(cooldownTick);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (activeLock.get() == this) activeLock = new WeakReference<>(null);
        if (mode == MODE_LOCK) foreground = false;
        super.onDestroy();
    }

    private void applyMode(Intent intent) {
        handler.removeCallbacks(maskReveal);
        handler.removeCallbacks(clearError);
        handler.removeCallbacks(submitEntered);
        handler.removeCallbacks(cooldownTick);
        entered.setLength(0);
        pendingPin = null;
        errorShowing = false;
        submitting = false;
        revealIndex = -1;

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
        renderSlots();
        syncCooldown();
    }

    private void updatePromptText() {
        switch (step) {
            case STEP_UNLOCK:
                titleView.setText(R.string.pin_locked_title);
                subtitleView.setText(R.string.pin_locked_subtitle);
                break;
            case STEP_VERIFY_CURRENT:
                titleView.setText(R.string.pin_verify_title);
                subtitleView.setText(R.string.pin_verify_subtitle);
                break;
            case STEP_CREATE:
                titleView.setText(mode == MODE_CHANGE ? R.string.pin_new_title : R.string.pin_create_title);
                subtitleView.setText(mode == MODE_CHANGE ? R.string.pin_new_subtitle : R.string.pin_create_subtitle);
                break;
            case STEP_CONFIRM:
                titleView.setText(R.string.pin_confirm_title);
                subtitleView.setText(R.string.pin_confirm_subtitle);
                break;
            default:
                break;
        }
    }

    private void attachFocusMotion(View key) {
        key.setOnFocusChangeListener((v, hasFocus) -> {
            if (!animations) return;
            float scale = hasFocus ? 1.09f : 1f;
            long duration = reducedMotion ? Motion.REDUCED_MS : 130L;
            v.animate().scaleX(scale).scaleY(scale).setDuration(duration)
                    .setInterpolator(new DecelerateInterpolator(1.6f)).start();
        });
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
        revealIndex = entered.length() - 1;
        statusView.setText("");
        renderSlots();
        handler.removeCallbacks(maskReveal);
        handler.postDelayed(maskReveal, MASK_DELAY_MS);
        if (entered.length() == TvLock.PIN_LENGTH) {
            submitting = true;
            handler.removeCallbacks(submitEntered);
            handler.postDelayed(submitEntered, SUBMIT_DELAY_MS);
        }
    }

    private void deleteLastDigit() {
        if (cooldownActive || submitting) return;
        if (errorShowing) {
            clearDigits();
            return;
        }
        if (entered.length() == 0) return;
        handler.removeCallbacks(maskReveal);
        entered.deleteCharAt(entered.length() - 1);
        revealIndex = -1;
        statusView.setText("");
        renderSlots();
    }

    private void clearDigits() {
        if (cooldownActive || submitting) return;
        handler.removeCallbacks(maskReveal);
        handler.removeCallbacks(clearError);
        errorShowing = false;
        entered.setLength(0);
        revealIndex = -1;
        statusView.setText("");
        renderSlots();
    }

    private void evaluatePin() {
        submitting = false;
        String code = entered.toString();
        if (!TvLock.isValidPin(code)) {
            clearDigits();
            return;
        }
        if (step == STEP_UNLOCK) {
            TvLock.VerifyResult result = TvLock.verifyPin(this, code);
            if (result == TvLock.VerifyResult.OK) {
                TvLock.unlock(this);
                foreground = false;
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
                    revealIndex = -1;
                    statusView.setText("");
                    updatePromptText();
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
            revealIndex = -1;
            statusView.setText("");
            updatePromptText();
            renderSlots();
            return;
        }
        if (step == STEP_CONFIRM) {
            if (!code.equals(pendingPin)) {
                pendingPin = null;
                step = STEP_CREATE;
                updatePromptText();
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
                digitKeys[1].requestFocus();
                return;
            }
            setResult(RESULT_OK);
            finish();
        }
    }

    private void showError(String message) {
        handler.removeCallbacks(maskReveal);
        handler.removeCallbacks(clearError);
        errorShowing = true;
        revealIndex = -1;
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
            TextView slot = slots[i];
            if (errorShowing) {
                slot.setBackgroundResource(R.drawable.pin_slot_error);
                slot.setText(i < len ? BULLET : "");
            } else if (i < len) {
                slot.setBackgroundResource(R.drawable.pin_slot_filled);
                slot.setText(i == revealIndex ? String.valueOf(entered.charAt(i)) : BULLET);
            } else if (i == len && !cooldownActive) {
                slot.setBackgroundResource(R.drawable.pin_slot_active);
                slot.setText("");
            } else {
                slot.setBackgroundResource(R.drawable.pin_slot_empty);
                slot.setText("");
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
            setKeypadEnabled(true);
        }
    }

    private void setKeypadEnabled(boolean enabled) {
        float alpha = enabled ? 1f : 0.35f;
        for (View key : digitKeys) {
            key.setAlpha(alpha);
        }
        keyClear.setAlpha(alpha);
        keyBack.setAlpha(alpha);
    }

    private void pulseKey(View key) {
        key.playSoundEffect(SoundEffectConstants.CLICK);
        if (!animations || reducedMotion) return;
        key.animate().scaleX(1.14f).scaleY(1.14f).setDuration(80L)
                .withEndAction(() -> key.animate()
                        .scaleX(key.hasFocus() ? 1.09f : 1f)
                        .scaleY(key.hasFocus() ? 1.09f : 1f)
                        .setDuration(100L).start())
                .start();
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

        // Physical number keys and backspace on remotes that have them.
        int digit = digitFromKeyCode(code);
        if (digit >= 0) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                pulseKey(digitKeys[digit]);
                appendDigit((char) ('0' + digit));
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_DEL) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                pulseKey(keyBack);
                deleteLastDigit();
            }
            return true;
        }

        if (mode == MODE_LOCK) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled() && entered.length() > 0) {
                    pulseKey(keyBack);
                    deleteLastDigit();
                }
                return true;
            }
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
            revealIndex = -1;
            statusView.setText("");
            updatePromptText();
            renderSlots();
            return;
        }
        setResult(RESULT_CANCELED);
        finish();
    }
}
