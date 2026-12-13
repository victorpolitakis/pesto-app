"""pesto-server: the backend, and the devices that may use it (Δ24).

  uv run pesto-server                  start the server
  uv run pesto-server pair             a one-time code for a new device (10 minutes)
  uv run pesto-server devices          the paired devices
  uv run pesto-server revoke NAME      remove a device: its token stops working at once
  uv run pesto-server showcase start   enable temporary showcase enrolment
  uv run pesto-server showcase stop    disable showcase and revoke showcase devices
  uv run pesto-server showcase status  show showcase enrolment status

Only the server needs PESTO_APP_TOKEN in backend/.env (for tools/ws_client.py).
pair, devices, revoke and showcase work with the server running or not: they
change backend/data/devices.json, which the server reads at every connection.
"""

import argparse
import os
import sys
from datetime import UTC, datetime
from pathlib import Path

from .config import Settings
from .devices import CODE_TTL_S, DeviceRegistry


def _load_settings(env_file: Path | None) -> Settings:
    path = env_file or os.environ.get("PESTO_ENV_FILE")
    if path:
        return Settings(_env_file=path)
    return Settings()


def _format_ts(ts: float) -> str:
    return datetime.fromtimestamp(ts, UTC).isoformat(timespec="seconds")


def main(argv: list[str] | None = None, settings: Settings | None = None) -> None:
    parser = argparse.ArgumentParser(
        prog="pesto-server", description=__doc__.split("\n\n")[0]
    )
    parser.add_argument(
        "--env-file",
        type=Path,
        default=None,
        help="path to .env file (defaults to PESTO_ENV_FILE or backend/.env)",
    )
    commands = parser.add_subparsers(dest="command")
    commands.add_parser("pair", help="a one-time code for a new device")
    commands.add_parser("devices", help="the paired devices")
    revoke = commands.add_parser("revoke", help="remove a paired device")
    revoke.add_argument("name")

    showcase = commands.add_parser("showcase", help="manage temporary showcase access")
    showcase_commands = showcase.add_subparsers(dest="showcase_command", required=True)
    sc_start = showcase_commands.add_parser("start", help="enable showcase enrolment")
    sc_start.add_argument(
        "--ttl-minutes",
        type=float,
        default=240,
        help="enrolment and token lifetime in minutes (default: 240)",
    )
    sc_start.add_argument(
        "--max-devices",
        type=int,
        default=15,
        help="maximum number of showcase devices (default: 15)",
    )
    secret_group = sc_start.add_mutually_exclusive_group(required=True)
    secret_group.add_argument(
        "--secret-file",
        type=Path,
        help="path to a file containing the enrolment secret",
    )
    secret_group.add_argument(
        "--secret-stdin",
        action="store_true",
        help="read the enrolment secret from standard input",
    )
    showcase_commands.add_parser(
        "stop", help="disable showcase and revoke all showcase devices"
    )
    showcase_commands.add_parser("status", help="show showcase status")

    args = parser.parse_args(argv)

    settings = settings or _load_settings(args.env_file)
    registry = DeviceRegistry(settings.devices_path)
    if args.command == "pair":
        code = registry.new_code()
        print(f"Pairing code: {code}")
        print(f"One use, for {CODE_TTL_S // 60} minutes. Type it in the app:")
        print("Settings, «Σύνδεση με τον backend».")
    elif args.command == "devices":
        devices = registry.devices()
        if not devices:
            print("No paired devices.")
        for device in devices:
            tag = " [showcase]" if device.showcase else ""
            print(f"{device.name}  (paired {device.paired_at}){tag}")
    elif args.command == "revoke":
        if not registry.revoke(args.name):
            raise SystemExit(f"No device named {args.name!r}")
        print(f"Revoked: {args.name}. Its next connection is refused.")
    elif args.command == "showcase":
        _handle_showcase(args, registry)
    else:
        serve(settings)


def _handle_showcase(args: argparse.Namespace, registry: DeviceRegistry) -> None:
    if args.showcase_command == "start":
        if args.secret_file is not None:
            try:
                secret = args.secret_file.read_text(encoding="utf-8").strip()
            except OSError as e:
                raise SystemExit(f"Could not read secret file: {e}") from None
        else:
            secret = sys.stdin.read().strip()
        try:
            expires_at = registry.enable_showcase(
                secret,
                ttl_s=args.ttl_minutes * 60,
                max_devices=args.max_devices,
            )
        except ValueError as e:
            raise SystemExit(str(e)) from None
        print(
            f"Showcase started. Expires at {_format_ts(expires_at)} "
            f"(max devices: {args.max_devices})."
        )
    elif args.showcase_command == "stop":
        revoked = registry.disable_showcase()
        print(f"Showcase stopped. Revoked {revoked} showcase device(s).")
    elif args.showcase_command == "status":
        status = registry.showcase_status()
        if status.active and status.expires_at is not None:
            print(
                f"Showcase: active (expires {_format_ts(status.expires_at)}, "
                f"devices: {status.device_count}/{status.max_devices})"
            )
        else:
            print(f"Showcase: inactive (devices: {status.device_count})")


def serve(settings: Settings) -> None:
    import uvicorn

    from .app import create_app

    if not settings.pesto_app_token:
        raise SystemExit("PESTO_APP_TOKEN is missing from backend/.env")
    # TODO(experimental): bind only to the Tailscale interface (Δ24, option b),
    # together with the pairing and the tunnel of phase 6.
    app = create_app(settings)
    if settings.showcase_mode:
        ws_max_size = max(
            settings.dictate_max_text_bytes, settings.dictate_max_binary_bytes
        )
        uvicorn.run(
            app, host=settings.host, port=settings.port, ws_max_size=ws_max_size
        )
    else:
        uvicorn.run(app, host=settings.host, port=settings.port)
