# Pesto Showcase Mode

Run a temporary, public Pesto demo from your Mac so testers on Android phones can scan a QR code, install the APK, and dictate right away without manual pairing codes.

## Quick Start

From the repository root:

```zsh
./tools/showcase
```

Or double-click `Showcase.command` in Finder.

Press **Ctrl-C** to stop the showcase, close the public tunnel, and automatically revoke all demo device tokens.

### Common Options

| Option | Default | Description |
|---|---|---|
| `--quick` | off | Use a temporary Cloudflare quick tunnel (`trycloudflare.com`) instead of Tailscale Funnel |
| `--url https://...` | — | Use an existing HTTPS URL without starting a tunnel (also `PESTO_SHOWCASE_URL`) |
| `--ttl-minutes N` | `240` | Demo window lifetime in minutes |
| `--max-devices N` | `15` | Maximum number of demo devices allowed to enrol |
| `--rebuild` | off | Force a fresh release APK build |
| `--no-build` | off | Reuse the cached APK (or `--apk PATH`) without invoking Gradle |
| `--rotate-secret` | off | Generate a new enrolment secret in stable mode (`tailscale` / `--url`) |

## Tunnel Modes

### 1. Tailscale Funnel (default)

Tailscale Funnel gives a stable `https://<node>.<tailnet>.ts.net` URL, so previously installed demo APKs keep working across runs as long as you keep the enrolment secret.

One-time setup:

1. Install Tailscale: `brew install tailscale`
2. Run `./tools/showcase`. If the dedicated daemon (`~/.local/share/pesto-tailscale`) is not signed in yet, the script prints:
   ```zsh
   tailscale --socket=~/.local/share/pesto-tailscale/tailscaled.sock up --hostname=pesto
   ```
3. In the Tailscale admin console, enable **MagicDNS**, **HTTPS Certificates**, and allow **Funnel** in Access Controls (the script prints the direct enable link if missing).

The launcher manages an isolated userspace `tailscaled` on `~/.local/share/pesto-tailscale/tailscaled.sock` and never modifies or stops your system Tailscale daemon.

### 2. Cloudflare Quick Tunnel (`--quick`)

If you do not want to set up Tailscale Funnel:

1. Install `cloudflared`: `brew install cloudflared`
2. Run `./tools/showcase --quick`

`trycloudflare.com` assigns a brand-new random URL on every run, so the script always generates a fresh enrolment secret and rebuilds the APK. Previously installed APKs will not connect.

### 3. Custom URL (`--url` / `PESTO_SHOWCASE_URL`)

If you already expose the backend over HTTPS (for example via a reverse proxy or hosted server), pass `--url https://your-host.example` or set `PESTO_SHOWCASE_URL`. No local tunnel is started.

## Moving to a Real Cloud Host

The demo setup runs the exact same FastAPI backend you would deploy to a server. To host Pesto permanently in the cloud:

1. Set `pesto.backendUrl` to your hosted `wss://<domain>/v1/dictate` endpoint when building the APK.
2. Run `pesto-server` (`--workers 1`) behind an HTTPS/WSS reverse proxy (Caddy, Nginx, Fly.io, etc.) with valid TLS certificates.
3. Swap the Mac-local `claude` CLI `LlmProvider` (`backend/src/pesto_server/llm/claude_cli.py`) for an Anthropic API key / SDK provider.
4. Mount persistent storage for `backend/data/devices.json` and `backend/logs/metrics.jsonl` instead of ephemeral container disk.
