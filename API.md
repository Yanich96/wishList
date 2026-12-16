# HTTP API Wishlist

База: `/api`. Веб- и мобильная страницы используют один JSON API. Ни одна операция не принимает `actor` или владельца из клиентского JSON: principal определяется серверной сессией. Неизвестные поля в телах запросов отклоняются.

## CSRF и cookie

Начните с `GET /api/session`. Ответ содержит `csrfToken`, `csrfHeader`, `authenticated` и `user`. Сохраните cookie ответа. Для всех POST/PUT/PATCH/DELETE отправляйте полученный токен в заголовке `X-CSRF-TOKEN`. Единственное исключение — Telegram webhook с отдельным секретом. CSRF проверяется Spring Security до контроллеров.

После успешного входа и выхода снова вызовите `GET /api/session`: при входе меняется ID сессии и CSRF-токен. При запросах из браузера того же origin используйте `credentials: 'same-origin'`.

```javascript
const state = await fetch('/api/session').then(response => response.json());

await fetch('/api/guest/session', {
    method: 'POST',
    headers: {
        'Content-Type': 'application/json',
        [state.csrfHeader]: state.csrfToken,
    },
    credentials: 'same-origin',
    body: JSON.stringify({ displayName: 'Катя' }),
});
```

Cookie зарегистрированной сессии хранится через Spring Session JDBC. Отдельная гостевая `WISHLIST_GUEST` является HttpOnly, SameSite=Lax и живёт до года. При HTTPS задайте `COOKIE_SECURE=true`. Гостевой секрет не выдаётся в JSON и не включается в URL. Повторное представление другим именем при действующей cookie не создаёт новую идентичность и не сбрасывает лимит.

## Регистрация и вход

| Метод | Путь | JSON / результат |
| --- | --- | --- |
| GET | `/api/session` | CSRF, состояние входа |
| POST | `/api/auth/challenges` | `{ "login": "alice", "telegramHint": "@alice" }` → `id`, `botStartUrl`, `expiresAt`, `codeSent` |
| POST | `/api/auth/challenges/{id}/verify` | `{ "code": "123456" }` → `id`, `login`; устанавливается вход |
| POST | `/api/auth/challenges/{id}/resend` | Повтор кода через 60 секунд |
| POST | `/api/auth/logout` | Выход, аннулирование зарегистрированной сессии; гостевая cookie сохраняется |
| POST | `/api/telegram/webhook` | Настоящий Telegram update, заголовок `X-Telegram-Bot-Api-Secret-Token` |

`telegramHint` принимает `@username` и `username` без учёта регистра; также поддерживается телефон E.164. Для известного подтверждённого username код отправляется сразу (`codeSent=true`). При первом входе (`false`) нужен Start по одноразовой ссылке; переход по ней после автоматической отправки не создаёт второй код. По телефону приложение не ищет Telegram-пользователя и не считает телефон подтверждённым. Регистрация происходит только после проверки кода в исходном браузере. Занятый логин возвращает HTTP 409 `LOGIN_TAKEN`; другой логин для известного Telegram — HTTP 409 `LOGIN_MISMATCH`. Приватная команда `/start` обновляет изменённый username существующего аккаунта по числовому Telegram ID.

Секрет webhook проверяется до обработки update. Повторные Telegram update идемпотентны. Окончательные ошибки устаревших /start подтверждаются 200, чтобы Telegram не повторял их бесконечно; временный сбой отправки возвращает 503.

Перед созданием challenge логин и username проверяются как пара одного аккаунта.
Если оба новые — начинается регистрация; если оба относятся к одному аккаунту —
повторный вход. Занятый логин с новым или чужим username отклоняется до отправки
кода и создания challenge, в том числе когда у старого аккаунта username пуст.
Такую привязку восстанавливает только доверенное приватное сообщение боту
`/start`. Телефон не заменяет подтверждённый username для повторного входа.
Старые сохранённые username с `@`, пробелами по краям и разным регистром
сопоставляются так же, как нормализованные значения.

Этот же webhook принимает личные сообщения `/start`, `/help`, `/wishlists`, `/lists_N`
и `/wish_N[_P]`. Числовой Telegram ID связывается с подтверждённым аккаунтом, ответы
формируются только из его личных и совместных списков. В групповых чатах команды
игнорируются. Командные ответы сохраняются в SQL-очередь вместе с дедупликацией update;
ошибки Telegram повторяются отдельным worker и не вызывают повторную обработку команды.

Личные сообщения также обслуживают меню «Мои вишлисты» → выбор списка →
«Список желаний» / «Добавить желание». Reply-клавиатура приходит в `sendMessage`
как `reply_markup`; её кнопки отправляют обычный `message.text` в существующий
webhook. Callback-query не используется.

Пошаговое добавление принимает описание (1–160 символов), необязательную HTTPS-ссылку
и необязательную цену, затем требует «Сохранить желание». Используются те же
сервисные методы и ограничения цены, ссылки, архивности и прав, что в веб-API.
Данные диалога и стабильные UUID выбранных списков хранятся в PostgreSQL;
после 30 минут бездействия черновик недействителен. Пагинация доступна кнопками.
«Отмена» / `/cancel` отменяют черновик. Выбор «Мои вишлисты» начинает диалог заново.
Сохранение желания, сброс черновика, регистрация update и постановка ответа
в очередь выполняются в одной транзакции. Повтор update не дублирует желание.
В архивном списке разрешён только просмотр; для совладельца доступны оба действия.

Успешное новое бронирование `/api/guest/reservations/{shareToken}/{itemId}` также
сохраняет в этой очереди по уведомлению каждому владельцу. Повтор своей действующей
брони идемпотентен; отклонённое бронирование сообщений не создаёт. Имена дарителей
в уведомления и ответы команд не включаются. При временном сбое доставки HTTP-результат
сохранённой брони остаётся успешным.

## Операции зарегистрированного владельца

Если дата праздника и срок доступности заданы, `expiresOn` должен быть **строго позже**
`occasionDate`. Одинаковые даты и срок до праздника отклоняются с HTTP 400 и кодом
`EXPIRATION_BEFORE_OCCASION` при создании списка и при изменении срока. `null` означает бессрочный список.

`GET /api/public/site` возвращает `{ "baseUrl": "https://публичный-домен" }` из `PUBLIC_BASE_URL`
(либо пустую строку, если адрес не настроен). Это единственное публичное поле конфигурации.
Интерфейс использует этот адрес для ссылок, создаваемых с локальной страницы.

| Метод | Путь | JSON / результат |
| --- | --- | --- |
| POST | `/api/lists` | `{ "title": "Праздник", "occasionDate": "2030-12-31", "expiresOn": null, "zone": "Europe/Moscow" }` |
| GET | `/api/lists?page=0&size=20` | Только собственные/совместные списки, включая архив |
| GET | `/api/lists/{id}` | Метаданные своего списка |
| PATCH | `/api/lists/{id}/expiration` | `{ "expiresOn": "2030-12-31" }` или `null` для бессрочного |
| POST | `/api/lists/{id}/items` | Текст или ссылка, примеры ниже |
| GET | `/api/lists/{id}/items` | Всё содержимое своего списка, включая выбранное гостями |
| DELETE | `/api/lists/{id}/items/{item}` | Удаление свободной позиции |
| GET | `/api/lists/{id}/reservations` | Статусы броней без личности дарителей |
| POST | `/api/lists/{id}/share` | `token`, относительный API `path` одного списка |
| POST | `/api/profile/share` | `token`, относительный API `path` всех активных списков |
| POST | `/api/lists/{id}/owner-invitations` | Необязательное тело `{ "addAsFriend": true }`; по умолчанию false. Возвращает одноразовый токен |
| GET | `/api/owner-invitations/{token}` | Для зарегистрированного получателя: `listTitle`, `addAsFriend` |
| POST | `/api/owner-invitations/{token}/accept` | Принять приглашение владельца |
| POST | `/api/friends/invitations` | Токен приглашения в друзья |
| POST | `/api/friends/invitations/{token}/accept` | Взаимная дружба после принятия |
| GET | `/api/friends` | ID и логины друзей, без Telegram ID |
| PUT | `/api/lists/{id}/owners/{friend}` | Добавить друга вторым владельцем выбранного списка |

`addAsFriend=true` создаёт взаимную дружбу с отправителем только при успешном
принятии приглашения владельца, в той же транзакции. Просроченное или использованное
приглашение дружбу не создаёт. Старые приглашения сохраняют `false`.

Простое пожелание:

```json
{ "kind": "TEXT", "description": "Поездка к морю", "price": null }
```

Товар:

```json
{
    "kind": "PRODUCT",
    "description": "Зелёная кружка",
    "url": "https://www.ozon.ru/product/example/",
    "price": 1500.00
}
```

Суммы в рублях, `BigDecimal`; ноль и неизвестная цена — разные значения. Цены не загружаются с маркетплейса автоматически. Ссылки ограничены HTTPS, без userinfo. Магазин определяется по hostname.

## Публичный просмотр и гости

| Метод | Путь | Результат |
| --- | --- | --- |
| GET | `/api/public/lists/{token}` | Метаданные активного списка, без ID владельцев |
| GET | `/api/public/lists/{token}/items` | Раздельно текст и маркетплейсы; забронированного здесь нет |
| GET | `/api/public/lists/{token}/marketplaces/{marketplace}/items` | Товары одного магазина |
| GET | `/api/public/profiles/{token}?page=0&size=20` | Все активные списки пользователя и их отдельные токены |
| POST | `/api/guest/session` | `{ "displayName": "Катя" }`; гостевая cookie, в JSON только имя |
| POST | `/api/guest/reservations/{shareToken}/{itemId}` | Забронировать, максимум 3 на этот список |
| DELETE | `/api/guest/reservations/{shareToken}/{itemId}` | Отменить свою бронь |
| GET | `/api/guest/reservations/{shareToken}` | Только свои выбранные подарки |

К содержимому/магазину можно добавить `minPrice`, `maxPrice`, `includeUnpriced=true|false`:

```text
/api/public/lists/TOKEN/items?minPrice=500&maxPrice=3000&includeUnpriced=false
/api/public/lists/TOKEN/marketplaces/OZON/items?maxPrice=3000
```

Магазины: `OZON`, `WILDBERRIES`, `YANDEX_MARKET`, `ALIEXPRESS`, `OTHER`. Пустые вкладки не возвращаются.

Архив появляется в полночь следующего дня в часовом поясе списка. Владельцам остаётся чтение; публичный доступ закрывается. Несколько зарегистрированных владельцев — максимум двое. Дружба не даёт прав редактирования сама по себе.

Если анонимный даритель позднее регистрируется, гостевая cookie связывается с подтверждённым аккаунтом. При входе владельцем его собственные анонимные брони в его списках освобождаются: владелец не может бронировать себе подарок.

## Ошибки

Формат: `{ "code": "RESERVATION_LIMIT" }`. Статусы:

- 400 — некорректные поля, цена, URL, UUID или JSON;
- 401 — требуется вход либо неверный код;
- 403 — чужие данные/бронь, неверный CSRF или секрет webhook;
- 404 — неизвестный список, позиция или токен;
- 409 — четвёртая бронь, занятая позиция, третий владелец, архивное редактирование;
- 410 — истёк срок списка/кода/приглашения;
- 429 — лимит попыток или частоты;
- 503 — Telegram не настроен или недоступен.

Регистрация через API без Telegram не предусмотрена. У сервиса нет endpoint с тестовым кодом, вводом произвольного владельца или обходом авторизации.

## Диагностика и хранение

Основная база — PostgreSQL; таблицы приложения и Spring Session создаются версионной
миграцией Flyway. Сессионные атрибуты хранятся в BYTEA. H2 не входит в production JAR.

Каждый HTTP-ответ содержит `X-Request-ID`. Для непредвиденного HTTP 500 JSON имеет вид
`{"code":"INTERNAL_ERROR","requestId":"..."}`. Этот ID можно найти в журнале сервиса.
Диагностические маршруты с чтением логов наружу не открываются.
Подробнее: LOGGING.md и POSTGRES.md.
# Telegram list creation and coowners (1.2.0)

The private-chat bot adds a persistent `Новый список желаний` dialog for title,
optional occasion, optional expiration, timezone and explicit confirmation. It uses
the existing `JdbcWishlists.create` rules and automatically selects the new list
for wish creation. Drafts are stored for 30 minutes; cancellation saves nothing.

`Добавить владельца` in a selected owned list asks whether to also add the recipient
as a friend, then issues the existing single-use owner invitation as a bot link:
`https://t.me/<bot>?start=ow_<token>`. Opening does not grant ownership. A registered
recipient explicitly confirms an inline button; a new recipient can register first
and then inspect and accept. The two-owner limit and existing reservation conflicts
are checked again on acceptance. These links use the existing signed webhook,
`message` and `callback_query`; there is no new HTTP endpoint.

# Telegram registration and sharing (1.1.0)

`POST /api/lists/{id}/telegram-share` requires owner authentication and CSRF.
It returns `{"url":"https://t.me/<bot>?start=wl_<share-token>"}`. The token gives
read/reservation access to one active list; it never grants ownership or friendship.

`GET /api/public/site` additionally returns `telegramBotUrl` (empty when Telegram
is disabled). It exposes only public addresses, not bot credentials.

The signed Telegram webhook now also handles `callback_query`. Only private-chat
updates with matching numeric sender and chat IDs can register or act. `/start`
prompts a new Telegram user for a free login; `/start wl_<token>` remembers a
received list, preserving the invite during registration for 30 minutes. Telegram
usernames come from the signed update, never from a manually entered identity.

Inline callbacks reference a list or gift ID. Every action checks the recipient's
persisted subscription, the current share token, list expiry, gift availability
and ownership. Reservations use a persistent hashed guest identity per account
and the same SQL reservation/notification path as the website; the limit is three
Telegram reservations per list. Repeated delivery of an update is idempotent.
Configure Telegram `allowed_updates` to include `message` and `callback_query`.
