"""
brain_server.py - ClaudeBot's brain server (runs on the laptop).

* Wi-Fi hub: the phone on the robot connects here over WebSocket (port 8765).
* MCP server: gives Claude tools to hear, speak, emote, look, move and remember.

Claude Code (or Claude Desktop) starts this file. Only ONE copy may run at a time,
because it owns port 8765.
"""

import asyncio
import base64
import json
import socket
import sys
import time
import uuid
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
WAIT_FOR = ("OK", "ERR", "STOP", "DIST", "SCAN", "STATUS")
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

    def init_async(self):
        self.events = asyncio.Queue()
        self.cmd_lock = asyncio.Lock()

    async def event(self, e: dict):
        e["time"] = time.strftime("%H:%M:%S")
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
                elif t == "status":
                    self.phone_info.update(msg)
                elif t == "robot":
                    line = msg.get("line", "")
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
                    await self.event(msg)
                elif t in ("touch", "idle"):
                    await self.event(msg)
                elif t == "typed":           # from talk.py on the laptop
                    diary("typed", msg.get("text", ""))
                    await self.event(msg)
        except Exception:
            pass
        finally:
            if ws is self.phone:
                self.phone = None
                log("phone disconnected")
                await self.event({"type": "phone_disconnected"})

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
            yield {}
    except OSError as e:
        log(f"could not open port {WS_PORT} ({e}) - is another brain_server already running?")
        yield {}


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

@mcp.tool()
async def wait_for_event(timeout_seconds: int = 240) -> str:
    """
    Block until something happens to the robot, then return all new events as JSON.
    Event types: heard {text, lang} (someone spoke), typed {text} (Akshat typed on the laptop),
    touch (screen petted), idle {seconds} (nobody around for a while, face went sleepy),
    robot {line} (unexpected robot message, e.g. 'STOP obstacle'), phone_connected, phone_disconnected.
    Returns {"events": []} if nothing happened before the timeout - just call it again.
    """
    timeout = max(5, min(int(timeout_seconds), 600))
    events = []
    try:
        events.append(await asyncio.wait_for(hub.events.get(), timeout))
        while not hub.events.empty():
            events.append(hub.events.get_nowait())
    except asyncio.TimeoutError:
        pass
    return json.dumps({"events": events, "phone_connected": hub.phone is not None}, ensure_ascii=False)


@mcp.tool()
async def look() -> Image:
    """Take a photo with the robot's front camera (the side its face is on) and see it. Use sparingly."""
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
