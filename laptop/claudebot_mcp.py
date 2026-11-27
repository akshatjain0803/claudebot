"""
claudebot_mcp.py - MCP server that gives Claude a body.

Claude (Claude Desktop or Claude Code on this laptop) launches this script and gets
tools to drive the robot over Bluetooth. Phase 2: movement, head, distance, scan.
Phase 3 will add look() (phone camera), face() and say().
"""

from mcp.server.fastmcp import FastMCP

from robot_link import RobotLink, load_config

cfg = load_config()
robot = RobotLink(cfg["port"], cfg.get("baud", 9600))

mcp = FastMCP(
    "claudebot",
    instructions=(
        "You control ClaudeBot, a small two-wheeled home robot. You cannot see yet "
        "(no camera in this phase), so move in short careful steps: prefer moves of "
        "300-1000 ms, check the replies, and stop if anything looks wrong. A forward "
        "move that replies 'STOP obstacle' was blocked by the robot's own sensor. "
        "Spinning left/right for about 400 ms turns roughly 90 degrees at 60% speed "
        "(calibrate with the user). Never chain more than a few moves without telling "
        "the user what you are doing."
    ),
)


def _fmt(lines: list[str]) -> str:
    return "\n".join(lines) if lines else "(no reply)"


@mcp.tool()
def robot_status() -> str:
    """Check the robot is connected: firmware version, whether it is moving, speed, distance."""
    return _fmt(robot.status())


@mcp.tool()
def robot_move(direction: str, duration_ms: int = 500) -> str:
    """
    Drive the robot. direction: 'forward', 'backward', 'left' (spin in place), 'right' (spin in place).
    duration_ms: 100-3000. The robot stops by itself when the time is up, and forward
    moves stop early if an obstacle is closer than 15 cm (when the distance sensor is on).
    Returns the robot's replies, ending in DONE (completed) or STOP (blocked).
    """
    direction = direction.lower().strip()
    if direction not in ("forward", "backward", "left", "right"):
        return "ERR direction must be forward, backward, left or right"
    return _fmt(robot.move(direction, duration_ms))


@mcp.tool()
def robot_stop() -> str:
    """Stop all motors immediately."""
    return _fmt(robot.stop())


@mcp.tool()
def robot_set_speed(percent: int = 60) -> str:
    """Set motor speed for future moves, 20-100 percent. Keep at 60 or below unless asked."""
    return _fmt(robot.set_speed(percent))


@mcp.tool()
def robot_head(angle: int = 90) -> str:
    """Turn the head servo: 90 = straight ahead, 150 = look left, 30 = look right."""
    return _fmt(robot.head(angle))


@mcp.tool()
def robot_distance() -> str:
    """Distance to the nearest object in front of the head, in cm (-1 = sensor off or nothing in range)."""
    return _fmt(robot.distance())


@mcp.tool()
def robot_scan() -> str:
    """
    Sweep the head left to right and measure distance at 5 angles.
    Reply format: 'SCAN 150:d 120:d 90:d 60:d 30:d' (angle:cm, 150 = far left, 30 = far right, -1 = nothing/off).
    Use this to pick the clearest direction before moving.
    """
    return _fmt(robot.scan())


@mcp.tool()
def robot_sensor(on: bool = True) -> str:
    """Turn the ultrasonic distance sensor on or off (only turn on once it is physically plugged in)."""
    return _fmt(robot.sensor(on))


if __name__ == "__main__":
    mcp.run()
