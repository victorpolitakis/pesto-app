"""The Mac showcase launcher: Tailscale, quick tunnel, preflight and cleanup.

Nothing here touches a real daemon, a real tunnel, the network, or backend/.env:
every external command goes through a fake runner, and the only real process is
a throwaway shell script in tmp_path.
"""

import importlib.util
import io
import json
import sys
import threading
import time
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT_PATH = REPO_ROOT / "tools" / "showcase.py"


def _load_launcher():
    spec = importlib.util.spec_from_file_location("showcase_launcher", SCRIPT_PATH)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


showcase = _load_launcher()

TAILSCALE = "/fake/bin/tailscale"
TAILSCALED = "/fake/bin/tailscaled"
CLOUDFLARED = "/fake/bin/cloudflared"
UV = "/fake/bin/uv"
CLAUDE = "/fake/bin/claude"
# A made-up tailnet hostname, exactly as the spec example uses it.
DEMO_HOST = "pesto.demo-net.ts.net"

READY_STATUS = {
    "BackendState": "Running",
    "Self": {
        "DNSName": f"{DEMO_HOST}.",
        "CapMap": {"funnel": [{"Host": DEMO_HOST}]},
    },
    "CertDomains": [DEMO_HOST],
}

BASE_ENV = {
    "PATH": "/fake/bin",
    "SONIOX_API_KEY": "soniox-test-key-not-real",
    "PESTO_APP_TOKEN": "app-token-test-key-not-real",
}


def ready_status(**overrides):
    data = json.loads(json.dumps(READY_STATUS))
    for key, value in overrides.items():
        if key == "self":
            data["Self"].update(value)
        else:
            data[key] = value
    return data


def fake_which(binaries: dict[str, str]):
    return lambda name, env: binaries.get(name)


class FakeStream:
    def __init__(self, lines: list[str]):
        self._lines = list(lines)

    def readline(self) -> str:
        if self._lines:
            return self._lines.pop(0)
        return ""


class FakeProcess:
    def __init__(self, *, lines=None, returncode=None):
        self.stdout = FakeStream(lines) if lines is not None else None
        self.stderr = None
        self._returncode = returncode
        self.terminated = False
        self.killed = False
        self.waited = False

    def poll(self) -> int | None:
        return self._returncode

    def terminate(self) -> None:
        self.terminated = True
        self._returncode = -15

    def kill(self) -> None:
        self.killed = True
        self._returncode = -9

    def wait(self, timeout: float | None = None) -> int:
        self.waited = True
        if self._returncode is None:
            self._returncode = 0
        return self._returncode


class FakeRunner:
    """Records every command and never starts anything real."""

    def __init__(self, *, run=None, popen=None):
        self.calls: list[dict] = []
        self.popen_calls: list[dict] = []
        self.procs: list[FakeProcess] = []
        self._run = run
        self._popen = popen

    def run(
        self,
        cmd,
        *,
        cwd=None,
        env=None,
        input_text=None,
        timeout=None,
    ):
        args = list(cmd)
        self.calls.append(
            {
                "cmd": args,
                "cwd": cwd,
                "env": env,
                "input_text": input_text,
                "timeout": timeout,
            }
        )
        if self._run is None:
            return showcase.CommandResult(0, "", "")
        return self._run(args, self.calls[-1])

    def popen(
        self,
        cmd,
        *,
        cwd=None,
        env=None,
        stdout=None,
        stderr=None,
        text=True,
    ):
        args = list(cmd)
        self.popen_calls.append({"cmd": args, "cwd": cwd, "env": env})
        proc = self._popen(args, self.popen_calls[-1]) if self._popen else FakeProcess()
        self.procs.append(proc)
        return proc

    def commands(self) -> list[list[str]]:
        return [call["cmd"] for call in self.calls]

    def find_run(self, *needles):
        for call in reversed(self.calls):
            if all(needle in call["cmd"] for needle in needles):
                return call
        return None


@dataclass
class TailscaleCase:
    deps: showcase.Dependencies
    runner: FakeRunner
    state_dir: Path
    socket_path: Path
    holder: dict[str, bool]


def tailscale_runner(status=None, *, probe=None, popen=None):
    def run(cmd, call):
        if "--json" in cmd:
            if status is None:
                return showcase.CommandResult(1, "", "no daemon")
            return showcase.CommandResult(0, json.dumps(status), "")
        if "funnel" in cmd:
            return probe or showcase.CommandResult(0, "", "")
        return showcase.CommandResult(0, "", "")

    return FakeRunner(run=run, popen=popen)


def tailscale_case(
    tmp_path,
    *,
    status=None,
    runner=None,
    socket_present=True,
    holder=None,
):
    state_dir = tmp_path / "tailscale"
    socket_path = state_dir / "tailscaled.sock"
    state = {"present": socket_present} if holder is None else holder
    if socket_present:
        state_dir.mkdir(parents=True, exist_ok=True)
        socket_path.touch()
    runner = runner or tailscale_runner(status)
    deps = showcase.Dependencies(
        runner=runner,
        env={},
        which=fake_which({"tailscale": TAILSCALE, "tailscaled": TAILSCALED}),
        socket_exists=lambda candidate: (
            state["present"] and Path(candidate) == socket_path
        ),
    )
    return TailscaleCase(
        deps=deps,
        runner=runner,
        state_dir=state_dir,
        socket_path=socket_path,
        holder=state,
    )


def prepare(case: TailscaleCase, port: int = 8000):
    return showcase.prepare_tailscale(
        deps=case.deps,
        state_dir=case.state_dir,
        port=port,
        env={},
    )


def reset_calls(runner: FakeRunner) -> int:
    return sum(1 for call in runner.calls if "reset" in call["cmd"])


# --- Tailscale preflight ---------------------------------------------------


def test_tailscale_must_be_installed(tmp_path):
    deps = showcase.Dependencies(
        runner=FakeRunner(), env={}, which=lambda name, env: None
    )
    with pytest.raises(showcase.ShowcaseError, match="brew install tailscale"):
        showcase.prepare_tailscale(
            deps=deps, state_dir=tmp_path / "ts", port=8000, env={}
        )


@pytest.mark.parametrize("backend_state", ["NeedsLogin", "Stopped"])
def test_tailscale_must_be_logged_in(tmp_path, backend_state):
    case = tailscale_case(tmp_path, status=ready_status(BackendState=backend_state))
    with pytest.raises(showcase.ShowcaseError) as err:
        prepare(case)
    message = str(err.value)
    assert "up --hostname=pesto" in message
    assert f"--socket={case.socket_path}" in message


def test_tailscale_requires_magic_dns(tmp_path):
    case = tailscale_case(tmp_path, status=ready_status(self={"DNSName": ""}))
    with pytest.raises(showcase.ShowcaseError, match="MagicDNS"):
        prepare(case)


def test_tailscale_funnel_error_shows_the_enable_link(tmp_path):
    status = ready_status(CertDomains=[], self={"CapMap": {}})
    probe = showcase.CommandResult(
        1,
        "",
        "To enable Funnel open https://login.tailscale.com/f/funnel?node=abc123",
    )
    case = tailscale_case(tmp_path, runner=tailscale_runner(status, probe=probe))
    with pytest.raises(showcase.ShowcaseError) as err:
        prepare(case)
    message = str(err.value)
    assert "HTTPS Certificates" in message
    assert "Funnel" in message
    assert "https://login.tailscale.com/f/funnel?node=abc123" in message


def test_tailscale_funnel_error_without_a_link_explains_the_admin_steps(tmp_path):
    status = ready_status(CertDomains=[], self={"CapMap": {}})
    probe = showcase.CommandResult(1, "", "funnel is not enabled")
    case = tailscale_case(tmp_path, runner=tailscale_runner(status, probe=probe))
    with pytest.raises(showcase.ShowcaseError) as err:
        prepare(case)
    message = str(err.value)
    assert "HTTPS Certificates and Funnel" in message
    assert "Access Controls" in message
    assert "Next step" in message


def test_a_missing_funnel_cap_is_reported_without_certificate_noise(tmp_path):
    status = ready_status(self={"CapMap": {}})
    probe = showcase.CommandResult(1, "", "not enabled")
    case = tailscale_case(tmp_path, runner=tailscale_runner(status, probe=probe))
    with pytest.raises(showcase.ShowcaseError) as err:
        prepare(case)
    message = str(err.value)
    assert message.startswith("Tailscale Funnel must be enabled")
    assert "HTTPS Certificates must be enabled" not in message


def test_a_ready_tailnet_gives_the_public_and_ws_urls(tmp_path):
    case = tailscale_case(tmp_path, status=ready_status())
    session = prepare(case)
    assert session.public_url == f"https://{DEMO_HOST}"
    assert session.ws_url == f"wss://{DEMO_HOST}/v1/dictate"
    assert session.started_tailscaled is False
    assert case.runner.popen_calls == []


def test_legacy_capabilities_list_is_accepted(tmp_path):
    status = ready_status(self={"CapMap": {}, "Capabilities": ["funnel", "https"]})
    case = tailscale_case(tmp_path, status=status)
    session = prepare(case)
    assert session.public_url == f"https://{DEMO_HOST}"


def test_preflight_runs_a_fake_tailscale_binary(tmp_path):
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    tailscale = bin_dir / "tailscale"
    tailscale.write_text(
        "#!/bin/sh\ncat <<'JSON'\n" + json.dumps(READY_STATUS) + "\nJSON\n"
    )
    tailscale.chmod(0o755)
    tailscaled = bin_dir / "tailscaled"
    tailscaled.write_text("#!/bin/sh\nexit 0\n")
    tailscaled.chmod(0o755)

    state_dir = tmp_path / "ts"
    state_dir.mkdir()
    (state_dir / "tailscaled.sock").touch()

    deps = showcase.Dependencies(
        runner=showcase.SubprocessRunner(),
        env={"PATH": str(bin_dir)},
        which=lambda name, env: str(bin_dir / name),
    )
    session = showcase.prepare_tailscale(
        deps=deps,
        state_dir=state_dir,
        port=8000,
        env={"PATH": str(bin_dir)},
    )
    assert session.public_url == f"https://{DEMO_HOST}"
    assert session.started_tailscaled is False


# --- Daemon ownership and cleanup ------------------------------------------


def test_a_running_daemon_is_reused_and_only_funnel_is_reset(tmp_path):
    case = tailscale_case(tmp_path, status=ready_status())
    session = prepare(case)
    assert session.started_tailscaled is False
    assert case.runner.popen_calls == []

    showcase.enable_tailscale_funnel(case.runner, session, 8000)
    assert session.funnel_enabled is True
    assert reset_calls(case.runner) == 1
    background = case.runner.find_run("funnel", "--bg")
    assert background is not None
    assert background["cmd"][-1] == "8000"

    showcase.cleanup_tailscale(case.runner, session)
    assert reset_calls(case.runner) == 2
    assert case.runner.procs == []


def test_a_missing_daemon_is_started_and_only_it_is_terminated(tmp_path):
    holder = {"present": False}

    def popen(cmd, call):
        holder["present"] = True
        return FakeProcess()

    runner = tailscale_runner(ready_status(), popen=popen)
    case = tailscale_case(tmp_path, runner=runner, holder=holder)

    session = prepare(case)
    assert session.started_tailscaled is True
    assert len(case.runner.popen_calls) == 1
    assert case.runner.popen_calls[0]["cmd"] == [
        TAILSCALED,
        "--tun=userspace-networking",
        f"--statedir={case.state_dir}",
        f"--socket={case.socket_path}",
        "--port=0",
    ]

    proc = case.runner.procs[0]
    showcase.cleanup_tailscale(case.runner, session)
    assert proc.terminated is True
    assert case.runner.find_run("funnel", "reset") is not None


# --- Quick tunnel ----------------------------------------------------------


def test_quick_tunnel_parses_the_url_and_warns(tmp_path):
    proc = FakeProcess(
        lines=[
            "INF Requesting new quick Tunnel\n",
            "INF |  https://abc.trycloudflare.com  |\n",
        ]
    )
    runner = FakeRunner(popen=lambda cmd, call: proc)
    out, err = io.StringIO(), io.StringIO()
    deps = showcase.Dependencies(
        runner=runner,
        env={},
        which=fake_which({"cloudflared": CLOUDFLARED}),
        stdout=out,
        stderr=err,
    )

    session = showcase.start_quick_tunnel(deps=deps, port=8765, env={})

    assert session.public_url == "https://abc.trycloudflare.com"
    assert session.ws_url == "wss://abc.trycloudflare.com/v1/dictate"
    assert "will NOT connect" in err.getvalue()
    assert runner.popen_calls[0]["cmd"] == [
        CLOUDFLARED,
        "tunnel",
        "--url",
        "http://127.0.0.1:8765",
        "--no-autoupdate",
    ]

    showcase._terminate_process(session.proc)
    assert proc.terminated is True


def test_quick_mode_always_uses_a_fresh_secret(tmp_path):
    first = showcase.resolve_secret(
        mode="quick", showcase_dir=tmp_path, rotate_secret=False
    )
    second = showcase.resolve_secret(
        mode="quick", showcase_dir=tmp_path, rotate_secret=False
    )
    assert first != second
    assert len(first) >= 32
    assert not (tmp_path / "secret").exists()


def test_stable_mode_reuses_the_secret_file(tmp_path):
    first = showcase.resolve_secret(
        mode="tailscale", showcase_dir=tmp_path, rotate_secret=False
    )
    second = showcase.resolve_secret(
        mode="tailscale", showcase_dir=tmp_path, rotate_secret=False
    )
    rotated = showcase.resolve_secret(
        mode="tailscale", showcase_dir=tmp_path, rotate_secret=True
    )
    assert first == second
    assert rotated != first
    secret_file = tmp_path / "secret"
    assert secret_file.read_text(encoding="utf-8").strip() == rotated
    assert secret_file.stat().st_mode & 0o777 == 0o600


def test_quick_mode_rebuilds_even_with_a_valid_cache(tmp_path):
    repo = tmp_path / "repo"
    android_dir = repo / "android"
    gradlew = android_dir / "gradlew"
    gradlew.parent.mkdir(parents=True)
    gradlew.write_text("#!/bin/sh\n")
    built_apk = (
        android_dir
        / "app"
        / "build"
        / "outputs"
        / "apk"
        / "release"
        / "app-release.apk"
    )
    built_apk.parent.mkdir(parents=True)
    built_apk.write_bytes(b"NEW-APK-BYTES")

    showcase_dir = repo / "backend" / "data" / "showcase"
    showcase_dir.mkdir(parents=True)
    cached = showcase_dir / "pesto-showcase.apk"
    cached.write_bytes(b"OLD-APK-BYTES")
    (showcase_dir / "pesto-showcase.apk.fingerprint").write_text("cached\n")

    def run(cmd, call):
        if cmd[0] == str(gradlew):
            return showcase.CommandResult(0, "BUILD SUCCESSFUL", "")
        return showcase.CommandResult(0, "", "")

    runner = FakeRunner(run=run)
    preflight = showcase.PreflightResult(
        merged_env={},
        uv_bin=UV,
        claude_bin=CLAUDE,
        android_sdk=None,
        java_home=None,
    )

    path = showcase.prepare_apk(
        repo_root=repo,
        showcase_dir=showcase_dir,
        mode="quick",
        ws_url="wss://abc.trycloudflare.com/v1/dictate",
        secret="quick-test-secret",
        rebuild=False,
        no_build=False,
        explicit_apk=None,
        preflight=preflight,
        deps=showcase.Dependencies(runner=runner, env={}),
    )

    assert path.read_bytes() == b"NEW-APK-BYTES"
    assert any(call["cmd"][0] == str(gradlew) for call in runner.calls)
    assert not (showcase_dir / "android.properties").exists()


# --- End-to-end run_showcase cleanup ---------------------------------------

PORT = 8765


class StepClock:
    def __init__(self, step: float = 10.0):
        self._value = 0.0
        self._step = step

    def __call__(self) -> float:
        current = self._value
        self._value += self._step
        return current


@dataclass
class LaunchCase:
    args: object
    deps: showcase.Dependencies
    runner: FakeRunner
    repo: Path
    backend_proc: FakeProcess
    tunnel_proc: FakeProcess | None
    showcase_dir: Path


def make_launch(
    tmp_path,
    *,
    quick=False,
    http_get=None,
    backend_returncode=None,
    monotonic=None,
):
    repo = tmp_path / "repo"
    showcase_dir = repo / "backend" / "data" / "showcase"
    showcase_dir.mkdir(parents=True)
    # Left behind by a crashed run: cleanup must remove it.
    (showcase_dir / "android.properties").write_text(
        "pesto.backendUrl=wss://old/v1/dictate\n"
    )
    apk = tmp_path / "pesto-demo.apk"
    apk.write_bytes(b"PK\x03\x04showcase")

    state_dir = tmp_path / "tailscale"
    state_dir.mkdir()
    socket_path = state_dir / "tailscaled.sock"
    socket_path.touch()

    status = ready_status()
    backend_proc = FakeProcess(returncode=backend_returncode)
    tunnel_proc = (
        FakeProcess(lines=["INF https://abc.trycloudflare.com\n"]) if quick else None
    )

    def run(cmd, call):
        if "--json" in cmd:
            return showcase.CommandResult(0, json.dumps(status), "")
        if cmd[0] == "osascript":
            return showcase.CommandResult(1, "", "no osascript here")
        return showcase.CommandResult(0, "", "")

    def popen(cmd, call):
        return tunnel_proc if cmd[0] == CLOUDFLARED else backend_proc

    runner = FakeRunner(run=run, popen=popen)
    deps = showcase.Dependencies(
        runner=runner,
        env=dict(BASE_ENV),
        monotonic=monotonic or time.monotonic,
        sleep=lambda seconds: None,
        now=lambda: datetime(2026, 1, 1, 12, 0, tzinfo=UTC),
        http_get=http_get or (lambda url, timeout: (200, b'{"status": "ok"}')),
        which=fake_which(
            {
                "claude": CLAUDE,
                "uv": UV,
                "tailscale": TAILSCALE,
                "tailscaled": TAILSCALED,
                "cloudflared": CLOUDFLARED,
            }
        ),
        port_free=lambda port: True,
        socket_exists=lambda candidate: Path(candidate) == socket_path,
        stdout=io.StringIO(),
        stderr=io.StringIO(),
    )

    argv = [
        "--no-build",
        "--apk",
        str(apk),
        "--no-caffeinate",
        "--no-qr-file",
        "--port",
        str(PORT),
        "--ttl-minutes",
        "60",
        "--max-devices",
        "3",
        "--env-file",
        str(tmp_path / "deliberately-absent.env"),
        "--tailscale-state-dir",
        str(state_dir),
    ]
    if quick:
        argv.insert(0, "--quick")
    args = showcase.build_arg_parser().parse_args(argv)
    return LaunchCase(
        args=args,
        deps=deps,
        runner=runner,
        repo=repo,
        backend_proc=backend_proc,
        tunnel_proc=tunnel_proc,
        showcase_dir=showcase_dir,
    )


def run(case: LaunchCase, *, stop=True) -> int:
    stop_event = threading.Event()
    if stop:
        stop_event.set()
    return showcase.run_showcase(
        case.args,
        repo_root=case.repo,
        deps=case.deps,
        stop_event=stop_event,
    )


def test_quick_mode_cleans_up_the_tunnel_and_backend(tmp_path):
    case = make_launch(tmp_path, quick=True)

    assert run(case) == 0

    assert case.tunnel_proc is not None
    assert case.tunnel_proc.terminated is True
    assert case.backend_proc.terminated is True
    assert "will NOT connect" in case.deps.stderr.getvalue()
    assert not (case.showcase_dir / "android.properties").exists()

    tunnel = case.runner.popen_calls[0]["cmd"]
    assert tunnel[0] == CLOUDFLARED
    start = case.runner.find_run("showcase", "start")
    assert start is not None
    assert case.runner.find_run("showcase", "stop") is not None
    assert all(call["cmd"][0] != TAILSCALED for call in case.runner.popen_calls)

    secret = start["input_text"].strip()
    assert len(secret) >= 32
    printed = case.deps.stdout.getvalue() + case.deps.stderr.getvalue()
    assert secret not in printed
    assert "https://abc.trycloudflare.com/" in printed


def test_a_backend_crash_still_resets_funnel_and_stops_showcase(tmp_path):
    case = make_launch(tmp_path, backend_returncode=1)

    with pytest.raises(showcase.ShowcaseError, match="Backend exited unexpectedly"):
        run(case, stop=False)

    assert case.runner.find_run("funnel", "reset") is not None
    assert case.runner.find_run("showcase", "stop") is not None
    assert not (case.showcase_dir / "android.properties").exists()
    assert all(call["cmd"][0] != TAILSCALED for call in case.runner.popen_calls)


def test_a_public_health_timeout_still_cleans_everything_up(tmp_path):
    def http_get(url, timeout):
        if url.startswith("http://127.0.0.1:"):
            return 200, b'{"status": "ok"}'
        return 503, b"not ready"

    case = make_launch(tmp_path, http_get=http_get, monotonic=StepClock())

    with pytest.raises(showcase.ShowcaseError, match="Health check timed out"):
        run(case, stop=False)

    assert case.backend_proc.terminated is True
    assert case.runner.find_run("funnel", "reset") is not None
    assert case.runner.find_run("funnel", "--bg") is not None
    assert case.runner.find_run("showcase", "stop") is not None
    assert not (case.showcase_dir / "android.properties").exists()

    secret = (case.showcase_dir / "secret").read_text(encoding="utf-8").strip()
    printed = case.deps.stdout.getvalue() + case.deps.stderr.getvalue()
    assert secret not in printed


# --- Preflight checks ------------------------------------------------------


def preflight_deps(env, *, which=None, port_free=True):
    return showcase.Dependencies(
        runner=FakeRunner(),
        env=env,
        which=which or fake_which({"claude": CLAUDE, "uv": UV}),
        port_free=lambda port: port_free,
    )


def test_preflight_requires_the_soniox_key(tmp_path):
    env = dict(BASE_ENV)
    env.pop("SONIOX_API_KEY")
    with pytest.raises(showcase.ShowcaseError) as err:
        showcase.run_common_preflight(
            deps=preflight_deps(env),
            env_file=tmp_path / "missing.env",
            port=PORT,
            needs_build=False,
        )
    message = str(err.value)
    assert "SONIOX_API_KEY" in message
    assert BASE_ENV["PESTO_APP_TOKEN"] not in message


def test_preflight_requires_the_app_token(tmp_path):
    env = dict(BASE_ENV)
    env.pop("PESTO_APP_TOKEN")
    with pytest.raises(showcase.ShowcaseError) as err:
        showcase.run_common_preflight(
            deps=preflight_deps(env),
            env_file=tmp_path / "missing.env",
            port=PORT,
            needs_build=False,
        )
    message = str(err.value)
    assert "PESTO_APP_TOKEN" in message
    assert BASE_ENV["SONIOX_API_KEY"] not in message


def test_preflight_requires_claude_without_leaking_secrets(tmp_path):
    with pytest.raises(showcase.ShowcaseError) as err:
        showcase.run_common_preflight(
            deps=preflight_deps(BASE_ENV, which=fake_which({"uv": UV})),
            env_file=tmp_path / "missing.env",
            port=PORT,
            needs_build=False,
        )
    message = str(err.value)
    assert "claude" in message
    assert BASE_ENV["SONIOX_API_KEY"] not in message
    assert BASE_ENV["PESTO_APP_TOKEN"] not in message


def test_preflight_rejects_an_occupied_port_without_leaking_secrets(tmp_path):
    with pytest.raises(showcase.ShowcaseError) as err:
        showcase.run_common_preflight(
            deps=preflight_deps(BASE_ENV, port_free=False),
            env_file=tmp_path / "missing.env",
            port=PORT,
            needs_build=False,
        )
    message = str(err.value)
    assert str(PORT) in message
    assert "in use" in message
    assert BASE_ENV["SONIOX_API_KEY"] not in message
    assert BASE_ENV["PESTO_APP_TOKEN"] not in message


# --- Security hardening regressions ---------------------------------------


def test_prepare_apk_strips_backend_secrets_from_gradle_env(tmp_path):
    repo = tmp_path / "repo"
    android_dir = repo / "android"
    android_dir.mkdir(parents=True)
    (android_dir / "gradlew").write_text("#!/bin/sh\n", encoding="utf-8")
    built_apk = (
        android_dir
        / "app"
        / "build"
        / "outputs"
        / "apk"
        / "release"
        / "app-release.apk"
    )
    built_apk.parent.mkdir(parents=True)
    built_apk.write_bytes(b"PK\x03\x04apk")

    showcase_dir = repo / "backend" / "data" / "showcase"
    showcase_dir.mkdir(parents=True)
    captured_gradle_env: dict[str, str] = {}

    def run_cmd(cmd, call):
        if cmd[0].endswith("gradlew"):
            captured_gradle_env.update(call["env"] or {})
        return showcase.CommandResult(0, "", "")

    runner = FakeRunner(run=run_cmd)
    deps = showcase.Dependencies(
        runner=runner,
        env=dict(BASE_ENV),
        stdout=io.StringIO(),
        stderr=io.StringIO(),
    )
    preflight = showcase.PreflightResult(
        merged_env=dict(BASE_ENV),
        uv_bin=UV,
        claude_bin=CLAUDE,
        android_sdk=tmp_path / "sdk",
        java_home=tmp_path / "jdk",
    )
    showcase.prepare_apk(
        repo_root=repo,
        showcase_dir=showcase_dir,
        mode="tailscale",
        ws_url="wss://pesto.example.ts.net/v1/dictate",
        secret="test-secret-0123456789abcdef",
        rebuild=True,
        no_build=False,
        explicit_apk=None,
        preflight=preflight,
        deps=deps,
    )
    assert "SONIOX_API_KEY" not in captured_gradle_env
    assert "PESTO_APP_TOKEN" not in captured_gradle_env


def test_prepare_tailscale_handles_full_cap_url_and_never_mutates_on_probe(tmp_path):
    state_dir = tmp_path / "ts-state"
    socket_path = state_dir / "tailscaled.sock"

    full_cap_status = json.dumps(
        {
            "BackendState": "Running",
            "Self": {
                "DNSName": "pesto.tail1234.ts.net.",
                "CapMap": {"https://tailscale.com/cap/funnel": None},
            },
            "CertDomains": ["pesto.tail1234.ts.net"],
        }
    )
    runner_ok = FakeRunner(
        run=lambda cmd, call: showcase.CommandResult(0, full_cap_status, "")
    )
    deps_ok = showcase.Dependencies(
        runner=runner_ok,
        env=dict(BASE_ENV),
        which=fake_which({"tailscale": TAILSCALE, "tailscaled": TAILSCALED}),
        socket_exists=lambda candidate: Path(candidate) == socket_path,
    )
    session = showcase.prepare_tailscale(
        deps=deps_ok, state_dir=state_dir, port=PORT, env=BASE_ENV
    )
    assert session.public_url == "https://pesto.tail1234.ts.net"

    # Missing funnel must only run read-only `funnel status`, never `funnel --bg`.
    no_funnel_status = json.dumps(
        {
            "BackendState": "Running",
            "Self": {"DNSName": "pesto.tail1234.ts.net.", "CapMap": {}},
            "CertDomains": ["pesto.tail1234.ts.net"],
        }
    )

    def run_no_funnel(cmd, call):
        if "status" in cmd and "--json" in cmd:
            return showcase.CommandResult(0, no_funnel_status, "")
        return showcase.CommandResult(
            1, "", "Enable funnel at https://login.tailscale.com/f/funnel"
        )

    runner_fail = FakeRunner(run=run_no_funnel)
    deps_fail = showcase.Dependencies(
        runner=runner_fail,
        env=dict(BASE_ENV),
        which=fake_which({"tailscale": TAILSCALE, "tailscaled": TAILSCALED}),
        socket_exists=lambda candidate: Path(candidate) == socket_path,
    )
    with pytest.raises(showcase.ShowcaseError, match="login.tailscale.com"):
        showcase.prepare_tailscale(
            deps=deps_fail, state_dir=state_dir, port=PORT, env=BASE_ENV
        )
    assert runner_fail.find_run("funnel", "--bg") is None


def test_teardown_stops_backend_before_revoking_showcase_devices(tmp_path):
    case = make_launch(tmp_path, quick=True)
    events: list[str] = []

    orig_terminate = case.backend_proc.terminate

    def tracked_terminate():
        events.append("backend_terminate")
        orig_terminate()

    case.backend_proc.terminate = tracked_terminate

    orig_run = case.runner.run

    def tracked_run(cmd, **kwargs):
        if "showcase" in cmd and "stop" in cmd:
            events.append("showcase_stop")
        return orig_run(cmd, **kwargs)

    case.runner.run = tracked_run

    assert run(case) == 0
    assert events.index("backend_terminate") < events.index("showcase_stop")
