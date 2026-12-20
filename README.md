# Bypass Control

<img src="assets/icon.png" width="84" alt="Bypass Control icon">

**Scheduled USB-PD bypass charging for Samsung Galaxy phones — outside of games, with no root.**

Samsung already built hardware bypass charging (*Pause USB PD charging*) into modern Galaxy phones, but locked it inside Game Booster so it only works while a game is open. **Bypass Control** automates Samsung's `pass_through` switch on your schedule and at your chosen battery percentage: once your phone hits your target %, it stops charging the battery and runs directly off the wall charger instead.

**Why use it?** Sitting plugged in at 100% ages lithium batteries fastest through heat, high voltage, and constant trickle micro-cycles. Bypass Control keeps your phone cool and lets the battery rest when plugged in at a desk, overnight, in a hot car, or as a hotspot. Free, open source, ~90 KB, no root, no ads, no network/location permissions.

## Features

- **Schedule + charge threshold:** Inside your time window (including overnight windows), charges below your target % and switches to bypass at or above it.
- **Hard Cap (80–95%):** Optional ceiling (default 95%) that stops charging in every mode, even Off.
- **Simple Auto | Off control:** Blue card/notification = bypass ON, black = charging/off. Toggle right from the persistent notification.
- **Automatic recovery:** Detects hardware bypass dropouts by battery current and runs a `0 → 4 s → 1` toggle recovery; verifies wired Auto OFF writes in deep sleep with a screen-off-safe `1 → 6 s → 0` pulse and 15-minute recheck backup; skips wireless-only pads automatically.
- **Direct write + Shizuku fallback:** Works directly with no helper app on phones that permit legacy `targetSdk 22` writes, with a built-in Shizuku fallback if your firmware blocks direct writes.

## Requirements

- A Samsung Galaxy phone that exposes the `pass_through` switch (typically Galaxy S22+ / Z Fold / Z Flip flagships; tested on Z Fold 8).
- A **25 W+ USB-PD PPS wall charger**, **Fast charging** enabled in Samsung Battery settings, and battery above **20%** (Samsung's hardware requirement — PC USB ports and wireless pads cannot bypass).
- Recommended: turn off Samsung's built-in **Battery Protection** so two limiters don't fight each other.

## How to Install

> **Why tapping the APK fails on Android 14+:** Bypass Control intentionally targets API 22 (`targetSdk 22`) so Direct writes work without keeping Shizuku running. Android 14+ blocks normal tap-installs of `targetSdk < 23` APKs (*"app isn't compatible with your phone"*), so install using **Option A** or **Option B** below.

1. Download the latest APK (e.g. `BypassControl-v1.10.0.apk`) from **[Releases](https://github.com/JDD700/bypass-control/releases)**.

### Option A — From a computer (ADB)

1. Enable **Developer options** and **USB debugging** on your phone and connect it via USB.
2. Run:
   ```bash
   adb install -r --bypass-low-target-sdk-block BypassControl-v1.10.0.apk
   ```
   *(PowerShell: `.\adb install -r --bypass-low-target-sdk-block "C:\path\to\BypassControl-v1.10.0.apk"` — `-r` preserves settings on updates.)*

### Option B — On-device, no computer

1. Install **[Shizuku](https://shizuku.rikka.app/)** and **[Install with Options](https://github.com/zacharee/InstallWithOptions)**.
2. Start **Shizuku** via **Wireless debugging** (in-app pairing guide).
3. Open **Install with Options**, check **Bypass Low Target SDK Block**, pick `BypassControl-v1.10.0.apk`, and tap **Install**.
   *(If your phone passes the Direct write test below, you don't need Shizuku running afterward.)*

## One-Time Setup

1. Open **Bypass Control** and tap **OK** on Android's one-time *"built for an older version of Android"* dialog.
2. In **SETUP CHECK**, tap **Run check** (flips `pass_through` and verifies readback).
3. Grant the reliability permissions from the **Log** card at the bottom:
   - Tap **Modify system settings** → allow.
   - Tap **Allow background run** → allow (and keep the app out of Samsung's deep-sleeping apps list).
   - Optional/recommended via ADB:
     ```bash
     adb shell pm grant com.pooh.passcontrol android.permission.WRITE_SECURE_SETTINGS
     ```
4. Re-run **Run check**:
   - **READY (Direct write path)** → you're done. Set your window, threshold, and Hard Cap.
   - **NOT READY (direct write failed)** → your firmware blocks direct writes. Start **Shizuku**, tap **Shizuku permission** → **Use Shizuku** → **Run check**. *(In Shizuku mode, Shizuku must be started again after each reboot.)*

Unplugging always resets `pass_through` to `0`, and bypass never enables below 25%.

## Troubleshooting

| Symptom | Fix |
|---|---|
| Write test fails (Direct) | Finish the Setup grants and re-test; if it still fails, switch to **Use Shizuku** in Setup Check. |
| Bypass ON, but % keeps rising | Charger isn't 25 W+ USB-PD PPS, or Samsung **Fast charging** is off. |
| Bypass ON, but % drains | Charger/cable can't cover current draw — use a stronger PPS charger. |
| Drops off with screen off / didn't charge after window | Built-in watchdog, current-first dropout recovery, and deep-sleep recheck/OFF-pulse handle this automatically. Verify **Background run** and **Exact alarms** are allowed in Setup Check. |
| Stops working after reboot | In Shizuku mode, restart Shizuku after rebooting (Direct mode survives reboots automatically). |

## Uninstall

Switch mode to **Off** in the app, then uninstall normally (optional belt-and-braces: `adb shell settings put system pass_through 0`).

## Build from source

Requires JDK 17+ and Android SDK (`platforms/android-34`, `build-tools/34.0.0`) via `JAVA_HOME` / `ANDROID_SDK_ROOT` (or under `./tools/`). Fetches Shizuku 12.2.0 jars automatically on first build:

```bash
# Linux / macOS
./build-manual.sh

# Windows PowerShell
powershell -ExecutionPolicy Bypass -File .\build-win.ps1
```

## Disclaimer & License

Use at your own risk. Bypass charging is a vendor feature; this app only automates its `pass_through` setting. Not affiliated with Samsung. MIT — see [LICENSE](LICENSE).
