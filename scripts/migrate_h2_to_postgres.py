#!/usr/bin/env python3
"""Run the offline, read-only legacy import with secrets in environment, not arguments."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
from local_environment import load_local_environment


def main():
    root = Path(__file__).resolve().parent.parent
    load_local_environment()
    if not os.environ.get("H2_SOURCE_URL"):
        os.environ["H2_SOURCE_URL"] = "jdbc:h2:file:" + str(root / "data/wishlist-service")
    if not os.environ.get("DATABASE_URL", "").startswith("jdbc:postgresql:"):
        sys.exit("Configure the target PostgreSQL DATABASE_URL first.")
    maven = os.environ.get("MAVEN_BIN") or shutil.which("mvn")
    bundled = root.parents[1] / "work/apache-maven-3.9.11/bin/mvn"
    if not maven and bundled.is_file():
        maven = str(bundled)
    if not maven:
        sys.exit("Maven 3.9+ is required. Set MAVEN_BIN or add mvn to PATH.")
    result = subprocess.run([
        maven, "-q", "-DskipTests", "test-compile",
        "org.codehaus.mojo:exec-maven-plugin:3.5.0:java",
        "-Dexec.mainClass=ru.wishlist.tools.H2ToPostgresMigration",
        "-Dexec.classpathScope=test",
    ], cwd=root)
    raise SystemExit(result.returncode)


if __name__ == "__main__":
    main()
