import gc
import hashlib
import json
import machine
import network
import os
import socket
import time
import ubinascii

import config
from mqtt_tls import MqttTlsClient

WIFI_FILE = "wifi.json"
led = machine.Pin(config.LED_PIN, machine.Pin.OUT)
boot_btn = machine.Pin(config.BOOT_BTN_PIN, machine.Pin.IN, machine.Pin.PULL_UP)

TOPIC_BASE = "pcwake/" + config.DEVICE_ID
TOPIC_STATUS = TOPIC_BASE + "/status"
TOPIC_CMD = TOPIC_BASE + "/cmd"
TOPIC_ACK = TOPIC_BASE + "/ack"


def blink(times=1, ms=100):
    for _ in range(times):
        led.value(1)
        time.sleep_ms(ms)
        led.value(0)
        time.sleep_ms(ms)


def gen_nonce():
    return ubinascii.hexlify(os.urandom(8)).decode()


def hmac_sha256_hex(key_str, msg_str):
    key = key_str.encode()
    msg = msg_str.encode()
    block_size = 64
    if len(key) > block_size:
        key = hashlib.sha256(key).digest()
    if len(key) < block_size:
        key = key + b"\x00" * (block_size - len(key))
    o_pad = bytes(b ^ 0x5C for b in key)
    i_pad = bytes(b ^ 0x36 for b in key)
    inner = hashlib.sha256(i_pad + msg).digest()
    outer = hashlib.sha256(o_pad + inner).digest()
    return ubinascii.hexlify(outer).decode()


def const_eq(a, b):
    if len(a) != len(b):
        return False
    diff = 0
    for x, y in zip(a, b):
        diff |= ord(x) ^ ord(y)
    return diff == 0


def load_settings():
    try:
        with open(WIFI_FILE, "r") as f:
            return json.loads(f.read())
    except Exception:
        return None


def save_settings(data):
    with open(WIFI_FILE, "w") as f:
        f.write(json.dumps(data))


def url_decode(s):
    s = s.replace("+", " ")
    out = bytearray()
    i = 0
    while i < len(s):
        if s[i] == "%" and i + 2 < len(s):
            try:
                out.append(int(s[i + 1:i + 3], 16))
                i += 3
                continue
            except Exception:
                pass
        out.append(ord(s[i]))
        i += 1
    return out.decode("utf-8", "ignore")


def parse_form(body):
    res = {}
    for pair in body.split("&"):
        if "=" in pair:
            k, v = pair.split("=", 1)
            res[url_decode(k)] = url_decode(v)
    return res


def run_setup_portal():
    print("[PORTAL] Wi-Fi kurulum modu baslatiliyor:", config.AP_SSID)
    sta = network.WLAN(network.STA_IF)
    sta.active(True)
    nets = []
    try:
        for n in sta.scan():
            ssid = n[0].decode("utf-8", "ignore")
            if ssid and ssid not in nets:
                nets.append(ssid)
    except Exception:
        pass

    ap = network.WLAN(network.AP_IF)
    ap.active(True)
    try:
        ap.config(ssid=config.AP_SSID, password=config.AP_PASS, authmode=network.AUTH_WPA_WPA2_PSK)
    except Exception:
        ap.config(essid=config.AP_SSID, password=config.AP_PASS, authmode=network.AUTH_WPA_WPA2_PSK)
    print("[PORTAL] AP IP:", ap.ifconfig()[0])

    options_html = "".join('<option value="{0}">{0}</option>'.format(s.replace('"', "&quot;")) for s in nets)
    html = """<!DOCTYPE html>
<html lang="tr"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>PC Wake ESP32 Kurulum</title>
<style>
body{font-family:sans-serif;background:#0f172a;color:#e2e8f0;padding:24px;max-width:420px;margin:auto}
.card{background:#1e293b;padding:20px;border-radius:16px;box-shadow:0 8px 24px rgba(0,0,0,.4)}
h2{margin-top:0;color:#38bdf8}
label{display:block;margin-top:14px;font-size:14px;color:#94a3b8}
input,select{width:100%;padding:12px;margin-top:6px;border-radius:10px;border:1px solid #334155;background:#0f172a;color:#fff;box-sizing:border-box;font-size:15px}
button{width:100%;padding:14px;margin-top:20px;border:0;border-radius:12px;background:#0284c7;color:#fff;font-size:16px;font-weight:700;cursor:pointer}
</style></head><body><div class="card">
<h2>PC Wake ESP32 Kurulum</h2>
<form method="POST" action="/save">
<label>Ev Wi-Fi Agi (Listeden sec veya alta yaz)</label>
<select onchange="document.getElementById('ssid').value=this.value">
<option value="">-- Ag Secin --</option>""" + options_html + """</select>
<input id="ssid" name="ssid" placeholder="Wi-Fi Adi (SSID)" required>
<label>Wi-Fi Sifresi</label>
<input name="pass" type="password" placeholder="Wi-Fi Sifresi">
<label>Bilgisayar MAC Adresi</label>
<input name="mac" value=\"""" + config.PC_MAC + """\" required>
<label>Bilgisayar Yerel IP</label>
<input name="ip" value=\"""" + config.PC_IP + """\" required>
<button type="submit">Kaydet ve Baglan</button>
</form></div></body></html>"""

    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", 80))
    srv.listen(2)
    srv.settimeout(1.0)

    blink_t = time.ticks_ms()
    while True:
        if time.ticks_diff(time.ticks_ms(), blink_t) > 600:
            led.value(1 - led.value())
            blink_t = time.ticks_ms()
        try:
            cl, _ = srv.accept()
        except OSError:
            continue
        try:
            cl.settimeout(3.0)
            req = cl.recv(2048).decode("utf-8", "ignore")
            if "POST /save" in req:
                body = req.split("\r\n\r\n", 1)[1] if "\r\n\r\n" in req else ""
                form = parse_form(body)
                ssid = form.get("ssid", "").strip()
                if ssid:
                    save_settings({
                        "ssid": ssid,
                        "pass": form.get("pass", ""),
                        "mac": form.get("mac", config.PC_MAC).strip(),
                        "ip": form.get("ip", config.PC_IP).strip(),
                    })
                    cl.send("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n\r\n"
                            "<html><body style='font-family:sans-serif;background:#0f172a;color:#4ade80;padding:30px;text-align:center'>"
                            "<h2>Kaydedildi!</h2><p>ESP32 yeniden baslatiliyor ve Wi-Fi agina baglaniyor...</p></body></html>")
                    cl.close()
                    time.sleep(1.5)
                    machine.reset()
            cl.send("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n\r\n" + html)
        except Exception as e:
            print("[PORTAL] err:", e)
        finally:
            try:
                cl.close()
            except Exception:
                pass


def send_wol(mac_str, pc_ip):
    clean = mac_str.replace(":", "").replace("-", "").strip()
    mac_bytes = ubinascii.unhexlify(clean)
    if len(mac_bytes) != 6:
        raise ValueError("Invalid MAC")
    magic = b"\xff" * 6 + mac_bytes * 16

    parts = pc_ip.split(".")
    subnet_bcast = ".".join(parts[:3]) + ".255" if len(parts) == 4 else "255.255.255.255"

    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        for _ in range(3):
            s.sendto(magic, ("255.255.255.255", 9))
            s.sendto(magic, (subnet_bcast, 9))
            time.sleep_ms(120)
    finally:
        s.close()
    blink(3, 80)
    print("[WOL] Magic Packet gonderildi ->", mac_str, subnet_bcast)


def probe_pc_online(pc_ip, port):
    s = socket.socket()
    s.settimeout(1.2)
    try:
        s.connect((pc_ip, port))
        s.close()
        return True
    except OSError as e:
        try:
            s.close()
        except Exception:
            pass
        # ECONNREFUSED (111) means the host OS IS running, just port closed
        code = e.args[0] if e.args else 0
        if code == 111:
            return True
        return False


def connect_wifi(ssid, password):
    try:
        machine.freq(80000000)  # Lower CPU clock to reduce USB current spikes
    except Exception:
        pass
    # Prevent false-positive brownout resets on thin USB cables / shared PC USB ports
    machine.mem32[0x3FF480D4] = 0
    time.sleep_ms(300)
    ap = network.WLAN(network.AP_IF)
    ap.active(False)
    sta = network.WLAN(network.STA_IF)
    sta.active(True)
    try:
        sta.config(txpower=8.5)  # Cuts Wi-Fi peak current sharply while keeping full home range
    except Exception:
        pass
    time.sleep_ms(150)
    if not sta.isconnected():
        print("[WIFI] Baglaniliyor:", ssid)
        sta.connect(ssid, password)
        for _ in range(40):
            if sta.isconnected():
                break
            if boot_btn.value() == 0:
                check_factory_reset()
            blink(1, 50)
            time.sleep_ms(400)
    if sta.isconnected():
        print("[WIFI] Baglandi! IP:", sta.ifconfig()[0])
        return sta
    return None


def check_factory_reset():
    t0 = time.ticks_ms()
    while boot_btn.value() == 0:
        if time.ticks_diff(time.ticks_ms(), t0) > 4000:
            print("[RESET] Wi-Fi ayarlari sifirlaniyor...")
            blink(6, 60)
            try:
                os.remove(WIFI_FILE)
            except Exception:
                pass
            machine.reset()
        time.sleep_ms(50)


def main():
    blink(2, 120)
    settings = load_settings()
    if not settings or not settings.get("ssid"):
        run_setup_portal()
        return

    pc_mac = settings.get("mac", config.PC_MAC)
    pc_ip = settings.get("ip", config.PC_IP)

    sta = connect_wifi(settings["ssid"], settings.get("pass", ""))
    if not sta:
        print("[WIFI] Baglanti basarisiz, kurulum portali aciliyor...")
        run_setup_portal()
        return

    current_nonce = gen_nonce()
    pc_state = "ON" if probe_pc_online(pc_ip, config.PC_PROBE_PORT) else "OFF"
    start_ms = time.ticks_ms()

    def publish_status(client):
        nonlocal pc_state
        try:
            rssi = sta.status("rssi")
        except Exception:
            rssi = 0
        payload = json.dumps({
            "online": True,
            "pc": pc_state,
            "nonce": current_nonce,
            "ip": sta.ifconfig()[0],
            "rssi": rssi,
            "uptime": time.ticks_diff(time.ticks_ms(), start_ms) // 1000,
        })
        client.publish(TOPIC_STATUS, payload, retain=True)

    client = None

    def on_message(topic, msg):
        nonlocal current_nonce, pc_state
        try:
            data = json.loads(msg.decode())
            act = data.get("act", "")
            nonce = data.get("nonce", "")
            sig = data.get("sig", "")
            expected = hmac_sha256_hex(config.SHARED_SECRET, act + ":" + nonce)
            if nonce != current_nonce or not const_eq(sig.lower(), expected.lower()):
                print("[SEC] Gecersiz imza veya eski nonce!")
                client.publish(TOPIC_ACK, json.dumps({"ok": False, "msg": "AUTH_FAIL", "pc": pc_state}))
                publish_status(client)
                return

            # Rotate nonce immediately after valid auth
            current_nonce = gen_nonce()

            if act == "WAKE":
                send_wol(pc_mac, pc_ip)
                client.publish(TOPIC_ACK, json.dumps({"ok": True, "msg": "WOL_SENT", "pc": pc_state}))
            elif act == "PING":
                pc_state = "ON" if probe_pc_online(pc_ip, config.PC_PROBE_PORT) else "OFF"
                client.publish(TOPIC_ACK, json.dumps({"ok": True, "msg": "PONG", "pc": pc_state}))
            else:
                client.publish(TOPIC_ACK, json.dumps({"ok": False, "msg": "UNKNOWN_ACT", "pc": pc_state}))

            publish_status(client)
        except Exception as e:
            print("[CMD] Hata:", e)

    while True:
        if boot_btn.value() == 0:
            check_factory_reset()

        if not sta.isconnected():
            print("[WIFI] Koptu, yeniden baglaniliyor...")
            sta = connect_wifi(settings["ssid"], settings.get("pass", ""))
            if not sta:
                time.sleep(5)
                continue

        try:
            gc.collect()
            client_id = "esp32-pcwake-" + config.DEVICE_ID[:8]
            client = MqttTlsClient(
                client_id=client_id,
                host=config.MQTT_HOST,
                port=config.MQTT_PORT,
                user=config.MQTT_USER,
                password=config.MQTT_PASS,
                keepalive=45,
            )
            client.set_last_will(TOPIC_STATUS, json.dumps({"online": False, "pc": "UNKNOWN"}), retain=True)
            client.set_callback(on_message)
            print("[MQTT] TLS baglantisi kuruluyor:", config.MQTT_HOST)
            client.connect()
            client.subscribe(TOPIC_CMD)
            print("[MQTT] Baglandi! Dinlenen topic:", TOPIC_CMD)
            led.value(1)
            time.sleep_ms(300)
            led.value(0)

            publish_status(client)
            last_probe = time.ticks_ms()
            last_nonce_rot = time.ticks_ms()

            while True:
                if boot_btn.value() == 0:
                    check_factory_reset()

                client.check_msg(250)

                now = time.ticks_ms()
                # Keepalive ping every 25s
                if time.ticks_diff(now, client.last_ping) > 25000:
                    client.ping()

                # Probe PC status every 8s
                if time.ticks_diff(now, last_probe) > 8000:
                    last_probe = now
                    new_state = "ON" if probe_pc_online(pc_ip, config.PC_PROBE_PORT) else "OFF"
                    if new_state != pc_state or time.ticks_diff(now, last_nonce_rot) > 60000:
                        pc_state = new_state
                        if time.ticks_diff(now, last_nonce_rot) > 60000:
                            current_nonce = gen_nonce()
                            last_nonce_rot = now
                        publish_status(client)

        except Exception as e:
            print("[MQTT] Hata / yeniden baglanilacak:", e)
            if client:
                client.disconnect()
            time.sleep(4)


main()
