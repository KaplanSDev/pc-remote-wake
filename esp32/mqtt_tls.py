import select
import socket
import ssl
import struct
import time


class MqttTlsClient:
    """Minimal, reliable MQTT 3.1.1 over TLS client for MicroPython ESP32."""

    def __init__(self, client_id, host, port=8883, user="", password="", keepalive=45):
        self.client_id = client_id.encode() if isinstance(client_id, str) else client_id
        self.host = host
        self.port = port
        self.user = user.encode() if isinstance(user, str) and user else None
        self.password = password.encode() if isinstance(password, str) and password else None
        self.keepalive = keepalive
        self.raw_sock = None
        self.sock = None
        self.cb = None
        self.lw_topic = None
        self.lw_msg = None
        self.lw_retain = False
        self.last_ping = 0
        self.pid = 1

    def set_callback(self, cb):
        self.cb = cb

    def set_last_will(self, topic, msg, retain=True):
        self.lw_topic = topic.encode() if isinstance(topic, str) else topic
        self.lw_msg = msg.encode() if isinstance(msg, str) else msg
        self.lw_retain = retain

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

    def _write_all(self, data):
        mv = memoryview(data)
        total = 0
        while total < len(data):
            n = self.sock.write(mv[total:])
            if n is None or n <= 0:
                raise OSError("MQTT write failed")
            total += n

    def _read_exact(self, n):
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.read(n - len(buf))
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
        addr = socket.getaddrinfo(self.host, self.port)[0][-1]
        raw = socket.socket()
        raw.settimeout(12)
        raw.connect(addr)
        self.raw_sock = raw
        self.sock = ssl.wrap_socket(raw, server_hostname=self.host)

        flags = 0x02  # Clean session
        payload = self._enc_str(self.client_id)
        if self.lw_topic is not None:
            flags |= 0x04  # Will flag
            if self.lw_retain:
                flags |= 0x20
            payload += self._enc_str(self.lw_topic) + self._enc_str(self.lw_msg)
        if self.user is not None:
            flags |= 0x80
            payload += self._enc_str(self.user)
            if self.password is not None:
                flags |= 0x40
                payload += self._enc_str(self.password)

        var_hdr = b"\x00\x04MQTT\x04" + bytes([flags]) + struct.pack("!H", self.keepalive)
        pkt = b"\x10" + self._enc_len(len(var_hdr) + len(payload)) + var_hdr + payload
        self._write_all(pkt)

        resp = self._read_exact(4)
        if resp[0] != 0x20 or resp[1] != 0x02 or resp[3] != 0x00:
            raise OSError("MQTT CONNACK error: %r" % (resp,))
        self.last_ping = time.ticks_ms()

    def disconnect(self):
        if self.sock:
            try:
                self.sock.close()
            except Exception:
                pass
            self.sock = None
        if self.raw_sock:
            try:
                self.raw_sock.close()
            except Exception:
                pass
            self.raw_sock = None

    def publish(self, topic, msg, retain=False):
        t = topic.encode() if isinstance(topic, str) else topic
        m = msg.encode() if isinstance(msg, str) else msg
        hdr = 0x30 | (0x01 if retain else 0x00)
        body = self._enc_str(t) + m
        pkt = bytes([hdr]) + self._enc_len(len(body)) + body
        self._write_all(pkt)

    def subscribe(self, topic):
        t = topic.encode() if isinstance(topic, str) else topic
        self.pid = (self.pid % 65000) + 1
        body = struct.pack("!H", self.pid) + self._enc_str(t) + b"\x00"
        pkt = b"\x82" + self._enc_len(len(body)) + body
        self._write_all(pkt)

    def ping(self):
        self._write_all(b"\xc0\x00")
        self.last_ping = time.ticks_ms()

    def check_msg(self, timeout_ms=200):
        # Use select on the underlying raw socket so TLS read never times out mid-record
        if not self.sock or not self.raw_sock:
            raise OSError("Not connected")
        r, _, _ = select.select([self.raw_sock], [], [], timeout_ms / 1000.0)
        if not r:
            return None

        first = self.sock.read(1)
        if not first:
            raise OSError("MQTT broker closed connection")

        op = first[0]
        rem_len = self._read_rem_len()
        data = self._read_exact(rem_len) if rem_len > 0 else b""

        pkt_type = op & 0xF0
        if pkt_type == 0x30:  # PUBLISH
            tlen = struct.unpack("!H", data[:2])[0]
            topic = data[2:2 + tlen]
            pos = 2 + tlen
            qos = (op >> 1) & 0x03
            if qos > 0:
                pos += 2
            msg = data[pos:]
            if self.cb:
                self.cb(topic, msg)
        elif pkt_type == 0xD0:  # PINGRESP
            pass
        elif pkt_type == 0x90:  # SUBACK
            pass
        return pkt_type
