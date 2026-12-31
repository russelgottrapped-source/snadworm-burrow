# Nearby-device monitoring & security-audit toolkit

A reference list of open-source / widely-documented tools for **discovering, fingerprinting, tagging and tracking nearby devices to find security flaws** — on networks and hardware **you own or are explicitly authorized to test**, and for **spotting devices watching you** (counter-surveillance).

> ⚠️ **Authorized use only.** Scanning, probing or tracking devices, networks or people you don't own or have written permission to test is illegal in most places. Everything below is for auditing your own gear, authorized pentests/CTFs, and detecting trackers near you. This app stays on the read-only / defensive side of that line.

---

## 1. Bluetooth / BLE
| Tool | Platform | What it's for |
|---|---|---|
| **nRF Connect** (Nordic) | Android/iOS/desktop | Scan, fingerprint and enumerate BLE services/characteristics; test your own peripherals. |
| **BlueZ** (`bluetoothctl`, `btmgmt`, `hcitool`) | Linux | Low-level BT stack: enumerate, inspect, log. |
| **Bettercap** (BLE module) | Linux | Recon + security testing of BLE devices you control. |
| **Sniffle** + TI CC1352 | Linux + HW | Open-source BLE sniffer, follows connections across channels. |
| **Ubertooth One** | HW + host | Classic BT/BLE RF sniffing and monitoring. |
| **BLE Radar / nRF Sniffer** | Android / Wireshark | Live advertisement capture and RSSI proximity (what this app's Locate does). |

## 2. Wi-Fi
| Tool | Platform | What it's for |
|---|---|---|
| **Kismet** | Linux/macOS | Passive wireless IDS: discovers APs/clients, flags rogue/new devices, logs over time. |
| **Wireshark / tshark** | all | Deep packet inspection of your own traffic. |
| **Aircrack-ng suite** (`airodump-ng`, `airmon-ng`) | Linux | Monitor-mode capture, AP/client enumeration, WPA audit of your own net. |
| **nmap** | all | Host discovery + service/OS fingerprinting on your LAN. |
| **Bettercap** | Linux | Wi-Fi recon, de-auth testing, net probing (authorized only). |
| **WiGLE** | Android/web | Wardriving DB — identify/catalog APs by BSSID & location. |
| **Acrylic / WiFiAnalyzer** | Windows/Android | Channel, signal and BSSID mapping for your area. |

## 3. NFC / RFID
| Tool | Platform | What it's for |
|---|---|---|
| **libnfc / nfc-tools** | Linux | Read/inspect tags, dump UIDs, tech lists, lock bytes. |
| **NFC Tools** (wakdev) | Android | Read tag type, UID, memory, lock/read-only state — great for the wallet. |
| **MIFARE Classic Tool (MCT)** | Android | Audit MIFARE Classic sector/key security on your own cards. |
| **Proxmark3** | HW + host | The reference RFID/NFC research platform (HF+LF), cloning/analysis of your own tags. |
| **ChameleonMini / Tiny** | HW | Emulate/analyze 13.56 MHz tags for testing. |
| **TagMo** | Android | Amiibo-specific NFC (NTAG215). *Held for now — GPL-3.0 + needs Nintendo keys; see note below.* |

## 4. Network & device discovery
| Tool | Platform | What it's for |
|---|---|---|
| **nmap / Zenmap** | all | The standard for host + port + service discovery. |
| **arp-scan / netdiscover** | Linux | Fast layer-2 enumeration of everything on your LAN. |
| **Fing** | Android/iOS/desktop | Friendly "who's on my network", new-device alerts, open-port checks. |
| **masscan** | Linux | Very fast large-range scanning (authorized ranges only). |
| **Angry IP Scanner** | all | Lightweight cross-platform host sweeper. |

## 5. RF / SDR (beyond BT/Wi-Fi)
| Tool | Platform | What it's for |
|---|---|---|
| **RTL-SDR + GQRX / SDR#** | cheap HW | Listen across the RF spectrum; find beacons/transmitters. |
| **HackRF One + GNU Radio** | HW | Wide-band TX/RX research platform. |
| **Universal Radio Hacker (URH)** | desktop | Reverse-engineer unknown wireless protocols (remotes, sensors). |
| **Flipper Zero** | HW | Sub-GHz, NFC, RFID, IR, BadUSB, BLE in one device — the closest hardware analog to this app. |

## 6. Counter-surveillance (find a device watching *you*)
| Tool | Platform | What it's for |
|---|---|---|
| **AirGuard** (open source) | Android | Detects AirTags/BLE trackers following you over time. |
| **Apple Tracker Detect** | Android | Scan for nearby AirTags. |
| **Android "Unknown tracker alerts"** | built-in | Settings → Safety & emergency → automatic tracker warnings. |
| **Google Find Hub** (ex Find My Device) | Android | Locate your *own* lost phone/tags. |
| **This app's Locate** | Android | Walk-toward RSSI "hotter/colder" meter for any BLE/Wi-Fi device you pick. |

## 7. All-in-one platforms / firmware
- **Kali NetHunter** — Android pentest ROM/overlay (Wi-Fi, BT, HID, SDR).
- **Pwnagotchi** — AI-driven Wi-Fi handshake auditing (your own nets).
- **ESP32 Marauder** — cheap ESP32 Wi-Fi/BLE recon firmware.
- **Wi-Fi Pineapple** — managed rogue-AP / audit appliance.
- **Flipper Zero + qFlipper** — multitool firmware & IR/NFC/Sub-GHz code databases.

---

## How this maps onto the app we're building
| App feature | Mirrors | Stays defensive by… |
|---|---|---|
| Nearby scan (BLE+Wi-Fi, flags new/unknown) | Kismet, Fing, nRF Connect | read-only beacons; never connects/impersonates. |
| Locate (RSSI hotter/colder) | BLE Radar, AirGuard | live signal only; no history, no movement tracking. |
| NFC wallet + **new: tag analysis** | NFC Tools, libnfc | reads type/UID/lock state; no cloning/writing. |
| IR remote | Flipper IR / LIRC DB | transmits only on hardware that has an emitter. |
| HID tool | Flipper BadUSB | manual/visible scripts on your own devices; needs root. |

## TagMo / amiibo (the repo you flagged)
TagMo is **GPL-3.0**, so vendoring its code would force the *whole app* to GPL-3.0. Amiibo writing also needs **Nintendo's `key_retail.bin`** keys, which you'd have to supply yourself. So we're **holding** TagMo integration. Instead we'll add plain, license-safe **NFC tag analysis** to the wallet — tag type (NTAG/MIFARE/etc.), UID, memory size, and lock/read-only state — which covers the "understand this tag" part without the licensing or key problem.
