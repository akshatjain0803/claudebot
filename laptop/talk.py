"""
talk.py - type to ClaudeBot from the laptop while its mind is running.

Usage:  python talk.py
Each line you type arrives to Claude as a 'typed' event, and the robot answers out loud.
"""

import asyncio
import json

from websockets.asyncio.client import connect

from robot_link import load_config


async def main():
    port = int(load_config().get("ws_port", 8765))
    async with connect(f"ws://127.0.0.1:{port}") as ws:
        print("Connected to ClaudeBot's brain. Type a message and press Enter (Ctrl+C to quit).")
        loop = asyncio.get_running_loop()
        while True:
            text = (await loop.run_in_executor(None, input, "> ")).strip()
            if text:
                await ws.send(json.dumps({"type": "typed", "text": text}, ensure_ascii=False))


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
    except OSError:
        print("Can't reach the brain - is Claude Code running in this folder?")
