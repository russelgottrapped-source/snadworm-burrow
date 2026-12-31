# Android Multitool

A Flipper-style multitool for **your own** cards, network and devices you are
authorized to test. Four modules:

| Module | What it does | Galaxy A32 |
|---|---|---|
| **NFC** | Read a tag/card you tap and save it to a local catalog (UID, tech list, NDEF). Read-only — no cloning/emulation. | ✅ works (A32 has NFC) |
| **BT/Wi-Fi scan** | Passively lists nearby BLE + Wi-Fi beacons, remembers what it's seen, flags new/unknown devices. Read-only — never connects, impersonates or interferes. | ✅ works |
| **IR remote** | Transmits consumer-IR codes via `ConsumerIrManager`. | ❌ A32 has **no IR emitter**; inert on this phone. Works on IR-capable phones. |
| **HID keyboard** | Runs a short, user-written keystroke script to a USB HID gadget to automate your own device. Visible/manual only. | ⚠️ needs **root** + `/dev/hidg0`; inert on stock A32. |

Out of scope (declined): license-plate tracking, covert keyboard exfiltration,
BT/Wi-Fi spoofing/impersonation.

## Build
```
# SDK path (local.properties) is generated on the build machine
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Requires JDK 17 and the Android SDK (API 34).
