#!/usr/bin/env python3
"""
wscan+ AVF Debian Guest Execution Daemon (port 8766)

Run inside the native Android AVF Debian Terminal VM and forward TCP port 8766
in Android Terminal Settings -> Port forwarding.

Authentication:
  Reads the shared bearer token from:
    1. WSCAN_MCP_TOKEN environment variable
    2. ~/.config/wscanplus/token (mode 0600)
    3. Optional one-time import from /mnt/shared/Download/wscanplus/token (rejects symlinks)
  Never pass the token on the command line.

Protocol (line-delimited UTF-8 over TCP):
  Client -> AUTH <token>\n
  Server -> AUTH_OK\n  (or AUTH_FAILED\n and close)
  Client -> PING\n
  Server -> PONG\n
    OR
  Client -> EXEC <single-line command>\n
  Server -> <stdout/stderr lines>\n
  Server -> EXIT_CODE:<int>\n

Supervision:
  Pass --supervise to run with bounded exponential backoff (1s..16s, max 5 rapid
  failures, counter resets after 60s healthy uptime) and atomic 0600 PID/state files.
  Pass --install-systemd to install a persistent systemd --user unit.
"""

import argparse
import hmac
import os
import shutil
import signal
import socketserver
import subprocess
import sys
import tempfile
import time
from pathlib import Path

DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 8766
MAX_LINE_BYTES = 16384
EXEC_TIMEOUT_SECONDS = 30

CONFIG_DIR = Path.home() / ".config" / "wscanplus"
TOKEN_FILE = CONFIG_DIR / "token"
PID_FILE = CONFIG_DIR / "daemon.pid"
STATE_FILE = CONFIG_DIR / "supervisor.state"
SHARED_DOWNLOAD_TOKEN = Path("/mnt/shared/Download/wscanplus/token")

MAX_RAPID_RESTARTS = 5
INITIAL_BACKOFF_SECONDS = 1
MAX_BACKOFF_SECONDS = 16
HEALTHY_UPTIME_RESET_SECONDS = 60


def write_atomic_private(path: Path, content: str) -> None:
    """Atomically write a private 0600 file using temp file + fsync + replace."""
    path.parent.mkdir(parents=True, exist_ok=True)
    os.chmod(path.parent, 0o700)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=str(path.parent))
    try:
        os.chmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_name, path)
        os.chmod(path, 0o600)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def load_token() -> str:
    env_token = os.environ.get("WSCAN_MCP_TOKEN", "").strip()
    if env_token:
        return env_token

    if TOKEN_FILE.exists():
        if TOKEN_FILE.is_symlink():
            raise RuntimeError(f"Refusing symlink token file: {TOKEN_FILE}")
        file_token = TOKEN_FILE.read_text(encoding="utf-8").strip()
        if file_token:
            return file_token
        raise RuntimeError(f"Token file {TOKEN_FILE} is empty.")

    # Safe optional handoff from Android Terminal shared Downloads mount (never follow symlinks)
    if SHARED_DOWNLOAD_TOKEN.exists() and not SHARED_DOWNLOAD_TOKEN.is_symlink() and SHARED_DOWNLOAD_TOKEN.is_file():
        shared_token = SHARED_DOWNLOAD_TOKEN.read_text(encoding="utf-8").strip()
        if shared_token:
            write_atomic_private(TOKEN_FILE, shared_token + "\n")
            return shared_token

    raise RuntimeError(
        f"No token configured. Set WSCAN_MCP_TOKEN or write token to {TOKEN_FILE} (chmod 600)."
    )


class GuestAgentHandler(socketserver.StreamRequestHandler):
    timeout = 20

    def handle(self) -> None:
        expected = self.server.auth_token
        auth_line = self.rfile.readline(MAX_LINE_BYTES)
        if not auth_line:
            return
        auth_text = auth_line.decode("utf-8", errors="replace").strip()
        if not auth_text.startswith("AUTH "):
            self.wfile.write(b"AUTH_FAILED missing AUTH prefix\n")
            self.wfile.flush()
            return

        candidate = auth_text[5:].strip()
        if not candidate or not hmac.compare_digest(candidate, expected):
            self.wfile.write(b"AUTH_FAILED invalid token\n")
            self.wfile.flush()
            return

        self.wfile.write(b"AUTH_OK\n")
        self.wfile.flush()

        cmd_line = self.rfile.readline(MAX_LINE_BYTES)
        if not cmd_line:
            return
        cmd_text = cmd_line.decode("utf-8", errors="replace").rstrip("\r\n")

        if cmd_text == "PING":
            self.wfile.write(b"PONG\n")
            self.wfile.flush()
            return

        if not cmd_text.startswith("EXEC "):
            self.wfile.write(b"ERROR expected EXEC or PING frame\nEXIT_CODE:2\n")
            self.wfile.flush()
            return

        command = cmd_text[5:].strip()
        if not command or "\n" in command or "\r" in command or "\x00" in command:
            self.wfile.write(b"ERROR invalid command framing\nEXIT_CODE:2\n")
            self.wfile.flush()
            return

        try:
            proc = subprocess.run(
                ["/bin/sh", "-c", command],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=EXEC_TIMEOUT_SECONDS,
                text=True,
                errors="replace",
            )
            for line in proc.stdout.splitlines():
                safe_line = f" {line}" if line.startswith("EXIT_CODE:") else line
                self.wfile.write((safe_line + "\n").encode("utf-8", errors="replace"))
            self.wfile.write(f"EXIT_CODE:{proc.returncode}\n".encode("utf-8"))
        except subprocess.TimeoutExpired:
            self.wfile.write(b"ERROR command timed out\nEXIT_CODE:124\n")
        except Exception as exc:
            self.wfile.write(f"ERROR {exc}\nEXIT_CODE:1\n".encode("utf-8", errors="replace"))
        self.wfile.flush()


class ThreadedTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


def serve_once(host: str, port: int) -> int:
    token = load_token()
    write_atomic_private(PID_FILE, f"{os.getpid()}\n")
    write_atomic_private(STATE_FILE, f"status=running\nhost={host}\nport={port}\npid={os.getpid()}\n")

    with ThreadedTCPServer((host, port), GuestAgentHandler) as server:
        server.auth_token = token

        def _handle_signal(_signum, _frame):
            server._BaseServer__shutdown_request = True

        signal.signal(signal.SIGTERM, _handle_signal)
        print(f"wscan+ AVF guest daemon listening on {host}:{port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
    write_atomic_private(STATE_FILE, "status=stopped\n")
    return 0


def run_supervised(host: str, port: int) -> int:
    """Bounded exponential backoff supervisor (1s..16s, max 5 rapid restarts, 60s healthy reset)."""
    restarts = 0
    backoff = INITIAL_BACKOFF_SECONDS
    script_path = str(Path(__file__).resolve())

    while True:
        started_at = time.monotonic()
        write_atomic_private(
            STATE_FILE,
            f"status=starting\nrestarts={restarts}\nhost={host}\nport={port}\n",
        )
        proc = subprocess.run([sys.executable, script_path, "--host", host, "--port", str(port)])
        uptime = time.monotonic() - started_at

        if proc.returncode == 0:
            write_atomic_private(STATE_FILE, "status=stopped\nexit=0\n")
            return 0

        if uptime >= HEALTHY_UPTIME_RESET_SECONDS:
            restarts = 0
            backoff = INITIAL_BACKOFF_SECONDS
        else:
            restarts += 1

        if restarts > MAX_RAPID_RESTARTS:
            write_atomic_private(
                STATE_FILE,
                f"status=failed\nreason=max_restarts_exceeded\nrestarts={restarts}\n",
            )
            print(
                f"ERROR: guest daemon exceeded max rapid restarts ({MAX_RAPID_RESTARTS}); halting supervisor.",
                file=sys.stderr,
                flush=True,
            )
            return 1

        write_atomic_private(
            STATE_FILE,
            f"status=restarting\nrestarts={restarts}\nbackoff_seconds={backoff}\n",
        )
        print(
            f"Guest daemon exited with {proc.returncode}; restarting in {backoff}s (attempt {restarts}/{MAX_RAPID_RESTARTS})...",
            file=sys.stderr,
            flush=True,
        )
        time.sleep(backoff)
        backoff = min(backoff * 2, MAX_BACKOFF_SECONDS)


def install_systemd_user_unit(host: str, port: int) -> int:
    """Installs a persistent systemd --user service for the wscan+ AVF guest daemon."""
    unit_dir = Path.home() / ".config" / "systemd" / "user"
    unit_dir.mkdir(parents=True, exist_ok=True)
    unit_file = unit_dir / "wscanplus-avf-daemon.service"
    script_path = str(Path(__file__).resolve())
    unit_content = (
        "[Unit]\n"
        "Description=wscan+ AVF Debian Guest Daemon\n"
        "After=network.target\n\n"
        "[Service]\n"
        "Type=simple\n"
        f"ExecStart={sys.executable} {script_path} --host {host} --port {port}\n"
        "Restart=on-failure\n"
        "RestartSec=3\n"
        "UMask=0077\n\n"
        "[Install]\n"
        "WantedBy=default.target\n"
    )
    unit_file.write_text(unit_content, encoding="utf-8")
    print(f"Wrote systemd user unit: {unit_file}")
    if shutil.which("systemctl"):
        subprocess.run(["systemctl", "--user", "daemon-reload"], check=False)
        subprocess.run(["systemctl", "--user", "enable", "--now", "wscanplus-avf-daemon.service"], check=False)
    else:
        print("systemctl not found; run with --supervise inside AVF Terminal instead.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="wscan+ AVF Debian Guest Daemon")
    parser.add_argument("--host", default=DEFAULT_HOST, help="Bind host (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help="Bind port (default: 8766)")
    parser.add_argument("--supervise", action="store_true", help="Run with bounded exponential backoff supervision")
    parser.add_argument("--install-systemd", action="store_true", help="Install persistent systemd --user unit")
    args = parser.parse_args()

    if args.install_systemd:
        return install_systemd_user_unit(args.host, args.port)
    if args.supervise:
        return run_supervised(args.host, args.port)
    return serve_once(args.host, args.port)


if __name__ == "__main__":
    sys.exit(main())
