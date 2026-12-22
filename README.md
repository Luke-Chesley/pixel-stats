# Pixel Stats

A **Material You / Pixel-native** system and power monitor for Google Pixel phones (tailored for **Pixel 11 Pro / Android 17** and compatible with Android 15+), inspired by [mac-stats.com](https://mac-stats.com/).

## Highlights

- **Customizable Home-Screen Widgets (`2×2` primary, plus `4×2` and `4×4`):**
  - Pick any module (**Power Draw, Battery, ODPM Power Rails, Per-App Drain, CPU, RAM, Thermals, Network, Storage, Bluetooth, or Pixel Stats Self-Monitor**).
  - Choose chart style (**Sparkline, Bar Chart, Radial Gauge, Stacked ODPM Rail Breakdown, Stat Grid**), time window (**Live, 1h, 24h, 7d, Since Charge**), aggregation (**Live, Avg, Peak, Total Energy**), and Material You surface tint.
  - Tap any widget to open directly into that module in the full app.
- **Pixel Hardware Power Rails (ODPM):**
  - Reads live hardware power rails via Android 15+ `SystemHealthManager` (`getSupportedPowerMonitors` / `getPowerMonitorReadings`) — works even without Shizuku!
  - Pre-mapped for Pixel 11 Pro (`grizzly`) 32-channel ODPM rails (CPU Big/Mid/Little/DSU, GPU, Tensor TPU, Aurora DSP, OLED Display, Modem/RFFE, Wi-Fi/BT/mmWave, LPDDR/GMC, UFS, Camera, Media, Audio) with auto-discovery fallback for all Pixels.
- **Deep Telemetry via Shizuku (No Root):**
  - Unlocks per-app battery drain (`dumpsys batterystats --charged`), all physical Pixel HAL thermal zones & cooling frequency caps (`dumpsys thermalservice`), live CPU load & top CPU/RAM processes, and connected Bluetooth battery levels.
  - Includes a 5-second bind timeout detector for the known Android 17 official-Shizuku `bindUserService` hang, guiding users to Android 17-compatible Shizuku forks (e.g., `thedjchi/Shizuku` or `Shizuku+`).
- **Built-In Self-Monitor & Battery-Friendly Polling:**
  - Dedicated **Self-Monitor** tracking Pixel Stats' own battery drain (mAh & %), CPU time, wakelock time, average poll duration (ms), Shizuku IPC calls, and Room database footprint.
  - Zero `INTERNET` permission — 100% local and private.
  - Adaptive `WorkManager` polling (7-day rolling Room history), pausing heavy Shizuku dumps when the screen is off.

## Security & Efficiency

- **No shell interpreter (`sh -c`):** Shizuku `UserService` executes only fixed-argv `DiagnosticCommand` enum IDs via `ProcessBuilder` with a hard 4-second subprocess timeout and child reaping.
- **Binder caller verification:** Every `IShellService` call verifies `Binder.getCallingUid()` against `com.pixelstats.app` (and allows `destroy()` only from Shizuku/root or this app).
- **Minimal attack surface:** Zero `INTERNET` permission, `android:allowBackup="false"`, unused permissions removed (`PACKAGE_USAGE_STATS`, `BLUETOOTH_CONNECT`), and widget ownership validated in `WidgetConfigActivity`.
- **Battery & RAM discipline:** Auto-unbinds the Shizuku `uid 2000` process after 20s idle (or immediately when screen-off in background), replaces heavy `dumpsys meminfo` with Toybox `ps -A -o PID,RSS,ARGS`, caches hardware/DB reads, and drops `material-icons-extended` to keep the APK lean.

## Building

Requires JDK 17+ and Android SDK 36 (`compileSdk = 36`, `minSdk = 35`):

```bash
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
