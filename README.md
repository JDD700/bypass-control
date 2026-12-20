# Bypass Control

<img src="assets/icon.png" width="84" alt="Bypass Control icon">

**Run your Samsung Galaxy phone directly off the charger — on your schedule, at your battery %, in any app, with no root.**

### What is bypass charging, and why would you want it?

Normally, plugging in your phone keeps charging the battery until it hits 100%. With **bypass (pass-through) charging**, once your battery reaches a % you choose, power flows straight from the wall charger to the phone — **skipping the battery completely**.

Samsung already built this feature into modern Galaxy phones (*Pause USB PD charging*, backed by a hidden `pass_through` system setting), but locked it inside **Game Booster** so it only works while a game is open. **Bypass Control** unlocks and automates it everywhere.

- **Less battery wear & heat:** Sitting plugged in at 100% for hours creates heat and constant tiny top-up charges that age lithium batteries fastest. Bypass charging lets the battery rest and stay cool.
- **Great for everyday plug-in use:** Desk work, overnight charging, hot climates, car navigation/dashcam, or using your phone as a hotspot.
- **Lightweight & private:** Free, open source, ~90 KB, no root, no ads, and no internet or location permissions.

## Features

- **Schedule + battery %:** Pick a daily time window (overnight schedules work too) and one battery % — below it your phone charges normally; at or above it, bypass turns on and the phone runs off the charger.
- **Hard Cap (80–95%):** An optional ceiling (default 95%) that stops charging in *every* mode, even when the app is set to Off.
- **At-a-glance status & quick toggle:** Blue card/notification = bypass ON (running off charger); black = charging or off. Switch **Auto / Off** directly from the notification shade.
- **Self-healing recovery:** Monitors battery current so if the charger or phone drops out of bypass — or if deep sleep prevents charging from resuming after your window ends — it automatically toggles `pass_through` to recover without waking your screen. Automatically skips wireless charging pads (bypass only works over USB-C).
- **Direct write + Shizuku backup:** Works on its own with no helper app on phones that permit direct writes (survives reboots). If your phone's firmware blocks direct writes, it includes a **Shizuku** fallback (a helper app that grants ADB-level permission without root).

## What you need

- A **Samsung Galaxy phone** that supports hardware bypass (`pass_through` — typically Galaxy S22+ / Z Fold / Z Flip flagships; tested on Z Fold 8). The app's built-in **Setup Check** will tell you if your device is supported.
- A **25 W+ USB-PD PPS wall charger** (for example, Samsung's 25W or 45W *Super Fast Charger*), with **Fast charging** turned on (*Settings → Battery → Charging settings*) and battery above **20%**. Standard bricks, laptop USB ports, and wireless pads cannot engage USB-PD bypass.
- Recommended: turn off Samsung's built-in **Battery Protection** so two charge limiters aren't fighting each other.

## How to Install

> **Why you can't just tap the APK to install it on Android 14+:** To change Samsung's hidden `pass_through` setting directly without root or extra apps, Bypass Control intentionally targets an older Android compatibility level (`targetSdk 22`). As a safety default, Android 14+ blocks normal tap-installs of older-target APKs (*"App not installed as app isn't compatible with your phone"*). Installing once via **Option A (computer)** or **Option B (on-device, no computer)** tells Android to allow this install.

First, download the latest APK (e.g. `BypassControl-v1.10.0.apk`) from **[Releases](https://github.com/JDD700/bypass-control/releases)**.

### Option A — Using a computer (ADB)

1. On your phone: enable **Developer options** (*Settings → About phone → Software information → tap Build number 7 times*), turn on **USB debugging**, connect to your computer, and tap **Allow** on the phone prompt.
2. Using [ADB (Android Platform Tools)](https://developer.android.com/tools/releases/platform-tools) in the folder with the APK, run:
   ```bash
   adb install -r --bypass-low-target-sdk-block BypassControl-v1.10.0.apk
   ```
   *(Windows PowerShell: `.\adb install -r --bypass-low-target-sdk-block "C:\path\to\BypassControl-v1.10.0.apk"`. The `-r` flag lets you install future updates while keeping your settings.)*

### Option B — On your phone, no computer needed

1. Install **[Shizuku](https://shizuku.rikka.app/)** (lets apps run ADB-level commands on your phone without a PC) and **[Install with Options](https://github.com/zacharee/InstallWithOptions)** (an open-source installer that can pass the older-SDK install flag).
2. Open **Shizuku** and start it using its built-in **Wireless debugging** guide (no computer needed).
3. Open **Install with Options**, grant it Shizuku access, check **Bypass Low Target SDK Block**, pick `BypassControl-v1.10.0.apk`, and tap **Install**.
   *(If your phone passes the Direct write check below, you only needed Shizuku for this install — Bypass Control will keep working across reboots even with Shizuku stopped or uninstalled.)*

## One-Time Setup

1. Open **Bypass Control** and tap **OK** on Android's one-time *"built for an older version of Android"* popup.
2. In **SETUP CHECK**, tap **Run check** — it flips `pass_through` on and back off to verify your phone actually accepts writes.
3. Grant the reliability permissions from the **Log** card at the bottom:
   - **Modify system settings** → allow (lets the app change system settings).
   - **Allow background run** → allow (keeps Samsung from putting the app to sleep; also keep it out of *Deep sleeping apps*).
   - Recommended via ADB (one time; blank output means success):
     ```bash
     adb shell pm grant com.pooh.passcontrol android.permission.WRITE_SECURE_SETTINGS
     ```
4. Tap **Run check** again:
   - **READY (Direct write path)** → you're all set. Choose your time window, battery %, and Hard Cap.
   - **NOT READY (direct write failed)** → your phone's firmware blocks direct writes. Start **Shizuku**, tap **Shizuku permission** → **Use Shizuku** → **Run check**. *(In Shizuku mode, Shizuku has to be started again after each phone reboot; Direct mode does not.)*

Safety rails: unplugging always resets bypass off (`pass_through = 0`), and bypass will never turn on below 25%.

## Troubleshooting

| Symptom | Cause & fix |
|---|---|
| Write test fails (Direct path) | Complete the One-Time Setup grants and re-test; if it still fails, switch to **Use Shizuku** in Setup Check. |
| Bypass ON, but % keeps rising | Your charger isn't a 25 W+ USB-PD PPS charger (e.g. Samsung Super Fast Charger), or **Fast charging** is off in Samsung Battery settings. |
| Bypass ON, but % drains | The charger/cable can't keep up with power draw — use a stronger PPS charger or better cable. |
| Drops out with screen off / didn't charge overnight | Built-in dropout recovery and deep-sleep checks handle this automatically. Make sure **Background run** and **Exact alarms** show allowed in Setup Check. |
| Stops working after a phone reboot | In Shizuku mode, open Shizuku and start it again after rebooting (Direct mode survives reboots on its own). |

## Uninstall

Switch the app to **Off** (this cleanly turns bypass off), then uninstall normally. Optional extra check via ADB: `adb shell settings put system pass_through 0`.

## Build from source

Requires JDK 17+ and Android SDK (`platforms/android-34`, `build-tools/34.0.0`) via `JAVA_HOME` / `ANDROID_SDK_ROOT` (or under `./tools/`). Fetches the Shizuku 12.2.0 libraries automatically on first build:

```bash
# Linux / macOS
./build-manual.sh

# Windows PowerShell
powershell -ExecutionPolicy Bypass -File .\build-win.ps1
```

## Disclaimer & License

Use at your own risk. Bypass charging is a built-in hardware feature of your phone; this app only automates its `pass_through` setting. Not affiliated with Samsung. MIT — see [LICENSE](LICENSE).
