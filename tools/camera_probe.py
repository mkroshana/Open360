#!/usr/bin/env python3
"""
Open360 camera probe: talk to an Insta360 camera from a PC, for working out and checking
protocol details without the phone.

    camera_probe.py scan
        Passive Bluetooth scan for cameras.

    camera_probe.py hold --dir STATE [--wake]
        Holds a Bluetooth link (sync, keep-alive every 2 s), which keeps the camera's Wi-Fi up.
        With --wake it first sends the wake-up authorization, taken from the environment
        variable OPEN360_WAKE_ID. Everything received is appended to STATE/ble.log. Commands
        put in STATE/inbox by `ble` are sent over the link. Create STATE/stop to end it.

    camera_probe.py ble --dir STATE COMMAND [MESSAGE JSON]
        Sends one command through a running `hold` and prints the reply.

    camera_probe.py tcp [--host 192.168.42.1] COMMAND [MESSAGE JSON] [-- COMMAND ...]
        Sends commands over the camera's Wi-Fi port 6666 and prints the replies, and any
        notifications that arrive meanwhile. The PC must be on the camera's Wi-Fi.

COMMAND is a number (decimal or 0x hex) or, with --proto, a name from the MessageCode enum
with or without its PHONE_COMMAND_ prefix. MESSAGE names the request's message type and JSON
gives its fields ({"option_types": ["LOCAL_TIME"]}); `hex:0a01...` in place of MESSAGE sends
raw bytes. Replies are decoded by the message named with --reply, by default the request's
name plus Resp.

--proto points at a .proto file of the camera's messages (not kept in this repository; see
CLAUDE.md for the published ones). Without it, commands are numbers, payloads are raw hex and
replies are printed as untyped protobuf fields.

Needs Python 3.9+, and `bleak` for the Bluetooth subcommands.
"""

import argparse
import asyncio
import json
import os
import re
import socket
import struct
import sys
import threading
import time

BE81 = "0000be81-0000-1000-8000-00805f9b34fb"
BE82 = "0000be82-0000-1000-8000-00805f9b34fb"
INSTA360_COMPANY_ID = 0x4F47


# ---------------------------------------------------------------- protobuf wire format

def enc_varint(v):
    v &= (1 << 64) - 1
    out = bytearray()
    while v >= 0x80:
        out.append((v & 0x7F) | 0x80)
        v >>= 7
    out.append(v)
    return bytes(out)


def dec_varint(data, pos):
    result = 0
    shift = 0
    while True:
        if pos >= len(data):
            raise ValueError("truncated varint")
        b = data[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if not b & 0x80:
            return result, pos
        shift += 7
        if shift > 70:
            raise ValueError("varint too long")


def read_fields(data):
    """Top-level fields as (number, wire type, value) in order. Raises on malformed input."""
    pos = 0
    out = []
    while pos < len(data):
        key, pos = dec_varint(data, pos)
        number, wire = key >> 3, key & 7
        if number == 0:
            raise ValueError("field number 0")
        if wire == 0:
            value, pos = dec_varint(data, pos)
        elif wire == 1:
            if pos + 8 > len(data):
                raise ValueError("truncated fixed64")
            value = data[pos:pos + 8]
            pos += 8
        elif wire == 2:
            length, pos = dec_varint(data, pos)
            if pos + length > len(data):
                raise ValueError("truncated bytes")
            value = data[pos:pos + length]
            pos += length
        elif wire == 5:
            if pos + 4 > len(data):
                raise ValueError("truncated fixed32")
            value = data[pos:pos + 4]
            pos += 4
        else:
            raise ValueError(f"wire type {wire}")
        out.append((number, wire, value))
    return out


VARINT_TYPES = {"int32", "int64", "uint32", "uint64", "bool"}
ZIGZAG_TYPES = {"sint32", "sint64"}
FIXED32_TYPES = {"fixed32", "sfixed32", "float"}
FIXED64_TYPES = {"fixed64", "sfixed64", "double"}


class Schema:
    """Messages and enums read from a .proto file, enough to encode and decode by name."""

    def __init__(self):
        self.messages = {}   # full name -> {number: (name, type, repeated)}
        self.enums = {}      # full name -> {number: name}
        self.package = ""
        self.packed = True   # repeated numbers as one packed field (proto3) or one field each

    @classmethod
    def load(cls, path):
        schema = cls()
        stack = []  # (kind, full name)
        field_re = re.compile(r"^(repeated\s+|optional\s+|required\s+)?([.\w]+)\s+(\w+)\s*=\s*(-?\d+)")
        value_re = re.compile(r"^(\w+)\s*=\s*(-?\d+)")
        with open(path, encoding="utf-8") as fh:
            for raw in fh:
                line = raw.split("//")[0].strip()
                if not line:
                    continue
                m = re.match(r"^package\s+([\w.]+)\s*;", line)
                if m:
                    schema.package = m.group(1)
                    continue
                m = re.match(r"^(message|enum|oneof)\s+(\w+)\s*\{", line)
                if m:
                    kind, name = m.groups()
                    owner = next((full for k, full in reversed(stack) if k == "message"), "")
                    if kind == "oneof":
                        stack.append(("oneof", owner))
                    else:
                        full = f"{owner}.{name}" if owner else name
                        stack.append((kind, full))
                        (schema.messages if kind == "message" else schema.enums).setdefault(full, {})
                    continue
                if line.startswith("}"):
                    if stack:
                        stack.pop()
                    continue
                if not stack:
                    continue
                kind, full = stack[-1]
                if kind == "enum":
                    m = value_re.match(line)
                    if m:
                        schema.enums[full].setdefault(int(m.group(2)), m.group(1))
                else:
                    m = field_re.match(line)
                    if m:
                        label, ftype, fname, number = m.groups()
                        schema.messages[full][int(number)] = (fname, ftype, bool(label and label.startswith("repeated")))
        return schema

    def resolve(self, ftype, scope=""):
        """Full name of a message or enum type as written in a field, or None for a scalar."""
        name = ftype.lstrip(".")
        if self.package and name.startswith(self.package + "."):
            name = name[len(self.package) + 1:]
        if name in self.messages or name in self.enums:
            return name
        parts = scope.split(".") if scope else []
        while parts:
            candidate = ".".join(parts) + "." + name
            if candidate in self.messages or candidate in self.enums:
                return candidate
            parts.pop()
        return None

    def enum_number(self, enum_name, value):
        if isinstance(value, int):
            return value
        for number, name in self.enums[enum_name].items():
            if name == value:
                return number
        raise ValueError(f"{value} is not in enum {enum_name}")

    def encode(self, message, obj):
        fields = self.messages[message]
        by_name = {name: (number, ftype, rep) for number, (name, ftype, rep) in fields.items()}
        out = bytearray()
        for key, value in obj.items():
            if key.isdigit() or (key.startswith("#") and key[1:].isdigit()):
                number = int(key.lstrip("#"))
                fname, ftype, rep = fields.get(number, (key, "bytes", False))
            else:
                if key not in by_name:
                    raise ValueError(f"{message} has no field {key}")
                number, ftype, rep = by_name[key]
            values = value if isinstance(value, list) else [value]
            target = self.resolve(ftype, message)
            if target in self.messages:
                for v in values:
                    body = self.encode(target, v)
                    out += enc_varint(number << 3 | 2) + enc_varint(len(body)) + body
            elif ftype in ("string", "bytes"):
                for v in values:
                    body = bytes.fromhex(v[4:]) if isinstance(v, str) and v.startswith("hex:") else str(v).encode("utf-8")
                    out += enc_varint(number << 3 | 2) + enc_varint(len(body)) + body
            else:
                packed = bytearray()
                for v in values:
                    if target in self.enums:
                        packed += enc_varint(self.enum_number(target, v))
                    elif ftype in VARINT_TYPES:
                        packed += enc_varint(int(v))
                    elif ftype in ZIGZAG_TYPES:
                        v = int(v)
                        packed += enc_varint((v << 1) ^ (v >> 63))
                    elif ftype == "float":
                        packed += struct.pack("<f", v)
                    elif ftype == "double":
                        packed += struct.pack("<d", v)
                    elif ftype in FIXED32_TYPES:
                        packed += struct.pack("<I", int(v) & 0xFFFFFFFF)
                    elif ftype in FIXED64_TYPES:
                        packed += struct.pack("<Q", int(v) & (1 << 64) - 1)
                    else:
                        raise ValueError(f"cannot encode type {ftype}")
                    if not (rep and self.packed):
                        wire = 0 if (target in self.enums or ftype in VARINT_TYPES or ftype in ZIGZAG_TYPES) else (5 if ftype in FIXED32_TYPES else 1)
                        out += enc_varint(number << 3 | wire) + packed
                        packed = bytearray()
                if rep and self.packed:
                    out += enc_varint(number << 3 | 2) + enc_varint(len(packed)) + packed
        return bytes(out)

    def scalar(self, ftype, target, wire, value):
        if wire == 0:
            if target in self.enums:
                return self.enums[target].get(value, value)
            if ftype == "bool":
                return bool(value)
            if ftype in ZIGZAG_TYPES:
                return (value >> 1) ^ -(value & 1)
            if ftype in ("int32", "int64") and value >= 1 << 63:
                return value - (1 << 64)
            return value
        if wire == 5:
            return struct.unpack("<f", value)[0] if ftype == "float" else struct.unpack("<I", value)[0]
        if wire == 1:
            return struct.unpack("<d", value)[0] if ftype == "double" else struct.unpack("<Q", value)[0]
        return value

    def decode(self, message, data):
        """A dict of the message's fields by name; fields it does not know are keyed #number."""
        fields = self.messages.get(message, {})
        out = {}

        def put(key, value, rep):
            if rep or key in out:
                out.setdefault(key, [])
                if not isinstance(out[key], list):
                    out[key] = [out[key]]
                out[key].append(value)
            else:
                out[key] = value

        for number, wire, value in read_fields(data):
            if number not in fields:
                put(f"#{number}", untyped_value(wire, value), False)
                continue
            fname, ftype, rep = fields[number]
            target = self.resolve(ftype, message)
            if wire == 2:
                if target in self.messages:
                    put(fname, self.decode(target, value), rep)
                elif ftype == "string":
                    put(fname, value.decode("utf-8", "replace"), rep)
                elif ftype == "bytes":
                    put(fname, "hex:" + value.hex(), rep)
                else:  # packed numbers
                    pos = 0
                    while pos < len(value):
                        if target in self.enums or ftype in VARINT_TYPES or ftype in ZIGZAG_TYPES:
                            v, pos = dec_varint(value, pos)
                            put(fname, self.scalar(ftype, target, 0, v), True)
                        elif ftype in FIXED32_TYPES:
                            put(fname, self.scalar(ftype, target, 5, value[pos:pos + 4]), True)
                            pos += 4
                        else:
                            put(fname, self.scalar(ftype, target, 1, value[pos:pos + 8]), True)
                            pos += 8
            else:
                put(fname, self.scalar(ftype, target, wire, value), rep)
        return out


def untyped_value(wire, value):
    if wire == 0:
        return value
    if wire in (1, 5):
        return "hex:" + value.hex()
    return untyped(value)


def untyped(data):
    """Best guess at bytes with no schema: a nested message, else text, else hex."""
    if not data:
        return ""
    try:
        fields = read_fields(data)
        if fields and all(0 < n < 5000 for n, _, _ in fields):
            out = {}
            for number, wire, value in fields:
                key = f"#{number}"
                v = untyped_value(wire, value)
                if key in out:
                    if not isinstance(out[key], list):
                        out[key] = [out[key]]
                    out[key].append(v)
                else:
                    out[key] = v
            return out
    except ValueError:
        pass
    try:
        text = data.decode("utf-8")
        if all(c.isprintable() for c in text):
            return text
    except UnicodeDecodeError:
        pass
    return "hex:" + data.hex()


def message_code(schema, command):
    """(number, CamelCase message name guess) for a command given as a number or enum name."""
    try:
        return int(command, 0), None
    except ValueError:
        pass
    if schema is None:
        raise SystemExit(f"{command}: command names need --proto")
    for prefix in ("", "PHONE_COMMAND_"):
        for number, name in schema.enums.get("MessageCode", {}).items():
            if name == prefix + command:
                short = name[len("PHONE_COMMAND_"):] if name.startswith("PHONE_COMMAND_") else name
                return number, "".join(part.capitalize() for part in short.split("_"))
    raise SystemExit(f"{command} is not in MessageCode")


def code_name(schema, number):
    if schema is None:
        return hex(number)
    return schema.enums.get("MessageCode", {}).get(number, hex(number))


def build_request(schema, parts):
    """(code, payload, reply message name) from COMMAND [MESSAGE JSON] or COMMAND hex:..."""
    code, guess = message_code(schema, parts[0])
    payload = b""
    message = guess
    if len(parts) >= 2 and parts[1].startswith("hex:"):
        payload = bytes.fromhex(parts[1][4:])
    elif len(parts) >= 2:
        if schema is None:
            raise SystemExit("typed payloads need --proto; use hex:...")
        message = parts[1]
        if message not in schema.messages:
            raise SystemExit(f"no message {message} in the .proto")
        payload = schema.encode(message, json.loads(parts[2]) if len(parts) >= 3 else {})
    return code, payload, (message + "Resp") if message else None


def show(schema, reply_name, body):
    if schema is not None and reply_name in schema.messages:
        return json.dumps(schema.decode(reply_name, body), ensure_ascii=False)
    return json.dumps(untyped(body), ensure_ascii=False) if body else "{}"


# Notifications whose message type does not follow from their name
NOTIFICATION_MESSAGES = {
    "CAMERA_NOTIFICATION_BATTERY_UPDATE": "NotificationBatteryUpdate",
    "CAMERA_NOTIFICATION_STORAGE_UPDATE": "NotificationCardUpdate",
    "CAMERA_NOTIFICATION_CURRENT_CAPTURE_STATUS": "CameraCaptureStatus",
}


def show_notification(schema, code, body):
    name = code_name(schema, code)
    message = NOTIFICATION_MESSAGES.get(name)
    return f"{name} {show(schema, message, body)}"


# ---------------------------------------------------------------- Wi-Fi port 6666

SYNC = b"\x06\x00\x00syNceNdinS"
KEEPALIVE = b"\x05\x00\x00"


def frame(payload):
    return struct.pack("<I", len(payload) + 4) + payload


def tcp_command(code, seq, body):
    header = b"\x04\x00\x00" + struct.pack("<H", code) + b"\x02" + struct.pack("<I", seq)[:3] + b"\x80\x00\x00"
    return frame(header + body)


class TcpLink:
    def __init__(self, host, port, schema, quiet=False):
        self.schema = schema
        self.quiet = quiet
        self.sock = socket.create_connection((host, port), timeout=5)
        self.sock.settimeout(None)
        self.seq = 0
        self.replies = {}
        self.cond = threading.Condition()
        self.alive = True
        self.sock.sendall(frame(SYNC))
        threading.Thread(target=self._reader, daemon=True).start()
        threading.Thread(target=self._keepalive, daemon=True).start()

    def _keepalive(self):
        while self.alive:
            time.sleep(1.0)
            try:
                self.sock.sendall(frame(KEEPALIVE))
            except OSError:
                return

    def _reader(self):
        buf = b""
        while self.alive:
            try:
                chunk = self.sock.recv(65536)
            except OSError:
                break
            if not chunk:
                break
            buf += chunk
            while len(buf) >= 4:
                (length,) = struct.unpack("<I", buf[:4])
                if length < 4 or len(buf) < length:
                    break
                packet, buf = buf[4:length], buf[length:]
                self._packet(packet)
        self.alive = False
        with self.cond:
            self.cond.notify_all()

    def _packet(self, packet):
        if len(packet) < 12 or packet[:3] != b"\x04\x00\x00":
            return
        code = struct.unpack("<H", packet[3:5])[0]
        seq = int.from_bytes(packet[6:9], "little")
        body = packet[12:]
        with self.cond:
            if seq in self.replies and self.replies[seq] is None:
                self.replies[seq] = (code, body)
                self.cond.notify_all()
                return
        if not self.quiet:
            print(f"  << {show_notification(self.schema, code, body)}", flush=True)

    def request(self, code, body, timeout=8.0):
        self.seq += 1
        seq = self.seq
        with self.cond:
            self.replies[seq] = None
        self.sock.sendall(tcp_command(code, seq, body))
        deadline = time.time() + timeout
        with self.cond:
            while self.replies[seq] is None and self.alive:
                left = deadline - time.time()
                if left <= 0:
                    break
                self.cond.wait(left)
            return self.replies.pop(seq)

    def close(self):
        self.alive = False
        try:
            self.sock.close()
        except OSError:
            pass


def run_tcp(args, schema):
    groups = [[]]
    for token in args.request:
        if token == "--":
            groups.append([])
        else:
            groups[-1].append(token)
    link = TcpLink(args.host, args.port, schema)
    time.sleep(0.3)
    try:
        for parts in groups:
            if not parts:
                continue
            code, payload, reply_name = build_request(schema, parts)
            reply = link.request(code, payload, args.timeout)
            head = f"{code_name(schema, code)} {payload.hex() or '(empty)'}"
            if reply is None:
                print(f"{head}\n  -> no reply in {args.timeout:g} s", flush=True)
                continue
            status, body = reply
            print(f"{head}\n  -> {status} {show(schema, args.reply or reply_name, body) if status == 200 else show(schema, None, body)}", flush=True)
        if args.listen:
            time.sleep(args.listen)
    finally:
        link.close()


# ---------------------------------------------------------------- Bluetooth

def crc16_modbus(data):
    crc = 0xFFFF
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = (crc >> 1) ^ 0xA001 if crc & 1 else crc >> 1
    return crc


def ble_packet(type_byte, subtype, inner):
    head = bytes([0xFF, type_byte, subtype]) + struct.pack("<H", len(inner)) + inner
    return head + struct.pack("<H", crc16_modbus(head))


def ble_inner(code, seq, payload):
    total = 16 + len(payload)
    return (struct.pack("<I", total) + b"\x04\x00\x00" + struct.pack("<H", code) + b"\x02" +
            bytes([seq & 0xFF]) + b"\x00\x00\x80\x00\x00" + payload)


def ble_parse(raw):
    """(type, subtype, inner) of a packet from the camera, or None when it is not whole."""
    if len(raw) < 7 or raw[0] != 0xFF:
        return None
    size = struct.unpack("<H", raw[3:5])[0]
    if len(raw) < 5 + size + 2:
        return None
    if crc16_modbus(raw[:5 + size]) != struct.unpack("<H", raw[5 + size:7 + size])[0]:
        return None
    return raw[1], raw[2], raw[5:5 + size]


async def find_camera(prefix, seconds=10.0):
    from bleak import BleakScanner

    def match(device, adv):
        name = adv.local_name or device.name or ""
        uuids = [u.lower() for u in (adv.service_uuids or [])]
        if prefix and not name.startswith(prefix):
            return False
        return INSTA360_COMPANY_ID in (adv.manufacturer_data or {}) or any(u[4:8] == "be80" for u in uuids)

    return await BleakScanner.find_device_by_filter(match, timeout=seconds)


async def run_scan(args):
    from bleak import BleakScanner
    seen = {}

    def cb(device, adv):
        md = adv.manufacturer_data or {}
        uuids = [u.lower() for u in (adv.service_uuids or [])]
        if INSTA360_COMPANY_ID in md or any(u[4:8] == "be80" for u in uuids):
            seen[device.address] = (adv.local_name or device.name or "", adv.rssi, md.get(INSTA360_COMPANY_ID, b"").hex())

    scanner = BleakScanner(cb)
    await scanner.start()
    await asyncio.sleep(args.seconds)
    await scanner.stop()
    for address, (name, rssi, data) in seen.items():
        print(f"{address}  {name!r}  rssi {rssi}  advert {data}")
    if not seen:
        print("no camera seen")


async def run_hold(args, schema):
    from bleak import BleakClient

    os.makedirs(args.dir, exist_ok=True)
    stop_path = os.path.join(args.dir, "stop")
    inbox_path = os.path.join(args.dir, "inbox")
    log_path = os.path.join(args.dir, "ble.log")
    for path in (stop_path, inbox_path):
        if os.path.exists(path):
            os.remove(path)
    log = open(log_path, "a", encoding="utf-8")

    def note(text):
        line = f"{time.strftime('%H:%M:%S')}.{int(time.time() * 1000) % 1000:03d} {text}"
        log.write(line + "\n")
        log.flush()
        print(line, flush=True)

    device = await find_camera(args.name)
    if device is None:
        note("no camera found")
        return 1
    note(f"found {device.name} {device.address}")
    outgoing = asyncio.Queue()
    state = {"answering": False, "seq": 0}

    def on_notify(_, data):
        raw = bytes(data)
        parsed = ble_parse(raw)
        if parsed is None:
            note(f"RX raw {raw.hex()}")
            return
        type_byte, subtype, inner = parsed
        if type_byte == 0x0D:
            verdict = "accepted" if inner[:1] == bytes([1]) else "refused"
            note(f"wake authorization {verdict} ({raw.hex()})")
            return
        if not state["answering"]:
            state["answering"] = True
            note("camera is answering")
        if subtype == 0x41:
            note("sync from camera")
            outgoing.put_nowait(ble_packet(0x07, 0x41, bytes(7)))
            return
        if len(inner) >= 16 and inner[4] == 0x04:
            code = struct.unpack("<H", inner[7:9])[0]
            seq = inner[10]
            body = inner[16:]
            if code in (200, 400, 500, 501):
                note(f"REPLY seq={seq} status={code} {body.hex()}")
            elif (code, body) == state.get("last_notification"):
                # Some notifications repeat every second while nothing changes
                state["repeats"] = state.get("repeats", 0) + 1
            else:
                if state.get("repeats"):
                    note(f"  (the last notification came {state['repeats']} more times)")
                state["last_notification"] = (code, body)
                state["repeats"] = 0
                note(f"NOTIFY {code:#06x} {show_notification(schema, code, body)} raw={body.hex()}")
        elif inner != b"\x07\x00\x00\x00\x05\x00\x00":
            note(f"RX {raw.hex()}")

    async with BleakClient(device, timeout=20.0) as client:
        note(f"linked, mtu {client.mtu_size}")
        await client.start_notify(BE82, on_notify)
        if args.wake:
            wake_id = os.environ.get("OPEN360_WAKE_ID", "")
            if len(wake_id) != 36:
                note("OPEN360_WAKE_ID is not set to a 36-character id; not waking")
            else:
                await client.write_gatt_char(BE81, ble_packet(0x0C, 0x02, wake_id.encode("ascii")), response=True)
                note("wake-up authorization sent")
        last_keepalive = 0.0
        inbox_pos = 0
        while client.is_connected and not os.path.exists(stop_path):
            while not outgoing.empty():
                await client.write_gatt_char(BE81, outgoing.get_nowait(), response=True)
            if os.path.exists(inbox_path):
                with open(inbox_path, encoding="utf-8") as fh:
                    fh.seek(inbox_pos)
                    lines = fh.readlines()
                    inbox_pos = fh.tell()
                for line in lines:
                    parts = line.split()
                    if len(parts) < 2:
                        continue
                    code = int(parts[1])
                    payload = bytes.fromhex(parts[2]) if len(parts) > 2 else b""
                    state["seq"] = state["seq"] % 254 + 1
                    note(f"SEND tag={parts[0]} seq={state['seq']} code={code} {payload.hex()}")
                    await client.write_gatt_char(BE81, ble_packet(0x07, 0x40, ble_inner(code, state["seq"], payload)), response=True)
            now = time.time()
            if state["answering"] and now - last_keepalive >= 2.0:
                last_keepalive = now
                await client.write_gatt_char(BE81, ble_packet(0x07, 0x40, b"\x07\x00\x00\x00\x05\x00\x00"), response=True)
            await asyncio.sleep(0.1)
        note("link ended" if not client.is_connected else "stopping")
    return 0


def run_ble(args, schema):
    code, payload, reply_name = build_request(schema, args.request)
    tag = f"t{int(time.time() * 1000)}"
    log_path = os.path.join(args.dir, "ble.log")
    start = os.path.getsize(log_path) if os.path.exists(log_path) else 0
    with open(os.path.join(args.dir, "inbox"), "a", encoding="utf-8") as fh:
        fh.write(f"{tag} {code} {payload.hex()}\n")
    deadline = time.time() + args.timeout
    seq = None
    print(f"{code_name(schema, code)} {payload.hex() or '(empty)'}")
    while time.time() < deadline:
        time.sleep(0.1)
        with open(log_path, encoding="utf-8") as fh:
            fh.seek(start)
            for line in fh:
                if seq is None:
                    m = re.search(rf"SEND tag={tag} seq=(\d+)", line)
                    if m:
                        seq = m.group(1)
                    continue
                m = re.search(rf"REPLY seq={seq} status=(\d+) ?([0-9a-f]*)", line)
                if m:
                    status, body = int(m.group(1)), bytes.fromhex(m.group(2))
                    print(f"  -> {status} {show(schema, args.reply or reply_name, body) if status == 200 else show(schema, None, body)}")
                    return 0
    print(f"  -> no reply in {args.timeout:g} s")
    return 1


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--proto", help="a .proto file of the camera's messages, for names")
    parser.add_argument("--unpacked", action="store_true",
                        help="send repeated numbers one field each, as the Insta360 app does in SetOptions")
    sub = parser.add_subparsers(dest="mode", required=True)
    p = sub.add_parser("scan")
    p.add_argument("--seconds", type=float, default=8.0)
    p = sub.add_parser("hold")
    p.add_argument("--dir", required=True)
    p.add_argument("--name", default="", help="only a camera whose name starts with this")
    p.add_argument("--wake", action="store_true")
    p = sub.add_parser("ble")
    p.add_argument("--dir", required=True)
    p.add_argument("--reply")
    p.add_argument("--timeout", type=float, default=8.0)
    p.add_argument("request", nargs="+")
    p = sub.add_parser("tcp")
    p.add_argument("--host", default="192.168.42.1")
    p.add_argument("--port", type=int, default=6666)
    p.add_argument("--reply")
    p.add_argument("--timeout", type=float, default=8.0)
    p.add_argument("--listen", type=float, default=0.0, help="seconds to go on printing notifications afterwards")
    p.add_argument("request", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    schema = Schema.load(args.proto) if args.proto else None
    if schema is not None and args.unpacked:
        schema.packed = False
    if args.mode == "scan":
        asyncio.run(run_scan(args))
    elif args.mode == "hold":
        sys.exit(asyncio.run(run_hold(args, schema)))
    elif args.mode == "ble":
        sys.exit(run_ble(args, schema))
    else:
        run_tcp(args, schema)


if __name__ == "__main__":
    main()
