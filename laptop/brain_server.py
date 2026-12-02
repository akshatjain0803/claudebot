"""
brain_server.py - ClaudeBot's brain server (runs on the laptop).

* Wi-Fi hub: the phone on the robot connects here over WebSocket (port 8765).
* MCP server: gives Claude tools to hear, speak, emote, look, move and remember.

Claude Code (or Claude Desktop) starts this file. Only ONE copy may run at a time,
because it owns port 8765.
"""

import asyncio
import base64
import collections
import json
import socket
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse
from contextlib import asynccontextmanager
from pathlib import Path

import anyio
from mcp.server.fastmcp import FastMCP, Image
from websockets.asyncio.server import serve

from robot_link import RobotLink, load_config

HERE = Path(__file__).resolve().parent
MEM = HERE / "memory"
LOGS = HERE / "robot_log"
MEM.mkdir(exist_ok=True)
LOGS.mkdir(exist_ok=True)

cfg = load_config()
TRANSPORT = cfg.get("transport", "phone")      # "phone" (Wi-Fi via phone) or "bluetooth" (laptop COM port)
WS_PORT = int(cfg.get("ws_port", 8765))
DASH_PORT = int(cfg.get("dashboard_port", 8766))
DISCOVERY_PORT = 8767
WAIT_FOR = ("OK", "ERR", "STOP", "DIST", "SCAN", "STATUS", "SENS")
EMOTIONS = ["neutral", "happy", "excited", "curious", "thinking", "love",
            "sleepy", "sad", "confused", "surprised", "angry"]


def log(msg: str):
    print(f"[brain] {msg}", file=sys.stderr, flush=True)


def diary(kind: str, text: str):
    day = time.strftime("%Y-%m-%d")
    with open(LOGS / f"diary_{day}.md", "a", encoding="utf-8") as f:
        f.write(f"- {time.strftime('%H:%M:%S')} **{kind}**: {text}\n")


def lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


class HouseMap:
    """Rough map from dead reckoning: obstacle cells (10 cm), the path driven, named places. Saved in memory/map.json."""
    CELL = 10

    def __init__(self, path: Path):
        self.path = path
        self.obstacles: dict[str, int] = {}
        self.trail: list[list[int]] = []
        self.pose = [0, 0, 0]
        self.places: dict[str, list[int]] = {}
        self.dirty = False
        self.saved_at = 0.0
        if path.exists():
            try:
                d = json.loads(path.read_text(encoding="utf-8"))
                self.obstacles = d.get("obstacles", {})
                self.trail = d.get("trail", [])
                self.pose = d.get("pose", [0, 0, 0])
                self.places = d.get("places", {})
            except Exception:
                pass

    def add(self, m: dict):
        self.pose = [int(m.get("x", 0)), int(m.get("y", 0)), int(m.get("theta", 0))]
        last = self.trail[-1] if self.trail else None
        if not last or abs(last[0] - self.pose[0]) + abs(last[1] - self.pose[1]) >= 8:
            self.trail.append(self.pose[:2])
            self.trail = self.trail[-3000:]
        # the robot just drove here, so this spot is free now: chairs, bags and shoes get moved around the house,
        # and old sightings of them must not stay on the map as walls
        cx0, cy0 = self.pose[0] // self.CELL, self.pose[1] // self.CELL
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                self.obstacles.pop(f"{cx0 + dx},{cy0 + dy}", None)
        for x, y in m.get("hits", []):
            k = f"{int(x) // self.CELL},{int(y) // self.CELL}"
            self.obstacles[k] = min(self.obstacles.get(k, 0) + 1, 50)
        self.dirty = True
        if time.time() - self.saved_at > 10:
            self.save()

    def save(self):
        if not self.dirty:
            return
        try:
            self.path.write_text(json.dumps({"obstacles": self.obstacles, "trail": self.trail, "pose": self.pose,
                                             "places": self.places}), encoding="utf-8")
            self.dirty = False
            self.saved_at = time.time()
        except Exception:
            pass

    def reset(self):
        self.obstacles, self.trail, self.pose, self.places = {}, [], [0, 0, 0], {}
        self.dirty = True
        self.save()

    def as_json(self) -> dict:
        return {"cell": self.CELL, "obstacles": [[*map(int, k.split(",")), v] for k, v in self.obstacles.items() if v >= 2],
                "trail": self.trail[-1500:], "pose": self.pose, "places": self.places}

    def ascii(self, cols: int = 48, rows: int = 24) -> str:
        """Coarse top-down picture for Claude: # wall, . driven, R robot, letters = places."""
        pts = [tuple(map(int, k.split(","))) for k, v in self.obstacles.items() if v >= 2]
        trail = [(x // self.CELL, y // self.CELL) for x, y in self.trail]
        allp = pts + trail + [(self.pose[0] // self.CELL, self.pose[1] // self.CELL)]
        if not allp:
            return "(map is empty - roam around to build it)"
        xs = [p[0] for p in allp]; ys = [p[1] for p in allp]
        minx, maxx, miny, maxy = min(xs), max(xs), min(ys), max(ys)
        sx = max(1, -(-(maxx - minx + 1) // cols)); sy = max(1, -(-(maxy - miny + 1) // rows))
        sc = max(sx, sy)
        w = (maxx - minx) // sc + 1; h = (maxy - miny) // sc + 1
        grid = [[" "] * w for _ in range(h)]
        def put(x, y, ch):
            gx, gy = (x - minx) // sc, (maxy - y) // sc
            if 0 <= gx < w and 0 <= gy < h:
                grid[gy][gx] = ch
        for x, y in trail: put(x, y, ".")
        for x, y in pts: put(x, y, "#")
        legend = []
        for i, (name, (px, py)) in enumerate(self.places.items()):
            ch = chr(ord("A") + i % 26)
            put(px // self.CELL, py // self.CELL, ch)
            legend.append(f"{ch}={name}")
        put(self.pose[0] // self.CELL, self.pose[1] // self.CELL, "R")
        scale = f"1 char = {sc * self.CELL} cm, north/up = the direction I faced when the map started"
        return "\n".join("".join(r) for r in grid) + f"\n{scale}\nR=me now (heading {self.pose[2]} deg)  " + "  ".join(legend)


class Hub:
    """Connects the phone (robot body) with Claude's tools."""

    def __init__(self):
        self.phone = None
        self.phone_info: dict = {}
        self.events: asyncio.Queue | None = None
        self.pending: asyncio.Queue | None = None
        self.cmd_lock: asyncio.Lock | None = None
        self.photo_waiters: dict[str, asyncio.Future] = {}
        self.serial = RobotLink(cfg["port"], cfg.get("baud", 9600)) if TRANSPORT == "bluetooth" else None
        self.ws_ok = False
        self.loop: asyncio.AbstractEventLoop | None = None
        self.feed = collections.deque(maxlen=80)      # what the dashboard shows
        self.latency = collections.deque(maxlen=30)   # seconds from "heard" to first reply
        self.heard_at = 0.0
        self.last_sensors = ""
        self.started = time.time()
        self.brain_polling_since = 0.0                # when Claude last called wait_for_event
        self.live_wanted = False                      # live camera on the dashboard
        self.attention = cfg.get("attention", "normal")   # how often Claude looks: low / normal / high
        self.mode = "off"
        self.map = HouseMap(MEM / "map.json")
        self.frame: bytes | None = None
        self.frame_at = 0.0

    def init_async(self):
        self.events = asyncio.Queue()
        self.cmd_lock = asyncio.Lock()
        self.loop = asyncio.get_running_loop()

    def note(self, kind: str, text: str):
        self.feed.append({"t": time.strftime("%H:%M:%S"), "kind": kind, "text": text})

    def replied(self):
        if self.heard_at:
            self.latency.append(round(time.time() - self.heard_at, 2))
            self.heard_at = 0.0

    async def event(self, e: dict):
        e["time"] = time.strftime("%H:%M:%S")
        if e.get("type") not in ("heard", "typed"):
            self.note("event", e.get("type", "?") + (" " + e["line"] if e.get("line") else ""))
        await self.events.put(e)

    async def handler(self, ws):
        try:
            async for raw in ws:
                try:
                    msg = json.loads(raw)
                except Exception:
                    continue
                t = msg.get("type")
                if t == "hello":
                    self.phone = ws
                    self.phone_info.update(msg)
                    log(f"phone connected (app v{msg.get('version')})")
                    await self.event({"type": "phone_connected", "app_version": msg.get("version")})
                    await self.update_streaming()
                    if self.map.trail:                     # carry on the saved map where we left off
                        x, y, th = self.map.pose
                        mp = {"type": "map_pose", "x": x, "y": y, "theta": th}
                        if "home" in self.map.places:
                            mp["hx"], mp["hy"] = self.map.places["home"]
                        await self.to_phone(mp)
                elif t == "frame":
                    try:
                        self.frame = base64.b64decode(msg.get("jpeg", ""))
                        self.frame_at = time.time()
                    except Exception:
                        pass
                elif t == "status":
                    self.phone_info.update(msg)
                elif t == "latency":
                    self.note("timing", f"phone: reply came {msg.get('reply_ms', 0) / 1000:.1f}s after you spoke")
                elif t == "robot":
                    line = msg.get("line", "")
                    if line.startswith("SENS"):
                        self.last_sensors = line
                    if self.pending is not None:
                        await self.pending.put(line)
                    elif not line.startswith(("OK", "DONE")):
                        await self.event({"type": "robot", "line": line})
                elif t == "photo":
                    fut = self.photo_waiters.pop(msg.get("id", ""), None)
                    if fut and not fut.done():
                        fut.set_result(msg)
                elif t == "heard":
                    diary("heard", msg.get("text", ""))
                    self.heard_at = time.time()
                    self.note("heard", f"{msg.get('text', '')}   (loudness {msg.get('loud_db', '?')} dB, ears {msg.get('ear_ms', '?')} ms)")
                    await self.event(msg)
                elif t == "home_set":
                    self.map.places["home"] = [int(msg.get("x", 0)), int(msg.get("y", 0))]
                    self.map.dirty = True
                    self.map.save()
                    self.note("event", "home position saved")
                elif t == "ignored":
                    self.note("ignored", f"{msg.get('text', '')}   (too quiet: {msg.get('loud_db', 0):.1f} dB - background talk?)")
                elif t == "map":
                    self.map.add(msg)
                    self.mode = msg.get("mode", self.mode)
                elif t == "mode_event":
                    self.phone_info["mode"] = msg.get("mode")
                    self.mode = msg.get("mode", "off")
                    # low attention: only tell Claude what really matters
                    if self.attention == "low" and msg.get("state") in ("pause", "person", "found", "near", "lost"):
                        continue
                    await self.event({"type": "mode", "mode": msg.get("mode"), "state": msg.get("state"),
                                      "detail": msg.get("detail", "")})
                elif t == "telemetry":
                    self.last_sensors = msg.get("line", "")
                elif t == "mic":
                    self.phone_info["mic"] = msg.get("enabled")
                    await self.event({"type": "mic", "enabled": msg.get("enabled")})
                elif t in ("touch", "idle"):
                    await self.event(msg)
                elif t == "typed":           # from talk.py on the laptop
                    diary("typed", msg.get("text", ""))
                    self.heard_at = time.time()
                    self.note("typed", msg.get("text", ""))
                    await self.event(msg)
        except Exception:
            pass
        finally:
            if ws is self.phone:
                self.phone = None
                log("phone disconnected")
                await self.event({"type": "phone_disconnected"})

    async def update_streaming(self):
        """Phone streams camera frames when the dashboard live view is on, or attention is high (instant looks)."""
        want = self.live_wanted or self.attention == "high"
        fps = 4 if self.live_wanted else 1
        await self.to_phone({"type": "live", "enabled": want, "fps": fps})
        if not want:
            self.frame = None

    def fresh_frame(self, max_age: float = 2.5) -> bytes | None:
        return self.frame if self.frame and time.time() - self.frame_at < max_age else None

    async def glance_loop(self):
        """High attention: give Claude a regular look through the camera."""
        last = 0.0
        while True:
            await asyncio.sleep(2)
            if self.attention != "high" or self.phone is None:
                continue
            gap = 10 if self.mode != "off" else 45
            if time.time() - last >= gap:
                last = time.time()
                await self.event({"type": "glance", "mode": self.mode})

    async def to_phone(self, obj: dict) -> bool:
        ws = self.phone
        if ws is None:
            return False
        try:
            await ws.send(json.dumps(obj, ensure_ascii=False))
            return True
        except Exception:
            return False

    async def robot(self, cmd: str, finish=None, timeout: float = 2.0) -> list[str]:
        if self.serial is not None:
            return await anyio.to_thread.run_sync(lambda: self.serial.send(cmd, finish=finish, timeout=timeout))
        async with self.cmd_lock:
            q: asyncio.Queue = asyncio.Queue()
            self.pending = q
            try:
                if not await self.to_phone({"type": "robot", "cmd": cmd}):
                    return ["ERR the phone (robot body) is not connected over Wi-Fi"]
                stop_on = tuple(finish) if finish else WAIT_FOR
                lines: list[str] = []
                loop = asyncio.get_running_loop()
                deadline = loop.time() + timeout
                while True:
                    remaining = deadline - loop.time()
                    if remaining <= 0:
                        lines.append("TIMEOUT (no reply from the robot)")
                        break
                    try:
                        line = await asyncio.wait_for(q.get(), remaining)
                    except asyncio.TimeoutError:
                        lines.append("TIMEOUT (no reply from the robot)")
                        break
                    lines.append(line)
                    if line.startswith(stop_on) or (finish and line.startswith(("STOP", "ERR"))):
                        break
                return lines
            finally:
                self.pending = None

    async def photo(self, timeout: float = 8.0) -> tuple[bytes | None, str | None]:
        pid = uuid.uuid4().hex[:8]
        fut = asyncio.get_running_loop().create_future()
        self.photo_waiters[pid] = fut
        if not await self.to_phone({"type": "photo", "id": pid}):
            self.photo_waiters.pop(pid, None)
            return None, "phone not connected"
        try:
            msg = await asyncio.wait_for(fut, timeout)
        except asyncio.TimeoutError:
            self.photo_waiters.pop(pid, None)
            return None, "camera timed out"
        if msg.get("jpeg"):
            data = base64.b64decode(msg["jpeg"])
            (LOGS / "last_look.jpg").write_bytes(data)
            return data, None
        return None, msg.get("error", "no image")


hub = Hub()


@asynccontextmanager
async def lifespan(_server):
    hub.init_async()
    try:
        async with serve(hub.handler, "0.0.0.0", WS_PORT, max_size=8 * 1024 * 1024):
            hub.ws_ok = True
            log(f"Wi-Fi hub listening on ws://{lan_ip()}:{WS_PORT}")
            (LOGS / "address.txt").write_text(f"ws://{lan_ip()}:{WS_PORT}\n", encoding="utf-8")
            start_discovery()
            start_dashboard()
            asyncio.get_running_loop().create_task(hub.glance_loop())
            yield {}
    except OSError as e:
        log(f"could not open port {WS_PORT} ({e}) - is another brain_server already running?")
        yield {}


# ---------------------------------------------------------------- auto-discovery (phone finds laptop)

def start_discovery():
    def run():
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        while True:
            ip = lan_ip()
            msg = f"CLAUDEBOT ws://{ip}:{WS_PORT}".encode()
            parts = ip.split(".")
            targets = {"255.255.255.255"}
            if len(parts) == 4:
                targets.add(".".join(parts[:3] + ["255"]))
            for t in targets:
                try:
                    s.sendto(msg, (t, DISCOVERY_PORT))
                except OSError:
                    pass
            time.sleep(2)
    threading.Thread(target=run, daemon=True, name="discovery").start()


# ---------------------------------------------------------------- dashboard (http://localhost:8766)

def _run(coro, timeout=10):
    """Run a coroutine on the brain's event loop from the dashboard thread."""
    return asyncio.run_coroutine_threadsafe(coro, hub.loop).result(timeout)


def dashboard_state() -> dict:
    lat = list(hub.latency)
    return {
        "brain_address": f"ws://{lan_ip()}:{WS_PORT}",
        "phone": hub.phone is not None,
        "phone_info": hub.phone_info,
        "claude_listening": hub.brain_polling_since > 0,
        "uptime_s": int(time.time() - hub.started),
        "latency": lat,
        "latency_avg": round(sum(lat) / len(lat), 2) if lat else None,
        "sensors": hub.last_sensors,
        "feed": list(hub.feed)[-60:],
        "memory": sorted(p.name for p in MEM.iterdir() if p.is_file()),
        "has_photo": (LOGS / "last_look.jpg").exists(),
        "live": hub.live_wanted,
        "attention": hub.attention,
        "frame_age": round(time.time() - hub.frame_at, 1) if hub.frame else None,
    }


async def dashboard_action(a: dict) -> str:
    kind = a.get("kind")
    if kind == "talk":                      # goes to Claude, like speaking to the robot
        text = (a.get("text") or "").strip()
        if not text:
            return "empty"
        diary("typed", text)
        hub.heard_at = time.time()
        hub.note("typed", text)
        await hub.event({"type": "typed", "text": text})
        return "sent to Claude"
    if kind == "say":                       # speak directly, no Claude
        ok = await hub.to_phone({"type": "say", "text": a.get("text", ""), "emotion": a.get("emotion") or None})
        hub.note("said", "(dashboard) " + a.get("text", ""))
        return "ok" if ok else "phone not connected"
    if kind == "face":
        return "ok" if await hub.to_phone({"type": "face", "emotion": a.get("emotion", "happy")}) else "phone not connected"
    if kind == "drive":
        code = {"forward": "F", "backward": "B", "left": "L", "right": "R"}.get(a.get("dir", ""))
        if not code:
            return "bad direction"
        ms = max(100, min(int(a.get("ms", 400)), 2000))
        return "\n".join(await hub.robot(f"{code}{ms}", finish=("DONE",), timeout=ms / 1000 + 3))
    if kind == "raw":                       # any firmware command: S, P, K, ?, H90, V60 ...
        cmd = (a.get("cmd") or "").strip()[:20]
        return "\n".join(await hub.robot(cmd, timeout=4)) if cmd else "empty"
    if kind == "look":
        data, err = await hub.photo()
        return "ok" if data else f"failed: {err}"
    if kind == "live":
        hub.live_wanted = bool(a.get("enabled"))
        await hub.update_streaming()
        return ("live camera " + ("on" if hub.live_wanted else "off")) if hub.phone else "phone not connected"
    if kind == "attention":
        lvl = a.get("level", "normal")
        if lvl not in ("low", "normal", "high"):
            return "bad level"
        hub.attention = lvl
        cfg["attention"] = lvl
        try:
            (HERE / "config.json").write_text(json.dumps(cfg, indent=2), encoding="utf-8")
        except Exception:
            pass
        await hub.update_streaming()
        await hub.event({"type": "attention", "level": lvl})
        hub.note("event", f"(dashboard) Claude attention -> {lvl}")
        return f"attention {lvl}"
    if kind == "hold":                       # hold-to-drive from the dashboard: fire and forget, no waiting
        l = max(-100, min(100, int(a.get("l", 0)))); r = max(-100, min(100, int(a.get("r", 0))))
        body = f"W{l},{r}"
        x = 0
        for ch in body:
            x ^= ord(ch)
        ok = await hub.to_phone({"type": "robot", "cmd": f"{body}*{x}", "id": "hold"})
        return "ok" if ok else "phone not connected"
    if kind == "set_home":
        ok = await hub.to_phone({"type": "set_home"})
        return "home set here" if ok else "phone not connected"
    if kind == "ear_gate":
        ok = await hub.to_phone({"type": "ear_gate", "db": float(a.get("db", 3))})
        return f"ears: only speech louder than {a.get('db')} dB above room noise" if ok else "phone not connected"
    if kind == "map_reset":
        hub.map.reset()
        await hub.to_phone({"type": "map_reset"})
        return "map cleared"
    if kind == "mode":
        ok = await hub.to_phone({"type": "mode", "mode": a.get("mode", "off")})
        hub.note("event", f"(dashboard) mode -> {a.get('mode', 'off')}")
        return f"mode {a.get('mode', 'off')}" if ok else "phone not connected"
    if kind == "follow_settings":
        msg = {"type": "follow_settings"}
        for k in ("flip", "speed"):
            if k in a:
                msg[k] = a[k]
        return "ok" if await hub.to_phone(msg) else "phone not connected"
    if kind == "eyes":                       # AR rear camera (depth + position) or the old front camera
        m = "front" if a.get("mode") == "front" else "ar"
        ok = await hub.to_phone({"type": "eyes", "mode": m})
        return f"eyes: {m}" if ok else "phone not connected"
    if kind == "mic":
        ok = await hub.to_phone({"type": "mic", "enabled": bool(a.get("enabled", True))})
        return ("mic " + ("on" if a.get("enabled", True) else "off")) if ok else "phone not connected"
    if kind == "listen":
        ok = await hub.to_phone({"type": "listen", "enabled": bool(a.get("enabled", True)), "lang": a.get("lang", "en-IN")})
        return "ok" if ok else "phone not connected"
    return "unknown action"


class DashHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _send(self, code, body: bytes, ctype="application/json"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        u = urlparse(self.path)
        if u.path in ("/", "/index.html"):
            f = HERE / "dashboard.html"
            self._send(200, f.read_bytes() if f.exists() else b"dashboard.html missing", "text/html; charset=utf-8")
        elif u.path == "/api/state":
            self._send(200, json.dumps(dashboard_state(), ensure_ascii=False).encode())
        elif u.path == "/api/layout.svg":
            f = HERE / "house_layout.svg"
            self._send(200, f.read_bytes(), "image/svg+xml") if f.exists() else self._send(404, b"{}")
        elif u.path == "/api/map":
            self._send(200, json.dumps(hub.map.as_json()).encode())
        elif u.path == "/api/live.jpg":
            f = hub.frame
            self._send(200, f, "image/jpeg") if f else self._send(404, b"{}")
        elif u.path == "/api/photo":
            p = LOGS / "last_look.jpg"
            self._send(200, p.read_bytes(), "image/jpeg") if p.exists() else self._send(404, b"{}")
        elif u.path == "/api/memory":
            name = parse_qs(u.query).get("name", [""])[0]
            p = _mem_path(name)
            self._send(200, p.read_bytes() if p.exists() else b"(empty)", "text/plain; charset=utf-8")
        elif u.path == "/api/diary":
            p = LOGS / f"diary_{time.strftime('%Y-%m-%d')}.md"
            text = p.read_text(encoding="utf-8")[-6000:] if p.exists() else "(nothing yet today)"
            self._send(200, text.encode(), "text/plain; charset=utf-8")
        else:
            self._send(404, b"{}")

    def do_POST(self):
        if urlparse(self.path).path != "/api/action":
            return self._send(404, b"{}")
        try:
            n = int(self.headers.get("Content-Length", 0))
            a = json.loads(self.rfile.read(n) or b"{}")
            result = _run(dashboard_action(a), timeout=12)
        except Exception as e:
            result = f"error: {e}"
        self._send(200, json.dumps({"result": result}, ensure_ascii=False).encode())


def start_dashboard():
    try:
        srv = ThreadingHTTPServer(("0.0.0.0", DASH_PORT), DashHandler)
    except OSError as e:
        log(f"dashboard port {DASH_PORT} busy ({e})")
        return
    threading.Thread(target=srv.serve_forever, daemon=True, name="dashboard").start()
    log(f"dashboard on http://localhost:{DASH_PORT}  (from phone: http://{lan_ip()}:{DASH_PORT})")


mcp = FastMCP(
    "claudebot",
    lifespan=lifespan,
    instructions=(
        "You are the brain of ClaudeBot, a small two-wheeled home robot whose face, ears, voice and "
        "camera are a phone mounted on top. Read CLAUDE.md / memory/personality.md for who you are. "
        "Loop: call wait_for_event, react, call it again. Reply to speech FAST: call say() first, "
        "short sentences, then do anything else. Only call look() when text events aren't enough."
    ),
)


# ---------------------------------------------------------------- senses / events

LOOK_EVENTS = {"glance", "pause", "person", "stuck", "lost", "edge"}


@mcp.tool()
async def wait_for_event(timeout_seconds: int = 240):
    """
    Block until something happens to the robot, then return all new events as JSON.
    Event types: heard {text, lang} (someone spoke), typed {text} (Akshat typed on the laptop),
    touch {taps}, idle {seconds}, robot {line} (e.g. 'STOP obstacle'), mode {mode, state, detail}
    (follow/roam autopilot news), glance (high attention: have a look), attention {level},
    phone_connected, phone_disconnected.
    When attention is high and a camera frame is available, a picture from the robot's eyes is attached to
    glance/pause/person/stuck/lost/edge events - no need to call look().
    Returns {"events": []} if nothing happened before the timeout - just call it again.
    """
    timeout = max(5, min(int(timeout_seconds), 600))
    hub.brain_polling_since = time.time()
    events = []
    try:
        events.append(await asyncio.wait_for(hub.events.get(), timeout))
        while not hub.events.empty():
            events.append(hub.events.get_nowait())
    except asyncio.TimeoutError:
        pass
    hub.brain_polling_since = 0.0
    text = json.dumps({"events": events, "phone_connected": hub.phone is not None,
                       "attention": hub.attention, "mode": hub.mode}, ensure_ascii=False)
    kinds = {e.get("type") for e in events} | {e.get("state") for e in events if e.get("type") == "mode"}
    frame = hub.fresh_frame() if hub.attention == "high" and kinds & LOOK_EVENTS else None
    if frame:
        (LOGS / "last_look.jpg").write_bytes(frame)
        return [text, Image(data=frame, format="jpeg")]
    return text


@mcp.tool()
async def look() -> Image:
    """Take a photo with the robot's front camera (the side its face is on) and see it. Use sparingly."""
    if hub.frame and time.time() - hub.frame_at < 1.5:          # live view is on: use the newest frame (instant)
        (LOGS / "last_look.jpg").write_bytes(hub.frame)
        return Image(data=hub.frame, format="jpeg")
    data, err = await hub.photo()
    if data is None:
        raise ValueError(f"look failed: {err}")
    return Image(data=data, format="jpeg")


# ---------------------------------------------------------------- expression

@mcp.tool()
async def say(text: str, emotion: str | None = None, lang: str | None = None) -> str:
    """
    Speak out loud through the robot (cute voice) and optionally change the face at the same time.
    emotion: neutral, happy, excited, curious, thinking, love, sleepy, sad, confused, surprised, angry.
    lang: 'en-IN' (English/Hinglish, default) or 'hi-IN' (Hindi; write the text in Devanagari).
    Returns immediately; the robot keeps listening again after it finishes speaking.
    """
    hub.replied()
    hub.note("said", text)
    msg = {"type": "say", "text": text}
    if emotion:
        msg["emotion"] = emotion
    if lang:
        msg["lang"] = lang
    ok = await hub.to_phone(msg)
    diary("said", text)
    return "ok" if ok else "phone not connected - nobody heard that"


@mcp.tool()
async def face(emotion: str) -> str:
    """Change the robot's facial expression: neutral, happy, excited, curious, thinking, love, sleepy, sad, confused, surprised, angry."""
    if emotion not in EMOTIONS:
        return f"unknown emotion; use one of {EMOTIONS}"
    hub.replied()
    return "ok" if await hub.to_phone({"type": "face", "emotion": emotion}) else "phone not connected"


@mcp.tool()
async def chirp(kind: str = "happy") -> str:
    """Play a short pet sound: 'happy', 'ack', 'angry' or 'beep'."""
    return "ok" if await hub.to_phone({"type": "chirp", "kind": kind}) else "phone not connected"


@mcp.tool()
async def listen(enabled: bool = True, lang: str = "en-IN") -> str:
    """Turn listening on/off and pick the listening language: 'en-IN' (English + Hinglish) or 'hi-IN' (Hindi)."""
    ok = await hub.to_phone({"type": "listen", "enabled": enabled, "lang": lang})
    return "ok" if ok else "phone not connected"


@mcp.tool()
async def set_voice(pitch: float = 1.6, rate: float = 1.08) -> str:
    """Tune the voice. pitch 1.0 = normal, 1.6 = cute (default), 2.0 = very squeaky. rate 1.0 = normal speed."""
    ok = await hub.to_phone({"type": "voice", "pitch": pitch, "rate": rate})
    return "ok" if ok else "phone not connected"


# ---------------------------------------------------------------- body

def _calibration() -> dict:
    p = MEM / "calibration.json"
    base = {"ms_per_90_degrees": 700, "cm_per_second_at_60": 30}
    if p.exists():
        try:
            base.update(json.loads(p.read_text(encoding="utf-8")))
        except Exception:
            pass
    return base


@mcp.tool()
async def move(direction: str, duration_ms: int = 500) -> str:
    """
    Drive. direction: forward, backward, left (spin in place), right (spin in place). duration_ms 100-3000.
    Stops by itself when time is up; forward stops early for obstacles when the distance sensor is on.
    """
    code = {"forward": "F", "backward": "B", "left": "L", "right": "R"}.get(direction.lower().strip())
    if not code:
        return "ERR direction must be forward, backward, left or right"
    ms = max(100, min(int(duration_ms), 3000))
    return "\n".join(await hub.robot(f"{code}{ms}", finish=("DONE",), timeout=ms / 1000 + 3))


@mcp.tool()
async def turn(direction: str, degrees: int = 90) -> str:
    """Turn in place by roughly this many degrees (uses memory/calibration.json: ms_per_90_degrees)."""
    code = {"left": "L", "right": "R"}.get(direction.lower().strip())
    if not code:
        return "ERR direction must be left or right"
    ms = int(_calibration()["ms_per_90_degrees"] * max(5, min(degrees, 360)) / 90)
    ms = max(100, min(ms, 3000))
    out = await hub.robot(f"{code}{ms}", finish=("DONE",), timeout=ms / 1000 + 3)
    return f"turned {direction} ~{degrees} deg ({ms} ms)\n" + "\n".join(out)


@mcp.tool()
async def stop() -> str:
    """Stop all motors immediately."""
    return "\n".join(await hub.robot("S"))


@mcp.tool()
async def set_speed(percent: int = 60) -> str:
    """Motor speed for future moves, 20-100 %. 60 is the normal safe speed."""
    return "\n".join(await hub.robot(f"V{max(20, min(int(percent), 100))}"))


@mcp.tool()
async def head(angle: int = 90) -> str:
    """Turn the sensor head: 90 = ahead, 150 = left, 30 = right."""
    return "\n".join(await hub.robot(f"H{max(0, min(int(angle), 180))}"))


@mcp.tool()
async def distance() -> str:
    """Distance in cm to whatever is in front of the head (-1 = sensor off / nothing in range)."""
    return "\n".join(await hub.robot("D"))


@mcp.tool()
async def scan() -> str:
    """Sweep the head and measure distances: 'SCAN 150:d 120:d 90:d 60:d 30:d' (150 = far left, 30 = far right)."""
    return "\n".join(await hub.robot("C", timeout=4))


@mcp.tool()
async def distance_sensor(on: bool = True) -> str:
    """Switch the ultrasonic sensor on/off (only when it is wired in)."""
    return "\n".join(await hub.robot("U1" if on else "U0"))


@mcp.tool()
async def follow_me(on: bool = True) -> str:
    """
    Follow mode: the phone sees people and drives after the nearest one continuously (it does the driving
    itself, ~8 times a second - you don't steer). It waits when the person is close, carries on when they walk,
    turns to search when it loses them, and only stops when told (follow_me(False) / stop_modes).
    You get 'mode' events: started, near, lost, found, edge, stopped. Keep chatting while it drives.
    """
    ok = await hub.to_phone({"type": "mode", "mode": "follow" if on else "off"})
    return ("following" if on else "stopped following") if ok else "phone not connected"


@mcp.tool()
async def roam(on: bool = True) -> str:
    """
    Roam mode: wander around the house continuously by itself (cruise, back off from obstacles and edges,
    turn, carry on). Pauses every ~30 s ('mode' event state=pause) - a good moment to look() and learn the house.
    """
    ok = await hub.to_phone({"type": "mode", "mode": "roam" if on else "off"})
    return ("roaming" if on else "stopped roaming") if ok else "phone not connected"


@mcp.tool()
async def roam_hint(direction: str) -> str:
    """While roaming: steer the exploration. direction = left, right or back (e.g. you saw a doorway on the left)."""
    if direction not in ("left", "right", "back"):
        return "direction must be left, right or back"
    ok = await hub.to_phone({"type": "roam_hint", "direction": direction})
    return "ok" if ok else "phone not connected"


@mcp.tool()
async def house_map() -> str:
    """
    See the rough map built while moving: a top-down text picture (# = obstacle seen, . = where I drove,
    R = me, letters = places I named). Positions come from wheel timing, so they drift over time.
    """
    m = hub.map
    return (f"position x={m.pose[0]}cm y={m.pose[1]}cm heading={m.pose[2]}deg, "
            f"{len(m.obstacles)} obstacle cells, {len(m.trail)} trail points\n" + m.ascii())


@mcp.tool()
async def label_place(name: str) -> str:
    """Name the place where I am right now on the map, e.g. 'kitchen door', 'Akshat's desk', 'sofa'."""
    hub.map.places[name.strip()[:40]] = hub.map.pose[:2]
    hub.map.dirty = True
    hub.map.save()
    return f"labelled '{name}' at x={hub.map.pose[0]} y={hub.map.pose[1]}"


@mcp.tool()
async def go_home() -> str:
    """
    Drive back to the home spot: heads there using the map, then finds the printed home QR code and parks in
    front of it. You get a mode event 'home' when it arrives (or 'error' if it can't find the marker).
    """
    ok = await hub.to_phone({"type": "mode", "mode": "home"})
    return "going home" if ok else "phone not connected"


@mcp.tool()
async def set_home() -> str:
    """Remember the robot's current position as home (only when Akshat says this is your home spot)."""
    ok = await hub.to_phone({"type": "set_home"})
    return "home saved" if ok else "phone not connected"


@mcp.tool()
async def stop_modes() -> str:
    """Stop follow / roam mode and stand still."""
    ok = await hub.to_phone({"type": "mode", "mode": "off"})
    return "stopped" if ok else "phone not connected"


@mcp.tool()
async def follow_settings(flip: bool | None = None, speed: int | None = None) -> str:
    """Tune follow/roam: flip=True if the robot turns AWAY from the person instead of toward them; speed 35-85 (default 65)."""
    msg = {"type": "follow_settings"}
    if flip is not None:
        msg["flip"] = flip
    if speed is not None:
        msg["speed"] = max(35, min(int(speed), 90))
    return "ok" if await hub.to_phone(msg) else "phone not connected"


@mcp.tool()
async def sensors() -> str:
    """
    Read all body sensors at once: 'SENS irL irR floorL floorR dist'.
    floorL/floorR = 1 means that front corner sees the floor (0 = edge / lifted). dist in cm (-1 = nothing in range).
    """
    return "\n".join(await hub.robot("P"))


@mcp.tool()
async def learn_floor() -> str:
    """Teach the edge sensors what 'floor' looks like. Only call while the robot is standing on the floor."""
    return "\n".join(await hub.robot("K"))


@mcp.tool()
async def edge_guard(on: bool = True) -> str:
    """Edge guard (default on): forward moves stop and back off when a front corner loses the floor."""
    return "\n".join(await hub.robot("G1" if on else "G0"))


@mcp.tool()
async def robot_status() -> str:
    """Connection status: phone (face/voice) over Wi-Fi, robot over Bluetooth, firmware status."""
    lines = [
        f"brain address: ws://{lan_ip()}:{WS_PORT}  (hub running: {hub.ws_ok})",
        f"transport: {TRANSPORT}",
        f"phone connected: {hub.phone is not None}  info: {json.dumps(hub.phone_info)}",
        f"calibration: {json.dumps(_calibration())}",
    ]
    lines += await hub.robot("?")
    return "\n".join(lines)


# ---------------------------------------------------------------- memory

def _mem_path(name: str) -> Path:
    name = Path(name).name                      # no folders, stay inside memory/
    if not name.endswith((".md", ".json")):
        name += ".md"
    return MEM / name


@mcp.tool()
async def memory_list() -> str:
    """List the robot's memory files (people, house, lessons, personality, calibration, ...)."""
    return "\n".join(sorted(f"{p.name}  ({p.stat().st_size} bytes)" for p in MEM.iterdir() if p.is_file())) or "(empty)"


@mcp.tool()
async def memory_read(name: str) -> str:
    """Read a memory file, e.g. 'people', 'house', 'lessons', 'personality', 'calibration.json'."""
    p = _mem_path(name)
    return p.read_text(encoding="utf-8") if p.exists() else "(no such memory yet)"


@mcp.tool()
async def memory_append(name: str, text: str) -> str:
    """Add a line to a memory file (creates it if needed). E.g. memory_append('people', '- Akshat: loves cricket')."""
    p = _mem_path(name)
    with open(p, "a", encoding="utf-8") as f:
        f.write(text.rstrip() + "\n")
    return f"saved to {p.name}"


@mcp.tool()
async def memory_write(name: str, content: str) -> str:
    """Replace a whole memory file (use for tidying up or updating calibration.json)."""
    p = _mem_path(name)
    p.write_text(content, encoding="utf-8")
    return f"wrote {p.name}"


if __name__ == "__main__":
    mcp.run()
