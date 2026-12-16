#!/usr/bin/env python3
"""Register the owner's Telegram webhook. Credentials are read only from environment."""
import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

from local_environment import load_local_environment


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env-file", help="Read settings from this file instead of .env")
    arguments = parser.parse_args()
    try:
        load_local_environment(arguments.env_file)
    except ValueError as error:
        sys.exit(str(error))
    token = os.environ.get("TELEGRAM_BOT_TOKEN", "")
    secret = os.environ.get("TELEGRAM_WEBHOOK_SECRET", "")
    base = os.environ.get("PUBLIC_BASE_URL") or (
        "https://" + os.environ["DOMAIN"] if os.environ.get("DOMAIN") else ""
    )
    base = base.rstrip("/")
    parsed = urllib.parse.urlparse(base)
    if not re.fullmatch(r"[0-9]+:[A-Za-z0-9_-]+", token):
        sys.exit("Set TELEGRAM_BOT_TOKEN in the environment.")
    if not re.fullmatch(r"[A-Za-z0-9_-]{32,256}", secret):
        sys.exit("Set TELEGRAM_WEBHOOK_SECRET: 32-256 letters, digits, underscore or hyphen.")
    if (parsed.scheme != "https" or not parsed.hostname or parsed.query or parsed.fragment
            or parsed.username or parsed.hostname in {"example.org", "wishlist.example.org", "localhost"}):
        sys.exit("PUBLIC_BASE_URL must be the public HTTPS origin of this service.")
    body = json.dumps({
        "url": base + "/api/telegram/webhook",
        "secret_token": secret,
        "allowed_updates": ["message", "callback_query"],
        "drop_pending_updates": False,
    }).encode("utf-8")
    request = urllib.request.Request(
        "https://api.telegram.org/bot" + token + "/setWebhook",
        data=body, headers={"Content-Type": "application/json"}, method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            result = json.load(response)
    except (urllib.error.URLError, TimeoutError):
        sys.exit("Webhook registration failed. Check network, bot credentials and public HTTPS configuration.")
    if not result.get("ok"):
        sys.exit("Telegram did not accept the webhook configuration.")
    print("Telegram webhook registered successfully.")


if __name__ == "__main__":
    main()
