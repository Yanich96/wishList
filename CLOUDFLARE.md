# Временный публичный адрес на ВМ

Cloudflare Quick Tunnel выдаёт случайный HTTPS-адрес `*.trycloudflare.com`
без покупки домена и без аккаунта Cloudflare. Приложение, база, Caddy и туннель
работают на ВМ, ноутбук для их работы не требуется. Quick Tunnels предназначены
для демонстрации/тестирования, без гарантии доступности. Имя может измениться
после перезапуска процесса туннеля. Старые отправленные ссылки тогда перестанут
работать; автоматическая синхронизация не сохраняет прежнее доменное имя.

## Конфигурация

Используйте вместе `compose.production.yaml` и `compose.cloudflare.yaml`.
`compose.preview.yaml` одновременно подключать нельзя: он отключает Secure cookie.
Нужен Docker Compose 2.24.4+ с поддержкой `!reset`.

- PostgreSQL остаётся во внутренней сети, приложение — на loopback порту 8080.
- У Caddy удалены публикации портов 80/443. Внутренний listener `:8081`
  принимает запросы от cloudflared, очищает Forwarded-заголовки и передаёт HTTPS-схему.
- Cloudflared устанавливает исходящий HTTP/2-туннель к Cloudflare.
- Сессии и гостевые cookie имеют флаг Secure. Публичные ссылки берутся из
  `PUBLIC_BASE_URL` в приватном `.env.production`.
- Скрипт `scripts/sync_cloudflare.py` получает адрес из логов туннеля, обновляет
  `PUBLIC_BASE_URL`, пересоздаёт только Java-контейнер, ждёт публичного HTTPS,
  затем регистрирует Telegram webhook. Данные БД сохраняются.
- Один бот имеет один webhook: после переключения сообщения приходят на ВМ.

Если выбранный DNS адрес `api.telegram.org` недоступен с ВМ, можно дополнительно
подключить `compose.telegram-network.yaml` и задать `TELEGRAM_API_IP` в приватном
env-файле. Указывайте только проверенный доступный адрес официального API:
TLS продолжает проверять сертификат имени `api.telegram.org`. Это привязка к IP,
её нужно пересмотреть при изменении сети Telegram. На текущей ВМ 2026-11-23
адрес из DNS `149.154.166.110` не отвечал, а `149.154.167.220` прошёл проверку HTTPS.
При наличии этой переменной синхронизатор автоматически подключает третий файл.
В ручные команды Compose на такой ВМ добавляйте
`-f compose.telegram-network.yaml`. Вызовы API при регистрации webhook выполняются
через curl внутри Java-контейнера с теми же сетевыми настройками; токен передаётся
через stdin и не попадает в аргументы команд.

## Запуск

Нужна заполненная приватная `.env.production` из PRODUCTION.md. Пока нет своего
домена, оставьте в ней технические заглушки `DOMAIN=wishlist.example.invalid`
и `ACME_EMAIL=pending@example.invalid`: в этом режиме Caddy не запрашивает сертификат
для них. Публичный адрес устанавливается отдельно в `PUBLIC_BASE_URL` скриптом.

```sh
sudo docker compose --env-file .env.production -f compose.production.yaml -f compose.cloudflare.yaml config --quiet
sudo docker compose --env-file .env.production -f compose.production.yaml -f compose.cloudflare.yaml up -d
sudo python3 scripts/sync_cloudflare.py
```

Первая синхронизация может потребовать повторного запуска, пока Cloudflare выдаёт
адрес и распространяется DNS. Скрипт не создаёт аккаунты и не отправляет тестовые
сообщения пользователям; он настраивает webhook бота.

## Автоматическое обновление адреса

На Linux-хосте установите systemd unit-файлы из `docker/systemd/`, заменив
`@PROJECT_DIR@` в service-файле абсолютным путём к проекту на сервере.
Выполняется от root: нужен доступ к Docker и приватному env-файлу.

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now wishlist-cloudflare-sync.timer
sudo systemctl start wishlist-cloudflare-sync.service
```

Таймер проверяет адрес раз в минуту и после загрузки ВМ. Изменение адреса требует
короткого перезапуска Java-контейнера. При ошибке синхронизация повторяется позже.
Файл `.cloudflare-sync-state.json` содержит последний успешно настроенный адрес.
Блокировка не допускает одновременных запусков. Файлы состояния и секреты не входят
в Git/build context. Не выводите целиком env-файл или Docker inspect в общий чат.

Посмотреть текущий адрес и состояние:

```sh
cat .cloudflare-sync-state.json
sudo systemctl status wishlist-cloudflare-sync.timer --no-pager
sudo journalctl -u wishlist-cloudflare-sync.service -n 20 --no-pager
```

Повторный запуск туннеля может выдать новый адрес:

```sh
sudo docker compose --env-file .env.production -f compose.production.yaml -f compose.cloudflare.yaml restart cloudflared
```

Перед переходом на собственный домен остановите и отключите этот таймер,
остановите cloudflared и настройте DOMAIN/ACME_EMAIL по PRODUCTION.md.
Запускайте production Compose без cloudflare override, затем зарегистрируйте
webhook для нового домена. Удалите либо обновите временный PUBLIC_BASE_URL.

Документация: [Cloudflare Quick Tunnels](https://developers.cloudflare.com/tunnel/get-started/quick-tunnels/).
