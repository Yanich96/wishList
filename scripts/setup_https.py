#!/usr/bin/env python3
"""Prepare localhost TLS and enable the HTTPS profile, preserving other settings.

Does not install a system trust anchor. That final step requires the Mac owner's
administrator password and is described in HTTPS.md.
"""

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile


ROOT = Path(__file__).resolve().parent.parent
TLS = ROOT / ".local-tls"


def openssl(*arguments):
    result = subprocess.run(
        ["openssl", *map(str, arguments)],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        text=True,
    )
    if result.returncode:
        raise RuntimeError("OpenSSL could not prepare the local certificate. Existing settings were preserved.")


def configure_environment():
    path = ROOT / ".env"
    original = path.read_text(encoding="utf-8") if path.exists() else ""
    profiles = []
    for line in original.splitlines():
        match = re.match(r"\s*(?:export\s+)?SPRING_PROFILES_ACTIVE\s*=(.*)$", line)
        if match:
            value = match.group(1).strip().strip("\"'")
            profiles = [part.strip() for part in value.split(",") if part.strip()]
    if "https" not in profiles:
        profiles.append("https")
    changes = {
        "SPRING_PROFILES_ACTIVE": ",".join(profiles),
        "TLS_CERTIFICATE": str(TLS / "localhost.pem"),
        "TLS_PRIVATE_KEY": str(TLS / "localhost-key.pem"),
        "COOKIE_SECURE": "true",
        "LOCAL_BASE_URL": "https://localhost:8080",
        "LOCAL_CA_CERTIFICATE": str(TLS / "root-ca.pem"),
    }
    lines = []
    for line in original.splitlines():
        match = re.match(r"\s*(?:export\s+)?([A-Z][A-Z0-9_]*)\s*=", line)
        if not match or match.group(1) not in changes:
            lines.append(line)
    lines.extend(key + "=" + value for key, value in changes.items())
    # Atomic replacement; no secrets are printed or put in process arguments.
    handle, temporary = tempfile.mkstemp(prefix=".env-https-", dir=ROOT)
    try:
        with os.fdopen(handle, "w", encoding="utf-8") as output:
            output.write("\n".join(lines) + "\n")
        os.chmod(temporary, 0o600)
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def main():
    if not shutil.which("openssl"):
        sys.exit("OpenSSL is required. It is included with macOS.")
    os.umask(0o077)
    TLS.mkdir(mode=0o700, exist_ok=True)
    ca = TLS / "root-ca.pem"
    ca_key = TLS / "root-ca-key.pem"
    certificate = TLS / "localhost.pem"
    private_key = TLS / "localhost-key.pem"
    if ca.exists() != ca_key.exists():
        sys.exit("Incomplete local CA. Restore its missing file before continuing; no files were replaced.")

    with tempfile.TemporaryDirectory(prefix="certificate-", dir=TLS) as directory:
        working = Path(directory)
        config = working / "openssl.cnf"
        config.write_text("""[req]
distinguished_name=subject
prompt=no
[subject]
CN=Wishlist Local Development CA
[ca]
basicConstraints=critical,CA:TRUE,pathlen:0
keyUsage=critical,keyCertSign,cRLSign
subjectKeyIdentifier=hash
[server]
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:localhost,IP:127.0.0.1,IP:::1
subjectKeyIdentifier=hash
authorityKeyIdentifier=keyid,issuer
""", encoding="utf-8")
        if not ca.exists():
            openssl("genrsa", "-out", working / "ca-key.pem", "3072")
            openssl("req", "-new", "-x509", "-sha256", "-days", "3650",
                    "-key", working / "ca-key.pem", "-out", working / "ca.pem",
                    "-config", config, "-extensions", "ca")
            os.replace(working / "ca-key.pem", ca_key)
            os.replace(working / "ca.pem", ca)
        # A matching, unexpired leaf certificate can be reused on repeated runs.
        reusable = certificate.exists() and private_key.exists()
        if reusable:
            result = subprocess.run(["openssl", "x509", "-checkend", "86400", "-noout", "-in", str(certificate)],
                                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            reusable = result.returncode == 0
        if not reusable:
            openssl("genrsa", "-out", working / "server-rsa.pem", "2048")
            openssl("pkcs8", "-topk8", "-nocrypt", "-in", working / "server-rsa.pem",
                    "-out", working / "server-key.pem")
            openssl("req", "-new", "-sha256", "-key", working / "server-key.pem",
                    "-subj", "/CN=localhost", "-out", working / "server.csr")
            openssl("x509", "-req", "-sha256", "-days", "365", "-in", working / "server.csr",
                    "-CA", ca, "-CAkey", ca_key, "-set_serial", "0x" + os.urandom(16).hex(),
                    "-extfile", config, "-extensions", "server", "-out", working / "server.pem")
            os.replace(working / "server-key.pem", private_key)
            os.replace(working / "server.pem", certificate)
    configure_environment()
    print("Local HTTPS prepared. Private keys and existing environment secrets were not printed.")
    print("Next: trust .local-tls/root-ca.pem as described in HTTPS.md, then restart IntelliJ's run configuration.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError) as error:
        sys.exit(str(error))
