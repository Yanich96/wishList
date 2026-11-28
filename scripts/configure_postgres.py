#!/usr/bin/env python3
"""Prepare private settings for a new local Docker PostgreSQL, preserving bot/TLS settings."""
import os
from pathlib import Path
import re
import secrets
import shlex
import tempfile

from local_environment import load_local_environment


def main():
    load_local_environment()
    root = Path(__file__).resolve().parent.parent
    path = root / ".env"
    original = path.read_text(encoding="utf-8") if path.exists() else ""
    existing_url = os.environ.get("DATABASE_URL", "")
    if existing_url.startswith("jdbc:postgresql:") and existing_url != "jdbc:postgresql://127.0.0.1:5432/wishlist":
        raise SystemExit("An existing PostgreSQL target is configured. Keep its settings; this helper is only for a new local Docker database.")
    password = (os.environ.get("DATABASE_PASSWORD") if existing_url.startswith("jdbc:postgresql:") else None) or secrets.token_urlsafe(32)
    changes = {
        "DATABASE_URL": "jdbc:postgresql://127.0.0.1:5432/wishlist",
        "DATABASE_USER": "wishlist",
        "DATABASE_PASSWORD": password,
        "DATABASE_ADMIN_PASSWORD": os.environ.get("DATABASE_ADMIN_PASSWORD") or secrets.token_urlsafe(32),
        "DATABASE_NAME": "wishlist",
    }
    if not existing_url.startswith("jdbc:postgresql:") and (root / "data/wishlist-service.mv.db").exists():
        changes["H2_SOURCE_USER"] = os.environ.get("H2_SOURCE_USER", os.environ.get("DATABASE_USER", "sa"))
        changes["H2_SOURCE_PASSWORD"] = os.environ.get("H2_SOURCE_PASSWORD", os.environ.get("DATABASE_PASSWORD", ""))
    lines = [line for line in original.splitlines()
             if not any(re.match(r"\s*(?:export\s+)?" + key + r"\s*=", line) for key in changes)]
    lines.extend(key + "=" + shlex.quote(value) for key, value in changes.items())
    handle, temporary = tempfile.mkstemp(prefix=".env-postgres-", dir=root)
    try:
        with os.fdopen(handle, "w", encoding="utf-8") as output:
            output.write("\n".join(lines) + "\n")
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary): os.unlink(temporary)
    print("Local PostgreSQL settings saved privately. Existing bot and TLS settings were preserved.")
    print("Next: docker compose up -d postgres. See POSTGRES.md before starting the application.")


if __name__ == "__main__":
    main()
