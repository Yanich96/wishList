# Запуск на сервере

`compose.production.yaml` — самостоятельная конфигурация для одного Linux-сервера.
Не объединяйте её с локальным `compose.yaml`: в локальном файле опубликованы порты
базы и приложения. Всегда указывайте production-файл и production-окружение явно.
Имя Compose-проекта `wishlist-production` отделяет его тома от локальной разработки.

## Что подготовить

- Linux-сервер с Docker Engine, Compose v2 и Python 3 для регистрации webhook.
- Домен, направленный A-записью на сервер. Если есть AAAA-запись, IPv6 тоже должен
  вести на этот сервер и пропускать HTTPS; иначе удалите ошибочную AAAA-запись.
- Входящие TCP 80 и 443; SSH только для администрирования. Порты 8080 и 5432
  публиковать не нужно. Не запускайте одновременно другой proxy на 80/443.
- Исходники проекта целиком, включая `docker/`, `src/` и `pom.xml`.

Начальная конфигурация ограничивает приложение 1536 MiB памяти, PostgreSQL —
768 MiB, Caddy — 128 MiB. Для такого комплекта разумно выделить сервер с 4 GiB RAM,
оставив память ОС и Docker. Это стартовый бюджет, а не результат нагрузочного теста.
Сборка образа также требует дополнительной памяти: при её нехватке собирайте образ
отдельно и переносите через приватный registry. Диску нужен запас под базу, образы,
бэкапы и несколько дампов до размера Java heap; следите за свободным местом.

## 1. Приватные настройки

В корне проекта на сервере:

```sh
cp .env.production.example .env.production
chmod 600 .env.production
```

Заполните файл редактором:

- `DOMAIN`: реальный домен без схемы, порта и пути, например `wish.example.net`.
- `ACME_EMAIL`: ваша почта для ACME.
- `DATABASE_NAME`, `DATABASE_USER`: для новой установки можно оставить `wishlist`.
  Не используйте `postgres` как пользователя приложения.
- `DATABASE_ADMIN_PASSWORD`, `DATABASE_PASSWORD`, `OTP_SECRET`,
  `TELEGRAM_WEBHOOK_SECRET`: четыре отдельных случайных значения. Для каждого
  отдельно выполните `openssl rand -hex 32` и перенесите результат в файл.
- `TELEGRAM_BOT_USERNAME`: имя бота без `@`; `TELEGRAM_BOT_TOKEN`: токен BotFather.
- `APP_VERSION`: метка образа, например `2026-11-16-1`.

Не включайте в production локальные TLS-сертификаты и профиль `https`.
Публичный адрес приложения автоматически получается как `https://DOMAIN`,
cookie всегда Secure, TLS завершается на Caddy. Production-Compose требует
настройки Telegram и не включает режим входа с тестовым отправителем.
Файл `.env.production` исключён из Git и Docker build context. Секреты передаются
процессам через environment, поэтому доступ к Docker должен быть только у администраторов.
Не публикуйте вывод `docker inspect` или `docker compose config` без `--quiet`.

При переносе существующих данных сохраните прежний `OTP_SECRET` и настройки бота.
Изменение паролей в env-файле не меняет пароли ролей в уже созданной PostgreSQL.
Локальные тома автоматически не переносятся. Для H2 используйте порядок переноса
из POSTGRES.md до первого запуска приложения; для PostgreSQL — dump/restore.

## 2. Проверка и запуск

Проверка подстановки переменных без вывода секретов:

```sh
docker compose --env-file .env.production -f compose.production.yaml config --quiet
```

Проверка Caddyfile с вашими настройками без запроса сертификата:

```sh
docker compose --env-file .env.production -f compose.production.yaml run --rm --no-deps caddy caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
```

Сборка запускает Java-тесты. Первый запуск создаёт новую БД и применяет Flyway:

```sh
docker compose --env-file .env.production -f compose.production.yaml up -d --build --wait --wait-timeout 300
docker compose --env-file .env.production -f compose.production.yaml ps
```

Caddy получает и продлевает публичный сертификат, перенаправляет HTTP на HTTPS.
Проверяйте именно ваш домен, а не `https://localhost:8080`:

```sh
curl --fail https://wish.example.net/api/health
```

Замените `wish.example.net` своим доменом. Проверка публичного HTTPS нужна отдельно:
статус running у Caddy ещё не означает, что DNS/сертификат уже работают.

После доступности HTTPS зарегистрируйте webhook:

```sh
python3 scripts/register_webhook.py --env-file .env.production
```

Скрипт использует `DOMAIN` из этого файла. Переменные текущего терминала имеют
приоритет: не запускайте его из окружения со старыми локальными `PUBLIC_BASE_URL`
или токенами. Один Telegram-бот имеет один webhook: регистрация на сервере
перенаправит его с локального туннеля. Для независимого тестирования используйте
отдельного бота. Проверьте вход на сайте и бронирование с уведомлением владельцу.

## 3. Готовность и ограничения

Java healthcheck обращается к `/api/health/readiness`: SELECT 1 к базе даёт 200 UP,
ошибка подключения — 503 DOWN без деталей подключения. Caddy закрывает этот
служебный маршрут от внешних посетителей. `/api/health` остаётся проверкой работы
процесса и настройки Telegram; он не проверяет доставку сообщений.

Compose ждёт БД перед запуском Java и Java перед запуском Caddy. Docker перезапускает
завершившийся процесс по `unless-stopped`. Статус unhealthy сам по себе НЕ вызывает
перезапуск; для уведомлений о нём нужен внешний мониторинг.

Публичный proxy ограничивает тело запроса 64 KB. Приложение работает от UID 10001,
без Linux capabilities, с read-only корневой файловой системой и отдельным tmpfs.
Caddy удаляет клиентский Forwarded и сам задаёт X-Forwarded-*; приложение доверяет
этим заголовкам, поэтому его порт нельзя дополнительно публиковать напрямую.
База подключена только к внутренней сети, Java имеет исходящий доступ к Telegram.

Перед реальными данными обязательно выполните PostgreSQL-тесты из POSTGRES.md на
отдельной тестовой БД. Обычная Docker-сборка проверяет H2-контракты и не заменяет
эту проверку. Глобальные блокировки SQL пока остаются; нагрузка не подтверждена.

## 4. Логи и дампы

```sh
docker compose --env-file .env.production -f compose.production.yaml logs --tail=100 wishlist
docker compose --env-file .env.production -f compose.production.yaml logs --tail=100 caddy
```

Прикладные файлы хранятся в томе `application-logs`: до 14 дней и 500 MB архивов.
Docker stdout/stderr ротируются отдельно: 3 файла по 10 MB на сервис.
Access-лог Caddy выключен, чтобы не сохранять токены ссылок в URL; диагностические
записи Caddy остаются в Docker logs. Query/body/cookie не добавляются в Java-логи.

JVM: heap до 768 MiB внутри лимита контейнера 1536 MiB, direct memory до 128 MiB.
Остальная память нужна metaspace, потокам, JVM и нативным библиотекам.
При поддерживаемом OutOfMemoryError включены heap dump и выход процесса.
Дампы `.hprof` и аварийные отчёты `hs_err-*.log` сохраняются в томе `diagnostics`.
Имена содержат время старта: перезапуск PID 1 не перезапишет предыдущий дамп.
При SIGKILL, OOM-kill ядром или нехватке диска дамп не гарантирован.

Посмотреть файлы:

```sh
docker compose --env-file .env.production -f compose.production.yaml exec wishlist ls -lh /app/diagnostics
```

Скопировать даже из остановленного контейнера:

```sh
mkdir -p diagnostics
chmod 700 diagnostics
docker compose --env-file .env.production -f compose.production.yaml cp wishlist:/app/diagnostics/. ./diagnostics/
```

Дампы могут содержать персональные данные, коды и секреты. Храните их приватно.
Автоматического удаления дампов нет: проверяйте место и удаляйте разобранные файлы.
Отправка уведомлений/логов/дампов в Telegram или внешнее хранилище и сбор исторических
метрик в этой конфигурации пока не подключены. Они требуют следующего этапа мониторинга.

## 5. Резервная копия

Бэкап PostgreSQL перед каждым обновлением и регулярно по расписанию. Сохраняйте
вне сервера; Docker-том не является резервной копией. Пример ручного бэкапа:

```sh
mkdir -p backups
chmod 700 backups
umask 077
docker compose --env-file .env.production -f compose.production.yaml exec -T postgres sh -c 'pg_dump -U "$APP_DATABASE_USER" -d "$POSTGRES_DB" -Fc' > backups/wishlist.dump
```

Команда перезаписывает `wishlist.dump`: перед следующим бэкапом сохраняйте предыдущий
под отдельным именем. Проверяйте код завершения и восстановление в отдельной базе.
Расписание, выгрузка и контроль успешности пока не автоматизированы.

## 6. Обновление и остановка

После бэкапа загрузите новую версию исходников, измените `APP_VERSION` и выполните:

```sh
docker compose --env-file .env.production -f compose.production.yaml up -d --build --wait --wait-timeout 300
```

Обновление одного экземпляра может дать короткий перерыв. Миграции выполняются
при старте; откат образа не откатывает схему базы. Перед обновлением сохраняйте
исходники/тег образа предыдущего релиза и проверенный бэкап. Для воспроизводимых
релизов фиксируйте проверенные digest базовых образов вместо плавающих тегов.

Остановить без удаления данных:

```sh
docker compose --env-file .env.production -f compose.production.yaml down
```

Не добавляйте `-v`: он удаляет тома базы, сертификатов, логов и диагностики.
Переименование проекта/томов тоже подключит другие, пустые хранилища.

## Статус проверки

Проверено 2026-11-16: `mvn package` на Java 21 завершился успешно;
178 тестов прошли без ошибок, падений и пропусков. Новые проверки покрывают
readiness с доступной/недоступной БД и доступ к нему через HTTP без авторизации.
YAML разобран парсером с проверкой закрытых портов, внутренней сети, healthcheck,
лимитов памяти и тома диагностики; синтаксис shell/Python также проверен.
В среде Codex Docker недоступен: сборка образов, выполнение Compose, выдача
сертификата и запуск на настоящей PostgreSQL здесь не подтверждены.
Команды выше нужно выполнить на сервере до публикации сайта.

Справка: [Compose на сервере](https://docs.docker.com/compose/how-tos/production/),
[автоматический HTTPS Caddy](https://caddyserver.com/docs/automatic-https),
[параметры Java 21](https://docs.oracle.com/en/java/javase/21/docs/specs/man/java.html).
