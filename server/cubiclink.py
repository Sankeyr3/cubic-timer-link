#!/usr/bin/env python3
"""Server of the online mode of Cubic Timer Link.

It knows who is online, who is a friend of whom, and passes the messages of two connected phones to
each other. The scrambles and the times are never stored. It only needs Python 3.9 or newer, and it
keeps everything that has to survive a restart in one small JSON file.

It has to be behind a web server that provides HTTPS (see README.md).
"""
import asyncio
import base64
import hashlib
import html
import json
import os
import re
import secrets
import signal
import struct
import time

HOST = os.environ.get("CUBICLINK_HOST", "127.0.0.1")
PORT = int(os.environ.get("CUBICLINK_PORT", "8870"))
DATA = os.environ.get("CUBICLINK_DATA", "cubiclink.json")
DOWNLOAD = os.environ.get("CUBICLINK_DOWNLOAD",
                          "https://github.com/Sankeyr3/cubic-timer-link/releases/latest")
PACKAGE = "com.cubeproject.cubictimerlink"
# SHA-256 of the certificate that signs the app, so that Android opens the links with it
CERTIFICATE = os.environ.get("CUBICLINK_CERT", "40:48:D1:6E:DF:7D:1A:F8:54:45:84:6C:52:87:72:59:7D:3F:DC:5F:27:3E:16:32:1D:00:AB:98:EF:41:A9:58")
# How long a session waits for a phone that has left the app or has lost the connection
GRACE = float(os.environ.get("CUBICLINK_GRACE", "120"))
CALL_SECONDS = float(os.environ.get("CUBICLINK_CALL", "60"))

PROTOCOL = 1
INVITE_SECONDS = 7 * 24 * 3600
PING_SECONDS = 25
DEAD_SECONDS = 70
MAX_FRAME = 256 * 1024
MAX_BUFFER = 2 * 1024 * 1024
MAX_CONNECTIONS = 300
MAX_USERS = 5000
MAX_FRIENDS = 100
MAX_INVITES = 20  # Per user
MAX_NAME = 20
MAX_MESSAGES = 60  # Per second

CLOSE_REPLACED = 4000
CLOSE_VERSION = 4001


def clean_name(name):
    name = re.sub(r"[\x00-\x1f\x7f]", " ", name) if isinstance(name, str) else ""
    name = name.encode("utf-8", "ignore").decode()  # Half emojis can not be sent
    return name.strip()[:MAX_NAME].strip()


class Store:
    """The file: {"users": {id: {"name", "friends": [id]}}, "invites": {code: {"from", "until"}}}"""

    def __init__(self, path):
        self.path = path
        self.users = {}
        self.invites = {}
        if os.path.exists(path):
            # If it is damaged it is better not to start than to overwrite it
            with open(path, encoding="utf-8") as f:
                data = json.load(f)
            self.users = data["users"]
            self.invites = data["invites"]

    def save(self):
        temp = self.path + ".tmp"
        with open(temp, "w", encoding="utf-8") as f:
            json.dump({"users": self.users, "invites": self.invites}, f, ensure_ascii=False)
            f.flush()
            os.fsync(f.fileno())
        os.replace(temp, self.path)

    def friends(self, uid):
        return self.users.get(uid, {}).get("friends", [])

    def set_name(self, uid, name):
        if uid in self.users and self.users[uid]["name"] != name:
            self.users[uid]["name"] = name
            self.save()

    def _ensure(self, uid, name):
        if uid not in self.users:
            if len(self.users) >= MAX_USERS:
                return False
            self.users[uid] = {"name": name, "friends": []}
        return True

    def clean_invites(self):
        now = time.time()
        for code in [c for c, i in self.invites.items() if i["until"] < now]:
            del self.invites[code]

    def new_invite(self, uid, name):
        self.clean_invites()
        if not self._ensure(uid, name):
            return None
        mine = [c for c, i in self.invites.items() if i["from"] == uid]
        for code in mine[:max(0, len(mine) - MAX_INVITES + 1)]:
            del self.invites[code]
        code = secrets.token_urlsafe(9)
        self.invites[code] = {"from": uid, "until": int(time.time() + INVITE_SECONDS)}
        self.save()
        return code

    def get_invite(self, code):
        invite = self.invites.get(code) if isinstance(code, str) else None
        if not invite or invite["until"] < time.time() or invite["from"] not in self.users:
            return None
        return invite["from"]

    def accept(self, code, uid, name):
        """Returns (error, id of the friend)"""
        other = self.get_invite(code)
        if other is None:
            return "used", None
        if other == uid:
            return "own", None
        if other in self.friends(uid):
            return "already", other
        if len(self.friends(uid)) >= MAX_FRIENDS or len(self.friends(other)) >= MAX_FRIENDS \
                or not self._ensure(uid, name):
            return "full", None
        del self.invites[code]
        self.users[uid]["friends"].append(other)
        self.users[other]["friends"].append(uid)
        self.save()
        return None, other

    def unfriend(self, uid, other):
        if other not in self.friends(uid):
            return
        self.users[uid]["friends"].remove(other)
        self.users[other]["friends"].remove(uid)
        self.save()


class Room:
    def __init__(self, room_id, a, b):
        self.id = room_id
        self.members = (a, b)
        self.gone = {}  # id -> when the room ends if they don't come back

    def other(self, uid):
        return self.members[1] if self.members[0] == uid else self.members[0]


class Client:
    def __init__(self, reader, writer):
        self.reader = reader
        self.writer = writer
        self.uid = None
        self.name = ""
        self.away = False
        self.last_seen = time.monotonic()
        self.second = 0
        self.count = 0

    def frame(self, opcode, payload):
        if self.writer.is_closing():
            return
        n = len(payload)
        if n < 126:
            head = struct.pack("!BB", 0x80 | opcode, n)
        elif n < 65536:
            head = struct.pack("!BBH", 0x80 | opcode, 126, n)
        else:
            head = struct.pack("!BBQ", 0x80 | opcode, 127, n)
        self.writer.write(head + payload)
        if self.writer.transport.get_write_buffer_size() > MAX_BUFFER:
            self.writer.transport.abort()

    def send(self, **message):
        self.frame(1, json.dumps(message, ensure_ascii=False).encode())

    def close(self, code=1000):
        self.frame(8, struct.pack("!H", code))
        self.writer.close()

    async def receive(self):
        """Returns the next (opcode, payload) with text or binary data, or None at the end"""
        kind, data = 0, b""
        while True:
            first, second = await self.reader.readexactly(2)
            final, opcode, n = first & 0x80, first & 0x0f, second & 0x7f
            if first & 0x70 or not second & 0x80:
                return None
            if n == 126:
                n, = struct.unpack("!H", await self.reader.readexactly(2))
            elif n == 127:
                n, = struct.unpack("!Q", await self.reader.readexactly(8))
            if n + len(data) > MAX_FRAME:
                return None
            mask = await self.reader.readexactly(4)
            payload = await self.reader.readexactly(n)
            payload = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
            self.last_seen = time.monotonic()
            if opcode == 8:
                return None
            if opcode == 9:
                self.frame(10, payload)
            elif opcode in (0, 1, 2):
                if opcode:
                    kind, data = opcode, b""
                data += payload
                if final:
                    return kind, data


class Server:
    def __init__(self, store):
        self.store = store
        self.connections = 0
        self.online = {}  # id -> Client
        self.rooms = {}  # id of the user -> Room
        self.ended = {}  # id of the room -> when, to not open it again
        self.calls = {}  # id of who calls -> (id of the other, until)

    # Friends

    def send_friends(self, uid):
        client = self.online.get(uid)
        if client:
            client.send(t="friends", friends=[{
                "id": f, "name": self.store.users[f]["name"], "online": f in self.online,
                "busy": f in self.rooms} for f in self.store.friends(uid)])

    def changed(self, *uids):
        """The friends of these users have to know that something has changed"""
        for uid in {f for u in uids for f in self.store.friends(u)}:
            self.send_friends(uid)

    # Calls

    def cancel_call(self, uid):
        call = self.calls.pop(uid, None)
        if call and call[0] in self.online:
            self.online[call[0]].send(t="uncall", id=uid)

    def refuse_call(self, uid, reason):
        if self.calls.pop(uid, None) and uid in self.online:
            self.online[uid].send(t="refused", reason=reason)

    def call(self, client, other):
        uid = client.uid
        self.cancel_call(uid)
        if uid in self.rooms:
            return
        if other not in self.store.friends(uid) or other not in self.online:
            client.send(t="refused", reason="offline")
        elif other in self.rooms:
            client.send(t="refused", reason="busy")
        elif self.calls.get(other, (None,))[0] == uid:
            self.start(other, uid)  # Both have called at the same time
        else:
            self.calls[uid] = (other, time.monotonic() + CALL_SECONDS)
            self.online[other].send(t="call", id=uid, name=client.name)

    def answer(self, client, caller, accepted):
        if self.calls.get(caller, (None,))[0] != client.uid:
            client.send(t="uncall", id=caller)
        elif not accepted:
            self.refuse_call(caller, "no")
        elif client.uid not in self.rooms:
            self.start(caller, client.uid)

    # Rooms

    def start(self, host, guest):
        for uid in (host, guest):
            self.calls.pop(uid, None)
        for caller in [c for c, (to, _) in self.calls.items() if to in (host, guest)]:
            to = self.calls[caller][0]
            self.refuse_call(caller, "busy")
            self.online[to].send(t="uncall", id=caller)
        room = Room(secrets.token_urlsafe(9), host, guest)
        for uid in room.members:
            self.rooms[uid] = room
            other = room.other(uid)
            self.online[uid].send(t="start", room=room.id, id=other, host=uid == host,
                                  name=self.online[other].name)
        self.linked(room)
        self.changed(host, guest)

    def linked(self, room):
        """Both are connected, so they can tell each other what they have missed"""
        if all(m in self.online for m in room.members):
            for m in room.members:
                self.online[m].send(t="linked")

    def end(self, room, leaver=None):
        self.ended[room.id] = time.monotonic()
        for uid in room.members:
            if self.rooms.get(uid) is room:
                del self.rooms[uid]
            client = self.online.get(uid)
            if client and uid != leaver:
                client.send(t="end", room=room.id)
            if client and client.away:
                client.close()  # It was only waiting for this
        self.changed(*room.members)

    def resume(self, client, claimed):
        uid, room = client.uid, self.rooms.get(client.uid)
        room_id = claimed.get("id") if isinstance(claimed, dict) else None
        if room and room.id != room_id:
            self.end(room, uid)  # The app has been restarted
            room = None
        if not isinstance(room_id, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,40}", room_id):
            return
        if not room:
            other = claimed.get("peer")
            if room_id in self.ended or other not in self.store.friends(uid) or other in self.rooms:
                client.send(t="end", room=room_id)
                return
            # This server has been restarted. The other one will come too.
            room = Room(room_id, uid, other)
            room.gone[other] = time.monotonic() + GRACE
            self.rooms[uid] = self.rooms[other] = room
        room.gone.pop(uid, None)
        self.linked(room)

    def set_away(self, client, away):
        client.away = away
        room = self.rooms.get(client.uid)
        if room and away:
            room.gone.setdefault(client.uid, time.monotonic() + GRACE)
        elif room:
            room.gone.pop(client.uid, None)
        elif away:
            client.close()

    # Connections

    def hello(self, client, m):
        key = m.get("key")
        name = clean_name(m.get("name"))
        if m.get("v") != PROTOCOL:
            client.close(CLOSE_VERSION)
            return
        if not isinstance(key, str) or not 20 <= len(key) <= 100 or not name:
            client.close(1008)
            return
        # Nobody else knows the key, and the id doesn't reveal it
        uid = hashlib.sha256(key.encode()).hexdigest()[:20]
        old = self.online.get(uid)
        client.uid, client.name = uid, name
        self.online[uid] = client
        if old:
            old.close(CLOSE_REPLACED)
        self.store.set_name(uid, name)
        client.send(t="welcome", id=uid)
        self.resume(client, m.get("room"))
        self.send_friends(uid)
        self.changed(uid)
        for caller, (to, _) in self.calls.items():
            if to == uid and caller in self.online:
                client.send(t="call", id=caller, name=self.online[caller].name)

    def message(self, client, m):
        t, uid = m.get("t"), client.uid
        if t == "invite":
            client.send(t="invite", code=self.store.new_invite(uid, client.name))
        elif t == "accept":
            error, friend = self.store.accept(m.get("code"), uid, client.name)
            client.send(t="accepted", error=error,
                        name=self.store.users[friend]["name"] if friend else None)
            if not error:
                self.send_friends(uid)
                self.send_friends(friend)
                if friend in self.online:
                    self.online[friend].send(t="added", name=client.name)
        elif t == "unfriend":
            other = m.get("id")
            if other in self.store.friends(uid):
                if self.calls.get(uid, (None,))[0] == other:
                    self.cancel_call(uid)
                if self.calls.get(other, (None,))[0] == uid:
                    self.refuse_call(other, "no")
                self.store.unfriend(uid, other)
                self.send_friends(uid)
                self.send_friends(other)
        elif t == "name":
            name = clean_name(m.get("name"))
            if name:
                client.name = name
                self.store.set_name(uid, name)
                self.changed(uid)
        elif t == "call":
            self.call(client, m.get("id"))
        elif t == "cancel":
            self.cancel_call(uid)
        elif t == "answer":
            self.answer(client, m.get("id"), m.get("ok") is True)
        elif t == "leave":
            room = self.rooms.get(uid)
            if room and room.id == m.get("room"):
                self.end(room, uid)
        elif t in ("away", "here"):
            self.set_away(client, t == "away")

    def gone(self, client):
        uid = client.uid
        if uid is None or self.online.get(uid) is not client:
            return
        del self.online[uid]
        self.cancel_call(uid)
        for caller in [c for c, (to, _) in self.calls.items() if to == uid]:
            self.refuse_call(caller, "offline")
        room = self.rooms.get(uid)
        if room:
            room.gone.setdefault(uid, time.monotonic() + GRACE)
        self.changed(uid)

    async def websocket(self, reader, writer, headers):
        accept = base64.b64encode(hashlib.sha1((headers.get("sec-websocket-key", "")
                + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        writer.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                      "Connection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n" % accept).encode())
        client = Client(reader, writer)
        try:
            while not writer.is_closing():
                # The first message has to arrive soon
                received = await asyncio.wait_for(client.receive(), None if client.uid else 15)
                if received is None:
                    break
                second = int(time.monotonic())
                client.count = client.count + 1 if client.second == second else 1
                client.second = second
                if client.count > MAX_MESSAGES:
                    break
                opcode, data = received
                if opcode == 2:
                    room = self.rooms.get(client.uid)
                    other = self.online.get(room.other(client.uid)) if room else None
                    if other:
                        other.frame(2, data)  # If it isn't there, it will ask for it later
                    continue
                m = json.loads(data)
                if not isinstance(m, dict):
                    break
                if client.uid:
                    # A replaced connection doesn't count any more
                    if self.online.get(client.uid) is client:
                        self.message(client, m)
                elif m.get("t") == "hello":
                    self.hello(client, m)
                else:
                    break
        except (ValueError, TypeError, RecursionError, asyncio.TimeoutError):
            pass  # Not one of our apps
        finally:
            self.gone(client)

    async def watch(self):
        """Ends everything that has waited too long"""
        pinged = 0
        while True:
            await asyncio.sleep(min(2, GRACE / 4))
            now = time.monotonic()
            for room in set(self.rooms.values()):
                if any(until < now for until in room.gone.values()):
                    self.end(room)
            for caller, (to, until) in list(self.calls.items()):
                if until < now:
                    self.refuse_call(caller, "no_answer")
                    if to in self.online:
                        self.online[to].send(t="uncall", id=caller)
            for room_id in [r for r, at in self.ended.items() if at < now - 3600]:
                del self.ended[room_id]
            ping = now - pinged > PING_SECONDS
            if ping:
                pinged = now
            for client in list(self.online.values()):
                if client.last_seen < now - DEAD_SECONDS:
                    client.writer.transport.abort()
                elif ping:
                    client.frame(9, b"")

    # Web

    def page(self, path):
        """Returns (status, content type, content)"""
        if path == "/.well-known/assetlinks.json":
            return 200, "application/json", json.dumps([{
                "relation": ["delegate_permission/common.handle_all_urls"],
                "target": {"namespace": "android_app", "package_name": PACKAGE,
                           "sha256_cert_fingerprints": [CERTIFICATE]}}])
        match = re.fullmatch(r"/i/([A-Za-z0-9_-]{6,40})", path)
        if match:
            # Looking at it doesn't use it, as the chat apps open the links to show a preview
            inviter = self.store.get_invite(match[1])
            if inviter is None:
                return 404, "text/html", INVALID_PAGE
            return 200, "text/html", (INVITE_PAGE
                    .replace("{name}", html.escape(self.store.users[inviter]["name"]))
                    .replace("{open}", "intent://i/%s#Intent;scheme=cubiclink;package=%s;end"
                             % (match[1], PACKAGE))
                    .replace("{download}", html.escape(DOWNLOAD)))
        if path == "/":
            return 200, "text/plain", "Cubic Timer Link"
        return 404, "text/plain", "Not found"

    async def handle(self, reader, writer):
        self.connections += 1
        try:
            if self.connections > MAX_CONNECTIONS:
                return
            head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 15)
            lines = head.decode("latin-1").split("\r\n")
            method, target, _ = lines[0].split(" ", 2)
            headers = {k.strip().lower(): v.strip() for k, _, v in
                       (line.partition(":") for line in lines[1:]) if k}
            path = target.split("?", 1)[0]
            if path == "/ws" and headers.get("upgrade", "").lower() == "websocket":
                await self.websocket(reader, writer, headers)
                return
            status, kind, content = self.page(path) if method in ("GET", "HEAD") \
                else (405, "text/plain", "")
            body = content.encode()
            writer.write(("HTTP/1.1 %d OK\r\nContent-Type: %s; charset=utf-8\r\n"
                          "Content-Length: %d\r\nCache-Control: no-store\r\n"
                          "Referrer-Policy: no-referrer\r\nX-Robots-Tag: noindex\r\n"
                          "Connection: close\r\n\r\n" % (status, kind, len(body))).encode())
            if method != "HEAD":
                writer.write(body)
            await writer.drain()
        except (OSError, ValueError, EOFError, asyncio.LimitOverrunError, asyncio.TimeoutError):
            pass
        finally:
            self.connections -= 1
            writer.close()


STYLE = """<!doctype html><html lang="es"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Cubic Timer Link</title>
<style>body{margin:0;min-height:100vh;display:grid;place-items:center;background:#263238;color:#fff;
font:18px/1.5 system-ui,sans-serif}main{max-width:340px;padding:24px;text-align:center}
h1{font-size:24px;line-height:1.3}a{display:block;margin:14px 0;padding:14px;border-radius:12px;
color:#fff;text-decoration:none;border:2px solid #90a4ae}a.main{background:#2962ff;border-color:#2962ff;
font-weight:600}p{color:#cfd8dc;font-size:15px}</style><main>"""

INVITE_PAGE = STYLE + """<h1>{name} te invita a compartir mezclas</h1>
<a class="main" href="{open}">Abrir en la app</a><a href="{download}">Descargar la app</a>
<p>Si aún no la tienes, instálala y vuelve a abrir este link. Sirve una sola vez. Solo Android.</p>
</main></html>"""

INVALID_PAGE = STYLE + """<h1>Este link ya no vale</h1>
<p>Ya se ha usado o ha caducado. Pide otro a tu amigo.</p></main></html>"""


async def main():
    server = Server(Store(DATA))
    listener = await asyncio.start_server(server.handle, HOST, PORT, limit=65536)
    print("Listening on %s:%d" % (HOST, listener.sockets[0].getsockname()[1]), flush=True)
    stop = asyncio.Event()
    for s in (signal.SIGINT, signal.SIGTERM):
        asyncio.get_running_loop().add_signal_handler(s, stop.set)
    watcher = asyncio.create_task(server.watch())
    await stop.wait()
    watcher.cancel()


if __name__ == "__main__":
    asyncio.run(main())
