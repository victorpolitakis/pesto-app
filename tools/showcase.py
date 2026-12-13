#!/usr/bin/env python3
"""Mac-side launcher for Pesto showcase mode (stdlib only)."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import queue
import re
import secrets
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Protocol

DEFAULT_PORT = 8000
DEFAULT_TTL_MINUTES = 240
DEFAULT_MAX_DEVICES = 15
DEFAULT_TAILSCALE_STATE_DIR = Path("~/.local/share/pesto-tailscale")
LOCAL_HEALTH_TIMEOUT_S = 20.0
PUBLIC_HEALTH_TIMEOUT_S = 90.0
PUBLIC_HEALTH_REQUEST_TIMEOUT_S = 45.0
TAILSCALED_READY_TIMEOUT_S = 15.0
CLOUDFLARED_READY_TIMEOUT_S = 30.0

_TRYCLOUDFLARE_RE = re.compile(r"https://[a-z0-9-]+\.trycloudflare\.com\b")
_TAILSCALE_URL_RE = re.compile(r"https://(?:login\.)?tailscale\.com/\S+")

_JXA_QR_SCRIPT = r"""
ObjC.import("CoreImage");
ObjC.import("AppKit");
ObjC.import("Foundation");

function run(argv) {
  var text = argv[0];
  var outPath = argv.length > 1 ? argv[1] : "";
  var nsStr = $.NSString.stringWithString(text);
  var data = nsStr.dataUsingEncoding($.NSUTF8StringEncoding);
  var filter = $.CIFilter.filterWithName("CIQRCodeGenerator");
  filter.setValueForKey(data, "inputMessage");
  filter.setValueForKey("M", "inputCorrectionLevel");
  var ciImage = filter.outputImage;
  var rep = $.NSBitmapImageRep.alloc.initWithCIImage(ciImage);
  var w = Number(rep.pixelsWide);
  var h = Number(rep.pixelsHigh);
  var rows = [];
  for (var y = 0; y < h; y++) {
    var row = "";
    for (var x = 0; x < w; x++) {
      var c = rep.colorAtXY(x, y);
      row += (Number(c.redComponent) < 0.5) ? "1" : "0";
    }
    rows.push(row);
  }
  if (outPath) {
    var scale = 12;
    var pad = 2;
    var pw = (w + pad * 2) * scale;
    var ph = (h + pad * 2) * scale;
    var allocRep = $.NSBitmapImageRep.alloc;
    var initSel =
      "initWithBitmapDataPlanesPixelsWidePixelsHighBitsPerSample" +
      "SamplesPerPixelHasAlphaIsPlanarColorSpaceNameBytesPerRowBitsPerPixel";
    var outRep = allocRep[initSel](
      null, pw, ph, 8, 4, true, false, $.NSCalibratedRGBColorSpace, 0, 0
    );
    var ctx = $.NSGraphicsContext.graphicsContextWithBitmapImageRep(outRep);
    $.NSGraphicsContext.saveGraphicsState;
    $.NSGraphicsContext.setCurrentContext(ctx);
    ctx.imageInterpolation = $.NSImageInterpolationNone;
    $.NSColor.whiteColor.setFill;
    $.NSRectFill($.NSMakeRect(0, 0, pw, ph));
    rep.drawInRect($.NSMakeRect(pad * scale, pad * scale, w * scale, h * scale));
    ctx.flushGraphics;
    $.NSGraphicsContext.restoreGraphicsState;
    var pngData = outRep.representationUsingTypeProperties(
      $.NSBitmapImageFileTypePNG,
      $({})
    );
    pngData.writeToFileAtomically(outPath, true);
  }
  return JSON.stringify({width: w, height: h, rows: rows});
}
"""


class ShowcaseError(RuntimeError):
    """User-facing error with an actionable next step."""


@dataclass(frozen=True)
class CommandResult:
    returncode: int
    stdout: str
    stderr: str


class ProcessLike(Protocol):
    stdout: Any
    stderr: Any

    def poll(self) -> int | None: ...
    def terminate(self) -> None: ...
    def kill(self) -> None: ...
    def wait(self, timeout: float | None = None) -> int: ...


class Runner(Protocol):
    def run(
        self,
        cmd: Sequence[str],
        *,
        cwd: Path | None = None,
        env: Mapping[str, str] | None = None,
        input_text: str | None = None,
        timeout: float | None = None,
    ) -> CommandResult: ...

    def popen(
        self,
        cmd: Sequence[str],
        *,
        cwd: Path | None = None,
        env: Mapping[str, str] | None = None,
        stdout: Any = None,
        stderr: Any = None,
        text: bool = True,
    ) -> ProcessLike: ...


class SubprocessRunner:
    """Default Runner backed by Python's subprocess module."""

    def run(
        self,
        cmd: Sequence[str],
        *,
        cwd: Path | None = None,
        env: Mapping[str, str] | None = None,
        input_text: str | None = None,
        timeout: float | None = None,
    ) -> CommandResult:
        completed = subprocess.run(
            list(cmd),
            cwd=str(cwd) if cwd is not None else None,
            env=dict(env) if env is not None else None,
            input=input_text,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
        return CommandResult(
            returncode=completed.returncode,
            stdout=completed.stdout or "",
            stderr=completed.stderr or "",
        )

    def popen(
        self,
        cmd: Sequence[str],
        *,
        cwd: Path | None = None,
        env: Mapping[str, str] | None = None,
        stdout: Any = None,
        stderr: Any = None,
        text: bool = True,
    ) -> ProcessLike:
        return subprocess.Popen(
            list(cmd),
            cwd=str(cwd) if cwd is not None else None,
            env=dict(env) if env is not None else None,
            stdout=stdout,
            stderr=stderr,
            text=text,
            start_new_session=True,
        )


@dataclass
class Dependencies:
    """Injectable external dependencies for clean unit testing."""

    runner: Runner = field(default_factory=SubprocessRunner)
    env: Mapping[str, str] = field(default_factory=lambda: dict(os.environ))
    monotonic: Callable[[], float] = time.monotonic
    sleep: Callable[[float], None] = time.sleep
    now: Callable[[], datetime] = lambda: datetime.now().astimezone()
    http_get: Callable[[str, float], tuple[int, bytes]] | None = None
    which: Callable[[str, Mapping[str, str]], str | None] | None = None
    port_free: Callable[[int], bool] | None = None
    socket_exists: Callable[[Path], bool] = Path.exists
    stdout: Any = sys.stdout
    stderr: Any = sys.stderr


def default_http_get(url: str, timeout_s: float) -> tuple[int, bytes]:
    req = urllib.request.Request(url, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout_s) as resp:
            return int(resp.status), resp.read()
    except urllib.error.HTTPError as exc:
        return int(exc.code), exc.read()
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise ShowcaseError(str(exc)) from exc


def default_which(name: str, env: Mapping[str, str]) -> str | None:
    home = Path(env.get("HOME") or "~").expanduser()
    extra_dirs = ["/opt/homebrew/bin", str(home / ".local" / "bin"), "/usr/local/bin"]
    path_parts = [p for p in env.get("PATH", "").split(os.pathsep) if p]
    for extra in extra_dirs:
        if extra not in path_parts:
            path_parts.append(extra)
    search_path = os.pathsep.join(path_parts)
    import shutil

    return shutil.which(name, path=search_path)


def default_port_free(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.settimeout(0.2)
        if probe.connect_ex(("127.0.0.1", port)) == 0:
            return False
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("127.0.0.1", port))
        except OSError:
            return False
    return True


def build_subprocess_env(env: Mapping[str, str]) -> dict[str, str]:
    merged = dict(env)
    home = Path(merged.get("HOME") or "~").expanduser()
    extra_dirs = ["/opt/homebrew/bin", str(home / ".local" / "bin"), "/usr/local/bin"]
    parts = [p for p in merged.get("PATH", "").split(os.pathsep) if p]
    for d in reversed(extra_dirs):
        if d not in parts:
            parts.insert(0, d)
    merged["PATH"] = os.pathsep.join(parts)
    return merged


def parse_env_file(path: Path) -> dict[str, str]:
    """Parse a dotenv file without executing shell code or logging values."""
    if not path.is_file():
        return {}
    values: dict[str, str] = {}
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[len("export ") :].strip()
        if "=" not in line:
            continue
        key, raw_val = line.split("=", 1)
        key = key.strip()
        if not key:
            continue
        val = raw_val.strip()
        if len(val) >= 2 and val[0] == val[-1] and val[0] in {"'", '"'}:
            quote = val[0]
            inner = val[1:-1]
            if quote == '"':
                inner = inner.replace('\\"', '"').replace("\\n", "\n")
            val = inner
        elif " #" in val:
            val = val.split(" #", 1)[0].rstrip()
        values[key] = val
    return values


def merge_env_with_file(env: Mapping[str, str], env_file: Path) -> dict[str, str]:
    merged = parse_env_file(env_file)
    for key, val in env.items():
        if val != "" or key not in merged:
            merged[key] = val
    return merged


def write_private_file(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        handle = os.fdopen(fd, "w", encoding="utf-8")
    except BaseException:
        os.close(fd)
        raise
    with handle:
        handle.write(content)
    os.chmod(path, 0o600)


def ensure_private_dir(path: Path) -> None:
    path.mkdir(parents=True, exist_ok=True)
    os.chmod(path, 0o700)


def resolve_mode(
    *,
    mode: str | None,
    quick: bool,
    url: str | None,
    env: Mapping[str, str],
) -> tuple[str, str | None]:
    env_url = (env.get("PESTO_SHOWCASE_URL") or "").strip() or None
    chosen_url = (url or "").strip() or None

    if quick and chosen_url is not None:
        raise ShowcaseError("--quick and --url cannot be used together.")
    if mode is not None:
        if quick and mode != "quick":
            raise ShowcaseError(f"--quick conflicts with --mode {mode}.")
        if chosen_url is not None and mode != "url":
            raise ShowcaseError(f"--url conflicts with --mode {mode}.")
        resolved_mode = mode
    elif quick:
        resolved_mode = "quick"
    elif chosen_url is not None or env_url is not None:
        resolved_mode = "url"
    else:
        resolved_mode = "tailscale"

    effective_url = chosen_url if chosen_url is not None else env_url
    if resolved_mode == "url" and not effective_url:
        raise ShowcaseError(
            "URL mode requires --url https://... or PESTO_SHOWCASE_URL."
        )
    return resolved_mode, effective_url if resolved_mode == "url" else None


def parse_custom_url(raw_url: str) -> tuple[str, str]:
    parsed = urllib.parse.urlsplit(raw_url.strip())
    if parsed.scheme != "https" or not parsed.netloc:
        raise ShowcaseError(
            "Custom showcase URL must use https:// with a valid host "
            f"(got {raw_url!r})."
        )
    if parsed.query or parsed.fragment:
        raise ShowcaseError(
            "Custom showcase URL must not include query parameters or fragments."
        )
    base_path = parsed.path.rstrip("/")
    public_url = f"https://{parsed.netloc}{base_path}"
    ws_url = f"wss://{parsed.netloc}{base_path}/v1/dictate"
    return public_url, ws_url


def find_android_sdk(env: Mapping[str, str]) -> Path | None:
    home = Path(env.get("HOME") or "~").expanduser()
    candidates = [
        env.get("ANDROID_HOME"),
        env.get("ANDROID_SDK_ROOT"),
        str(home / "android-sdk"),
        str(home / "Library" / "Android" / "sdk"),
    ]
    for item in candidates:
        if not item:
            continue
        path = Path(item).expanduser()
        if path.is_dir():
            return path
    return None


def find_java_home(env: Mapping[str, str], runner: Runner) -> Path | None:
    env_java = env.get("JAVA_HOME")
    if env_java:
        path = Path(env_java).expanduser()
        if path.is_dir():
            return path
    try:
        res = runner.run(["/usr/libexec/java_home", "-v", "21"], timeout=5.0)
        if res.returncode == 0 and res.stdout.strip():
            path = Path(res.stdout.strip())
            if path.is_dir():
                return path
    except OSError:
        pass
    home = Path(env.get("HOME") or "~").expanduser()
    for base in [
        home / "Library" / "Java" / "JavaVirtualMachines",
        Path("/Library/Java/JavaVirtualMachines"),
    ]:
        if not base.is_dir():
            continue
        for entry in sorted(base.iterdir()):
            candidate = entry / "Contents" / "Home"
            if "21" in entry.name and candidate.is_dir():
                return candidate
    return None


@dataclass(frozen=True)
class PreflightResult:
    merged_env: dict[str, str]
    uv_bin: str
    claude_bin: str
    android_sdk: Path | None
    java_home: Path | None


def run_common_preflight(
    *,
    deps: Dependencies,
    env_file: Path,
    port: int,
    needs_build: bool,
) -> PreflightResult:
    if not (1 <= port <= 65535):
        raise ShowcaseError(f"Invalid --port {port}; expected 1..65535.")

    which = deps.which or default_which
    port_free = deps.port_free or default_port_free
    merged = merge_env_with_file(deps.env, env_file)

    if not (merged.get("SONIOX_API_KEY") or "").strip():
        raise ShowcaseError(
            f"SONIOX_API_KEY is missing. Set it in your environment or {env_file}."
        )
    if not (merged.get("PESTO_APP_TOKEN") or "").strip():
        raise ShowcaseError(
            f"PESTO_APP_TOKEN is missing. Set it in your environment or {env_file}."
        )

    claude_bin = which("claude", merged)
    if not claude_bin:
        raise ShowcaseError(
            "`claude` CLI not found on PATH (checked ~/.local/bin). "
            "Install Claude Code CLI and sign in first."
        )

    uv_bin = which("uv", merged)
    if not uv_bin:
        raise ShowcaseError("`uv` not found on PATH. Next step: brew install uv")

    if not port_free(port):
        raise ShowcaseError(
            f"Local port 127.0.0.1:{port} is already in use. "
            f"Stop the existing server or run with --port <other>."
        )

    android_sdk: Path | None = None
    java_home: Path | None = None
    if needs_build:
        android_sdk = find_android_sdk(merged)
        if android_sdk is None:
            raise ShowcaseError(
                "Android SDK not found. Set ANDROID_HOME or install to ~/android-sdk."
            )
        java_home = find_java_home(merged, deps.runner)
        if java_home is None:
            raise ShowcaseError(
                "Java 21 JDK not found. Set JAVA_HOME or install JDK 21."
            )

    return PreflightResult(
        merged_env=merged,
        uv_bin=uv_bin,
        claude_bin=claude_bin,
        android_sdk=android_sdk,
        java_home=java_home,
    )


@dataclass
class TailscaleSession:
    tailscale_bin: str
    state_dir: Path
    socket_path: Path
    public_url: str
    ws_url: str
    started_tailscaled: bool
    tailscaled_proc: ProcessLike | None = None
    funnel_enabled: bool = False


def _try_tailscale_status(
    runner: Runner, tailscale_bin: str, socket_path: Path
) -> dict[str, Any] | None:
    try:
        res = runner.run(
            [tailscale_bin, f"--socket={socket_path}", "status", "--json"],
            timeout=5.0,
        )
    except OSError:
        return None
    except subprocess.TimeoutExpired:
        return None
    raw = res.stdout.strip()
    if not raw:
        return None
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        return None
    if not isinstance(data, dict):
        return None
    return data


def _extract_tailscale_enable_url(text: str) -> str | None:
    match = _TAILSCALE_URL_RE.search(text)
    if not match:
        return None
    return match.group(0).rstrip(".,);]")


def _has_funnel_capability(cap_map: Any, capabilities: Any) -> bool:
    if isinstance(cap_map, Mapping):
        for key in cap_map:
            text = str(key)
            if text == "funnel" or "cap/funnel" in text:
                return True
    if isinstance(capabilities, list):
        for item in capabilities:
            text = str(item)
            if text == "funnel" or "cap/funnel" in text:
                return True
    return False


def prepare_tailscale(
    *,
    deps: Dependencies,
    state_dir: Path,
    port: int,
    env: Mapping[str, str],
) -> TailscaleSession:
    del port
    which = deps.which or default_which
    tailscale_bin = which("tailscale", env)
    tailscaled_bin = which("tailscaled", env)
    if not tailscale_bin or not tailscaled_bin:
        raise ShowcaseError(
            "Tailscale is not installed. Next step: brew install tailscale"
        )

    state_dir = state_dir.expanduser()
    socket_path = state_dir / "tailscaled.sock"
    started_tailscaled = False
    tailscaled_proc: ProcessLike | None = None

    status: dict[str, Any] | None = None
    if deps.socket_exists(socket_path):
        status = _try_tailscale_status(deps.runner, tailscale_bin, socket_path)

    if status is None:
        ensure_private_dir(state_dir)
        log_path = state_dir / "tailscaled.log"
        log_fd = os.open(log_path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
        log_handle = os.fdopen(log_fd, "a", encoding="utf-8")
        try:
            tailscaled_proc = deps.runner.popen(
                [
                    tailscaled_bin,
                    "--tun=userspace-networking",
                    f"--statedir={state_dir}",
                    f"--socket={socket_path}",
                    "--port=0",
                ],
                stdout=log_handle,
                stderr=subprocess.STDOUT,
                text=True,
            )
        finally:
            log_handle.close()
        started_tailscaled = True

        deadline = deps.monotonic() + TAILSCALED_READY_TIMEOUT_S
        while deps.monotonic() < deadline:
            if tailscaled_proc.poll() is not None:
                raise ShowcaseError(f"tailscaled exited prematurely. Check {log_path}.")
            if deps.socket_exists(socket_path):
                status = _try_tailscale_status(deps.runner, tailscale_bin, socket_path)
                if status is not None:
                    break
            deps.sleep(0.25)

        if status is None:
            _terminate_process(tailscaled_proc)
            raise ShowcaseError(
                f"Timed out waiting for tailscaled socket at {socket_path}. "
                f"Check {log_path}."
            )

    try:
        backend_state = str(status.get("BackendState") or "")
        if backend_state != "Running":
            state_label = backend_state or "unknown"
            raise ShowcaseError(
                f"Tailscale is not connected (BackendState={state_label}). "
                f"Next step: tailscale --socket={socket_path} up --hostname=pesto"
            )

        self_info = status.get("Self")
        if not isinstance(self_info, dict):
            self_info = {}
        dns_name = str(self_info.get("DNSName") or "").strip().rstrip(".")
        if not dns_name:
            raise ShowcaseError(
                "Tailscale MagicDNS is disabled (Self.DNSName is empty). "
                "Next step: enable MagicDNS in the Tailscale admin console (DNS tab)."
            )

        cert_domains = status.get("CertDomains") or []
        has_funnel = _has_funnel_capability(
            self_info.get("CapMap"), self_info.get("Capabilities")
        )

        if not cert_domains or not has_funnel:
            probe_text = ""
            try:
                probe = deps.runner.run(
                    [tailscale_bin, f"--socket={socket_path}", "funnel", "status"],
                    input_text="",
                    timeout=5.0,
                )
                probe_text = f"{probe.stdout}\n{probe.stderr}".strip()
            except OSError, subprocess.TimeoutExpired:
                pass

            enable_url = _extract_tailscale_enable_url(probe_text)
            missing_parts: list[str] = []
            if not cert_domains:
                missing_parts.append("HTTPS Certificates")
            if not has_funnel:
                missing_parts.append("Funnel")
            missing_desc = " and ".join(missing_parts)
            if enable_url:
                raise ShowcaseError(
                    f"Tailscale {missing_desc} must be enabled for this tailnet. "
                    f"Next step: open {enable_url} to enable it, then retry."
                )
            raise ShowcaseError(
                f"Tailscale {missing_desc} must be enabled for this tailnet. "
                "Next step: enable MagicDNS + HTTPS Certificates in the Tailscale "
                "admin DNS tab and allow Funnel in Access Controls, then retry."
            )
    except BaseException:
        if started_tailscaled and tailscaled_proc is not None:
            _terminate_process(tailscaled_proc)
        raise

    return TailscaleSession(
        tailscale_bin=tailscale_bin,
        state_dir=state_dir,
        socket_path=socket_path,
        public_url=f"https://{dns_name}",
        ws_url=f"wss://{dns_name}/v1/dictate",
        started_tailscaled=started_tailscaled,
        tailscaled_proc=tailscaled_proc,
    )


def enable_tailscale_funnel(
    runner: Runner, session: TailscaleSession, port: int
) -> None:
    runner.run(
        [session.tailscale_bin, f"--socket={session.socket_path}", "funnel", "reset"],
        timeout=10.0,
    )
    res = runner.run(
        [
            session.tailscale_bin,
            f"--socket={session.socket_path}",
            "funnel",
            "--bg",
            "--yes",
            str(port),
        ],
        input_text="",
        timeout=15.0,
    )
    if res.returncode != 0:
        combined = f"{res.stdout}\n{res.stderr}".strip()
        enable_url = _extract_tailscale_enable_url(combined)
        if enable_url:
            raise ShowcaseError(
                f"Failed to enable Tailscale Funnel. Open {enable_url} and retry."
            )
        raise ShowcaseError(
            f"Failed to enable Tailscale Funnel: {combined or 'unknown error'}"
        )
    session.funnel_enabled = True


def cleanup_tailscale(runner: Runner, session: TailscaleSession) -> None:
    try:
        runner.run(
            [
                session.tailscale_bin,
                f"--socket={session.socket_path}",
                "funnel",
                "reset",
            ],
            timeout=10.0,
        )
    except OSError:
        pass
    except subprocess.TimeoutExpired:
        pass
    if session.started_tailscaled and session.tailscaled_proc is not None:
        _terminate_process(session.tailscaled_proc)


@dataclass
class QuickTunnelSession:
    proc: ProcessLike
    public_url: str
    ws_url: str
    output_lines: list[str] = field(default_factory=list)


def start_quick_tunnel(
    *,
    deps: Dependencies,
    port: int,
    env: Mapping[str, str],
) -> QuickTunnelSession:
    which = deps.which or default_which
    cloudflared_bin = which("cloudflared", env)
    if not cloudflared_bin:
        raise ShowcaseError(
            "cloudflared is not installed. Next step: brew install cloudflared"
        )

    print(
        "WARNING: Quick tunnel mode: this URL changes on every run — "
        "previously installed APKs will NOT connect.",
        file=deps.stderr,
    )

    proc = deps.runner.popen(
        [
            cloudflared_bin,
            "tunnel",
            "--url",
            f"http://127.0.0.1:{port}",
            "--no-autoupdate",
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )

    line_queue: queue.Queue[str | None] = queue.Queue()
    captured: list[str] = []

    def _drain() -> None:
        try:
            stream = proc.stdout
            if stream is None:
                return
            for line in iter(stream.readline, ""):
                line_queue.put(line)
        finally:
            line_queue.put(None)

    thread = threading.Thread(target=_drain, daemon=True)
    thread.start()

    deadline = deps.monotonic() + CLOUDFLARED_READY_TIMEOUT_S
    found_url: str | None = None
    while deps.monotonic() < deadline:
        remaining = max(0.05, min(0.25, deadline - deps.monotonic()))
        try:
            item = line_queue.get(timeout=remaining)
        except queue.Empty:
            if proc.poll() is not None:
                break
            continue
        if item is None:
            break
        captured.append(item.rstrip())
        match = _TRYCLOUDFLARE_RE.search(item)
        if match:
            found_url = match.group(0)
            break

    if not found_url:
        _terminate_process(proc)
        tail = "\n".join(captured[-10:])
        raise ShowcaseError(
            "Timed out waiting for cloudflared quick tunnel URL.\n"
            + (f"cloudflared output:\n{tail}" if tail else "")
        )

    # Keep draining output in background so cloudflared never stalls on full pipe.
    def _drain_forever() -> None:
        while True:
            try:
                item = line_queue.get(timeout=1.0)
            except queue.Empty:
                if proc.poll() is not None:
                    break
                continue
            if item is None:
                break
            captured.append(item.rstrip())

    threading.Thread(target=_drain_forever, daemon=True).start()

    host = urllib.parse.urlsplit(found_url).netloc
    return QuickTunnelSession(
        proc=proc,
        public_url=found_url,
        ws_url=f"wss://{host}/v1/dictate",
        output_lines=captured,
    )


def resolve_secret(
    *,
    mode: str,
    showcase_dir: Path,
    rotate_secret: bool,
) -> str:
    if mode == "quick":
        return secrets.token_urlsafe(32)

    secret_file = showcase_dir / "secret"
    if not rotate_secret and secret_file.is_file():
        existing = secret_file.read_text(encoding="utf-8").strip()
        if existing:
            os.chmod(secret_file, 0o600)
            return existing

    fresh = secrets.token_urlsafe(32)
    write_private_file(secret_file, fresh + "\n")
    return fresh


def compute_apk_fingerprint(
    repo_root: Path,
    ws_url: str,
    secret: str,
    runner: Runner,
) -> str:
    secret_hash = hashlib.sha256(secret.encode("utf-8")).hexdigest()
    head_res = runner.run(
        ["git", "-C", str(repo_root), "rev-parse", "HEAD"], timeout=5.0
    )
    status_res = runner.run(
        ["git", "-C", str(repo_root), "status", "--porcelain", "--", "android"],
        timeout=5.0,
    )
    diff_res = runner.run(
        ["git", "-C", str(repo_root), "diff", "HEAD", "--", "android"],
        timeout=10.0,
    )
    untracked_res = runner.run(
        [
            "git",
            "-C",
            str(repo_root),
            "ls-files",
            "--others",
            "--exclude-standard",
            "--",
            "android",
        ],
        timeout=5.0,
    )
    untracked_hashes: dict[str, str] = {}
    if untracked_res.returncode == 0:
        for rel in untracked_res.stdout.splitlines():
            rel = rel.strip()
            if not rel or rel == "android/showcase.properties":
                continue
            fpath = repo_root / rel
            if fpath.is_file():
                untracked_hashes[rel] = hashlib.sha256(fpath.read_bytes()).hexdigest()

    payload = {
        "ws_url": ws_url,
        "secret_sha256": secret_hash,
        "git_head": head_res.stdout.strip() if head_res.returncode == 0 else "nogit",
        "git_status_android": (
            status_res.stdout if status_res.returncode == 0 else "nogit"
        ),
        "git_diff_android_sha256": hashlib.sha256(
            diff_res.stdout.encode("utf-8")
        ).hexdigest(),
        "untracked_android": untracked_hashes,
    }
    return hashlib.sha256(
        json.dumps(payload, sort_keys=True).encode("utf-8")
    ).hexdigest()


def prepare_apk(
    *,
    repo_root: Path,
    showcase_dir: Path,
    mode: str,
    ws_url: str,
    secret: str,
    rebuild: bool,
    no_build: bool,
    explicit_apk: Path | None,
    preflight: PreflightResult,
    deps: Dependencies,
) -> Path:
    cached_apk = showcase_dir / "pesto-showcase.apk"
    fingerprint_file = showcase_dir / "pesto-showcase.apk.fingerprint"

    if explicit_apk is not None:
        if rebuild:
            raise ShowcaseError("--apk cannot be combined with --rebuild.")
        if not explicit_apk.is_file():
            raise ShowcaseError(f"APK file not found: {explicit_apk}")
        return explicit_apk.resolve()

    if no_build:
        if not cached_apk.is_file():
            raise ShowcaseError(
                f"--no-build specified, but no cached APK exists at {cached_apk}."
            )
        return cached_apk

    fingerprint = compute_apk_fingerprint(repo_root, ws_url, secret, deps.runner)
    can_reuse = (
        mode != "quick"
        and not rebuild
        and cached_apk.is_file()
        and fingerprint_file.is_file()
        and fingerprint_file.read_text(encoding="utf-8").strip() == fingerprint
    )
    if can_reuse:
        print(f"Reusing cached showcase APK: {cached_apk}", file=deps.stdout)
        return cached_apk

    android_dir = repo_root / "android"
    gradlew = android_dir / "gradlew"
    if not gradlew.is_file():
        raise ShowcaseError(f"Gradle wrapper not found at {gradlew}")

    props_file = showcase_dir / "android.properties"
    write_private_file(
        props_file,
        f"pesto.backendUrl={ws_url}\npesto.showcaseSecret={secret}\n",
    )

    gradle_env = build_subprocess_env(deps.env)
    gradle_env.pop("SONIOX_API_KEY", None)
    gradle_env.pop("PESTO_APP_TOKEN", None)
    if preflight.android_sdk is not None:
        gradle_env["ANDROID_HOME"] = str(preflight.android_sdk)
    if preflight.java_home is not None:
        gradle_env["JAVA_HOME"] = str(preflight.java_home)

    print("Building showcase release APK...", file=deps.stdout)
    try:
        res = deps.runner.run(
            [
                str(gradlew),
                "assembleRelease",
                f"-Ppesto.showcaseConfig={props_file.resolve()}",
                "--console=plain",
            ],
            cwd=android_dir,
            env=gradle_env,
        )
    finally:
        props_file.unlink(missing_ok=True)

    if res.returncode != 0:
        combined = f"{res.stdout}\n{res.stderr}".strip()
        tail = "\n".join(combined.splitlines()[-25:])
        raise ShowcaseError(f"Gradle build failed (exit {res.returncode}):\n{tail}")

    built_apk = (
        android_dir
        / "app"
        / "build"
        / "outputs"
        / "apk"
        / "release"
        / "app-release.apk"
    )
    if not built_apk.is_file():
        raise ShowcaseError(f"Expected built APK at {built_apk}, but it was not found.")

    tmp_apk = showcase_dir / "pesto-showcase.apk.tmp"
    tmp_apk.write_bytes(built_apk.read_bytes())
    os.replace(tmp_apk, cached_apk)
    write_private_file(fingerprint_file, fingerprint + "\n")
    return cached_apk


def wait_for_health(
    *,
    url: str,
    timeout_s: float,
    request_timeout_s: float,
    deps: Dependencies,
    process_check: Callable[[], None] | None = None,
) -> None:
    http_get = deps.http_get or default_http_get
    deadline = deps.monotonic() + timeout_s
    last_error = "no response"

    while deps.monotonic() < deadline:
        if process_check is not None:
            process_check()
        try:
            status, body = http_get(url, request_timeout_s)
            if status == 200:
                try:
                    data = json.loads(body.decode("utf-8"))
                except ValueError:
                    data = {}
                if isinstance(data, dict) and data.get("status") == "ok":
                    return
                last_error = f"HTTP 200 unexpected body: {body[:120]!r}"
            else:
                last_error = f"HTTP {status}"
        except ShowcaseError as exc:
            last_error = str(exc)
        deps.sleep(0.5)

    raise ShowcaseError(
        f"Health check timed out after {int(timeout_s)}s for {url} ({last_error})."
    )


def generate_qr_matrix(
    url: str,
    png_path: Path | None = None,
    *,
    runner: Runner | None = None,
) -> list[list[bool]]:
    active_runner = runner or SubprocessRunner()
    cmd = ["osascript", "-l", "JavaScript", "-", url]
    if png_path is not None:
        png_path.parent.mkdir(parents=True, exist_ok=True)
        cmd.append(str(png_path))

    res = active_runner.run(cmd, input_text=_JXA_QR_SCRIPT, timeout=15.0)
    if res.returncode != 0:
        detail = res.stderr.strip() or res.stdout.strip()
        raise ShowcaseError(f"CoreImage QR generation failed: {detail}")
    try:
        payload = json.loads(res.stdout.strip())
        rows = payload["rows"]
        matrix = [[ch == "1" for ch in row] for row in rows]
    except (KeyError, TypeError, ValueError) as exc:
        raise ShowcaseError(f"Invalid QR output from osascript: {exc}") from exc
    return matrix


def render_terminal_qr(
    matrix: Sequence[Sequence[bool]],
    *,
    pad: int = 1,
    use_ansi: bool = True,
) -> str:
    if not matrix or not matrix[0]:
        return ""
    width = len(matrix[0])
    padded: list[list[bool]] = []
    empty_row = [False] * (width + pad * 2)
    for _ in range(pad):
        padded.append(empty_row)
    for row in matrix:
        padded.append(([False] * pad) + list(row) + ([False] * pad))
    for _ in range(pad):
        padded.append(empty_row)

    lines: list[str] = []
    for y in range(0, len(padded), 2):
        top_row = padded[y]
        bot_row = padded[y + 1] if y + 1 < len(padded) else empty_row
        chars: list[str] = []
        for top, bot in zip(top_row, bot_row, strict=True):
            if top and bot:
                chars.append("█")
            elif not top and not bot:
                chars.append(" ")
            elif top:
                chars.append("▀")
            else:
                chars.append("▄")
        line = "".join(chars)
        if use_ansi:
            lines.append(f"\x1b[30;107m{line}\x1b[0m")
        else:
            lines.append(line)
    return "\n".join(lines)


def _terminate_process(proc: ProcessLike | None, timeout_s: float = 5.0) -> None:
    if proc is None or proc.poll() is not None:
        return
    is_popen = isinstance(proc, subprocess.Popen)
    try:
        if is_popen:
            os.killpg(proc.pid, signal.SIGTERM)
        else:
            proc.terminate()
    except OSError:
        try:
            proc.terminate()
        except OSError:
            return
    try:
        proc.wait(timeout=timeout_s)
    except subprocess.TimeoutExpired:
        try:
            if is_popen:
                os.killpg(proc.pid, signal.SIGKILL)
            else:
                proc.kill()
        except OSError:
            try:
                proc.kill()
            except OSError:
                return
        try:
            proc.wait(timeout=2.0)
        except OSError, subprocess.TimeoutExpired:
            pass


def _read_tail(path: Path, max_lines: int = 20) -> str:
    if not path.is_file():
        return ""
    lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    return "\n".join(lines[-max_lines:])


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="showcase",
        description="Start a temporary public Pesto demo showcase on this Mac.",
    )
    parser.add_argument(
        "--mode",
        choices=["tailscale", "quick", "url"],
        default=None,
        help="Tunnel mode (default: tailscale, or url if PESTO_SHOWCASE_URL is set).",
    )
    parser.add_argument(
        "--quick",
        action="store_true",
        help="Use a temporary Cloudflare quick tunnel (URL changes every run).",
    )
    parser.add_argument(
        "--url",
        default=None,
        help="Use an already configured https:// public URL without starting a tunnel.",
    )
    parser.add_argument(
        "--tailscale-state-dir",
        type=Path,
        default=None,
        help=(
            "Tailscale daemon state directory "
            "(default: ~/.local/share/pesto-tailscale)."
        ),
    )
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--ttl-minutes", type=int, default=DEFAULT_TTL_MINUTES)
    parser.add_argument("--max-devices", type=int, default=DEFAULT_MAX_DEVICES)
    parser.add_argument("--rebuild", action="store_true", help="Force APK rebuild.")
    parser.add_argument(
        "--no-build",
        action="store_true",
        help="Skip Gradle build and use --apk or cached showcase APK.",
    )
    parser.add_argument(
        "--apk",
        type=Path,
        default=None,
        help="Path to a pre-built APK (used with --no-build).",
    )
    parser.add_argument(
        "--rotate-secret",
        action="store_true",
        help="Regenerate the persistent enrolment secret in stable mode.",
    )
    parser.add_argument(
        "--env-file",
        type=Path,
        default=None,
        help="Path to backend .env file (default: backend/.env).",
    )
    parser.add_argument(
        "--devices-file",
        type=Path,
        default=None,
        help="Path to devices.json (default: backend/data/devices.json).",
    )
    parser.add_argument(
        "--no-caffeinate",
        action="store_true",
        help="Do not spawn caffeinate while showcase is running.",
    )
    parser.add_argument(
        "--no-qr-file",
        action="store_true",
        help="Do not save a QR PNG file to backend/data/showcase/qr.png.",
    )
    return parser


def run_showcase(
    args: argparse.Namespace,
    *,
    repo_root: Path,
    deps: Dependencies | None = None,
    stop_event: threading.Event | None = None,
) -> int:
    deps = deps or Dependencies()
    stop_event = stop_event or threading.Event()

    mode, custom_url = resolve_mode(
        mode=args.mode,
        quick=args.quick,
        url=args.url,
        env=deps.env,
    )

    if args.ttl_minutes <= 0:
        raise ShowcaseError("--ttl-minutes must be positive.")
    if args.max_devices <= 0:
        raise ShowcaseError("--max-devices must be positive.")

    backend_dir = repo_root / "backend"
    env_file = (
        args.env_file.expanduser().resolve()
        if args.env_file is not None
        else backend_dir / ".env"
    )
    devices_file = (
        args.devices_file.expanduser().resolve()
        if args.devices_file is not None
        else backend_dir / "data" / "devices.json"
    )
    showcase_dir = backend_dir / "data" / "showcase"
    ensure_private_dir(showcase_dir)

    needs_build = (args.apk is None) and (not args.no_build)
    preflight = run_common_preflight(
        deps=deps,
        env_file=env_file,
        port=args.port,
        needs_build=needs_build,
    )

    ts_session: TailscaleSession | None = None
    quick_session: QuickTunnelSession | None = None
    backend_proc: ProcessLike | None = None
    caffeinate_proc: ProcessLike | None = None
    showcase_started = False
    backend_env = build_subprocess_env(preflight.merged_env)
    backend_env["DEVICES_PATH"] = str(devices_file)
    backend_env["PESTO_ENV_FILE"] = str(env_file)

    try:
        if mode == "tailscale":
            ts_state_dir = (
                args.tailscale_state_dir
                or Path(
                    preflight.merged_env.get("PESTO_TAILSCALE_STATE_DIR")
                    or DEFAULT_TAILSCALE_STATE_DIR
                )
            ).expanduser()
            ts_session = prepare_tailscale(
                deps=deps,
                state_dir=ts_state_dir,
                port=args.port,
                env=preflight.merged_env,
            )
            public_url = ts_session.public_url
            ws_url = ts_session.ws_url
        elif mode == "url":
            assert custom_url is not None
            public_url, ws_url = parse_custom_url(custom_url)
        else:
            quick_session = start_quick_tunnel(
                deps=deps,
                port=args.port,
                env=preflight.merged_env,
            )
            public_url = quick_session.public_url
            ws_url = quick_session.ws_url
        secret = resolve_secret(
            mode=mode,
            showcase_dir=showcase_dir,
            rotate_secret=args.rotate_secret,
        )
        apk_path = prepare_apk(
            repo_root=repo_root,
            showcase_dir=showcase_dir,
            mode=mode,
            ws_url=ws_url,
            secret=secret,
            rebuild=args.rebuild,
            no_build=args.no_build,
            explicit_apk=args.apk,
            preflight=preflight,
            deps=deps,
        )

        start_res = deps.runner.run(
            [
                preflight.uv_bin,
                "run",
                "pesto-server",
                "showcase",
                "start",
                "--ttl-minutes",
                str(args.ttl_minutes),
                "--max-devices",
                str(args.max_devices),
                "--secret-stdin",
            ],
            cwd=backend_dir,
            env=backend_env,
            input_text=secret + "\n",
            timeout=20.0,
        )
        if start_res.returncode != 0:
            detail = (start_res.stderr or start_res.stdout).strip()
            raise ShowcaseError(f"Failed to start showcase state: {detail}")
        showcase_started = True

        serve_env = dict(backend_env)
        serve_env["HOST"] = "127.0.0.1"
        serve_env["PORT"] = str(args.port)
        serve_env["SHOWCASE_MODE"] = "1"
        serve_env["SHOWCASE_APK_PATH"] = str(apk_path)

        backend_log = showcase_dir / "backend.log"
        log_fd = os.open(backend_log, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        log_handle = os.fdopen(log_fd, "w", encoding="utf-8")
        try:
            backend_proc = deps.runner.popen(
                [preflight.uv_bin, "run", "pesto-server"],
                cwd=backend_dir,
                env=serve_env,
                stdout=log_handle,
                stderr=subprocess.STDOUT,
                text=True,
            )
        finally:
            log_handle.close()

        def _check_backend_alive() -> None:
            if backend_proc is not None and backend_proc.poll() is not None:
                tail = _read_tail(backend_log)
                raise ShowcaseError(
                    f"Backend exited unexpectedly (code {backend_proc.poll()}).\n"
                    + (f"Recent backend log:\n{tail}" if tail else "")
                )

        print(
            f"Waiting for local backend on http://127.0.0.1:{args.port}/health...",
            file=deps.stdout,
        )
        wait_for_health(
            url=f"http://127.0.0.1:{args.port}/health",
            timeout_s=LOCAL_HEALTH_TIMEOUT_S,
            request_timeout_s=2.0,
            deps=deps,
            process_check=_check_backend_alive,
        )

        if ts_session is not None:
            enable_tailscale_funnel(deps.runner, ts_session, args.port)

        print(
            f"Waiting for public URL {public_url}/health "
            "(TLS certificate issuance can take ~30s on first run)...",
            file=deps.stdout,
        )
        wait_for_health(
            url=f"{public_url}/health",
            timeout_s=PUBLIC_HEALTH_TIMEOUT_S,
            request_timeout_s=PUBLIC_HEALTH_REQUEST_TIMEOUT_S,
            deps=deps,
            process_check=_check_backend_alive,
        )

        if not args.no_caffeinate:
            which = deps.which or default_which
            caffeinate_bin = which("caffeinate", preflight.merged_env)
            if caffeinate_bin:
                caffeinate_proc = deps.runner.popen(
                    [caffeinate_bin, "-di", "-w", str(os.getpid())]
                )

        install_url = f"{public_url}/"
        apk_url = f"{public_url}/pesto.apk"
        qr_path = None if args.no_qr_file else showcase_dir / "qr.png"

        try:
            matrix = generate_qr_matrix(install_url, qr_path, runner=deps.runner)
            use_ansi = bool(
                getattr(deps.stdout, "isatty", lambda: False)()
                and not preflight.merged_env.get("NO_COLOR")
            )
            qr_text = render_terminal_qr(matrix, use_ansi=use_ansi)
        except ShowcaseError as exc:
            qr_text = ""
            print(f"Note: could not render QR code ({exc})", file=deps.stderr)

        expires_at = deps.now() + timedelta(minutes=args.ttl_minutes)
        print(file=deps.stdout)
        if qr_text:
            print(qr_text, file=deps.stdout)
            print(file=deps.stdout)
        print(f"Install URL:  {install_url}", file=deps.stdout)
        print(f"Direct APK:   {apk_url}", file=deps.stdout)
        if qr_path is not None and qr_path.is_file():
            print(f"QR PNG:       {qr_path}", file=deps.stdout)
        print(
            f"Expires:      {expires_at.strftime('%Y-%m-%d %H:%M %Z')} "
            f"({args.ttl_minutes} min)",
            file=deps.stdout,
        )
        print(f"Max devices:  {args.max_devices}", file=deps.stdout)
        print(
            "Press Ctrl-C to stop showcase and revoke demo devices.",
            file=deps.stdout,
        )

        while not stop_event.is_set():
            _check_backend_alive()
            if quick_session is not None and quick_session.proc.poll() is not None:
                raise ShowcaseError("cloudflared quick tunnel exited unexpectedly.")
            stop_event.wait(0.5)

        return 0
    finally:
        if ts_session is not None:
            cleanup_tailscale(deps.runner, ts_session)
        if quick_session is not None:
            _terminate_process(quick_session.proc)
        _terminate_process(backend_proc)
        if showcase_started:
            try:
                deps.runner.run(
                    [preflight.uv_bin, "run", "pesto-server", "showcase", "stop"],
                    cwd=backend_dir,
                    env=backend_env,
                    timeout=15.0,
                )
            except OSError:
                pass
            except subprocess.TimeoutExpired:
                pass
        _terminate_process(caffeinate_proc)
        (showcase_dir / "android.properties").unlink(missing_ok=True)


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)
    repo_root = Path(__file__).resolve().parents[1]
    stop_event = threading.Event()

    def _handle_signal(signum: int, _frame: Any) -> None:
        del signum
        first = not stop_event.is_set()
        stop_event.set()
        if first:
            raise KeyboardInterrupt()

    signals = [signal.SIGINT, signal.SIGTERM]
    if hasattr(signal, "SIGHUP"):
        signals.append(signal.SIGHUP)
    prev_handlers = {sig: signal.getsignal(sig) for sig in signals}
    for sig in signals:
        signal.signal(sig, _handle_signal)
    try:
        return run_showcase(args, repo_root=repo_root, stop_event=stop_event)
    except KeyboardInterrupt:
        return 0
    except ShowcaseError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    finally:
        for sig, prev in prev_handlers.items():
            signal.signal(sig, prev)


if __name__ == "__main__":
    raise SystemExit(main())
