package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserManager;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Sends the remote's Home button to this launcher on remotes that emit KEYCODE_ALL_APPS for Home
 * (Xiaomi sticks and boxes). Android TV 9 routes that key only to the system-image launcher, so once
 * the stock launcher is disabled the button does nothing. Every other key passes through untouched.
 *
 * With stock_home_redirect set, it also sends the stock launcher's home screen back here, for firmware that turns
 * that launcher on again after it was disabled (XGIMI's xrmservice does, on its own remote keys), or that cannot be
 * disabled at all, and a short press of Home opens this launcher even when the stock home is already on screen.
 *
 * Enable over adb:
 *   settings put secure enabled_accessibility_services com.gathin.tvhome/.HomeKeyService
 *   settings put secure accessibility_enabled 1
 */
public class HomeKeyService extends AccessibilityService {

    private static final long STOCK_VISIT_GRACE_MS = 1_500L;
    private static volatile HomeKeyService activeInstance;
    private static volatile boolean stockHomeVisitAllowed;
    private static volatile long stockHomeVisitStartedMs;

    /** Launches the lock screen from the bound AccessibilityService so remote LOCK bypasses BAL limits. */
    static boolean requestLockScreenFromBridge() {
        HomeKeyService service = activeInstance;
        if (service == null) return false;
        service.handler.post(() -> service.openLockScreen(false));
        return true;
    }

    /** Brings Aurora Home to front from the bound AccessibilityService so remote UNLOCK dismisses dreams/apps. */
    static boolean requestHomeFromBridge() {
        HomeKeyService service = activeInstance;
        if (service == null) return false;
        service.handler.post(service::openHome);
        return true;
    }

    /** Allows a user-initiated visit to the stock home launcher until leaving for another app, returning Home, sleeping, or locking. */
    static void allowStockHomeVisit() {
        stockHomeVisitStartedMs = SystemClock.uptimeMillis();
        stockHomeVisitAllowed = true;
    }

    static void endStockHomeVisit() {
        stockHomeVisitAllowed = false;
    }

    static boolean shouldEndStockHomeVisit(boolean visitAllowed, long startedUptimeMs, long nowUptimeMs,
                                           String ownPackage, String stockPkg, String eventPkg, String eventCls) {
        if (!visitAllowed) return false;
        if (isPassiveWindowEvent(ownPackage, eventPkg, eventCls)) return false;
        if (stockPkg != null && stockPkg.equals(eventPkg)) return false;
        if (eventPkg != null && eventPkg.equals(ownPackage) && nowUptimeMs - startedUptimeMs < STOCK_VISIT_GRACE_MS) {
            return false;
        }
        return true;
    }

    /** restore_key_services was on when the config was read: this helper is noted for ServiceRepair. */
    private boolean repairRecord;
    /** Remote buttons that should open Settings (config.xml, settings_key_scancodes and settings_key_keycodes). */
    private int[] settingsScancodes = new int[0];
    private int[] settingsKeycodes = new int[0];
    private boolean settingsPanel;
    /** consume_volume_keys: Volume Up/Down go to VolumeKeys instead of on to the firmware. */
    private boolean consumeVolumeKeys;
    /** app_keys, the same maps InputKeyService reads, for setups that run only this service. */
    private Map<Integer, String> appKeys = Collections.emptyMap();
    private Map<Integer, String> appScancodes = Collections.emptyMap();
    private Map<Integer, String> holdAppKeys = Collections.emptyMap();
    private Map<Integer, String> holdAppScancodes = Collections.emptyMap();

    /** Waits for the user to unlock when Android binds this service at boot; null once the config is read. */
    private BroadcastReceiver unlockReceiver;
    /** Watches screen wake and dream exit so inactivity auto-lock and stock-home redirect fire immediately. */
    private BroadcastReceiver screenReceiver;
    /** Package name of the stock launcher configured in stock_home_redirect. */
    private String stockHomePackage = "";
    /** The stock launcher's HOME activities (stock_home_redirect), disabled ones and alias targets included. */
    private final Set<String> stockHome = new HashSet<>();
    /** Latest non-transient foreground package and class seen via TYPE_WINDOW_STATE_CHANGED. */
    private String lastWindowPackage = "";
    private String lastWindowClass = "";
    private volatile boolean dreaming;
    private AudioManager audioManager;
    /** Stops key filtering while a game controller is connected; null unless gamepad_passthrough and key_filter, or before the unlock. */
    private GamepadPassthrough gamepads;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        activeInstance = this;
        settingsScancodes = getResources().getIntArray(R.array.settings_key_scancodes);
        // The service is directBootAware: Android 11 skips a service that is not while the user is still
        // locked at boot, writes accessibility_enabled=0 and, on TCL G03 firmware, never binds it after the
        // unlock. Config.load reads credential-protected storage, so wait for the unlock before reading it.
        UserManager users = getSystemService(UserManager.class);
        if (users.isUserUnlocked()) {
            loadConfig();
            return;
        }
        unlockReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                stopWaitingForUnlock();
                loadConfig();
            }
        };
        registerReceiver(unlockReceiver, new IntentFilter(Intent.ACTION_USER_UNLOCKED));
        // The unlock may have happened between the check and the registration.
        if (users.isUserUnlocked()) {
            stopWaitingForUnlock();
            loadConfig();
        }
    }

    private void stopWaitingForUnlock() {
        if (unlockReceiver == null) return;
        unregisterReceiver(unlockReceiver);
        unlockReceiver = null;
    }

    private void registerScreenReceiver() {
        if (screenReceiver != null) return;
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                if (Intent.ACTION_DREAMING_STARTED.equals(action)) {
                    dreaming = true;
                    return;
                }
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    dreaming = false;
                    endStockHomeVisit();
                    return;
                }
                if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_DREAMING_STOPPED.equals(action)) {
                    if (Intent.ACTION_DREAMING_STOPPED.equals(action)) dreaming = false;
                    sendBridgeHeartbeatNow();
                    checkInactivityLock();
                    if (TvLock.applyLockOnBoot(HomeKeyService.this)) {
                        if (!PinLockActivity.isForeground() && !ClockActivity.isForeground() && !dreaming) {
                            openLockScreen(false);
                        }
                    } else if (!stockHomePackage.isEmpty() && stockHomePackage.equals(lastWindowPackage)) {
                        handler.removeCallbacks(stockHomeRecheck);
                        handler.postDelayed(stockHomeRecheck, STOCK_HOME_RECHECK_MS);
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_DREAMING_STARTED);
        filter.addAction(Intent.ACTION_DREAMING_STOPPED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenReceiver, filter);
        }
    }

    private void unregisterScreenReceiver() {
        if (screenReceiver == null) return;
        unregisterReceiver(screenReceiver);
        screenReceiver = null;
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        handler.removeCallbacksAndMessages(null);
        stopWaitingForUnlock();
        unregisterScreenReceiver();
        if (gamepads != null) gamepads.stop();
        if (consumeVolumeKeys) VolumeKeys.stop();
        super.onDestroy();
    }

    private void loadConfig() {
        // Keycodes and the panel choice can also come from a theme; theme.sh restarts this service.
        Config config = Config.load(this);
        // restore_key_services: note that this helper runs, so Home can put it back after a force stop. Here, not
        // in onServiceConnected: the note is in credential-protected storage too, readable only after the unlock.
        repairRecord = config.restoreKeyServices;
        if (repairRecord) ServiceRepair.connected(this, getClass());
        settingsKeycodes = config.settingsKeycodes;
        settingsPanel = config.settingsKeyPanel;
        consumeVolumeKeys = config.consumeVolumeKeys;
        appKeys = RemoteKeys.parseAppKeys(config.appKeys);
        appScancodes = RemoteKeys.parseAppScancodes(config.appKeys);
        RemoteKeys.applyKeyFilter(this, config.keyFilter);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        stockHome.clear();
        stockHomePackage = config.stockHomeRedirect;
        if (!stockHomePackage.isEmpty()) {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(stockHomePackage);
            for (ResolveInfo ri : getPackageManager().queryIntentActivities(home, PackageManager.MATCH_DISABLED_COMPONENTS)) {
                if (ri.activityInfo != null) {
                    stockHome.add(ri.activityInfo.name);
                    if (ri.activityInfo.targetActivity != null && !ri.activityInfo.targetActivity.isEmpty()) {
                        stockHome.add(ri.activityInfo.targetActivity);
                    }
                }
            }
        }
        // Watch window changes for stock_home_redirect and TvLock enforcement, and lightweight UI
        // interaction events so inactivity auto-lock works even with key_filter=false.
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.eventTypes |= AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    | AccessibilityEvent.TYPE_VIEW_FOCUSED
                    | AccessibilityEvent.TYPE_VIEW_CLICKED
                    | AccessibilityEvent.TYPE_VIEW_SELECTED
                    | AccessibilityEvent.TYPE_VIEW_SCROLLED;
            setServiceInfo(info);
        }
        registerScreenReceiver();
        sendBridgeHeartbeatNow();
        TvLock.recordActivity();
        handler.removeCallbacks(inactivityCheck);
        handler.postDelayed(inactivityCheck, INACTIVITY_POLL_MS);
        if (TvLock.applyLockOnBoot(this)) {
            openLockScreen(false);
        } else if (!stockHome.isEmpty() || !stockHomePackage.isEmpty()) {
            probeAtBoot();
        }
        holdAppKeys = RemoteKeys.parseHoldAppKeys(config.appKeys);
        holdAppScancodes = RemoteKeys.parseHoldAppScancodes(config.appKeys);
        // gamepad_passthrough, off by default. Only with key_filter on: off, the service never filters keys.
        if (config.gamepadPassthrough && config.keyFilter && gamepads == null) {
            gamepads = new GamepadPassthrough(this);
            gamepads.start();
        }
    }

    private boolean isSettingsKey(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_SETTINGS) return true;
        for (int code : settingsScancodes) if (event.getScanCode() == code) return true;
        for (int code : settingsKeycodes) if (event.getKeyCode() == code) return true;
        return false;
    }

    static boolean shouldInterceptSettingsKey(int keyCode, int scanCode,
                                              int[] settingsScancodes, int[] settingsKeycodes,
                                              boolean settingsPanel, String stockHomePackage) {
        for (int code : settingsScancodes) if (scanCode == code) return true;
        for (int code : settingsKeycodes) if (keyCode == code) return true;
        return keyCode == KeyEvent.KEYCODE_SETTINGS
                && (settingsPanel || stockHomePackage == null || stockHomePackage.isEmpty());
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (TvLock.isLocked(this)) {
            if (isSettingsKey(event) || event.getKeyCode() == KeyEvent.KEYCODE_ALL_APPS
                    || event.getKeyCode() == KeyEvent.KEYCODE_HOME
                    || appScancodes.containsKey(event.getScanCode())
                    || holdAppScancodes.containsKey(event.getScanCode())
                    || appKeys.containsKey(event.getKeyCode())
                    || holdAppKeys.containsKey(event.getKeyCode())) {
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) openLockScreen(false);
                return true;
            }
            return false;
        }
        TvLock.recordActivity();
        if (consumeVolumeKeys && VolumeKeys.handle(this, event)) return true;
        // A scancode entry is more specific than any keycode, so it goes first.
        if (RemoteKeys.handle(this, event, appScancodes.get(event.getScanCode()),
                holdAppScancodes.get(event.getScanCode()))) return true;
        // The stock launcher handled the remote's Settings button; with it disabled the button does nothing.
        // When stock_home_redirect is active (stock/vendor handlers still enabled), preserve native Settings unless
        // settings_key_panel or explicit settings key mappings are configured.
        if (shouldInterceptSettingsKey(event.getKeyCode(), event.getScanCode(),
                settingsScancodes, settingsKeycodes, settingsPanel, stockHomePackage)) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                Intent open = settingsPanel ? new Intent(this, QuickSettingsActivity.class)
                        : SystemSettings.intent(this, Settings.ACTION_SETTINGS);
                try {
                    startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException | SecurityException unavailable) {
                    Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show();
                }
            }
            return true;
        }
        if (RemoteKeys.handle(this, event, appKeys.get(event.getKeyCode()),
                holdAppKeys.get(event.getKeyCode()))) return true;
        if (event.getKeyCode() == KeyEvent.KEYCODE_HOME && !stockHome.isEmpty()) {
            redirectHomeKey(event);
            return false;
        }
        if (event.getKeyCode() != KeyEvent.KEYCODE_ALL_APPS) return false;
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(home);
        }
        return true;
    }

    /** Unbound by Android: the user turned the helper off, so Home doesn't put it back (ServiceRepair). */
    @Override
    public boolean onUnbind(Intent intent) {
        if (repairRecord) ServiceRepair.disconnected(this, getClass());
        return super.onUnbind(intent);
    }

    private static final long LOCK_LAUNCH_DEBOUNCE_MS = 150L;
    private static final long LOCK_RECHECK_DELAY_MS = 350L;
    private static final long STOCK_HOME_DEBOUNCE_MS = 150L;
    private static final long STOCK_HOME_RECHECK_MS = 350L;
    private static final long STOCK_PKG_SETTLE_MS = 450L;
    private static final long INACTIVITY_POLL_MS = 30_000L;
    private static final long BRIDGE_HEARTBEAT_MS = 5 * 60_000L;
    private long lastLockLaunchMs;
    private long lastStockHomeRedirectMs;
    private long lastBridgeHeartbeatElapsedMs;
    private final Runnable lockRecheck = () -> {
        boolean onAllowedDream = TvLock.isLockScreensaverEnabled(this)
                && (dreaming || TvLock.isAllowedScreensaverWindow(lastWindowPackage, lastWindowClass));
        if (TvLock.isLocked(this) && !PinLockActivity.isForeground()
                && !ClockActivity.isForeground() && !onAllowedDream) {
            openLockScreen(false);
        }
    };
    private final Runnable stockHomeRecheck = () -> {
        if (TvLock.isLocked(this) || stockHomeVisitAllowed) return;
        if (!stockHomePackage.isEmpty() && stockHomePackage.equals(lastWindowPackage)) {
            openHome();
        }
    };
    private final Runnable inactivityCheck = new Runnable() {
        @Override
        public void run() {
            maybeSendBridgeHeartbeat();
            checkInactivityLock();
            handler.postDelayed(this, INACTIVITY_POLL_MS);
        }
    };

    private void sendBridgeHeartbeatNow() {
        lastBridgeHeartbeatElapsedMs = SystemClock.elapsedRealtime();
        LockBridgeReceiver.broadcastState(this);
    }

    private void maybeSendBridgeHeartbeat() {
        long now = SystemClock.elapsedRealtime();
        if (lastBridgeHeartbeatElapsedMs == 0L || now - lastBridgeHeartbeatElapsedMs >= BRIDGE_HEARTBEAT_MS) {
            sendBridgeHeartbeatNow();
        }
    }

    private void checkInactivityLock() {
        if (!TvLock.hasPin(this) || TvLock.isLocked(this)) return;
        int minutes = TvLock.autoLockMinutes(this);
        if (minutes <= 0) return;
        boolean mediaPlaying = audioManager != null && audioManager.isMusicActive();
        if (mediaPlaying) {
            TvLock.recordActivity();
            return;
        }
        if (TvLock.isInactivityExceeded(true, false, minutes,
                TvLock.lastActivityElapsedMs(), SystemClock.elapsedRealtime(), false)) {
            endStockHomeVisit();
            if (TvLock.lock(this)) openLockScreen(true);
        }
    }

    static boolean isStockHomeActivity(String stockPkg, Set<String> stockActivities,
                                       String eventPkg, String eventCls) {
        if (eventCls == null || !stockActivities.contains(eventCls)) return false;
        return stockPkg == null || stockPkg.isEmpty()
                || eventPkg == null || eventPkg.isEmpty()
                || stockPkg.equals(eventPkg);
    }

    static boolean isStockPackageWindow(String stockPkg, String eventPkg, String eventCls) {
        if (stockPkg == null || stockPkg.isEmpty()) return false;
        if (!stockPkg.equals(eventPkg)) return false;
        return !"android.widget.Toast$TN".equals(eventCls);
    }

    static boolean isPassiveWindowEvent(String ownPackage, String eventPkg, String eventCls) {
        if (eventPkg == null || eventPkg.isEmpty()) return true;
        if ("android.widget.Toast$TN".equals(eventCls)) return true;
        if (TvLock.isAllowedScreensaverWindow(eventPkg, eventCls)) return true;
        if (eventPkg.equals(ownPackage) && eventCls != null
                && (eventCls.endsWith(".ClockActivity") || eventCls.endsWith(".ClockDream"))) {
            return true;
        }
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (!TvLock.isLocked(this)) TvLock.recordActivity();
            return;
        }
        String pkg = event.getPackageName() == null ? null : event.getPackageName().toString();
        String cls = event.getClassName() == null ? null : event.getClassName().toString();
        if (pkg != null && !pkg.isEmpty() && !"android.widget.Toast$TN".equals(cls)
                && (cls == null || (!cls.contains("VolumeDialog") && !cls.contains("VolumePanel")))) {
            lastWindowPackage = pkg;
            lastWindowClass = cls == null ? "" : cls;
        }
        if (TvLock.applyLockOnBoot(this)) {
            endStockHomeVisit();
            if (TvLock.shouldBlockWindow(getPackageName(), pkg, cls, TvLock.isLockScreensaverEnabled(this))) {
                long now = SystemClock.uptimeMillis();
                if (now - lastLockLaunchMs >= LOCK_LAUNCH_DEBOUNCE_MS) {
                    lastLockLaunchMs = now;
                    openLockScreen(false);
                }
                handler.removeCallbacks(lockRecheck);
                handler.postDelayed(lockRecheck, LOCK_RECHECK_DELAY_MS);
            }
            return;
        }
        if (!isPassiveWindowEvent(getPackageName(), pkg, cls)) {
            TvLock.recordActivity();
        }
        if (shouldEndStockHomeVisit(stockHomeVisitAllowed, stockHomeVisitStartedMs, SystemClock.uptimeMillis(),
                getPackageName(), stockHomePackage, pkg, cls)) {
            endStockHomeVisit();
        }
        if (stockHomeVisitAllowed) return;
        // stock_home_redirect: keep the stock launcher out of the foreground without disturbing
        // transient shortcut trampolines (e.g. dedicated Netflix/YouTube remote keys).
        if (stockHome.isEmpty() && stockHomePackage.isEmpty()) return;
        if (isStockHomeActivity(stockHomePackage, stockHome, pkg, cls)) {
            long now = SystemClock.uptimeMillis();
            if (now - lastStockHomeRedirectMs >= STOCK_HOME_DEBOUNCE_MS) {
                lastStockHomeRedirectMs = now;
                openHome();
            }
            handler.removeCallbacks(stockHomeRecheck);
            handler.postDelayed(stockHomeRecheck, STOCK_HOME_RECHECK_MS);
        } else if (isStockPackageWindow(stockHomePackage, pkg, cls)) {
            handler.removeCallbacks(stockHomeRecheck);
            handler.postDelayed(stockHomeRecheck, STOCK_PKG_SETTLE_MS);
        } else if (pkg != null && !pkg.isEmpty() && !pkg.equals(stockHomePackage)) {
            handler.removeCallbacks(stockHomeRecheck);
        }
    }

    /** How long after boot the first bind still counts as "at boot" for probeAtBoot. */
    static final long BOOT_WINDOW_MS = 3 * 60 * 1000L;

    /** stock_home_redirect at boot: the stock home is often on screen before Android binds this service, so no
     *  window event for it arrives (#1116). Once per boot, open ProbeActivity: when it closes, whatever was in
     *  front comes back and sends a window event, and onAccessibilityEvent covers it only if it is the stock home.
     *  An HDMI input or an app that the TV resumed at boot is left alone. */
    private void probeAtBoot() {
        int boot = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        SharedPreferences prefs = getSharedPreferences("boot", MODE_PRIVATE);
        if (!firstBindAfterBoot(boot, prefs.getInt("probe_boot", -1), SystemClock.elapsedRealtime())) return;
        prefs.edit().putInt("probe_boot", boot).apply();
        try {
            startActivity(new Intent(this, ProbeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
    }

    static boolean firstBindAfterBoot(int boot, int lastBoot, long uptimeMs) {
        return boot >= 0 && boot != lastBoot && uptimeMs < BOOT_WINDOW_MS;
    }

    /** Lets the system see the key, so a long press still does what the firmware gives it. */
    private static final long HOME_KEY_DELAY_MS = 250;
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** stock_home_redirect on the Home key: when the stock home is already on screen (it came up at boot, before
     *  Android bound this service), Home brings it up again with no window change, so the redirect above never
     *  fires and the TV stays on the stock home until another app opens (#1116). A short press opens this
     *  launcher shortly after the system has handled the key; a long press (Google TV's quick settings) is left
     *  alone. Held time, not repeats: key repeats are made after accessibility filtering, so none arrive here. */
    private void redirectHomeKey(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()
                && isShortPress(event.getDownTime(), event.getEventTime(), ViewConfiguration.getLongPressTimeout())) {
            handler.postDelayed(this::openHome, HOME_KEY_DELAY_MS);
        }
    }

    static boolean isShortPress(long downTime, long upTime, long longPressTimeout) {
        return upTime - downTime < longPressTimeout;
    }

    private void openHome() {
        startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(getPackageName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
    }

    private void openLockScreen(boolean autoLocked) {
        try {
            startActivity(PinLockActivity.lockIntent(this, autoLocked));
        } catch (ActivityNotFoundException | SecurityException e) {
            LockLog.failed("opening the lock screen", e);
        }
    }

    @Override
    public void onInterrupt() {
    }
}
