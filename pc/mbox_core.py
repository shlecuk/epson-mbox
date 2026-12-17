"""
Ядро: протокол Epson (команди st / rw) поверх SNMP (Wi-Fi) або D4 (USB).

Команда Epson = 2 ASCII-символи + довжина payload (<H) + payload.
По SNMP вона «зашита» в OID: 1.3.6.1.4.1.1248.1.2.2.44.1.1.2.1.<байти команди>,
принтер повертає OctetString з відповіддю.
"""
import hashlib, os, socket, struct, time

EPSON_CTRL_OID = (1, 3, 6, 1, 4, 1, 1248, 1, 2, 2, 44, 1, 1, 2, 1)
IEEE1284_ID_OID = (1, 3, 6, 1, 4, 1, 2699, 1, 2, 1, 2, 1, 1, 3, 1)
SYS_DESCR_OID = (1, 3, 6, 1, 2, 1, 1, 1, 0)

# ------------------------------------------------------------------ BER / SNMP v1


def _len(n):
    if n < 0x80:
        return bytes([n])
    b = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(b)]) + b


def _tlv(tag, value):
    return bytes([tag]) + _len(len(value)) + value


def _int(v):
    return _tlv(0x02, v.to_bytes((v.bit_length() + 8) // 8 or 1, "big", signed=True))


def _oid(oid):
    out = bytearray([40 * oid[0] + oid[1]])
    for sub in oid[2:]:
        chunk = [sub & 0x7F]
        sub >>= 7
        while sub:
            chunk.append(0x80 | (sub & 0x7F))
            sub >>= 7
        out += bytes(reversed(chunk))
    return _tlv(0x06, bytes(out))


def snmp_get_request(oid, req_id, community=b"public"):
    varbind = _tlv(0x30, _oid(oid) + b"\x05\x00")
    pdu = _tlv(0xA0, _int(req_id) + _int(0) + _int(0) + _tlv(0x30, varbind))
    return _tlv(0x30, _int(0) + _tlv(0x04, community) + pdu)


def _read_tlv(buf, pos):
    tag = buf[pos]
    pos += 1
    n = buf[pos]
    pos += 1
    if n & 0x80:
        k = n & 0x7F
        n = int.from_bytes(buf[pos:pos + k], "big")
        pos += k
    return tag, buf[pos:pos + n], pos + n


def snmp_parse_response(data):
    """-> (req_id, error_status, value_tag, value_bytes)"""
    _, msg, _ = _read_tlv(data, 0)
    _, _, p = _read_tlv(msg, 0)          # version
    _, _, p = _read_tlv(msg, p)          # community
    tag, pdu, _ = _read_tlv(msg, p)
    if tag != 0xA2:
        raise ValueError(f"не GetResponse: 0x{tag:02x}")
    _, rid, p = _read_tlv(pdu, 0)
    _, err, p = _read_tlv(pdu, p)
    _, _, p = _read_tlv(pdu, p)          # error index
    _, vbl, _ = _read_tlv(pdu, p)
    _, vb, _ = _read_tlv(vbl, 0)
    _, _, q = _read_tlv(vb, 0)           # oid
    vtag, val, _ = _read_tlv(vb, q)
    return (int.from_bytes(rid, "big", signed=True),
            int.from_bytes(err, "big"), vtag, val)


class SnmpLink:
    def __init__(self, ip, timeout=3.0, retries=2):
        self.ip, self.timeout, self.retries = ip, timeout, retries

    def get(self, oid):
        rid = int.from_bytes(os.urandom(3), "big")
        req = snmp_get_request(oid, rid)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(self.timeout)
            for _ in range(self.retries + 1):
                s.sendto(req, (self.ip, 161))
                try:
                    while True:
                        data, _ = s.recvfrom(65535)
                        r, err, tag, val = snmp_parse_response(data)
                        if r == rid:
                            if err:
                                raise RuntimeError(f"SNMP помилка {err}")
                            return val
                except socket.timeout:
                    continue
        raise TimeoutError(f"принтер {self.ip} не відповідає по SNMP")

    def epson(self, cmd: str, payload: bytes) -> bytes:
        raw = cmd.encode("ascii") + struct.pack("<H", len(payload)) + payload
        return self.get(EPSON_CTRL_OID + tuple(raw))

    def ieee1284_id(self):
        try:
            return self.get(IEEE1284_ID_OID).decode("ascii", "replace")
        except Exception:
            return ""

    def __str__(self):
        return f"Wi-Fi {self.ip}"


def discover(timeout=2.0):
    """Шукає принтери в локальній мережі SNMP-broadcast'ом. -> [(ip, опис)]"""
    found = {}
    req = snmp_get_request(SYS_DESCR_OID, 4242)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        s.settimeout(0.3)
        s.sendto(req, ("255.255.255.255", 161))
        end = time.time() + timeout
        while time.time() < end:
            try:
                data, (ip, _) = s.recvfrom(65535)
                _, _, _, val = snmp_parse_response(data)
                found[ip] = val.decode("ascii", "replace")
            except socket.timeout:
                continue
            except Exception:
                continue
    return sorted(found.items())


class UsbLink:
    """USB на Windows: стандартний драйвер принтера + протокол D4 з reinkpy."""

    def __init__(self):
        import reinkpy
        from winusbprint import WinUsbPrintIO
        self.io = WinUsbPrintIO.find()
        self.dev = reinkpy.UsbDevice(self.io)
        self.e = self.dev.epson

    def epson(self, cmd, payload):
        r = self.e.ctrl((cmd, payload))[0]
        return bytes(r or b"")

    def ieee1284_id(self):
        try:
            return self.e._read_id_string()
        except Exception:
            return ""

    def __str__(self):
        return "USB"

# ------------------------------------------------------------------ Epson


ERRORS = {
    0x00: "Фатальна помилка", 0x02: "Відкрита кришка", 0x04: "Зам'ятий папір",
    0x05: "Закінчилось чорнило", 0x06: "Немає паперу",
    0x10: "Переповнений памперс", 0x22: "Немає боксу обслуговування",
    0x36: "Відкрита кришка боксу", 0x41: "Потрібне обслуговування",
    0x47: "Друк заблоковано", 0x4A: "Бокс майже повний",
}
STATES = {0x00: "помилка", 0x01: "самодрук", 0x02: "зайнятий", 0x03: "очікує",
          0x04: "готовий", 0x05: "пауза", 0x07: "чистка", 0x0F: "тест дюз"}
BOX = {0: "не повний", 1: "майже повний", 2: "ПОВНИЙ"}


def parse_st2(data: bytes) -> dict:
    i = data.find(b"BDC ST2\r\n")
    if i < 0:
        raise ValueError("принтер повернув не статус ST2")
    p = i + 9
    ln = struct.unpack_from("<H", data, p)[0]
    buf = data[p + 2:p + 2 + ln]
    out = {"boxes": [], "fields": {}}
    while len(buf) >= 2:
        t, n = buf[0], buf[1]
        item, buf = buf[2:2 + n], buf[2 + n:]
        out["fields"][t] = item
        if t == 0x01 and item:
            out["state"] = STATES.get(item[0], f"0x{item[0]:02X}")
        elif t == 0x02 and item:
            out["error"] = ERRORS.get(item[0], f"код 0x{item[0]:02X}")
        elif t == 0x37 and item and item[0] in (1, 2):
            step = item[0]
            for k in range(1, len(item), step):
                b = {"status_code": item[k],
                     "status": BOX.get(item[k], f"? ({item[k]})")}
                if step == 2 and k + 1 < len(item):
                    b["bypass_count"] = item[k + 1]
                out["boxes"].append(b)
        elif t == 0x40:
            out["serial"] = item.decode("ascii", "replace").strip("\x00 ")
    return out


def parse_1284(s: str) -> dict:
    d = {}
    for part in s.split(";"):
        if ":" in part:
            k, v = part.split(":", 1)
            d[k.strip()] = v.strip()
    return d


def get_status(link) -> dict:
    st = parse_st2(link.epson("st", b"\x01"))
    ident = parse_1284(link.ieee1284_id())
    st["model"] = ident.get("MDL") or ident.get("MODEL") or "?"
    if not st.get("serial"):
        st["serial"] = ident.get("SN", "")
    return st


def bypass(link, serial: str) -> tuple[bool, str]:
    """Команда rw: тимчасово знімає блок «бокс повний» до вимкнення принтера."""
    if not serial:
        return False, "невідомий серійний номер"
    payload = struct.pack("<H", 1) + hashlib.sha1(serial.encode("ascii")).digest()
    r = link.epson("rw", payload)
    ok = b"rw:" in r and b":OK;" in r
    return ok, r.decode("ascii", "replace").strip("\x00")
