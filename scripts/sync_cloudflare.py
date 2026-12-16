#!/usr/bin/env python3
"""Synchronize a server Quick Tunnel URL, application origin and Telegram webhook.

Run as root on the Linux Docker host. No bot credentials are printed or passed
as command arguments. A systemd timer may run this repeatedly after boot.
"""
import fcntl
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.request


ROOT = Path(__file__).resolve().parent.parent
ENV_FILE = ROOT / ".env.production"
COMPOSE = [
    "docker", "compose", "--env-file", str(ENV_FILE),
    "-f", str(ROOT / "compose.production.yaml"),
    "-f", str(ROOT / "compose.cloudflare.yaml"),
]


def run(arguments, timeout=30):
    result = subprocess.run(arguments, cwd=ROOT, capture_output=True, text=True, timeout=timeout)
    if result.returncode:
        # Docker/configuration output can contain environment values.
        raise RuntimeError("Container operation failed; inspect private server logs")
    return result.stdout


def atomic_write(path, text):
    previous = path.stat() if path.exists() else ENV_FILE.stat()
    descriptor, temporary = tempfile.mkstemp(prefix=".cloudflare-", dir=ROOT)
    try:
        with os.fdopen(descriptor, "w") as output:
            output.write(text)
        os.chmod(temporary, 0o600)
        os.chown(temporary, previous.st_uid, previous.st_gid)
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def telegram(token, method, payload):
    # Use the application's network/DNS settings. Credentials go through stdin,
    # not Docker/curl command arguments, logs or a temporary configuration file.
    container = run(COMPOSE + ["ps", "-q", "wishlist"]).strip()
    configuration = "\n".join([
        "url = " + json.dumps("https://api.telegram.org/bot" + token + "/" + method),
        'request = "POST"',
        'header = "Content-Type: application/json"',
        "data = " + json.dumps(json.dumps(payload)),
    ]) + "\n"
    response = subprocess.run(
        ["docker", "exec", "-i", container, "curl", "--fail", "--silent", "--show-error",
         "--connect-timeout", "5", "--max-time", "15", "--config", "-"],
        input=configuration, capture_output=True, text=True, timeout=25,
    )
    if response.returncode:
        raise RuntimeError("Telegram API connection failed from application container")
    result = json.loads(response.stdout)
    if not result.get("ok"):
        raise RuntimeError("Telegram rejected the webhook configuration")
    return result.get("result")


def check_public_site(origin):
    for attempt in range(6):
        try:
            with urllib.request.urlopen(origin + "/api/public/site", timeout=8) as response:
                if json.load(response).get("baseUrl") == origin:
                    return
        except (OSError, ValueError):
            pass
        if attempt < 5:
            time.sleep(2)
    raise RuntimeError("Public HTTPS is not ready; webhook left unchanged")


def synchronize():
    from local_environment import load_local_environment
    load_local_environment(ENV_FILE)
    if os.environ.get("TELEGRAM_API_IP"):
        COMPOSE.extend(["-f", str(ROOT / "compose.telegram-network.yaml")])
    container = run(COMPOSE + ["ps", "-q", "cloudflared"]).strip()
    if not container:
        raise RuntimeError("Cloudflare container is not running")
    logs = subprocess.run(
        ["docker", "logs", "--tail", "3000", container],
        capture_output=True, text=True, timeout=15,
    )
    if logs.returncode:
        raise RuntimeError("Cannot read Cloudflare status")
    addresses = re.findall(r"https://[a-z0-9-]+\.trycloudflare\.com\b", logs.stdout + logs.stderr)
    if not addresses:
        raise RuntimeError("Waiting for a Quick Tunnel hostname")
    origin = addresses[-1]
    state_file = ROOT / ".cloudflare-sync-state.json"
    try:
        state = json.loads(state_file.read_text())
    except (FileNotFoundError, ValueError):
        state = {}
    old_origin = os.environ.get("PUBLIC_BASE_URL", "")
    if state.get("origin") == origin and old_origin == origin:
        return

    token = os.environ.get("TELEGRAM_BOT_TOKEN", "")
    secret = os.environ.get("TELEGRAM_WEBHOOK_SECRET", "")
    if not re.fullmatch(r"[0-9]+:[A-Za-z0-9_-]+", token):
        raise RuntimeError("Missing bot token")
    if not re.fullmatch(r"[A-Za-z0-9_-]{32,256}", secret):
        raise RuntimeError("Invalid webhook secret")

    if old_origin != origin:
        lines = ENV_FILE.read_text().splitlines()
        lines = [line for line in lines if not line.startswith("PUBLIC_BASE_URL=")]
        lines.append("PUBLIC_BASE_URL=" + origin)
        atomic_write(ENV_FILE, "\n".join(lines) + "\n")
    # Compose reads its process environment before --env-file.
    os.environ["PUBLIC_BASE_URL"] = origin
    run(COMPOSE + ["up", "-d", "--no-deps", "--wait", "--wait-timeout", "120", "wishlist"], timeout=150)
    check_public_site(origin)
    telegram(token, "setWebhook", {
        "url": origin + "/api/telegram/webhook",
        "secret_token": secret,
        "allowed_updates": ["message", "callback_query"],
        "drop_pending_updates": False,
    })
    info = telegram(token, "getWebhookInfo", {})
    if info.get("url") != origin + "/api/telegram/webhook":
        raise RuntimeError("Webhook URL verification failed")
    atomic_write(state_file, json.dumps({"origin": origin}) + "\n")
    print("Public site and Telegram webhook configured: " + origin, flush=True)


def main():
    os.umask(0o077)
    with (ROOT / ".cloudflare-sync.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return
        try:
            synchronize()
        except Exception as error:
            # Exceptions from urllib can embed the bot token in their URL.
            detail = str(error) if type(error) is RuntimeError else type(error).__name__
            print("Cloudflare synchronization failed: " + detail, file=sys.stderr)
            raise SystemExit(1) from None


if __name__ == "__main__":
    main()
