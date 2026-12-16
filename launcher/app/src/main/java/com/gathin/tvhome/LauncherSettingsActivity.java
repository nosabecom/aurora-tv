package com.gathin.tvhome;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Remote-friendly settings owned by the launcher; system settings stay one row away. */
public final class LauncherSettingsActivity extends Activity {
    static final String EXTRA_REORDER = "com.gathin.tvhome.extra.REORDER_FROM_SETTINGS";
    static final String EXTRA_FOCUS_LOCK = "com.gathin.tvhome.extra.FOCUS_LOCK";
    private static final int REQ_PIN_SETUP = 101;
    private static final int REQ_PIN_CHANGE = 102;
    private static final int REQ_PIN_VERIFY_REMOVE = 103;
    private static final int REQ_PIN_VERIFY_RANDOM = 104;
    private static final int REQ_PIN_VERIFY_BOOT_OFF = 105;
    private static final int REQ_PIN_VERIFY_AUTO_LOCK = 106;
    private SharedPreferences choices;
    private final TextView[] columnChoices = new TextView[4];
    private final TextView[] rowChoices = new TextView[4];
    private static final int[] DOCK_OPACITIES = {100, 70, 50, 30};
    private final TextView[] dockChoices = new TextView[DOCK_OPACITIES.length];
    private TextView wallpaperChoice;
    private TextView animationsChoice;
    private TextView advancedChoice;
    private TextView tvLockPinChoice;
    private TextView tvLockOnBootChoice;
    private TextView tvLockAutoLockChoice;
    private TextView tvLockScreensaverChoice;
    private TextView tvLockNowChoice;
    private TextView screensaverDelayChoice;
    private TextView screensaverStyleChoice;
    private TextView followThemeChoice;
    private TextView openOnStartChoice;
    private int columns;
    private int rowsBelowDock;
    private int dockOpacity;
    private boolean animations;
    private boolean advancedEffects;
    private int pendingAutoLockMinutes = -1;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (TvLock.applyLockOnBoot(this)) {
            startActivity(PinLockActivity.lockIntent(this));
            finish();
            return;
        }
        setContentView(R.layout.activity_launcher_settings);
        choices = getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE);
        Config config = Config.load(this);
        View reorderChoice = findViewById(R.id.reorderChoice);
        reorderChoice.setVisibility(config.launcherSettingsButton ? View.VISIBLE : View.GONE);
        reorderChoice.setOnClickListener(v -> {
            setResult(RESULT_OK, new Intent().putExtra(EXTRA_REORDER, true));
            finish();
        });
        columns = config.columns;
        rowsBelowDock = config.rowsBelowDock;
        dockOpacity = config.dockOpacity;
        animations = config.animations;
        advancedEffects = config.animations && config.advancedEffects;

        int[] ids = {R.id.columns4, R.id.columns5, R.id.columns6, R.id.columns7};
        for (int i = 0; i < ids.length; i++) {
            final int value = i + 4;
            columnChoices[i] = findViewById(ids[i]);
            columnChoices[i].setOnClickListener(v -> {
                if (columns == value) return;
                columns = value;
                choices.edit().putInt("columns", value).apply();
                changed();
                refresh();
            });
        }
        int[] rowIds = {R.id.rows0, R.id.rows1, R.id.rows2, R.id.rows3};
        for (int i = 0; i < rowIds.length; i++) {
            final int value = i;
            rowChoices[i] = findViewById(rowIds[i]);
            rowChoices[i].setOnClickListener(v -> {
                if (rowsBelowDock == value) return;
                rowsBelowDock = value;
                choices.edit().putInt(Config.ROWS_BELOW_DOCK_KEY, value).apply();
                changed();
                refresh();
            });
        }
        int[] dockIds = {R.id.dock100, R.id.dock70, R.id.dock50, R.id.dock30};
        for (int i = 0; i < dockIds.length; i++) {
            final int value = DOCK_OPACITIES[i];
            dockChoices[i] = findViewById(dockIds[i]);
            dockChoices[i].setOnClickListener(v -> {
                if (dockOpacity == value) return;
                dockOpacity = value;
                choices.edit().putInt(Config.DOCK_OPACITY_KEY, value).apply();
                changed();
                refresh();
            });
        }
        // Keep the numeric choices increasing in the Hebrew reading direction. Reorder the
        // actual views so D-pad focus follows their positions without changing the saved values.
        if (getResources().getBoolean(R.bool.rtl_app_grid)) {
            reverseRow(columnChoices);
            reverseRow(rowChoices);
            reverseRow(dockChoices);
        }
        wallpaperChoice = findViewById(R.id.wallpaperChoice);
        wallpaperChoice.setOnClickListener(v -> showWallpaperPicker());
        animationsChoice = findViewById(R.id.animationsChoice);
        animationsChoice.setOnClickListener(v -> {
            animations = !animations;
            if (!animations) advancedEffects = false;
            choices.edit().putBoolean("animations", animations)
                    .putBoolean("advanced_effects", advancedEffects).apply();
            changed();
            refresh();
        });
        advancedChoice = findViewById(R.id.advancedChoice);
        advancedChoice.setOnClickListener(v -> {
            if (advancedEffects) {
                setAdvanced(false);
            } else {
                new AlertDialog.Builder(this)
                        .setTitle(R.string.advanced_effects)
                        .setMessage(R.string.advanced_effects_warning)
                        .setPositiveButton(R.string.enable, (dialog, which) -> setAdvanced(true))
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            }
        });
        openOnStartChoice = findViewById(R.id.openOnStartChoice);
        if (config.openOnStartChoice) {
            openOnStartChoice.setVisibility(View.VISIBLE);
            openOnStartChoice.setOnClickListener(v -> showOpenOnStartPicker());
        }
        tvLockPinChoice = findViewById(R.id.tvLockPinChoice);
        tvLockPinChoice.setOnClickListener(v -> showTvLockMenu());
        tvLockOnBootChoice = findViewById(R.id.tvLockOnBootChoice);
        tvLockOnBootChoice.setOnClickListener(v -> toggleLockOnBoot());
        tvLockAutoLockChoice = findViewById(R.id.tvLockAutoLockChoice);
        tvLockAutoLockChoice.setOnClickListener(v -> showAutoLockPicker());
        tvLockScreensaverChoice = findViewById(R.id.tvLockScreensaverChoice);
        tvLockScreensaverChoice.setOnClickListener(v -> {
            TvLock.setLockScreensaverEnabled(this, !TvLock.isLockScreensaverEnabled(this));
            refresh();
        });
        tvLockNowChoice = findViewById(R.id.tvLockNowChoice);
        tvLockNowChoice.setOnClickListener(v -> lockTvNow());
        screensaverDelayChoice = findViewById(R.id.screensaverDelayChoice);
        screensaverDelayChoice.setOnClickListener(v -> showScreensaverDelayPicker());
        screensaverStyleChoice = findViewById(R.id.screensaverStyleChoice);
        screensaverStyleChoice.setOnClickListener(v -> showScreensaverStylePicker());
        followThemeChoice = findViewById(R.id.followThemeChoice);
        followThemeChoice.setOnClickListener(v -> {
            if (!hasOnTvChoices()) return;
            choices.edit().remove("columns").remove(Config.ROWS_BELOW_DOCK_KEY).remove("animations")
                    .remove("advanced_effects").remove(Config.WALLPAPER_CHOICE_KEY)
                    .remove(Config.DOCK_OPACITY_KEY).remove(OpenOnStart.KEY)
                    .remove(Config.IDLE_CLOCK_MINUTES_KEY).remove(Config.CLOCK_STYLE_KEY).commit();
            Config current = Config.load(this);
            columns = current.columns;
            rowsBelowDock = current.rowsBelowDock;
            dockOpacity = current.dockOpacity;
            animations = current.animations;
            advancedEffects = current.animations && current.advancedEffects;
            changed();
            refresh();
        });
        findViewById(R.id.defaultHomeChoice).setOnClickListener(v -> {
            Toast.makeText(this, R.string.home_settings_help, Toast.LENGTH_LONG).show();
            open(new Intent(Settings.ACTION_HOME_SETTINGS));
        });
        findViewById(R.id.tvSettingsChoice).setOnClickListener(v ->
                open(SystemSettings.intent(this, Settings.ACTION_SETTINGS)));
        refresh();
        if (getIntent().getBooleanExtra(EXTRA_FOCUS_LOCK, false)) tvLockPinChoice.requestFocus();
        else if (config.launcherSettingsButton) reorderChoice.requestFocus();
        else columnChoices[Math.max(0, Math.min(columns - 4, 3))].requestFocus();
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        TvLock.recordActivity();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (TvLock.applyLockOnBoot(this)) {
            startActivity(PinLockActivity.lockIntent(this));
            finish();
            return;
        }
        TvLock.recordActivity();
        refresh();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK) {
            if (requestCode == REQ_PIN_VERIFY_AUTO_LOCK) pendingAutoLockMinutes = -1;
            return;
        }
        if (requestCode == REQ_PIN_VERIFY_REMOVE) {
            TvLock.clearPin(this);
            Toast.makeText(this, R.string.tv_lock_pin_removed, Toast.LENGTH_SHORT).show();
        } else if (requestCode == REQ_PIN_VERIFY_RANDOM) {
            showRandomPinDialog();
        } else if (requestCode == REQ_PIN_VERIFY_BOOT_OFF) {
            TvLock.setLockOnBoot(this, false);
        } else if (requestCode == REQ_PIN_VERIFY_AUTO_LOCK && pendingAutoLockMinutes >= 0) {
            TvLock.setAutoLockMinutes(this, pendingAutoLockMinutes);
            pendingAutoLockMinutes = -1;
        }
        refresh();
    }

    private void showTvLockMenu() {
        if (!TvLock.hasPin(this)) {
            String[] items = {
                    getString(R.string.tv_lock_set_pin),
                    getString(R.string.tv_lock_random_pin)
            };
            new AlertDialog.Builder(this)
                    .setTitle(R.string.tv_lock_pin)
                    .setItems(items, (dialog, which) -> {
                        if (which == 0) {
                            startActivityForResult(PinLockActivity.intentForMode(this, PinLockActivity.MODE_SETUP), REQ_PIN_SETUP);
                        } else {
                            showRandomPinDialog();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        String[] items = {
                getString(R.string.tv_lock_change_pin),
                getString(R.string.tv_lock_random_pin),
                getString(R.string.tv_lock_remove_pin)
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.tv_lock_pin)
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        startActivityForResult(PinLockActivity.intentForMode(this, PinLockActivity.MODE_CHANGE), REQ_PIN_CHANGE);
                    } else if (which == 1) {
                        startActivityForResult(PinLockActivity.intentForMode(this, PinLockActivity.MODE_VERIFY), REQ_PIN_VERIFY_RANDOM);
                    } else {
                        startActivityForResult(PinLockActivity.intentForMode(this, PinLockActivity.MODE_VERIFY), REQ_PIN_VERIFY_REMOVE);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showRandomPinDialog() {
        String pin = TvLock.generateRandomPin(new SecureRandom());
        new AlertDialog.Builder(this)
                .setTitle(R.string.tv_lock_random_pin)
                .setMessage(getString(R.string.tv_lock_random_pin_message, pin))
                .setPositiveButton(R.string.tv_lock_use_pin, (dialog, which) -> {
                    TvLock.setPin(this, pin);
                    Toast.makeText(this, R.string.tv_lock_pin_saved, Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void toggleLockOnBoot() {
        if (!TvLock.hasPin(this)) {
            startActivityForResult(PinLockActivity.intentForMode(this, PinLockActivity.MODE_SETUP), REQ_PIN_SETUP);
            return;
        }
        if (TvLock.isLockOnBoot(this)) {
            startActivityForResult(PinLockActivity.intentForMode(this, PinLockActivity.MODE_VERIFY), REQ_PIN_VERIFY_BOOT_OFF);
        } else {
            TvLock.setLockOnBoot(this, true);
            refresh();
        }
    }

    private void showAutoLockPicker() {
        if (!TvLock.hasPin(this)) {
            startActivityForResult(PinLockActivity.intentForMode(this, PinLockActivity.MODE_SETUP), REQ_PIN_SETUP);
            return;
        }
        int current = TvLock.autoLockMinutes(this);
        String[] labels = new String[TvLock.AUTO_LOCK_PRESETS.length];
        int checked = -1;
        for (int i = 0; i < TvLock.AUTO_LOCK_PRESETS.length; i++) {
            int mins = TvLock.AUTO_LOCK_PRESETS[i];
            labels[i] = formatDuration(mins);
            if (mins == current) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.tv_lock_auto_lock)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    int chosen = TvLock.AUTO_LOCK_PRESETS[which];
                    if (chosen == current) return;
                    if (TvLock.isWeakeningAutoLock(current, chosen)) {
                        pendingAutoLockMinutes = chosen;
                        startActivityForResult(
                                PinLockActivity.intentForMode(this, PinLockActivity.MODE_VERIFY),
                                REQ_PIN_VERIFY_AUTO_LOCK);
                    } else {
                        TvLock.setAutoLockMinutes(this, chosen);
                        refresh();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showScreensaverDelayPicker() {
        int[] presets = TvLock.SCREENSAVER_PRESETS;
        String[] labels = new String[presets.length];
        boolean hasOverride = choices.contains(Config.IDLE_CLOCK_MINUTES_KEY);
        int current = hasOverride ? choices.getInt(Config.IDLE_CLOCK_MINUTES_KEY, -1) : -1;
        int checked = -1;
        for (int i = 0; i < presets.length; i++) {
            labels[i] = formatDuration(presets[i]);
            if (hasOverride && presets[i] == current) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.screensaver_delay)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    choices.edit().putInt(Config.IDLE_CLOCK_MINUTES_KEY, presets[which]).apply();
                    changed();
                    refresh();
                })
                .setNeutralButton(R.string.wallpaper_theme_default, (dialog, which) -> {
                    choices.edit().remove(Config.IDLE_CLOCK_MINUTES_KEY).apply();
                    changed();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showScreensaverStylePicker() {
        String[] values = {Config.CLOCK_STYLE_WALLPAPER, Config.CLOCK_STYLE_GLOW, Config.CLOCK_STYLE_BLACK};
        String[] labels = {
                getString(R.string.screensaver_style_wallpaper),
                getString(R.string.screensaver_style_glow),
                getString(R.string.screensaver_style_black)
        };
        String current = choices.getString(Config.CLOCK_STYLE_KEY, null);
        int checked = -1;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(current)) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.screensaver_style)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    choices.edit().putString(Config.CLOCK_STYLE_KEY, values[which]).apply();
                    changed();
                    refresh();
                })
                .setNeutralButton(R.string.wallpaper_theme_default, (dialog, which) -> {
                    choices.edit().remove(Config.CLOCK_STYLE_KEY).apply();
                    changed();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String formatDuration(int minutes) {
        if (minutes <= 0) return getString(R.string.off);
        if (minutes == 60) return getString(R.string.duration_one_hour);
        if (minutes % 60 == 0) return getString(R.string.duration_hours, minutes / 60);
        return getString(R.string.duration_minutes, minutes);
    }

    private String screensaverDelayLabel() {
        if (!choices.contains(Config.IDLE_CLOCK_MINUTES_KEY)) {
            return getString(R.string.wallpaper_theme_default);
        }
        return formatDuration(choices.getInt(Config.IDLE_CLOCK_MINUTES_KEY, 0));
    }

    private String screensaverStyleLabel() {
        String style = choices.getString(Config.CLOCK_STYLE_KEY, null);
        if (Config.CLOCK_STYLE_WALLPAPER.equals(style)) return getString(R.string.screensaver_style_wallpaper);
        if (Config.CLOCK_STYLE_GLOW.equals(style)) return getString(R.string.screensaver_style_glow);
        if (Config.CLOCK_STYLE_BLACK.equals(style)) return getString(R.string.screensaver_style_black);
        return getString(R.string.wallpaper_theme_default);
    }

    private void lockTvNow() {
        if (TvLock.hasPin(this)) {
            TvLock.lock(this);
            startActivity(PinLockActivity.lockIntent(this));
            finish();
        } else {
            startActivity(PinLockActivity.intentForMode(this, PinLockActivity.MODE_SETUP_AND_LOCK));
            finish();
        }
    }

    private void reverseRow(TextView[] views) {
        LinearLayout row = (LinearLayout) views[0].getParent();
        row.removeAllViews();
        for (int i = views.length - 1; i >= 0; i--) row.addView(views[i]);
    }

    private void showWallpaperPicker() {
        File dir = Config.dir(this);
        List<File> images = new java.util.ArrayList<>(WallpaperRotation.images(
                dir == null ? null : new File(dir, "wallpapers")));
        // A theme with a single JPG/PNG wallpaper offers that picture too (Config maps the choice back to it).
        File single = ThemeFiles.singleWallpaper(dir);
        if (single != null && single.isFile()) images.add(0, single);
        String[] labels = new String[images.size() + 1];
        for (int i = 0; i < images.size(); i++) labels[i] = images.get(i).getName();
        labels[images.size()] = getString(R.string.wallpaper_none);
        String current = choices.getString(Config.WALLPAPER_CHOICE_KEY, null);
        int checked = "none".equals(current) ? images.size()
                : indexOf(images, current);
        new AlertDialog.Builder(this)
                .setTitle(R.string.wallpaper_label)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == images.size()) {
                        choices.edit().putString(Config.WALLPAPER_CHOICE_KEY, "none").apply();
                    } else {
                        choices.edit().putString(Config.WALLPAPER_CHOICE_KEY,
                                images.get(which).getName()).apply();
                    }
                    changed();
                    Toast.makeText(this, R.string.wallpaper_applied, Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNeutralButton(R.string.wallpaper_theme_default, (dialog, which) -> {
                    choices.edit().remove(Config.WALLPAPER_CHOICE_KEY).apply();
                    changed();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Off, then every app with a TV entry point by name. Saved at once; it is read on the next boot. */
    private void showOpenOnStartPicker() {
        PackageManager pm = getPackageManager();
        List<String[]> apps = new ArrayList<>();
        Intent tv = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        for (ResolveInfo r : pm.queryIntentActivities(tv, 0)) {
            String pkg = r.activityInfo.packageName;
            if (pkg.equals(getPackageName())) continue;
            boolean seen = false;
            for (String[] a : apps) seen |= a[1].equals(pkg);
            if (!seen) apps.add(new String[]{r.loadLabel(pm).toString(), pkg});
        }
        Collections.sort(apps, (a, b) -> a[0].compareToIgnoreCase(b[0]));
        String[] labels = new String[apps.size() + 1];
        labels[0] = getString(R.string.off);
        String current = choices.getString(OpenOnStart.KEY, "");
        int checked = 0;
        for (int i = 0; i < apps.size(); i++) {
            labels[i + 1] = apps.get(i)[0];
            if (apps.get(i)[1].equals(current)) checked = i + 1;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.open_on_start_label)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == 0) choices.edit().remove(OpenOnStart.KEY).apply();
                    else {
                        OpenOnStart.skipThisBoot(this);
                        choices.edit().putString(OpenOnStart.KEY, apps.get(which - 1)[1]).apply();
                    }
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** The picked app's name, its package when it is gone, or Off. */
    private String openOnStartLabel() {
        String pkg = choices.getString(OpenOnStart.KEY, "");
        if (pkg.isEmpty()) return getString(R.string.off);
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    private static int indexOf(List<File> images, String name) {
        if (name == null) return -1;
        for (int i = 0; i < images.size(); i++) {
            if (images.get(i).getName().equals(name)) return i;
        }
        return -1;
    }

    /**
     * A choice was saved. Home rebuilds when it next resumes because the change count moved, whether these
     * settings are left with Back or with the remote's Home button (which cancels the activity result).
     */
    private void changed() {
        setResult(RESULT_OK);
        choices.edit().putLong(Config.SETTINGS_REVISION_KEY,
                choices.getLong(Config.SETTINGS_REVISION_KEY, 0) + 1).apply();
    }

    private void setAdvanced(boolean enabled) {
        advancedEffects = enabled;
        choices.edit().putBoolean("advanced_effects", enabled).apply();
        changed();
        refresh();
    }

    private void refresh() {
        for (int i = 0; i < columnChoices.length; i++) {
            columnChoices[i].setSelected(columns == i + 4);
        }
        for (int i = 0; i < rowChoices.length; i++) {
            rowChoices[i].setSelected(rowsBelowDock == i);
        }
        for (int i = 0; i < dockChoices.length; i++) {
            dockChoices[i].setSelected(dockOpacity == DOCK_OPACITIES[i]);
        }
        animationsChoice.setText(getString(R.string.animations_state,
                getString(animations ? R.string.on : R.string.off)));
        advancedChoice.setText(getString(R.string.advanced_effects_state,
                getString(advancedEffects ? R.string.on : R.string.off)));
        advancedChoice.setEnabled(animations);
        advancedChoice.setAlpha(animations ? 1f : 0.5f);
        String wallpaperCurrent = choices.getString(Config.WALLPAPER_CHOICE_KEY, null);
        wallpaperChoice.setText(getString(R.string.wallpaper_state,
                "none".equals(wallpaperCurrent) ? getString(R.string.wallpaper_none)
                        : wallpaperCurrent != null ? wallpaperCurrent
                        : getString(R.string.wallpaper_theme_default)));
        openOnStartChoice.setText(getString(R.string.open_on_start_state, openOnStartLabel()));
        boolean hasPin = TvLock.hasPin(this);
        tvLockPinChoice.setText(getString(R.string.tv_lock_pin_state,
                getString(hasPin ? R.string.tv_lock_pin_set : R.string.tv_lock_pin_not_set)));
        boolean lockOnBoot = TvLock.isLockOnBoot(this);
        tvLockOnBootChoice.setText(getString(R.string.tv_lock_on_boot_state,
                getString(lockOnBoot ? R.string.on : R.string.off)));
        tvLockOnBootChoice.setAlpha(hasPin ? 1f : 0.5f);
        tvLockAutoLockChoice.setText(getString(R.string.tv_lock_auto_lock_state,
                formatDuration(TvLock.autoLockMinutes(this))));
        tvLockAutoLockChoice.setAlpha(hasPin ? 1f : 0.5f);
        boolean lockScreensaver = TvLock.isLockScreensaverEnabled(this);
        tvLockScreensaverChoice.setText(getString(R.string.tv_lock_screensaver_state,
                getString(lockScreensaver ? R.string.on : R.string.off)));
        screensaverDelayChoice.setText(getString(R.string.screensaver_delay_state, screensaverDelayLabel()));
        screensaverStyleChoice.setText(getString(R.string.screensaver_style_state, screensaverStyleLabel()));
        followThemeChoice.setSelected(!hasOnTvChoices());
    }

    private boolean hasOnTvChoices() {
        return choices.contains("columns") || choices.contains(Config.ROWS_BELOW_DOCK_KEY)
                || choices.contains("animations") || choices.contains("advanced_effects")
                || choices.contains(Config.WALLPAPER_CHOICE_KEY) || choices.contains(Config.DOCK_OPACITY_KEY)
                || choices.contains(OpenOnStart.KEY)
                || choices.contains(Config.IDLE_CLOCK_MINUTES_KEY)
                || choices.contains(Config.CLOCK_STYLE_KEY);
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, R.string.not_available, Toast.LENGTH_LONG).show();
        }
    }
}
