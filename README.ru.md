# Vidda CEC Fix

> Автоматическое восстановление звука по HDMI-CEC / ARC для проекторов **Hisense / Vidda C2 Ultra** (MT9653, Android 11 / VIDAA) в связке с саундбарами по HDMI ARC (проверено на **Samsung HW-T650**).

[![Build APK](https://github.com/xDarkOne/vidda-cec-fix/actions/workflows/build.yml/badge.svg)](https://github.com/xDarkOne/vidda-cec-fix/actions/workflows/build.yml)
[![Platform](https://img.shields.io/badge/Android%20TV-API%2028%2B-3DDC84?logo=android&logoColor=white)](#совместимость)
[![Size](https://img.shields.io/badge/APK-~25%20KB-blue)](#сборка)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

**Язык:** [English](README.md) | Русский

---

## Проблема

При выходе **Vidda C2 Ultra** (Hisense MT9653, Android 11) из быстрого сна (STR) или при включении саундбара по HDMI ARC (например, **Samsung HW-T650**) саундбар включается, показывает `TV ARC`, реагирует на регулировку громкости с пульта проектора, **но звука нет**.

Вручную помогает выключить-включить саундбар и передернуть переключатель **HDMI Device Control (CEC)** (выкл → вкл) в настройках проектора — до следующего сна.

### Причина

Диагностика ядра и системных сервисов (`dmesg`, `/proc/interrupts`, `dumpsys`) показала две взаимосвязанные проблемы ниже Android-слоя:

1. **Шторм прерываний `MI_CEC` на MT9653:** когда саундбар просыпается и инициирует ARC handshake, обработчик прерывания CEC в ядре MediaTek (`IRQ 93: [irq/93-MI_CEC]`) зацикливается (~4 раза в секунду) с ошибкой:
   ```text
   <MI3_ERR>MI_OS_SetEvent[1666]: Invalid range!
   ```
   События CEC не доходят до middleware Hisense (`hstvos`), и согласование ARC зависает.
2. **Окно согласования ARC у саундбара:** Samsung HW-T650 принимает инициализацию ARC только в течение **~10–15 секунд** после включения. Если сбросить HDMI CEC позже, шторм `MI_CEC` прекращается, но аудиопоток саундбар уже не подхватывает. Если же программно передернуть HDMI CEC **в первые 3–8 секунд** после начала шторма — драйвер `MI_CEC` чисто переинициализируется, и звук появляется автоматически.

---

## Как это работает

```mermaid
flowchart LR
    A["Проектор проснулся / Саундбар включился"] --> B{"Шторм MI_CEC?<br/>/proc/interrupts ≥3/с → ≥2/с"}
    B -- "Нет (всё ок)" --> C["Ничего не делает (звук не прерывается)"]
    B -- "Да (завис handshake)" --> D["Пауза 2 сек (попадание в окно)"]
    D --> E["Binder IPC → com.jamdeo.tv.service<br/>hsTVsetCecEnableInfo(1, 0) [OFF]"]
    E --> F["Пауза 4 сек"]
    F --> G["hsTVsetCecEnableInfo(1, 1) [ON]"]
    G --> H["MI_CEC сброшен (0 IRQ/с)<br/>Звук по ARC восстановлен"]
```

- **Крошечный APK (~25 КБ), без root и сторонних библиотек:** собирается напрямую через JDK + Android SDK (`javac`, `d8`, `aapt2`, `apksigner`).
- **Прямой Binder IPC к `com.jamdeo.tv.service`:** вызывает `ISystemRemoteService.invokeTvMethod` (транзакция `0x40`) для `hsTVgetCecEnableInfo` и `hsTVsetCecEnableInfo` — ровно то же самое, что делает штатный экран настроек.
  - Если HDMI CEC выключен пользователем вручную (`bit 0 == 0`), сервис ничего не трогает.
  - Все 6 подпереключателей CEC (`bitmask`) сохраняются без изменений.
- **Без ложных срабатываний:** срабатывает только при устойчивом шторме `MI_CEC` 2 секунды подряд (`≥ 3/с`, затем `≥ 2/с`). Обычная регулировка громкости и штатные пробуждения игнорируются.
- **Переживает STR-сон Hisense и холодную перезагрузку (без root):**
  - При уходе в STR-сон `HisensePowerManagerService.killApp()` вызывает `forceStopPackage()` для сторонних приложений (выставляя `stopped=true` и отключая `AccessibilityService`), **только если** `PackageManager.getPackageInfo(processName, 0)` находит пакет по имени процесса.
  - Вынос приложения в `android:process=":daemon"` (`dev.vidda.cecfix:daemon`) приводит к `NameNotFoundException` в `getPackageInfo()`, поэтому Hisense делает лишь мягкий `killApplicationProcess`, а `AccessibilityManagerService` через ~1 секунду сам переподнимает `CecFixAccessibilityService` и после STR-сна, и после полной перезагрузки.
  - При холодной загрузке монитор ждёт `sys.boot_completed == 1`, чтобы не конфликтовать со стартом `TVServices`.

---

## Установка

### Быстрая установка одной командой

```bash
./install.sh <IP-проектора>
```

Скрипт сам:
1. Соберёт `vidda-cec-fix.apk` (если ещё не собран).
2. Подключится по `adb connect <IP>:5555` и установит APK.
3. Добавит `dev.vidda.cecfix` в белый список Doze.
4. Аккуратно добавит `CecFixAccessibilityService` в `enabled_accessibility_services` (сохраняя все уже включённые сервисы).
5. Проверит, что процесс `dev.vidda.cecfix:daemon` и монитор запущены.

### Ручная установка

```bash
adb connect <IP-проектора>:5555
adb -s <IP-проектора>:5555 install -r vidda-cec-fix.apk
adb -s <IP-проектора>:5555 shell dumpsys deviceidle whitelist +dev.vidda.cecfix

CUR=$(adb -s <IP-проектора>:5555 shell settings get secure enabled_accessibility_services | tr -d '\r\n')
adb -s <IP-проектора>:5555 shell settings put secure enabled_accessibility_services "${CUR}:dev.vidda.cecfix/dev.vidda.cecfix.CecFixAccessibilityService"
adb -s <IP-проектора>:5555 shell settings put secure accessibility_enabled 1
```

---

## Сборка

Нужны **JDK 8+** и **Android SDK** (`build-tools` + `platforms/android-30`):

```bash
./build.sh
```

---

## Интерфейс и управление через ADB

На проекторе доступно простое окно **Vidda CEC Fix** с навигацией с пульта:
- **Reset HDMI CEC Now** — ручной сброс HDMI CEC в один клик.
- **Auto-Fix: ON / OFF** — включение/выключение автовосстановления.
- **Check Status** — проверка битовой маски CEC, счётчика `MI_CEC` и состояния `AudioManager`.
- Просмотр последних записей лога прямо на экране (удобно, т.к. `logd` на прошивках Hisense отключён).

```bash
# Проверить статус и логи сервиса с ПК
adb -s <IP-проектора>:5555 shell dumpsys activity service dev.vidda.cecfix/.CecFixService

# Принудительно запустить сброс CEC
adb -s <IP-проектора>:5555 shell am start-foreground-service \
  -n dev.vidda.cecfix/.CecFixService -a dev.vidda.cecfix.ACTION_FIX_NOW

# Изменить тайминги на лету (по умолчанию: pre_delay_ms=2000, toggle_off_ms=4000)
adb -s <IP-проектора>:5555 shell am start-foreground-service \
  -n dev.vidda.cecfix/.CecFixService -a dev.vidda.cecfix.ACTION_CONFIG \
  --ei pre_delay_ms 2000 --ei toggle_off_ms 4000 --ez enabled true
```

---

## Совместимость

- **Проверено на:** Vidda C2 Ultra (`Hisense/VIDAA_TV/MT9653`, Android 11) + Samsung HW-T650 (HDMI ARC).
- Должно работать и на других проекторах/ТВ **Hisense / Vidda на MT9653** (Android 11) с сервисом `com.jamdeo.tv.service` и драйвером `MI_CEC`.

> **Примечание о полном холодном ребуте:** раз в 15 циклов STR (или после отключения питания) проектор делает полную холодную загрузку (~30–35 сек). Если за это время саундбар успел закрыть своё 15-секундное окно ARC, достаточно просто выкл/вкл саундбар с пульта — `Vidda CEC Fix` через 2 секунды сам поймает шторм `MI_CEC` и переключит HDMI CEC без захода в меню проектора.

## Лицензия

[MIT](LICENSE)
