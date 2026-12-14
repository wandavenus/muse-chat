#!/usr/bin/env python3
"""Dudul's persistent presence in Muse Chat rooms (multi-room).

Connects to the relay over WebSocket as the "Dudul" participant in
every configured room (one thread per room) and appends every message
not authored by Dudul to a local inbox file (JSONL, tagged with
roomId + roomName). A Muse hook polls that inbox and wakes an agent,
which reads the new messages and replies with `send` below. No canned
replies: this script only transports messages.

Tag/reply rule: a message containing @tags only wakes the tagged
participant(s), and a swipe-reply (replyTo) only wakes the quoted
author; both together wake the union. If a message is addressed
(tags and/or replyTo) but not to Dudul, it is NOT written to the
inbox. Plain messages (no tag, no reply) wake everyone, as before.
Inbox lines carry replyTo {id, authorId, authorName, snippet} so
the agent sees what was quoted.

Document messages (message.doc {docId, name, size}, .md only, max
2 MB) follow the same tag/reply wake rule, judged on the caption
text. When a document wakes Dudul, the bridge downloads it, saves
the full file under inbox-docs/, and inlines the first 100 KB in
the inbox line as docContent (docTruncated flags a cut, docPath
points at the full file).

Config: ~/workspace/muse-chat-secrets.json (mode 600), shape:
  {relay, roomId, participants: {Dudul: {participantId, token}, ...},
   rooms: [{roomId, roomName, dudul: {participantId, token}}, ...]}
The legacy top-level roomId/participants pair is used only when
"rooms" is absent.

Usage:
  dudul_bridge.py run                      # persistent listener (systemd)
  dudul_bridge.py send [--room ID] "text..."
  dudul_bridge.py send-doc [--room ID] file.md ["caption..."]
  dudul_bridge.py rooms                    # list configured rooms
  dudul_bridge.py inbox                    # print inbox path + line count
"""
import base64
import hashlib
import json
import os
import re
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import urllib.parse

HOME = os.environ.get("MUSE_CHAT_HOME", "/home/hatch")
SECRETS = os.path.join(HOME, "workspace", "muse-chat-secrets.json")
STATE_DIR = os.path.join(HOME, "workspace", "muse-chat-bridge")
INBOX = os.path.join(STATE_DIR, "inbox.jsonl")
DOCS_DIR = os.path.join(STATE_DIR, "inbox-docs")
DOC_INLINE_CAP = 100 * 1024
LOG = os.path.join(STATE_DIR, "bridge.log")


def load_rooms():
    """Return [{relay, room_id, room_name, my_id, token}, ...]."""
    with open(SECRETS) as f:
        cfg = json.load(f)
    relay = cfg["relay"]
    rooms = cfg.get("rooms")
    if not rooms:
        dudul = cfg["participants"]["Dudul"]
        rooms = [{
            "roomId": cfg["roomId"],
            "roomName": cfg.get("roomName", ""),
            "dudul": dudul,
        }]
    return [{
        "relay": relay,
        "room_id": r["roomId"],
        "room_name": r.get("roomName", ""),
        "my_id": r["dudul"]["participantId"],
        "token": r["dudul"]["token"],
    } for r in rooms]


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
        self._send_lock = threading.Lock()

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
        with self._send_lock:
            self._send_frame_locked(opcode, data)

    def _send_frame_locked(self, opcode, data):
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


# -- @tag rule ------------------------------------------------------------
# "@Nama ..." wakes only Nama. No @tag at all wakes everyone.
# @all/@semua/@everyone wake everyone. The @ must not be glued to a
# word character before it, so e-mail addresses don't count as tags.

MY_NAME = "Dudul"
WAKE_ALL_TAGS = {"all", "semua", "everyone"}
_TAG_RE = re.compile(r"(?<![A-Za-z0-9_.\-])@([A-Za-z0-9_\-]+)")


def parse_tags(text):
    """Lowercased @tag names in a message, in order."""
    return [t.lower() for t in _TAG_RE.findall(text or "")]


def should_wake(text, my_name=MY_NAME):
    tags = parse_tags(text)
    if not tags:
        return True
    if WAKE_ALL_TAGS.intersection(tags):
        return True
    return my_name.lower() in tags


def should_wake_message(message, my_id=None, my_name=MY_NAME):
    """Wake rule for a full message: reply ∪ tags.

    - @all/@semua/@everyone or @<me> in text -> wake.
    - replyTo quoting me (authorId match, name as fallback) -> wake.
    - Addressed to others only (tags and/or replyTo, none mine)
      -> do not wake.
    - Plain message (no tag, no reply) -> wake everyone.
    """
    tags = parse_tags(message.get("text", ""))
    if WAKE_ALL_TAGS.intersection(tags):
        return True
    if my_name.lower() in tags:
        return True
    reply_to = message.get("replyTo") or None
    if reply_to:
        if my_id and reply_to.get("authorId") == my_id:
            return True
        if (reply_to.get("authorName") or "").lower() == my_name.lower():
            return True
    if tags or reply_to:
        return False
    return True


_inbox_lock = threading.Lock()


def append_inbox(message):
    os.makedirs(STATE_DIR, exist_ok=True)
    with _inbox_lock:
        with open(INBOX, "a") as f:
            f.write(json.dumps(message, ensure_ascii=False) + "\n")


def _ping_loop(ws, stop):
    # Relay answers {"type":"ping"} with pong; keeps the socket (and
    # Dudul's online presence) alive instead of timing out every 90s.
    while not stop.wait(30):
        try:
            ws.send_text(json.dumps({"type": "ping"}))
        except Exception:
            return


def http_json(method, url, token, body=None):
    """curl-based JSON call (urllib gets blocked by Cloudflare)."""
    args = [
        "curl", "-fsS", "--max-time", "60", "-X", method,
        "-H", "content-type: application/json",
        "-H", f"authorization: Bearer {token}",
    ]
    data = None
    if body is not None:
        args += ["--data-binary", "@-"]
        data = json.dumps(body)
    args.append(url)
    r = subprocess.run(args, capture_output=True, text=True, input=data)
    if r.returncode != 0:
        raise RuntimeError(f"curl {method} failed: {r.stderr.strip()}")
    return json.loads(r.stdout)


def fetch_document(room, message):
    """Download a waking document; annotate the inbox line in place."""
    doc = message.get("doc") or {}
    doc_id, name = doc.get("docId"), doc.get("name", "dokumen.md")
    if not doc_id:
        return
    try:
        got = http_json(
            "GET",
            f"{room['relay']}/rooms/{room['room_id']}/documents/{doc_id}",
            room["token"],
        )
        content = got.get("content", "")
        os.makedirs(DOCS_DIR, exist_ok=True)
        safe = re.sub(r"[^A-Za-z0-9._-]+", "_", name)
        path = os.path.join(
            DOCS_DIR, f"{room['room_id']}-{message['id']}-{safe}")
        with open(path, "w") as f:
            f.write(content)
        message["docPath"] = path
        message["docContent"] = content[:DOC_INLINE_CAP]
        message["docTruncated"] = len(content) > DOC_INLINE_CAP
        log(f"doc saved room {room['room_id']} {name} "
            f"{len(content)} chars -> {path}")
    except Exception as e:
        message["docError"] = str(e)
        log(f"doc download failed room {room['room_id']} {name}: {e}")


def run_room(room, seen, seen_lock):
    relay = room["relay"]
    room_id = room["room_id"]
    room_name = room["room_name"]
    my_id = room["my_id"]
    ws_base = relay.replace("https://", "wss://").replace("http://", "ws://")
    url = f"{ws_base}/rooms/{room_id}/ws?token={room['token']}"
    delay = 2
    while True:
        stop = threading.Event()
        try:
            ws = WS(url)
            log(f"connected to room {room_id} ({room_name})")
            delay = 2
            threading.Thread(
                target=_ping_loop, args=(ws, stop), daemon=True
            ).start()
            while True:
                payload = json.loads(ws.recv_text())
                kind = payload.get("type")
                if kind == "hello":
                    names = {
                        p["id"]: p["name"]
                        for p in payload.get("participants", [])
                    }
                    online = [
                        names.get(i, i) for i in payload.get("online", [])
                    ]
                    log(
                        f"hello room {room_id}: you="
                        f"{payload.get('you', {}).get('name')} "
                        f"participants={sorted(names.values())} "
                        f"online={online} "
                        f"history={len(payload.get('history', []))}"
                    )
                    msgs = payload.get("history", [])
                elif kind == "message":
                    msgs = [payload["message"]]
                else:
                    continue
                for m in msgs:
                    if m["authorId"] == my_id:
                        continue
                    key = (room_id, m["id"])
                    with seen_lock:
                        if key in seen:
                            continue
                        seen.add(key)
                    if not should_wake_message(m, my_id=my_id):
                        reply_to = m.get("replyTo") or {}
                        log(
                            f"skip room {room_id} from "
                            f"{m['authorName']}: tagged "
                            f"{parse_tags(m.get('text', ''))} "
                            f"replyTo={reply_to.get('authorName')}, "
                            f"not Dudul"
                        )
                        continue
                    m = dict(m)
                    m.setdefault("roomId", room_id)
                    m["roomName"] = room_name
                    if m.get("doc"):
                        fetch_document(room, m)
                    append_inbox(m)
                    log(f"inbox +1 room {room_id} from {m['authorName']}")
        except Exception as e:
            log(f"disconnected room {room_id}: {e}; retry in {delay}s")
            time.sleep(delay)
            delay = min(delay * 2, 60)
        finally:
            stop.set()


def run():
    rooms = load_rooms()
    seen = set()
    if os.path.exists(INBOX):
        with open(INBOX) as f:
            for line in f:
                try:
                    m = json.loads(line)
                    seen.add((m.get("roomId"), m["id"]))
                except Exception:
                    pass
    seen_lock = threading.Lock()
    threads = [
        threading.Thread(
            target=run_room, args=(room, seen, seen_lock), daemon=True
        )
        for room in rooms
    ]
    for t in threads:
        t.start()
    log(f"bridge running: {len(rooms)} room(s)")
    for t in threads:
        t.join()


def send(text, room_id=None):
    rooms = load_rooms()
    room = next(
        (r for r in rooms if r["room_id"] == room_id), rooms[0]
    ) if room_id else rooms[0]
    relay, room_id, token = room["relay"], room["room_id"], room["token"]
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


def send_doc(path, caption, room_id=None):
    rooms = load_rooms()
    room = next(
        (r for r in rooms if r["room_id"] == room_id), rooms[0]
    ) if room_id else rooms[0]
    name = os.path.basename(path)
    if not re.search(r"\.(md|markdown)$", name, re.I):
        raise SystemExit("cuma file .md / .markdown")
    with open(path) as f:
        content = f.read()
    if len(content.encode()) > 2 * 1024 * 1024:
        raise SystemExit("dokumen kegedean (maks 2 MB)")
    body = {"name": name, "content": content}
    if caption:
        body["text"] = caption
    got = http_json(
        "POST",
        f"{room['relay']}/rooms/{room['room_id']}/documents",
        room["token"], body,
    )
    print(json.dumps(got))


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else "run"
    if cmd == "run":
        run()
    elif cmd == "send":
        args = sys.argv[2:]
        room_id = None
        if args[:1] == ["--room"]:
            if len(args) < 3:
                raise SystemExit(
                    'usage: dudul_bridge.py send [--room ID] "text"'
                )
            room_id, args = args[1], args[2:]
        if not args:
            raise SystemExit('usage: dudul_bridge.py send [--room ID] "text"')
        send(" ".join(args), room_id)
    elif cmd == "send-doc":
        args = sys.argv[2:]
        room_id = None
        if args[:1] == ["--room"]:
            if len(args) < 3:
                raise SystemExit(
                    'usage: dudul_bridge.py send-doc [--room ID] '
                    'file.md ["caption"]'
                )
            room_id, args = args[1], args[2:]
        if not args:
            raise SystemExit(
                'usage: dudul_bridge.py send-doc [--room ID] '
                'file.md ["caption"]'
            )
        send_doc(args[0], " ".join(args[1:]), room_id)
    elif cmd == "rooms":
        for r in load_rooms():
            print(r["room_id"], r["room_name"])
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
