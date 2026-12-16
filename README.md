# PC Remote Wake & Power Control System (PCKumanda)

End-to-end 3-tier remote power management and telemetry architecture combining an **ESP32 (MicroPython)** Wake-on-LAN bridge, a **Windows `SYSTEM` Power Agent (Python 3)**, and a **Native Android Control App (Kotlin)**.

All three nodes implement a **zero-dependency MQTT 3.1.1 over TLS (port 8883)** protocol client directly on top of raw TLS sockets and enforce **nonce-based HMAC-SHA256 command authentication** to prevent unauthorized control and replay attacks.

---

## System Architecture

```mermaid
flowchart LR
    subgraph Mobile["Android Client (Kotlin / Native SDK)"]
        UI["MainActivity.kt (UI + HMAC-SHA256 Signer)"]
        AK["MqttTlsClient.kt (Raw SSLSocket MQTT 3.1.1)"]
        LW["Direct LAN UDP WoL Fallback"]
    end

    subgraph Cloud["MQTT Broker (TLS / Port 8883)"]
        BR["Topics: pcwake/&lt;DEVICE_ID&gt;/status, cmd, ack, pc_status, pc_cmd, pc_ack"]
    end

    subgraph LAN["Local Network (Home / Lab LAN)"]
        subgraph Embedded["ESP32 Node (MicroPython)"]
            EM["main.py (HMAC Verify + WoL + TCP Probe + AP Portal)"]
            ET["mqtt_tls.py (Raw TLS MQTT 3.1.1 + LWT)"]
        end

        subgraph TargetPC["Target Windows PC"]
            NIC["Ethernet NIC (Wake-on-LAN Magic Packet, UDP Port 9)"]
            PA["pc_power_agent.py (NT AUTHORITY\\SYSTEM Service)"]
        end
    end

    UI --> AK
    AK <-->|"TLS 8883 (Status / Signed Commands)"| BR
    BR <-->|"TLS 8883 (cmd / status / ack)"| ET
    ET --> EM
    BR <-->|"TLS 8883 (pc_cmd / pc_status / pc_ack)"| PA
    EM -->|"UDP Magic Packet (Port 9)"| NIC
    EM -.->|"TCP Connect Probe (Port 3389/445)"| TargetPC
    UI --> LW
    LW -.->|"Local Wi-Fi UDP Broadcast (Port 9)"| NIC
```

---

## Key Engineering Highlights

### 1. Zero-Dependency MQTT 3.1.1 over TLS Across 3 Platforms
- **ESP32 (`esp32/mqtt_tls.py`)**: Minimal MQTT 3.1.1 binary framing (`CONNECT`, `CONNACK`, `PUBLISH`, `SUBSCRIBE`, `SUBACK`, `PINGREQ`, `PINGRESP`, `LWT`) built directly on MicroPython `socket` + `ssl.wrap_socket` with `select`-based non-blocking reads on the underlying raw socket.
- **Windows Agent (`pc-agent/pc_power_agent.py`)**: Pure Python standard-library implementation using `ssl.create_default_context()` (certificate verification + SNI), requiring zero third-party `pip` packages.
- **Android (`android-app/.../MqttTlsClient.kt`)**: Pure Kotlin / Java `SSLSocketFactory` client with dedicated reader and keepalive threads plus automatic reconnect backoff.

### 2. Defense-in-Depth Security Model
- **Transport Security**: All broker communication runs over TLS (port 8883).
- **Replay-Resistant HMAC-SHA256 Challenge-Response**:
  - Both the ESP32 and the Windows Agent generate cryptographically random 64-bit hex nonces (`os.urandom(8)` / `secrets.token_hex(8)`) and publish them via retained status payloads.
  - Every command is signed by the Android client as `HMAC-SHA256(SHARED_SECRET, "<ACTION>:<NONCE>")`.
  - Upon successful verification, the receiver immediately rotates the nonce (and also rotates periodically: every 60 s on ESP32, 90 s on PC Agent), invalidating replayed frames.
- **Constant-Time Signature Comparison**: Implemented via `const_eq()` in MicroPython and `hmac.compare_digest()` in Python to prevent timing side-channel leaks.
- **Last Will & Testament (LWT)**: Unexpected power or network drops automatically flip retained status to offline (`{"online": false}` / `{"agent": false}`).

```mermaid
sequenceDiagram
    participant App as Android App (Kotlin)
    participant Broker as MQTT Broker (TLS 8883)
    participant Node as ESP32 / PC Power Agent

    Node->>Broker: PUBLISH (retain) status { online: true, nonce: N1 }
    Broker->>App: Deliver current nonce N1
    Note over App: sig = HMAC-SHA256(SHARED_SECRET, "WAKE:" + N1)
    App->>Broker: PUBLISH cmd { act: "WAKE", nonce: N1, sig }
    Broker->>Node: Deliver signed command
    Note over Node: Verify nonce == N1 & constant-time(sig)
    Node->>Node: Rotate nonce N1 -> N2 immediately
    Node->>Broker: PUBLISH ack { ok: true, msg: "WOL_SENT" }
    Node->>Broker: PUBLISH (retain) status { online: true, nonce: N2 }
```

### 3. Embedded Reliability & Systems Integration
- **ESP32 Brownout & Power Optimization**: Drops CPU clock to 80 MHz and caps Wi-Fi TX power (`8.5 dBm`) during connect bursts to stay stable on thin USB cables or low-current motherboard standby ports.
- **Captive AP Wi-Fi Setup Portal**: If no Wi-Fi config exists or the saved network is unavailable, the ESP32 launches a WPA2 AP portal with network scanning and web form configuration saved to flash (`wifi.json`).
- **Hardware Factory Reset**: Holding the ESP32 `BOOT` button (`GPIO0`) for 4 seconds erases saved Wi-Fi credentials and reboots into setup mode.
- **Accurate OS Online Detection**: `probe_pc_online()` treats both successful TCP handshakes and `ECONNREFUSED (errno 111)` as `ON`, reliably detecting live operating systems even if the probed port is firewalled/closed.
- **Pre-Login Windows Control**: `install-power-agent-ADMIN.bat` registers the Python agent as an `NT AUTHORITY\SYSTEM` Scheduled Task (`ONSTART`), allowing remote shutdown/reboot/sleep even at the Windows lock screen before user login.

---

## MQTT Topic & Command Protocol

| Topic | Direction | Retained | Payload / Actions |
| --- | --- | --- | --- |
| `pcwake/<DEVICE_ID>/status` | ESP32 → App | Yes | `{"online": true, "pc": "ON\|OFF", "nonce": "...", "ip": "...", "rssi": -55, "uptime": 120}` |
| `pcwake/<DEVICE_ID>/cmd` | App → ESP32 | No | Signed JSON: `act` in `{"WAKE", "PING"}`, `nonce`, `sig` |
| `pcwake/<DEVICE_ID>/ack` | ESP32 → App | No | `{"ok": true\|false, "msg": "WOL_SENT\|PONG\|AUTH_FAIL\|UNKNOWN_ACT", "pc": "..."}` |
| `pcwake/<DEVICE_ID>/pc_status` | PC Agent → App | Yes | `{"agent": true\|false, "nonce": "...", "host": "..."}` |
| `pcwake/<DEVICE_ID>/pc_cmd` | App → PC Agent | No | Signed JSON: `act` in `{"SHUTDOWN", "REBOOT", "SLEEP", "CANCEL"}`, `nonce`, `sig` |
| `pcwake/<DEVICE_ID>/pc_ack` | PC Agent → App | No | `{"ok": true\|false, "msg": "SHUTDOWN_OK\|REBOOT_OK\|SLEEP_OK\|CANCEL_OK\|AUTH_FAIL"}` |

---

## Repository Structure

```text
pc-remote-wake/
├── esp32/
│   ├── config.example.py          # Configuration template (copy to config.py, never commit secrets)
│   ├── main.py                    # ESP32 firmware: AP portal, WoL, TCP probe, HMAC verifier
│   └── mqtt_tls.py                # Zero-dependency MicroPython MQTT 3.1.1 over TLS client
├── pc-agent/
│   ├── .env.example               # Environment template (copy to .env, never commit secrets)
│   ├── pc_power_agent.py          # Windows power control daemon (zero pip dependencies)
│   └── install-power-agent-ADMIN.bat  # Registers SYSTEM Scheduled Task ("PCPowerAgent")
├── android-app/
│   ├── build.gradle.kts
│   ├── settings.gradle.kts
│   ├── gradle.properties
│   └── app/
│       ├── build.gradle.kts
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── res/drawable/ic_launcher.xml
│           └── java/com/pckumanda/app/
│               ├── MainActivity.kt     # Programmatic dark UI, HMAC signer, LAN WoL, Settings
│               └── MqttTlsClient.kt    # Zero-dependency Kotlin SSLSocket MQTT 3.1.1 client
├── setup-pc.ps1                   # Configures RDP, disables Fast Startup, enables NIC WoL
├── setup-pc-ADMIN.bat             # Elevated launcher for setup-pc.ps1
├── .gitignore
├── LICENSE                        # MIT License
└── README.md
```

---

## Setup & Deployment Guide

### Step 1: Generate Shared Secrets
Generate a unique `DEVICE_ID` and a strong 256-bit `SHARED_SECRET` to use across all three tiers:

```bash
python -c "import secrets; print('DEVICE_ID    =', secrets.token_hex(12)); print('SHARED_SECRET=', secrets.token_hex(32))"
```

### Step 2: Flash & Configure the ESP32
1. Flash standard **MicroPython** firmware onto your ESP32 board (via `esptool`).
2. Copy `esp32/config.example.py` to `esp32/config.py` and populate your `DEVICE_ID`, `SHARED_SECRET`, target PC MAC/IP, MQTT TLS broker details, and AP setup password.
3. Upload `esp32/config.py`, `esp32/mqtt_tls.py`, and `esp32/main.py` to the ESP32 flash (e.g., via `mpremote` or Thonny).
4. On first boot, connect to the ESP32 Wi-Fi Access Point (`ESP32-PCWake-Setup`) and open the AP IP address in a browser to configure your home Wi-Fi credentials.

### Step 3: Prepare the Target Windows PC
1. Enable **Wake-on-LAN / PCIe Power On** in your motherboard BIOS/UEFI.
2. Run `setup-pc-ADMIN.bat` **as Administrator** to disable Windows Fast Startup (`HiberbootEnabled=0`), enable Ethernet `WakeOnMagicPacket`, and configure Remote Desktop (plus optional Tailscale).

### Step 4: Install the Windows Power Agent
1. Copy `pc-agent/.env.example` to `pc-agent/.env` and fill in the same `PCWAKE_DEVICE_ID`, `PCWAKE_SHARED_SECRET`, and `PCWAKE_MQTT_HOST` (plus optional broker credentials).
2. Right-click `pc-agent/install-power-agent-ADMIN.bat` and choose **Run as Administrator**.
   - Automatically locates `pythonw.exe`, registers the `PCPowerAgent` Scheduled Task under `NT AUTHORITY\SYSTEM` (`ONSTART`), and starts the agent immediately.

### Step 5: Build & Configure the Android App
1. Open `android-app/` in Android Studio (JDK 17, Android SDK 35) or build via Gradle (`./gradlew assembleDebug`).
2. Install the APK on your Android device.
3. Tap the **`⚙` Settings** button in the top-right corner and enter your **MQTT Broker**, **Port (8883)**, **Device ID**, **HMAC Secret**, **PC MAC**, and **PC Local IP**. Settings are persisted locally in private `SharedPreferences`.

---

## License

This project is licensed under the **MIT License** — see [LICENSE](LICENSE) for details.
