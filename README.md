# Vidda CEC Fix

> Automatic HDMI-CEC / ARC sound recovery daemon for **Hisense / Vidda C2 Ultra** (MT9653, Android 11 / VIDAA) projectors paired with HDMI ARC soundbars (e.g., **Samsung HW-T650**).

[![Build APK](https://github.com/xDarkOne/vidda-cec-fix/actions/workflows/build.yml/badge.svg)](https://github.com/xDarkOne/vidda-cec-fix/actions/workflows/build.yml)
[![Platform](https://img.shields.io/badge/Android%20TV-API%2028%2B-3DDC84?logo=android&logoColor=white)](#compatibility)
[![Size](https://img.shields.io/badge/APK-~45%20KB-blue)](#building)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

**Language:** English | [Русский](README.ru.md)

---

## The Problem

When waking a **Vidda C2 Ultra** (Hisense MT9653, Android 11) from Suspend-to-RAM (STR) sleep — or powering on an HDMI ARC soundbar such as the **Samsung HW-T650** — the soundbar powers on and shows `TV ARC`, volume keys respond, **yet there is no sound**.

Manually power-cycling the soundbar and toggling **HDMI Device Control (CEC)** OFF → ON in projector settings restores sound, until the next sleep/wake cycle.

### Root Cause

Kernel and middleware diagnostics (`dmesg`, `/proc/interrupts`, `dumpsys`) revealed two interacting bugs below the Android audio layer:

1. **MT9653 `MI_CEC` interrupt storm:** When the soundbar wakes and initiates HDMI ARC negotiation, the MediaTek kernel CEC ISR (`IRQ 93: [irq/93-MI_CEC]`) gets stuck firing ~4 times/sec with:
   ```text
   <MI3_ERR>MI_OS_SetEvent[1666]: Invalid range!
   ```
   Because CEC RX events fail to reach Hisense's `hstvos` middleware, the ARC handshake stalls.
2. **Soundbar ARC timeout window:** ARC soundbars like the Samsung HW-T650 only accept ARC re-initiation for ~10–15 seconds after powering on. Resetting HDMI CEC *after* that window silences `MI_CEC` but leaves the soundbar's ARC receiver un-latched. Resetting HDMI CEC **within 3–8 seconds** of storm onset cleanly re-initializes `MI_CEC` and completes the ARC handshake automatically.

---

## How It Works

```mermaid
flowchart LR
    CB["Cold Reboot?<br/>(new /proc/sys/kernel/random/boot_id)"] -- "Yes" --> SB["/dev/mik!cec JNI → LA 5<br/>CEC Standby (6s) → Wake"]
    SB --> A
    A["Projector wakes / Soundbar powers on"] --> B{"MI_CEC IRQ storm?<br/>/proc/interrupts ≥3/s → ≥2/s"}
    B -- "No (healthy)" --> C["Do nothing (zero audio blip)"]
    B -- "Yes (stuck handshake)" --> D["Wait 2s (golden window)"]
    D --> E["Binder IPC → com.jamdeo.tv.service<br/>hsTVsetCecEnableInfo(1, 0) [OFF]"]
    E --> F["Sleep 4s"]
    F --> G["hsTVsetCecEnableInfo(1, 1) [ON]"]
    G --> H["MI_CEC resets (0 IRQ/s)<br/>ARC audio restored"]
```

- **Zero external dependencies (~45 KB APK):** Built directly with JDK + Android SDK + `clang`/`lld` (no Gradle, no Android NDK, no root required).
- **Direct Hisense Binder IPC:** Binds to `com.jamdeo.tv.service/.SystemService` and invokes `ISystemRemoteService.invokeTvMethod` (transaction `0x40`) for `hsTVgetCecEnableInfo` and `hsTVsetCecEnableInfo` — the exact same call made by system `TvSettings`.
  - Respects user preference: if Master HDMI CEC (`bit 0`) is manually turned OFF, the service does nothing.
  - Preserves all 6 CEC sub-switches (`bitmask` intact).
- **Automatic Cold-Boot Soundbar Recovery (v2.2+):**
  - After a full cold reboot (~30–35s Android boot), soundbars like the HW-T650 have already closed their ~15s initial ARC handshake window.
  - A tiny freestanding ARM64 JNI bridge (`libmikcec.so`, ~4 KB) talks directly to `/dev/mik!cec` (`MI_CEC_GetHandle`, `MI_CEC_SendTxPolling`, `MI_CEC_SendTxMsg`).
  - Cold reboots are distinguished from STR wakes with 100% accuracy via `/proc/sys/kernel/random/boot_id` + `/proc/uptime`.
  - On a genuine cold boot (once `sys.boot_completed == 1` and Audio System LA `5` responds to CEC poll), the daemon sends CEC `<Standby>` (`0x36`), waits 6 seconds, and wakes the soundbar via `<System Audio Mode Request>` (`0x70`) + `<User Control Pressed: Power On>` (`0x44 0x6D`) — opening a fresh ARC window that the `MI_CEC` storm monitor immediately catches and completes.
- **Sleeping Soundbar Wake Nudge & Fallback Retry (v2.3+):**
  - If the soundbar fails to wake after STR standby (no `MI_CEC` storm within 16s and either audio fell back off ARC or zero CEC activity occurred), the daemon sends a **discrete CEC Wake** (`0x70` + `0x44 0x6D` + `0x45`, never `Standby`) so a sleeping soundbar wakes and latches onto ARC without disturbing an already-working one.
  - If a normal HDMI CEC reset fails to silence `MI_CEC` (`irqDeltaAfter >= 2`), the daemon automatically performs one rate-limited fallback soundbar power-cycle (`Standby` → 6s → `Wake`) to re-open a fresh ARC window.
- **Zero false positives:** Only triggers when `/proc/interrupts` shows a sustained `MI_CEC` interrupt storm for 2 consecutive seconds (`≥ 3/s` then `≥ 2/s`). Normal volume presses or healthy wake-ups are ignored.
- **Survives Hisense STR Standby & Cold Boot (no root!):**
  - On STR sleep, `HisensePowerManagerService.killApp()` force-stops third-party apps (setting `stopped=true` and stripping `AccessibilityService`), **only if** `PackageManager.getPackageInfo(processName, 0)` succeeds.
  - Running the entire app in `android:process=":daemon"` (`dev.vidda.cecfix:daemon`) causes `getPackageInfo("dev.vidda.cecfix:daemon")` to throw `NameNotFoundException`, so Hisense only performs a soft process kill. Android's `AccessibilityManagerService` immediately rebinds `CecFixAccessibilityService` (~1s later) and keeps the monitor alive across both STR sleep and full cold reboots.
  - On cold boot, the monitor waits for `sys.boot_completed == 1` before touching CEC so it never collides with `TVServices` startup.

---

## Installation

### Prerequisites
- ADB enabled on the projector (default port `5555`).
- `adb` installed on your computer.
- Either download `vidda-cec-fix.apk` from [GitHub Actions artifacts](https://github.com/xDarkOne/vidda-cec-fix/actions/workflows/build.yml) or build it locally.

### One-Command Install

```bash
./install.sh <projector-ip>
```

The script automatically:
1. Builds `vidda-cec-fix.apk` if not already built.
2. Connects via `adb connect <projector-ip>:5555` and installs the APK.
3. Adds `dev.vidda.cecfix` to the Doze whitelist.
4. Safely appends `CecFixAccessibilityService` to `enabled_accessibility_services` without removing existing services.
5. Verifies the `dev.vidda.cecfix:daemon` process and monitor thread are active.

### Manual Install

```bash
adb connect <projector-ip>:5555
adb -s <projector-ip>:5555 install -r vidda-cec-fix.apk
adb -s <projector-ip>:5555 shell dumpsys deviceidle whitelist +dev.vidda.cecfix

# Enable AccessibilityService while preserving existing services
CUR=$(adb -s <projector-ip>:5555 shell settings get secure enabled_accessibility_services | tr -d '\r\n')
adb -s <projector-ip>:5555 shell settings put secure enabled_accessibility_services "${CUR}:dev.vidda.cecfix/dev.vidda.cecfix.CecFixAccessibilityService"
adb -s <projector-ip>:5555 shell settings put secure accessibility_enabled 1
```

---

## Building Locally

Requires **JDK 8+**, **Android SDK** (`build-tools` + `platforms/android-30`), and **`clang` + `lld`** (no Android NDK required).

```bash
./build.sh
```

`build.sh` auto-detects `ANDROID_HOME` / `ANDROID_SDK_ROOT` and `JAVA_HOME`, compiles Java + freestanding `libmikcec.so`, and signs `vidda-cec-fix.apk` (~45 KB).

---

## TV UI & ADB Controls

The app includes a lightweight D-pad-friendly TV interface (**Vidda CEC Fix**):
- **Reset HDMI CEC Now** — manual one-click CEC OFF/ON reset.
- **Restart Soundbar** — power-cycles the ARC soundbar via HDMI-CEC (`Standby` → 6s → `Wake`) and lets the storm monitor complete the ARC handshake.
- **Auto-Fix: ON / OFF** — toggle automatic storm recovery.
- **Cold Boot Cycle: ON / OFF** — toggle automatic soundbar power-cycle after full cold reboots.
- **Check Status** — refresh live CEC bitmask, `MI_CEC` IRQ counter, LA 5 CEC poll status, and `AudioManager` state.
- Live rolling log viewer (useful on Hisense firmware where `logd` is disabled by default).

### ADB Diagnostics & Tuning

```bash
# Inspect live status & rolling logs (works even when logd is stopped)
adb -s <projector-ip>:5555 shell dumpsys activity service dev.vidda.cecfix/.CecFixService

# Trigger a manual CEC reset immediately
adb -s <projector-ip>:5555 shell am start-foreground-service \
  -n dev.vidda.cecfix/.CecFixService -a dev.vidda.cecfix.ACTION_FIX_NOW

# Power-cycle the soundbar via HDMI-CEC + auto-recover ARC
adb -s <projector-ip>:5555 shell am start-foreground-service \
  -n dev.vidda.cecfix/.CecFixService -a dev.vidda.cecfix.ACTION_CYCLE_SOUNDBAR

# Tune timings on the fly (defaults: pre_delay_ms=2000, toggle_off_ms=4000, soundbar_standby_ms=6000)
adb -s <projector-ip>:5555 shell am start-foreground-service \
  -n dev.vidda.cecfix/.CecFixService -a dev.vidda.cecfix.ACTION_CONFIG \
  --ei pre_delay_ms 2000 --ei toggle_off_ms 4000 --ei soundbar_standby_ms 6000 \
  --ez enabled true --ez cold_boot_cycle true
```

---

## Compatibility

- **Tested hardware:** Vidda C2 Ultra (`Hisense/VIDAA_TV/MT9653`, Android 11) + Samsung HW-T650 (HDMI ARC).
- Likely compatible with other **Hisense / Vidda MT9653** projectors and TVs running Android 11 with `com.jamdeo.tv.service` and the MediaTek `MI_CEC` kernel driver (`/dev/mik!cec`).

---

## Project Structure

```text
.
├── AndroidManifest.xml
├── build.sh                                         # Zero-Gradle / zero-NDK APK build script
├── install.sh                                       # One-command ADB installer & setup
├── jni/
│   └── mikcec.c                                     # Freestanding ARM64 JNI bridge to /dev/mik!cec
├── res/
│   ├── values/strings.xml
│   └── xml/accessibility_service_config.xml         # Zero-event persistence service config
└── src/dev/vidda/cecfix/
    ├── HisenseTvBridge.java                         # Binder IPC to com.jamdeo.tv.service + /proc/interrupts
    ├── MikCecNative.java                            # JNI wrapper for direct HDMI-CEC Standby/Wake frames
    ├── CecFixService.java                           # Foreground MI_CEC storm monitor & cold-boot recovery
    ├── CecFixAccessibilityService.java              # Keeps :daemon alive across STR sleep & cold boot
    ├── BootReceiver.java                            # ADB/boot intent forwarding
    └── MainActivity.java                            # TV D-pad UI & live log viewer
```

## License

[MIT](LICENSE)
