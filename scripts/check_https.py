#!/usr/bin/env python3
"""Exercise real TLS on an isolated service; never change system certificate trust."""

import http.cookiejar
import json
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import HTTPCookieProcessor, HTTPSHandler, Request, build_opener

import setup_https


def main():
    root = Path(__file__).resolve().parent.parent
    jar = next((file for file in [root / "target/wishlist-service-1.0.0-SNAPSHOT.jar",
                                 root / "wishlist-service.jar"] if file.exists()), None)
    if jar is None:
        raise RuntimeError("Build the JAR with mvn package first.")
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin/java") if java_home else shutil.which("java")
    if not java:
        raise RuntimeError("Java 21 is required.")
    test_database = os.environ.get("TEST_DATABASE_URL", "")
    if not test_database.startswith("jdbc:postgresql:"):
        raise RuntimeError("Set TEST_DATABASE_URL to a disposable PostgreSQL database; H2 is not packaged in the application.")
    server_environment = dict(os.environ)
    server_environment.update({
        "DATABASE_URL": test_database,
        "DATABASE_USER": os.environ.get("TEST_DATABASE_USER", "wishlist_test"),
        "DATABASE_PASSWORD": os.environ.get("TEST_DATABASE_PASSWORD", ""),
    })

    with tempfile.TemporaryDirectory(prefix="wishlist-https-test-") as directory:
        working = Path(directory)
        preserved = "TELEGRAM_BOT_TOKEN=synthetic_preservation_marker\nSPRING_PROFILES_ACTIVE=local\n"
        (working / ".env").write_text(preserved, encoding="utf-8")
        setup_https.ROOT = working
        setup_https.TLS = working / ".local-tls"
        setup_https.main()
        configured = (working / ".env").read_text(encoding="utf-8")
        assert "TELEGRAM_BOT_TOKEN=synthetic_preservation_marker" in configured
        assert "SPRING_PROFILES_ACTIVE=local,https" in configured
        first_ca = (setup_https.TLS / "root-ca.pem").read_bytes()
        first_leaf = (setup_https.TLS / "localhost.pem").read_bytes()
        setup_https.main()
        assert first_ca == (setup_https.TLS / "root-ca.pem").read_bytes(), "CA changed on repeated setup"
        assert first_leaf == (setup_https.TLS / "localhost.pem").read_bytes(), "Certificate changed on repeated setup"

        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            port = reservation.getsockname()[1]
        context = ssl.create_default_context(cafile=str(setup_https.TLS / "root-ca.pem"))
        cookies = http.cookiejar.CookieJar()
        client = build_opener(HTTPSHandler(context=context), HTTPCookieProcessor(cookies))
        base = "https://localhost:" + str(port)
        with (working / "server.log").open("w") as log:
            process = subprocess.Popen([
                java, "-jar", str(jar), "--spring.profiles.active=https",
                "--server.address=127.0.0.1", "--server.port=" + str(port),
                "--wishlist.telegram.enabled=false",
                "--TLS_CERTIFICATE=" + str(setup_https.TLS / "localhost.pem"),
                "--TLS_PRIVATE_KEY=" + str(setup_https.TLS / "localhost-key.pem"),
                # A conflicting setting must not disable Secure cookies in the HTTPS profile.
                "--COOKIE_SECURE=false",
            ], cwd=working, env=server_environment, stdout=log, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 35
                while True:
                    if process.poll() is not None:
                        raise RuntimeError("Isolated HTTPS server failed to start.")
                    try:
                        with client.open(base + "/api/health", timeout=2) as response:
                            assert json.load(response)["status"] == "UP"
                        break
                    except URLError:
                        if time.monotonic() > deadline:
                            raise RuntimeError("HTTPS startup timed out.") from None
                        time.sleep(0.2)

                with client.open(base + "/", timeout=5) as response:
                    assert "Тёплые желания" in response.read().decode()
                    assert "max-age=" in response.headers["Strict-Transport-Security"]
                with client.open(base + "/api/session", timeout=5) as response:
                    session = json.load(response)
                    assert "Secure" in ";".join(response.headers.get_all("Set-Cookie", []))
                headers = {"Content-Type": "application/json", session["csrfHeader"]: session["csrfToken"]}
                request = Request(base + "/api/guest/session", method="POST", headers=headers,
                                  data=json.dumps({"displayName": "HTTPS test"}).encode())
                with client.open(request, timeout=5) as response:
                    assert json.load(response)["displayName"] == "HTTPS test"
                    assert "Secure" in ";".join(response.headers.get_all("Set-Cookie", []))
                assert all(cookie.secure for cookie in cookies)
                try:
                    client.open(Request(base + "/api/guest/session", data=b'{}',
                                        headers={"Content-Type": "application/json"}), timeout=5)
                    raise AssertionError("Write without CSRF was accepted")
                except HTTPError as error:
                    assert error.code == 403
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=5) as raw:
                        with ssl.create_default_context().wrap_socket(raw, server_hostname="localhost"):
                            raise AssertionError("Unknown CA was trusted without configuration")
                except ssl.SSLCertVerificationError:
                    pass
                with socket.create_connection(("127.0.0.1", port), timeout=5) as raw:
                    raw.sendall(b"GET /api/health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    assert b'"UP"' not in raw.recv(8192), "Plain HTTP reached the API"
            finally:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
    print("HTTPS checks passed: verified TLS, HTML, Secure cookies, CSRF, rejected untrusted CA and plain HTTP.")


if __name__ == "__main__":
    main()
