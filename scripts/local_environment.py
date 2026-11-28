"""Read local settings as data; never execute the contents of an .env file."""
import os
from pathlib import Path
import re
import shlex


def load_local_environment(path=None):
    path = Path(path) if path is not None else Path(__file__).resolve().parent.parent / ".env"
    if not path.is_file():
        return
    parsed = {}
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[7:]
        key, separator, value = line.partition("=")
        key = key.strip()
        if not separator or not re.fullmatch(r"[A-Z][A-Z0-9_]*", key):
            raise ValueError(f"Invalid setting name in .env at line {number}")
        try:
            parts = shlex.split(value, comments=False, posix=True)
        except ValueError:
            raise ValueError(f"Invalid quoting in .env at line {number}") from None
        if len(parts) > 1:
            raise ValueError(f"Quote values containing spaces in .env at line {number}")
        parsed[key] = parts[0] if parts else ""
    for key, value in parsed.items():
        # Explicitly supplied process environment takes precedence over local defaults.
        os.environ.setdefault(key, value)
