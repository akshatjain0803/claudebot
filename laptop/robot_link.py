"""
robot_link.py - talks to the ClaudeBot Arduino over the HC-05 Bluetooth serial port.

The laptop pairs with HC-05 (PIN 1234) and Windows creates an "Outgoing" COM port for it.
Set that port in config.json (e.g. "COM5"), or the environment variable CLAUDEBOT_PORT.
"""

import json
import os
import threading
import time
from pathlib import Path

import serial  # pyserial

HERE = Path(__file__).resolve().parent
CONFIG_PATH = HERE / "config.json"
LOG_DIR = HERE / "robot_log"


def load_config() -> dict:
    cfg = {"port": "COM5", "baud": 9600, "default_speed": 60}
    if CONFIG_PATH.exists():
        cfg.update(json.loads(CONFIG_PATH.read_text(encoding="utf-8")))
    if os.environ.get("CLAUDEBOT_PORT"):
        cfg["port"] = os.environ["CLAUDEBOT_PORT"]
    return cfg


class RobotLink:
    """Line-based command/response link with simple reconnect and logging."""

    def __init__(self, port: str, baud: int = 9600, serial_factory=None):
        self.port = port
        self.baud = baud
        self._serial_factory = serial_factory or (lambda: serial.serial_for_url(port, baud, timeout=0.1))
        self._ser = None
        self._lock = threading.Lock()
        LOG_DIR.mkdir(exist_ok=True)
        self._log_path = LOG_DIR / f"session_{time.strftime('%Y%m%d')}.log"

    # ---------- connection ----------
    def _ensure_open(self):
        if self._ser is None or not self._ser.is_open:
            self._ser = self._serial_factory()
            time.sleep(0.3)
            self._ser.reset_input_buffer()

    def close(self):
        if self._ser is not None:
            try:
                self._ser.close()
            finally:
                self._ser = None

    def _log(self, direction: str, text: str):
        with open(self._log_path, "a", encoding="utf-8") as f:
            f.write(f"{time.strftime('%H:%M:%S')} {direction} {text}\n")

    def _readline(self) -> str:
        raw = self._ser.readline()
        if not raw:
            return ""
        return raw.decode("ascii", errors="replace").strip()

    # ---------- core ----------
    def send(self, cmd: str, wait_for=("OK", "ERR", "STOP", "DIST", "SCAN", "STATUS"),
             finish=None, timeout: float = 2.0) -> list[str]:
        """
        Send one command and collect reply lines.
        Stops collecting when a line starts with one of `finish` (if given),
        otherwise when a line starts with one of `wait_for`.
        """
        with self._lock:
            try:
                self._ensure_open()
                self._ser.reset_input_buffer()
                self._ser.write((cmd + "\n").encode("ascii"))
                self._ser.flush()
                self._log(">>", cmd)
            except serial.SerialException as e:
                self.close()
                return [f"ERR link: {e}"]

            stop_on = tuple(finish) if finish else tuple(wait_for)
            lines, deadline = [], time.time() + timeout
            while time.time() < deadline:
                try:
                    line = self._readline()
                except serial.SerialException as e:
                    self.close()
                    lines.append(f"ERR link: {e}")
                    break
                if not line:
                    continue
                self._log("<<", line)
                lines.append(line)
                if line.startswith(stop_on):
                    break
                # a refusal or error ends a move early
                if finish and line.startswith(("STOP", "ERR")):
                    break
            else:
                lines.append("TIMEOUT (no reply - is the robot powered and in range?)")
            return lines

    # ---------- robot actions ----------
    def move(self, direction: str, ms: int) -> list[str]:
        code = {"forward": "F", "backward": "B", "left": "L", "right": "R"}[direction]
        ms = max(100, min(int(ms), 3000))
        return self.send(f"{code}{ms}", finish=("DONE",), timeout=ms / 1000 + 3)

    def stop(self) -> list[str]:
        return self.send("S")

    def set_speed(self, pct: int) -> list[str]:
        return self.send(f"V{max(20, min(int(pct), 100))}")

    def head(self, angle: int) -> list[str]:
        return self.send(f"H{max(0, min(int(angle), 180))}")

    def distance(self) -> list[str]:
        return self.send("D")

    def scan(self) -> list[str]:
        return self.send("C", timeout=4)

    def sensor(self, on: bool) -> list[str]:
        return self.send("U1" if on else "U0")

    def status(self) -> list[str]:
        return self.send("?")
