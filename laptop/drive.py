"""
drive.py - manual test console for ClaudeBot (no Claude needed).

Usage:  python drive.py            (uses the port in config.json)
        python drive.py COM6       (override port)
Type raw commands like F800, L400, S, V60, H150, D, C, ? and press Enter. Ctrl+C to quit.
"""

import sys

from robot_link import RobotLink, load_config


def main():
    cfg = load_config()
    port = sys.argv[1] if len(sys.argv) > 1 else cfg["port"]
    robot = RobotLink(port, cfg.get("baud", 9600))
    print(f"Connecting to ClaudeBot on {port} ...")
    for line in robot.status():
        print("  ", line)
    print("Commands: F/B/L/R<ms>, S, V<pct>, H<angle>, D, C, U1/U0, ?   (Ctrl+C to quit)")
    try:
        while True:
            cmd = input("> ").strip()
            if not cmd:
                continue
            k = cmd[0].upper()
            if k in "FBLR":
                ms = int(cmd[1:] or 500)
                lines = robot.send(cmd.upper(), finish=("DONE",), timeout=ms / 1000 + 3)
            elif k == "C":
                lines = robot.send("C", timeout=4)
            else:
                lines = robot.send(cmd.upper())
            for line in lines:
                print("  ", line)
    except (KeyboardInterrupt, EOFError):
        print("\nStopping robot and closing.")
        robot.stop()
        robot.close()


if __name__ == "__main__":
    main()
