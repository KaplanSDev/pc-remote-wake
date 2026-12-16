import hashlib
import hmac
import json
import os
import secrets
import select
import socket
import ssl
import struct
import subprocess
import sys
import time


def _load_local_env():
    """Load key=value pairs from pc-agent/.env if present (zero external dependencies)."""
    env_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env")
    if not os.path.isfile(env_path):
        return
    try:
        with open(env_path, "r", encoding="utf-8") as f:
            for raw_line in f:
                line = raw_line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, val = line.split("=", 1)
                key = key.strip()
                val = val.strip().strip('"').strip("'")
                if key:
                    os.environ.setdefault(key, val)
    except Exception:
        pass


_load_local_env()

DEVICE_ID = os.getenv("PCWAKE_DEVICE_ID", os.getenv("DEVICE_ID", "")).strip()
SHARED_SECRET = os.getenv("PCWAKE_SHARED_SECRET", os.getenv("SHARED_SECRET", "")).strip()
MQTT_HOST = os.getenv("PCWAKE_MQTT_HOST", os.getenv("MQTT_HOST", "")).strip()
MQTT_PORT = int(os.getenv("PCWAKE_MQTT_PORT", os.getenv("MQTT_PORT", "8883")))
MQTT_USER = os.getenv("PCWAKE_MQTT_USER", os.getenv("MQTT_USER", "")).strip() or None
MQTT_PASS = os.getenv("PCWAKE_MQTT_PASS", os.getenv("MQTT_PASS", "")).strip() or None

TOPIC_BASE = f"pcwake/{DEVICE_ID}"
TOPIC_PC_STATUS = f"{TOPIC_BASE}/pc_status"
TOPIC_PC_CMD = f"{TOPIC_BASE}/pc_cmd"
TOPIC_PC_ACK = f"{TOPIC_BASE}/pc_ack"

LOG_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "pc_power_agent.log")


def log(msg):
    line = f"[{time.strftime('%Y-%m-%d %H:%M:%S')}] {msg}"
    try:
        with open(LOG_PATH, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass


class MqttTlsClient:
    def __init__(self, client_id, host, port=8883, user=None, password=None, keepalive=45):
        self.client_id = client_id.encode()
        self.host = host
        self.port = port
        self.user = user.encode() if user else None
        self.password = password.encode() if password else None
        self.keepalive = keepalive
        self.raw_sock = None
        self.sock = None
        self.last_ping = 0.0
        self.pid = 1
        self.lw_topic = None
        self.lw_msg = None
        self.cb = None

    def set_last_will(self, topic, msg):
        self.lw_topic = topic.encode()
        self.lw_msg = msg.encode()

    def set_callback(self, cb):
        self.cb = cb

    def _enc_len(self, length):
        out = bytearray()
        while True:
            d = length % 128
            length //= 128
            if length > 0:
                d |= 0x80
            out.append(d)
            if length == 0:
                break
        return bytes(out)

    def _enc_str(self, b):
        return struct.pack("!H", len(b)) + b

    def _read_exact(self, n):
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise OSError("MQTT EOF")
            buf.extend(chunk)
        return bytes(buf)

    def _read_rem_len(self):
        mult = 1
        val = 0
        while True:
            b = self._read_exact(1)[0]
            val += (b & 0x7F) * mult
            if (b & 0x80) == 0:
                return val
            mult *= 128

    def connect(self):
        self.disconnect()
        raw = socket.create_connection((self.host, self.port), timeout=12)
        ctx = ssl.create_default_context()
        self.raw_sock = raw
        self.sock = ctx.wrap_socket(raw, server_hostname=self.host)
        self.sock.settimeout(12)

        flags = 0x02  # Clean session
        payload = self._enc_str(self.client_id)
        if self.lw_topic is not None:
            flags |= 0x04 | 0x20  # Will + Retain
            payload += self._enc_str(self.lw_topic) + self._enc_str(self.lw_msg)
        if self.user is not None:
            flags |= 0x80
            payload += self._enc_str(self.user)
            if self.password is not None:
                flags |= 0x40
                payload += self._enc_str(self.password)

        var_hdr = b"\x00\x04MQTT\x04" + bytes([flags]) + struct.pack("!H", self.keepalive)
        pkt = b"\x10" + self._enc_len(len(var_hdr) + len(payload)) + var_hdr + payload
        self.sock.sendall(pkt)

        resp = self._read_exact(4)
        if resp[0] != 0x20 or resp[1] != 0x02 or resp[3] != 0x00:
            raise OSError(f"MQTT CONNACK error: {resp!r}")
        self.last_ping = time.monotonic()

    def disconnect(self):
        for s in (self.sock, self.raw_sock):
            if s:
                try:
                    s.close()
                except Exception:
                    pass
        self.sock = None
        self.raw_sock = None

    def publish(self, topic, msg, retain=False):
        t = topic.encode()
        m = msg.encode()
        hdr = 0x30 | (0x01 if retain else 0x00)
        body = self._enc_str(t) + m
        self.sock.sendall(bytes([hdr]) + self._enc_len(len(body)) + body)

    def subscribe(self, topic):
        t = topic.encode()
        self.pid = (self.pid % 65000) + 1
        body = struct.pack("!H", self.pid) + self._enc_str(t) + b"\x00"
        self.sock.sendall(b"\x82" + self._enc_len(len(body)) + body)

    def ping(self):
        self.sock.sendall(b"\xc0\x00")
        self.last_ping = time.monotonic()

    def check_msg(self, timeout_s=0.4):
        if self.sock.pending() == 0:
            r, _, _ = select.select([self.sock], [], [], timeout_s)
            if not r:
                return None
        first = self._read_exact(1)
        op = first[0]
        rem_len = self._read_rem_len()
        data = self._read_exact(rem_len) if rem_len > 0 else b""
        pkt_type = op & 0xF0
        if pkt_type == 0x30:
            tlen = struct.unpack("!H", data[:2])[0]
            topic = data[2:2 + tlen].decode("utf-8", "ignore")
            pos = 2 + tlen
            qos = (op >> 1) & 0x03
            if qos > 0:
                pos += 2
            msg = data[pos:].decode("utf-8", "ignore")
            if self.cb:
                self.cb(topic, msg)
        return pkt_type


def sign(act, nonce):
    return hmac.new(SHARED_SECRET.encode(), f"{act}:{nonce}".encode(), hashlib.sha256).hexdigest()


def _validate_config():
    missing = []
    if not DEVICE_ID or DEVICE_ID.startswith("REPLACE_WITH_"):
        missing.append("PCWAKE_DEVICE_ID")
    if not SHARED_SECRET or SHARED_SECRET.startswith("REPLACE_WITH_"):
        missing.append("PCWAKE_SHARED_SECRET")
    if not MQTT_HOST or MQTT_HOST.endswith(".example.com"):
        missing.append("PCWAKE_MQTT_HOST")
    if missing:
        msg = (
            "Eksik veya varsayilan yapilandirma: "
            + ", ".join(missing)
            + ". Lutfen pc-agent/.env dosyasini (.env.example tabanli) olusturun veya ortam degiskenlerini tanimlayin."
        )
        log(msg)
        print(msg, file=sys.stderr)
        sys.exit(1)


def run_agent():
    _validate_config()
    current_nonce = secrets.token_hex(8)
    log("PC Power Agent baslatildi.")

    while True:
        client = None
        try:
            cid = f"win-pcagent-{DEVICE_ID[:8]}"
            client = MqttTlsClient(
                cid,
                MQTT_HOST,
                MQTT_PORT,
                user=MQTT_USER,
                password=MQTT_PASS,
                keepalive=45,
            )
            client.set_last_will(TOPIC_PC_STATUS, json.dumps({"agent": False}))

            def publish_status():
                payload = json.dumps({
                    "agent": True,
                    "nonce": current_nonce,
                    "host": socket.gethostname(),
                })
                client.publish(TOPIC_PC_STATUS, payload, retain=True)

            def on_message(topic, msg):
                nonlocal current_nonce
                try:
                    data = json.loads(msg)
                    act = data.get("act", "")
                    nonce = data.get("nonce", "")
                    sig = data.get("sig", "")
                    expected = sign(act, nonce)
                    if nonce != current_nonce or not hmac.compare_digest(sig.lower(), expected.lower()):
                        log(f"Gecersiz imza/nonce: act={act}")
                        client.publish(TOPIC_PC_ACK, json.dumps({"ok": False, "msg": "AUTH_FAIL"}))
                        publish_status()
                        return

                    current_nonce = secrets.token_hex(8)

                    if act == "SHUTDOWN":
                        log("SHUTDOWN komutu onaylandi! PC 5 sn icinde kapatiliyor...")
                        client.publish(TOPIC_PC_ACK, json.dumps({"ok": True, "msg": "SHUTDOWN_OK"}))
                        client.publish(TOPIC_PC_STATUS, json.dumps({"agent": False}), retain=True)
                        subprocess.Popen(["shutdown", "/s", "/t", "5", "/f"], creationflags=0x08000000)
                    elif act == "REBOOT":
                        log("REBOOT komutu onaylandi! PC 5 sn icinde yeniden baslatiliyor...")
                        client.publish(TOPIC_PC_ACK, json.dumps({"ok": True, "msg": "REBOOT_OK"}))
                        client.publish(TOPIC_PC_STATUS, json.dumps({"agent": False}), retain=True)
                        subprocess.Popen(["shutdown", "/r", "/t", "5", "/f"], creationflags=0x08000000)
                    elif act == "SLEEP":
                        log("SLEEP komutu onaylandi! PC uykuya aliniyor...")
                        client.publish(TOPIC_PC_ACK, json.dumps({"ok": True, "msg": "SLEEP_OK"}))
                        publish_status()
                        subprocess.Popen(
                            ["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"],
                            creationflags=0x08000000,
                        )
                    elif act == "CANCEL":
                        log("SHUTDOWN iptal komutu alindi.")
                        subprocess.Popen(["shutdown", "/a"], creationflags=0x08000000)
                        client.publish(TOPIC_PC_ACK, json.dumps({"ok": True, "msg": "CANCEL_OK"}))
                        publish_status()
                    else:
                        client.publish(TOPIC_PC_ACK, json.dumps({"ok": False, "msg": "UNKNOWN_ACT"}))
                        publish_status()
                except Exception as e:
                    log(f"Komut hatasi: {e}")

            client.set_callback(on_message)
            client.connect()
            client.subscribe(TOPIC_PC_CMD)
            publish_status()
            log(f"MQTT TLS baglandi! Dinleniyor: {TOPIC_PC_CMD}")

            last_rot = time.monotonic()
            while True:
                client.check_msg(0.4)
                now = time.monotonic()
                if now - client.last_ping > 25:
                    client.ping()
                if now - last_rot > 90:
                    current_nonce = secrets.token_hex(8)
                    last_rot = now
                    publish_status()

        except Exception as e:
            log(f"Baglanti hatasi ({e}), 5 sn sonra yeniden denenecek...")
            if client:
                client.disconnect()
            time.sleep(5)


if __name__ == "__main__":
    run_agent()
