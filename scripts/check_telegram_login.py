"""Interactively check local Telegram login without reading bot credentials."""

import http.cookiejar
import json
import os
import re
import ssl
from urllib.error import HTTPError, URLError
from urllib.request import HTTPCookieProcessor, HTTPSHandler, Request, build_opener

from local_environment import load_local_environment


def main():
    load_local_environment()
    base_url = os.environ.get("LOCAL_BASE_URL", "https://localhost:8080").rstrip("/")
    ca = os.environ.get("LOCAL_CA_CERTIFICATE")
    context = ssl.create_default_context(cafile=ca) if ca else ssl.create_default_context()
    client = build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()), HTTPSHandler(context=context))

    def request(path, body=None, csrf=None):
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if csrf is not None:
            headers[csrf["csrfHeader"]] = csrf["csrfToken"]
        with client.open(Request(base_url + path, data=data, headers=headers), timeout=20) as response:
            return json.load(response)

    try:
        if not request("/api/health")["telegramConfigured"]:
            print("Telegram выключен. Проверьте переменные окружения и перезапустите сервис.")
            return 1

        session = request("/api/session")
        login = input("Логин для wishlist: ").strip()
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.-]{2,39}", login):
            print("Логин: 3–40 символов, первая — латинская буква; далее латиница, цифры, _, . или -.")
            print("Проверьте раскладку клавиатуры. Например: vanga")
            return 1
        telegram_hint = input("Ваш личный @username в Telegram: ").strip()
        if not re.fullmatch(r"@[A-Za-z0-9_]{3,32}", telegram_hint):
            print("Telegram username: @ и 3–32 символа из латинских букв, цифр и _.")
            return 1
        challenge = request("/api/auth/challenges", {
            "login": login,
            "telegramHint": telegram_hint,
        }, session)

        print("\nОткройте ссылку, нажмите Start / Запустить и получите код:")
        print(challenge["botStartUrl"])
        code = input("\nКод из Telegram: ").strip()
        request("/api/auth/challenges/" + challenge["id"] + "/verify", {"code": code}, session)
        verified = request("/api/session")
        if not verified["authenticated"]:
            print("Проверка не пройдена: сессия не авторизована.")
            return 1
        print("\nВход подтверждён. Пользователь: " + verified["user"]["login"])
        print("Это проверка через терминал; сессия браузера создаётся отдельно.")
        return 0
    except HTTPError as error:
        print("Ошибка API: HTTP " + str(error.code))
        try:
            code = json.load(error).get("code")
            if isinstance(code, str):
                print("Код ошибки: " + code)
        except (ValueError, AttributeError):
            pass
        return 1
    except URLError:
        print("Не удалось подключиться к сервису. Проверьте LOCAL_BASE_URL, запуск HTTPS и локальный сертификат.")
        return 1
    except (KeyboardInterrupt, EOFError):
        print("\nПроверка отменена.")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
