#!/usr/bin/env python3
"""Start the existing executable JAR with private local environment settings."""
import os
from pathlib import Path
import shutil
import sys

from local_environment import load_local_environment


def main():
    root = Path(__file__).resolve().parent.parent
    try:
        load_local_environment()
    except ValueError as error:
        sys.exit(str(error))
    candidates = [
        root / "target" / "wishlist-service-1.0.0-SNAPSHOT.jar",
        root / "wishlist-service.jar",
    ]
    jar = next((path for path in candidates if path.is_file()), None)
    if jar is None:
        sys.exit("Executable JAR not found. Build with mvn package or use the full service archive.")
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin" / "java") if java_home else shutil.which("java")
    if not java or not Path(java).is_file():
        sys.exit("Java not found. Install Java 21 or set JAVA_HOME.")
    print("Starting Wishlist with local configuration. Secret values are hidden.", flush=True)
    # Keep the caller's working directory so a relative data/ path is not silently moved.
    os.execv(java, [java, "-jar", str(jar), *sys.argv[1:]])


if __name__ == "__main__":
    main()
