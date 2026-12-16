# ESP32 PC Remote Wake - Configuration Template
# Copy this file to `config.py` and fill in your own values before flashing:
#   cp config.example.py config.py
# NEVER commit `config.py` containing real secrets or network info.

# Unique device identifier shared across ESP32, Windows Agent, and Android App
# Example generator: python -c "import secrets; print(secrets.token_hex(12))"
DEVICE_ID = "REPLACE_WITH_UNIQUE_DEVICE_ID"

# Shared HMAC-SHA256 secret shared across ESP32, Windows Agent, and Android App
# Example generator: python -c "import secrets; print(secrets.token_hex(32))"
SHARED_SECRET = "REPLACE_WITH_STRONG_HMAC_SECRET"

# Target PC network parameters (for Wake-on-LAN Magic Packet and TCP status probing)
PC_MAC = "XX:XX:XX:XX:XX:XX"
PC_IP = "YOUR_PC_LOCAL_IP"
PC_PROBE_PORT = 3389  # TCP port to probe PC online status (e.g., 3389 RDP or 445 SMB)

# MQTT over TLS (port 8883) broker settings
MQTT_HOST = "your-mqtt-broker.example.com"
MQTT_PORT = 8883
MQTT_USER = ""  # Optional broker username (leave empty if not required)
MQTT_PASS = ""  # Optional broker password (leave empty if not required)

# ESP32 Wi-Fi Captive Setup Portal (AP mode) settings
AP_SSID = "ESP32-PCWake-Setup"
AP_PASS = "REPLACE_WITH_MIN_8_CHAR_AP_PASS"

# ESP32 GPIO pin mapping (DevKit defaults: onboard LED=GPIO2, BOOT button=GPIO0)
LED_PIN = 2
BOOT_BTN_PIN = 0
