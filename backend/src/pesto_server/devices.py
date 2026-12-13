"""Devices that may dictate: a one-time pairing code and a token per device (Δ24).

`pesto-server pair` writes a code. The phone sends it to POST /v1/pair and
gets a token of its own, which `pesto-server revoke` can take back without
touching anything else. backend/data/devices.json (not in git) keeps only
sha256 hashes, of the code and of the tokens: nothing in it opens the
backend. The server reads the file at every check, so a `revoke` from the
command line works without a restart.

Never logged: a code or a token (same rule as the phone's PestoLog).
"""

import contextlib
import fcntl
import hashlib
import json
import os
import secrets
import tempfile
import time
from collections.abc import Callable
from dataclasses import asdict, dataclass
from datetime import UTC, datetime
from pathlib import Path

CODE_DIGITS = 8
CODE_TTL_S = 10 * 60
MAX_ATTEMPTS = 5
MAX_NAME = 60


MIN_SHOWCASE_SECRET_LEN = 16


@dataclass(frozen=True)
class Device:
    name: str
    token_sha256: str
    paired_at: str
    showcase: bool = False
    expires_at: float | None = None


@dataclass(frozen=True)
class ShowcaseStatus:
    active: bool
    expires_at: float | None
    max_devices: int
    device_count: int


def _sha256(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()


def _clean_name(raw: str, max_len: int) -> str:
    cleaned = "".join(c for c in raw if ord(c) >= 32 and ord(c) != 127)
    return cleaned.strip()[:max_len] or "device"


def _device_from_dict(d: dict) -> Device:
    return Device(
        name=d["name"],
        token_sha256=d["token_sha256"],
        paired_at=d["paired_at"],
        showcase=bool(d.get("showcase", False)),
        expires_at=d.get("expires_at"),
    )


def _is_expired(d: dict, now_ts: float) -> bool:
    expires_at = d.get("expires_at")
    return expires_at is not None and expires_at < now_ts


class DeviceRegistry:
    """The file: the active code, showcase state, if any, and the paired devices."""

    def __init__(self, path: Path, clock: Callable[[], float] = time.time):
        self._path = path
        self._clock = clock

    def now(self) -> float:
        return self._clock()

    @contextlib.contextmanager
    def _locked(self):
        self._path.parent.mkdir(parents=True, exist_ok=True)
        lock_path = self._path.parent / f".{self._path.name}.lock"
        fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX)
            yield
        finally:
            with contextlib.suppress(OSError):
                fcntl.flock(fd, fcntl.LOCK_UN)
            os.close(fd)

    def new_code(self) -> str:
        """A one-time code of 8 digits for 10 minutes. It replaces any earlier one."""
        code = f"{secrets.randbelow(10**CODE_DIGITS):0{CODE_DIGITS}d}"
        with self._locked():
            data = self._read()
            data["code"] = {
                "sha256": _sha256(code),
                "expires_at": self._clock() + CODE_TTL_S,
                "attempts": 0,
            }
            self._write(data)
        return code

    def pair(self, code: str, device_name: str) -> str | None:
        """The token of the new device, or None for a wrong, used or expired code.

        The code is dropped after its first use or after 5 wrong attempts, and
        without an active code every attempt is wrong. Pairing again with the
        name of a paired device replaces it (a reinstall loses its token).
        """
        with self._locked():
            data = self._read()
            active = data["code"]
            if not active:
                return None
            if active["expires_at"] < self._clock():
                data["code"] = None
                self._write(data)
                return None
            if not secrets.compare_digest(_sha256(code), active["sha256"]):
                active["attempts"] += 1
                if active["attempts"] >= MAX_ATTEMPTS:
                    data["code"] = None
                self._write(data)
                return None
            token = secrets.token_urlsafe(32)
            name = _clean_name(device_name, MAX_NAME)
            now = datetime.fromtimestamp(self._clock(), UTC)
            device = Device(
                name=name,
                token_sha256=_sha256(token),
                paired_at=now.isoformat(timespec="seconds"),
                showcase=False,
                expires_at=None,
            )
            data["devices"] = [
                d
                for d in data["devices"]
                if d.get("showcase", False) or d["name"] != name
            ]
            data["devices"].append(asdict(device))
            data["code"] = None
            self._write(data)
            return token

    def enable_showcase(
        self,
        secret: str,
        *,
        ttl_s: float = 4 * 3600,
        max_devices: int = 15,
    ) -> float:
        """Enable time-limited showcase enrolment using a shared secret."""
        if not isinstance(secret, str) or len(secret.strip()) < MIN_SHOWCASE_SECRET_LEN:
            raise ValueError(
                f"showcase secret must be at least {MIN_SHOWCASE_SECRET_LEN} characters"
            )
        if ttl_s <= 0:
            raise ValueError("ttl_s must be positive")
        if max_devices < 1:
            raise ValueError("max_devices must be at least 1")
        now_ts = self._clock()
        expires_at = now_ts + ttl_s
        new_digest = _sha256(secret)
        with self._locked():
            data = self._read()
            old_sc = data["showcase"]
            secret_changed = (
                old_sc is None
                or not secrets.compare_digest(
                    old_sc.get("secret_sha256", ""), new_digest
                )
                or old_sc.get("expires_at", 0) < now_ts
            )
            data["showcase"] = {
                "secret_sha256": new_digest,
                "expires_at": expires_at,
                "max_devices": max_devices,
            }
            if secret_changed:
                data["devices"] = [
                    d for d in data["devices"] if not d.get("showcase", False)
                ]
            else:
                data["devices"] = [
                    d
                    for d in data["devices"]
                    if not (d.get("showcase", False) and _is_expired(d, now_ts))
                ]
            self._write(data)
        return expires_at

    def disable_showcase(self) -> int:
        """Disable showcase enrolment and revoke all showcase devices."""
        with self._locked():
            data = self._read()
            data["showcase"] = None
            kept = [d for d in data["devices"] if not d.get("showcase", False)]
            removed = len(data["devices"]) - len(kept)
            data["devices"] = kept
            self._write(data)
            return removed

    def is_showcase_active(self) -> bool:
        sc = self._read()["showcase"]
        return sc is not None and sc["expires_at"] >= self._clock()

    def showcase_status(self) -> ShowcaseStatus:
        data = self._read()
        now_ts = self._clock()
        sc = data["showcase"]
        active = sc is not None and sc["expires_at"] >= now_ts
        device_count = sum(
            1
            for d in data["devices"]
            if d.get("showcase", False) and not _is_expired(d, now_ts)
        )
        return ShowcaseStatus(
            active=active,
            expires_at=sc["expires_at"] if active else None,
            max_devices=sc["max_devices"] if active else 0,
            device_count=device_count,
        )

    def enrol_showcase(
        self,
        secret: str,
        device_name: str,
        install_id: str | None = None,
    ) -> tuple[str | None, str]:
        """Enrol a temporary showcase device. Returns (token, reason)."""
        with self._locked():
            data = self._read()
            sc = data["showcase"]
            if not sc:
                return None, "disabled"
            now_ts = self._clock()
            if sc["expires_at"] < now_ts:
                data["showcase"] = None
                data["devices"] = [
                    d
                    for d in data["devices"]
                    if not (d.get("showcase", False) and _is_expired(d, now_ts))
                ]
                self._write(data)
                return None, "expired"
            if not secret or not secrets.compare_digest(
                _sha256(secret), sc["secret_sha256"]
            ):
                return None, "wrong_secret"

            active_devices = [
                d
                for d in data["devices"]
                if not (d.get("showcase", False) and _is_expired(d, now_ts))
            ]
            if install_id and install_id.strip():
                tag = hashlib.sha256(install_id.strip().encode()).hexdigest()[:8]
            else:
                tag = secrets.token_hex(4)
            base = _clean_name(device_name, 40)
            name = f"{base} [showcase:{tag}]"

            other_showcase_count = sum(
                1
                for d in active_devices
                if d.get("showcase", False) and d["name"] != name
            )
            if other_showcase_count >= sc["max_devices"]:
                return None, "cap_reached"

            token = secrets.token_urlsafe(32)
            device = Device(
                name=name,
                token_sha256=_sha256(token),
                paired_at=datetime.fromtimestamp(now_ts, UTC).isoformat(
                    timespec="seconds"
                ),
                showcase=True,
                expires_at=sc["expires_at"],
            )
            kept = [
                d
                for d in active_devices
                if not (d.get("showcase", False) and d["name"] == name)
            ]
            kept.append(asdict(device))
            data["devices"] = kept
            self._write(data)
            return token, "ok"

    def authenticate(self, token: str) -> Device | None:
        if not token:
            return None
        digest = _sha256(token)
        now_ts = self._clock()
        for d in self._read()["devices"]:
            if secrets.compare_digest(digest, d["token_sha256"]):
                device = _device_from_dict(d)
                if device.expires_at is not None and device.expires_at < now_ts:
                    return None
                return device
        return None

    def is_valid(self, token: str) -> bool:
        return self.authenticate(token) is not None

    def devices(self) -> list[Device]:
        now_ts = self._clock()
        return [
            _device_from_dict(d)
            for d in self._read()["devices"]
            if not _is_expired(d, now_ts)
        ]

    def revoke(self, name: str) -> bool:
        """False if no device has this name."""
        with self._locked():
            data = self._read()
            kept = [d for d in data["devices"] if d["name"] != name]
            if len(kept) == len(data["devices"]):
                return False
            data["devices"] = kept
            self._write(data)
            return True

    def _read(self) -> dict:
        try:
            data = json.loads(self._path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            data = {}
        return {
            "code": data.get("code"),
            "devices": data.get("devices", []),
            "showcase": data.get("showcase"),
        }

    def _write(self, data: dict) -> None:
        # A new file renamed over the old one: the server never reads half a
        # file while the command line writes it. mkstemp makes it 0600.
        self._path.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=self._path.parent, prefix=".devices-")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(data, f, indent=2)
            os.replace(tmp, self._path)
        except BaseException:
            with contextlib.suppress(FileNotFoundError):
                os.unlink(tmp)
            raise
