#!/usr/bin/env python3
"""Run the PostgreSQL test profile against a separately configured disposable database."""
import os
from pathlib import Path
import shutil
import subprocess
import sys


def main():
    root = Path(__file__).resolve().parent.parent
    if not os.environ.get("TEST_DATABASE_URL", "").startswith("jdbc:postgresql:"):
        sys.exit("Set TEST_DATABASE_URL, TEST_DATABASE_USER and TEST_DATABASE_PASSWORD for a disposable PostgreSQL database.")
    maven = os.environ.get("MAVEN_BIN") or shutil.which("mvn")
    if not maven:
        sys.exit("Maven 3.9+ is required. Set MAVEN_BIN or add mvn to PATH.")
    result = subprocess.run([maven, "-B", "-Ppostgres-tests", "test"], cwd=root)
    raise SystemExit(result.returncode)


if __name__ == "__main__":
    main()
