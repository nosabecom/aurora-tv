# Deployment and rollback

Build with JDK 17, Android SDK 34 and Gradle 8.9. The TV only accepts updates signed with the retained debug
keystore on `shitbook`: re-sign an APK built anywhere else on that machine with `apksigner`. The launcher and
bridge must share that key.

```powershell
.\gradlew.bat --no-daemon --max-workers=2 testReleaseUnitTest lintRelease assembleRelease
```

Keep the original CleanYourTV installed. Install the new com.nosabecom.auroratv APK alongside it; Java
components remain under com.gathin.tvhome. Use explicit new package/components, since inherited tools default
to upstream. Do not run the HOME/debloat installer on this firmware. Keep device/host identifiers, ADB port,
keys and private recovery records outside Git. Coordinate exclusive TV ownership and announce interruptions.

### Live-TV ADB safety guardrails

- **Coordinate exclusive TV ownership first.** Before any live-TV ADB interaction (connecting, probing,
  installing, pushing config, inspecting logs, or restarting), confirm exclusive TV ownership with the user
  and announce any interruption. Never interact with a live TV during active playback without an agreed window.
- **Forbid `adb connect` from unrequested hosts.** Never run `adb connect` (or any ADB connection attempt) to
  the TV from any host the user did not explicitly request. Connecting from an unrequested or unauthorized host
  triggers Android's `UsbDebuggingActivity` authorization dialog on screen and can stack prompts over active TV
  playback. Only connect from the host explicitly requested by the user.
- **Forbid unconfirmed `input keyevent` or UI dismissal commands.** Never inject `input keyevent` (including
  `BACK`/keycode `4`, `HOME`/keycode `3`, or any other synthetic key/UI event) or UI dismissal commands onto
  the live TV without explicit user confirmation. If an unexpected prompt or dialog appears, stop and ask the
  user instead of injecting keys to dismiss it.

Provision deploy/config.json and a single private local wallpaper.png (existing JPG themes remain supported) through the permission-protected
<applicationId>.theme provider. Rotation is disabled. Before updating a photo-enabled build, remove its
internal photos.json through the old provider and cancel its own JobScheduler jobs 4101/4102. The new build
has no photo renderer, sync service or Internet permission. Preserve app data and private rollback records.

The header retains the large clock and greeting. Down from the dock gives the app rows the screen by
scaling the clock/date/greeting in place at the top left; Up to the dock, Back, or Home restores the large header.
The transition scrolls the grid while scaling the existing text, without changing fonts or moving the
original top-right controls. Reduced motion applies the final state immediately. The first focused row
has clearance for its glow. Enable wallpaper_true_color for 32-bit decoding; keep the original desktop
PNG bytes lossless in wallpaper.png through the protected provider. Personal wallpaper files are not bundled or committed.
Settings opens Android TV settings directly. The dock remains Netflix, Prime Video, Disney+, YouTube.

The retained baseline package (`com.gathin.tvhome`) stays installed for rollback and owns `market://launch`
handling, while `deploy/config.json` hides it from Aurora TV's grid via `hidden_apps`. Aurora TV shows an
explicit stock-launcher tile (Google TV) that temporarily suspends `HomeKeyService`'s redirect for that
visit and automatically re-arms on app switch, return to Aurora TV, sleep, or lock. The duplicate
AppLaunchActivity is disabled only in the new manifest to avoid an ambiguous resolver while both packages
stay installed. Do not disable or uninstall the baseline package. Physical OEM app-shortcut behavior
requires a real remote test.


If native app buttons work from Home but fail inside apps, inspect ActivityTaskManager background-start
denials and map the caller UID to its package. On this firmware the rejected caller was Google TV, which
remains the registered Home app while Aurora is the active Home process. Google TV declares the overlay
permission, but its default app-op rejected it. Record its existing mode in a private recovery file before
applying this package-only exception:

```powershell
& $adb -P $adbPort -s $tvDevice shell cmd appops get --user 0 com.google.android.apps.tv.launcherx SYSTEM_ALERT_WINDOW
& $adb -P $adbPort -s $tvDevice shell cmd appops set --user 0 com.google.android.apps.tv.launcherx SYSTEM_ALERT_WINDOW allow
```

This is the system's Display over other apps permission for the stock Google TV package. Verify real
Netflix → YouTube and YouTube → Netflix shortcut presses afterward. If it does not resolve the traced
failure, restore the saved mode with the same set command; do not assume another device's prior mode.
This exception needs no change to key_filter or the original Home redirect, and no helper rebind or APK update.

Grant the declared location permission only for the original Wi-Fi name display, as upstream's installer does.
No WRITE_SECURE_SETTINGS grant to the app is required unless `restore_key_services` is enabled. Replace only the baseline HomeKeyService entry with
com.nosabecom.auroratv/com.gathin.tvhome.HomeKeyService, preserving all unrelated helpers. Do not run both
redirectors together. Preserve stock_home_redirect=com.google.android.apps.tv.launcherx; `deploy/config.json`
overrides the `config.xml` default (`key_filter=false`) with `key_filter=true` and
`app_keys: ["scan:362:lock"]` so the remote's TV icon button (`KEY_PROGRAM`, scancode 362) locks the TV
immediately without hijacking the native Settings key.
Never disable Google TV/setupwraith or change network, Tailscale, default-HOME priority or streaming state.

Verify APK hash, static wallpaper, Down/Up/Back/Home navigation, original controls, direct Settings,
screenshots and real remote buttons. After a normal reboot verify helper binding and network/VPN connectivity;
an existing Tailscale app launch may be needed to bring its retained connection back. Do not change its account,
routes, preferences or exit-node choice as part of launcher work. Casting troubleshooting is deferred by the owner; do not reopen it during launcher verification.

Rollback restores the exact saved accessibility values to com.gathin.tvhome/.HomeKeyService and starts the
original MainActivity. Both packages stay installed; no data clear, reinstall or network reset is necessary.

### Full-TV PIN lock provisioning and recovery

The top-bar Lock button, Settings hold menu, and Launcher settings manage the 4-digit TV PIN, lock on
startup, inactivity auto-lock (Off / 15m / 30m / 1h / 2h / 3h), screensaver while locked, screensaver
delay, and screensaver style directly on the TV through the Google TV-style dial (`PinLockActivity`) and
`LauncherSettingsActivity`. Keep personal PINs out of Git. `deploy/config.json` enables
`restore_key_services: true` (grant `WRITE_SECURE_SETTINGS` during deployment so `ServiceRepair` can
re-enable `HomeKeyService` after a force stop), while locked-mode screensaver launches the TV's regular
Google TV Ambient Mode screensaver via `com.android.systemui.Somnambulator` (falling back to Aurora's
clock screensaver only where unavailable). While ADB is temporarily enabled during deployment or recovery,
`LockControlReceiver` (protected by `WRITE_SECURE_SETTINGS`, so only `adb shell` can send it) supports
provisioning, configuration, and emergency unlock:

```powershell
# Set a 4-digit PIN, enable lock-on-startup + 1-hour inactivity auto-lock + locked screensaver, and lock immediately:
& $adb -P $adbPort -s $tvDevice shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver -a com.gathin.tvhome.action.SET_PIN --es pin "<4-digit-pin>" --ez lock_on_boot true --ei auto_lock_minutes 60 --ez lock_screensaver true --ez lock true

# Update inactivity auto-lock and screensaver preferences without changing the PIN:
& $adb -P $adbPort -s $tvDevice shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver -a com.gathin.tvhome.action.CONFIGURE --ei auto_lock_minutes 60 --ez lock_screensaver true --ei screensaver_minutes 5 --es screensaver_style wallpaper

# Lock immediately (when a PIN is already set):
& $adb -P $adbPort -s $tvDevice shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver -a com.gathin.tvhome.action.LOCK

# Emergency unlock or PIN clear over ADB:
& $adb -P $adbPort -s $tvDevice shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver -a com.gathin.tvhome.action.UNLOCK
& $adb -P $adbPort -s $tvDevice shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver -a com.gathin.tvhome.action.CLEAR_PIN
```

After final physical verification, close USB/network debugging, revoke ADB trust and verify the network ADB
port is closed from the build host. Preserve private closure evidence. Announce any required normal restart;
never interrupt someone watching without coordinating an available window.
