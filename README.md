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
  - Declares no `INTERNET` permission — all telemetry is stored and processed on-device.
  - Adaptive `WorkManager` polling (7-day rolling Room history), pausing heavy Shizuku dumps when the screen is off.

## Security & Efficiency

- **No shell interpreter (`sh -c`):** Shizuku `UserService` executes only fixed-argv `DiagnosticCommand` enum IDs via `ProcessBuilder` (stderr drained separately) with a hard 4-second subprocess timeout, one persistent 2-thread daemon reader pool, and child reaping.
- **Fail-closed Binder caller verification:** Every `IShellService` call verifies `Binder.getCallingUid()` against `com.pixelstats.app` (both with `Context` and via fixed-argv `cmd package list packages -U --user <id>` fallback, failing closed if identity cannot be established), and `destroy()` permits only Shizuku/root or this app.
- **In-service stream filtering:** `batterystats` is filtered down to the `Estimated power use (mAh):` block, `bluetooth_manager` keeps only device battery/state lines, and `ps` omits CLI arguments and kernel threads inside the shell process before crossing Binder, explicitly marking truncation (including mid-section raw-scan limits).
- **Minimal attack surface & schema safety:** No `INTERNET` permission (verified on both merged release manifest XML and packaged release APK via `aapt2`), `android:allowBackup="false"`, redundant `RECEIVE_BOOT_COMPLETED` removed, `QUERY_ALL_PACKAGES` retained for private sideloaded app-label lookup of `batterystats` UIDs, explicit `<queries>` for Shizuku managers, explicit Room `MIGRATION_1_2` and `MIGRATION_2_3` (per-metric validity flags) with exported schemas, and Gradle 8.13 wrapper pinned with `distributionSha256Sum`. (The three `GlanceAppWidgetReceiver` entries remain `android:exported="true"` for launcher compatibility.)
- **Demand-driven battery discipline:** Foreground polling scales by profile (`Foreground Only`, `Ultra Eco`, `Balanced`, `High Resolution`), diagnostics run only for the active tab or visibly rendered widget modules (ignoring hidden secondary defaults), `FOREGROUND_ONLY` renders widgets from cache without background sampling, `updatePeriodMillis="0"` leaves periodic scheduling solely to WorkManager, and Shizuku auto-unbinds after 90s idle in foreground (avoiding cold-start churn), 10s idle when backgrounded, or immediately on disable/permission loss/screen-off.

## Building

Requires JDK 17+ and Android SDK 36 (`compileSdk = 36`, `minSdk = 35`):

```bash
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
