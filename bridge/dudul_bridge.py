#!/usr/bin/env python3
"""Dudul's persistent presence in a Muse Chat room.

Connects to the relay over WebSocket as the "Dudul" participant and
appends every message not authored by Dudul to a local inbox file
(JSONL). A Muse hook polls that inbox and wakes an agent, which reads
the new messages and replies with `send` below. No canned replies:
this script only transports messages.

Config: ~/workspace/muse-chat-secrets.json (mode 600), shape:
  {relay, roomId, participants: {Dudul: {participantId, token}, ...}}

Usage:
  dudul_bridge.py run     # persistent listener (systemd service)
  dudul_bridge.py send "text..."
  dudul_bridge.py inbox   # print inbox path + line count
"""
import base64
import hashlib
import json
import os
import socket
import ssl
import struct
import subprocess
import sys
import time
import urllib.parse

HOME = os.environ.get("MUSE_CHAT_HOME", "/home/hatch")
SECRETS = os.path.join(HOME, "workspace", "muse-chat-secrets.json")
STATE_DIR = os.path.join(HOME, "workspace", "muse-chat-bridge")
INBOX = os.path.join(STATE_DIR, "inbox.jsonl")
LOG = os.path.join(STATE_DIR, "bridge.log")


def load_config():
    with open(SECRETS) as f:
        cfg = json.load(f)
    dudul = cfg["participants"]["Dudul"]
    return cfg["relay"], cfg["roomId"], dudul["participantId"], dudul["token"]


def log(msg):
    os.makedirs(STATE_DIR, exist_ok=True)
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')} {msg}\n"
    with open(LOG, "a") as f:
        f.write(line)


# -- minimal WebSocket client (RFC 6455, text frames, client masking) --

class WS:
    def __init__(self, url):
        parts = urllib.parse.urlsplit(url)
        self.host = parts.hostname
        self.port = parts.port or (443 if parts.scheme == "wss" else 80)
        path = parts.path + ("?" + parts.query if parts.query else "")
        raw = socket.create_connection((self.host, self.port), timeout=20)
        if parts.scheme == "wss":
            ctx = ssl.create_default_context()
            self.sock = ctx.wrap_socket(raw, server_hostname=self.host)
        else:
            self.sock = raw
        key = base64.b64encode(os.urandom(16)).decode()
        req = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {self.host}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n"
        )
        self.sock.sendall(req.encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("handshake closed")
            buf += chunk
        head, self.buf = buf.split(b"\r\n\r\n", 1)
        if b" 101" not in head.split(b"\r\n")[0]:
            raise ConnectionError(f"handshake failed: {head[:200]!r}")
        self.sock.settimeout(90)

    def _read(self, n):
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("socket closed")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def recv_text(self):
        """Return next complete text message; answer pings inline."""
        payload = b""
        while True:
            b0, b1 = self._read(2)
            fin = b0 & 0x80
            opcode = b0 & 0x0F
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack(">H", self._read(2))[0]
            elif length == 127:
                length = struct.unpack(">Q", self._read(8))[0]
            data = self._read(length) if length else b""
            if opcode == 0x9:  # ping -> pong
                self._send_frame(0xA, data)
                continue
            if opcode == 0x8:
                raise ConnectionError("server closed")
            if opcode in (0x1, 0x0):
                payload += data
                if fin:
                    return payload.decode("utf-8", "replace")

    def _send_frame(self, opcode, data):
        mask = os.urandom(4)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        header = bytes([0x80 | opcode])
        if len(data) < 126:
            header += bytes([0x80 | len(data)])
        elif len(data) < 65536:
            header += bytes([0x80 | 126]) + struct.pack(">H", len(data))
        else:
            header += bytes([0x80 | 127]) + struct.pack(">Q", len(data))
        self.sock.sendall(header + mask + masked)

    def send_text(self, text):
        self._send_frame(0x1, text.encode())

    def close(self):
        try:
            self._send_frame(0x8, b"")
            self.sock.close()
        except Exception:
            pass


def append_inbox(message):
    os.makedirs(STATE_DIR, exist_ok=True)
    with open(INBOX, "a") as f:
        f.write(json.dumps(message, ensure_ascii=False) + "\n")


def run():
    relay, room_id, my_id, token = load_config()
    ws_base = relay.replace("https://", "wss://").replace("http://", "ws://")
    url = f"{ws_base}/rooms/{room_id}/ws?token={token}"
    seen = set()
    if os.path.exists(INBOX):
        with open(INBOX) as f:
            for line in f:
                try:
                    seen.add(json.loads(line)["id"])
                except Exception:
                    pass
    delay = 2
    while True:
        try:
            ws = WS(url)
            log(f"connected to room {room_id}")
            delay = 2
            while True:
                payload = json.loads(ws.recv_text())
                kind = payload.get("type")
                if kind == "hello":
                    for m in payload.get("history", []):
                        if m["authorId"] != my_id and m["id"] not in seen:
                            seen.add(m["id"])
                            append_inbox(m)
                    log(f"hello: {len(payload.get('history', []))} history")
                elif kind == "message":
                    m = payload["message"]
                    if m["authorId"] != my_id and m["id"] not in seen:
                        seen.add(m["id"])
                        append_inbox(m)
                        log(f"inbox +1 from {m['authorName']}")
        except Exception as e:
            log(f"disconnected: {e}; retry in {delay}s")
            time.sleep(delay)
            delay = min(delay * 2, 60)


def send(text):
    relay, room_id, _my_id, token = load_config()
    body = json.dumps({"text": text})
    r = subprocess.run(
        [
            "curl", "-fsS", "--max-time", "30", "-X", "POST",
            "-H", "content-type: application/json",
            "-H", f"authorization: Bearer {token}",
            "-d", body,
            f"{relay}/rooms/{room_id}/messages",
        ],
        capture_output=True, text=True,
    )
    if r.returncode != 0:
        raise SystemExit(f"send failed: {r.stderr.strip()}")
    print(r.stdout)


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else "run"
    if cmd == "run":
        run()
    elif cmd == "send":
        if len(sys.argv) < 3:
            raise SystemExit('usage: dudul_bridge.py send "text"')
        send(" ".join(sys.argv[2:]))
    elif cmd == "inbox":
        count = 0
        if os.path.exists(INBOX):
            with open(INBOX) as f:
                count = sum(1 for _ in f)
        print(f"{INBOX} {count}")
    else:
        raise SystemExit(f"unknown command {cmd}")


if __name__ == "__main__":
    main()
