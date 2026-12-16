# HTTP service verification

Telegram list creation and coowner invitations (2026-12-16, `1.2.0-SNAPSHOT`):
Java 21 `mvn package` passed **245 tests**, zero failures, errors or skipped cases.
New coverage includes website-equivalent fields, optional dates/infinite lifetime,
strict calendar parsing, expiration after occasion, timezone/midnight checks,
explicit confirmation, immediate wish creation, persistent/cancelled/expired drafts,
duplicate saves, optional friendship, explicit acceptance/rejection, registration
before accepting, stale/forged/self invitations, existing guest reservations,
lost ownership, archived lists, simultaneous acceptance with two-owner capacity,
and rollback if list creation or acceptance cannot queue its reply. A signed HTTP
webhook journey creates a list, exposes it through the website API, accepts a
coowner, and adds that coowner's wish. OTP-token namespace collisions are covered.
V4-to-V5 migration on H2 retains accounts, reservations, subscriptions and pending
registrations. The executable JAR contains version 1.2.0-SNAPSHOT and Flyway V5.
No real Telegram messages, Git commit/push, server upgrade or webhook changes
were performed. V5 has not been verified on real PostgreSQL yet.

Telegram registration and shared-list booking (2026-12-16, `1.1.0-SNAPSHOT`):
Java 21 `mvn package` passed **227 tests**, zero failures, errors or skipped cases.
The JavaScript syntax check and `git diff --check` also passed. New scenarios
cover bot registration with occupied/invalid logins, cancellation/expiry, retries,
restart persistence, verified numeric identity and recycled usernames, website
OTP login after bot registration, share links, received lists without friendship,
free-gift visibility, three-reservation limit, two owners receiving notifications,
own-list rejection, stale/forged/unsigned buttons, concurrent booking, cancellation,
transaction rollback and persisted inline-keyboard/callback delivery. A signed
webhook HTTP journey registers a recipient, signs into the website, and books a
gift that then disappears from the public web API. Adapter tests verify Telegram
button JSON, answerCallbackQuery and terminal handling of expired callbacks.
V3-to-V4 migration is exercised using H2 with existing accounts, a reserved wish
and a queued keyboard. The executable artifact is `target/wishlist-service.jar`.
No real Telegram messages were sent, no server or webhook was changed, and V4
has not been exercised on real PostgreSQL at the time of this local test run.

Telegram wish editor (2026-12-13): Java 21 `mvn package` passed **210 tests**,
zero failures, errors or skipped cases. Coverage includes the reply keyboard
sendMessage payload, menu/list selection and paging, text/product creation with
optional price/link, invalid input, explicit confirmation, cancellation, duplicate
updates and repeated saves, persisted/expired drafts, coowners, archived lists,
lost ownership, private-chat checks, persisted keyboards and transactional rollback
if the reply cannot be queued. A signed-webhook HTTP journey creates a product
and reads it through the existing owner web API; unsigned and duplicate updates
are also exercised. V2-to-V3 SQL upgrade is tested on H2 and preserves old queued
notifications. The built JAR contains the editor and Flyway V3 migration.
Tests use H2 and local HTTP stubs, with no real Telegram messages. V3 has not yet
been applied to real PostgreSQL or deployed to the production server. Changes are
in `codex/telegram-wish-editor`.


Login regression fixes (2026-11-29): Java 21 `mvn package` passed **196 tests**
with zero failures, errors or skipped cases. New regression tests first failed
on the previous code: an occupied login with a missing legacy handle created
a challenge, and three legacy handle formats rejected an existing account.
After the fix, tests cover the complete login/username pairing matrix, rejection
before challenge creation, private bot refresh, and preserved account/list IDs.
An isolated copy of the two saved local accounts also passed repeat-login and
wrong-username checks with a fake sender; no Telegram messages were sent.
JavaScript syntax and `git diff --check` passed. Local HTTPS preview was restarted
using the same copied H2 database; production deployment was not changed.

Login and optional owner friendship changes (2026-11-28): Java 21 `mvn package`
passed **186 tests**, zero failures, errors or skipped cases. New coverage includes
username normalization, immediate repeat-login delivery, optional bot-link
idempotence, login conflicts, browser binding, delivery failures, per-account
rate limits, trusted username refresh, both invitation friendship choices and
expiry without side effects. V1 → V2 data backfill was exercised on H2 using the
production SQL scripts, including duplicate/unconfirmed handles and old invitations.
This run did not execute the new migration on a real PostgreSQL instance.
`node --check` and `git diff --check` passed. Changes were not deployed to the VM.

Production Compose preparation (2026-11-16): Java 21 `mvn package` passed
178 tests with zero failures, errors or skipped cases. Readiness tests cover
successful SQL access and sanitized HTTP 503 on connection failure; the HTTP suite
checks unauthenticated readiness access. Production YAML and shell/Python syntax
checks passed. Docker images, Caddy runtime/ACME and real PostgreSQL execution
remain unverified because Docker is unavailable here. See PRODUCTION.md.

Date: 2026-11-07. Java 21.0.10, Maven 3.9.11. Version: 1.0.0-SNAPSHOT.

**176 fast tests passed, zero failures, errors or skipped cases. PostgreSQL/Docker integration is not yet verified in this environment.**

| Suite | Cases | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: |
| ApplicationJourneyTest | 1 | 0 | 0 | 0 |
| ReservationContractTest | 19 | 0 | 0 | 0 |
| SharingPriceAndFriendsContractTest | 19 | 0 | 0 | 0 |
| TelegramAuthContractTest | 35 | 0 | 0 | 0 |
| WishlistContentsContractTest | 36 | 0 | 0 | 0 |
| WishlistLifecycleContractTest | 30 | 0 | 0 | 0 |
| SqlPersistenceTest | 4 | 0 | 0 | 0 |
| HttpApiTest | 11 | 0 | 0 | 0 |
| ServerRestartTest | 1 | 0 | 0 | 0 |
| TelegramSenderTest | 2 | 0 | 0 | 0 |
| TelegramWishlistTest | 12 | 0 | 0 | 0 |
| TelegramDeliveryWorkerTest | 1 | 0 | 0 | 0 |
| RequestLoggingTest | 4 | 0 | 0 | 0 |
| H2MigrationTest | 1 | 0 | 0 | 0 |

The original 135 contracts now run against JDBC/H2, not the former in-memory implementation.

Additional tests cover real HTTP requests, Spring Security CSRF filtering, authenticated principals, webhook protection, guest cookies, price filtering, friends, ownership, persistent OTP failure counters and concurrent writes from two service instances.

ServerRestartTest shuts down Spring Boot and restarts it with the same file database. Owner authentication, the wishlist, guest reservation management, hidden public items and subsequent cancellation all survive the restart.

TelegramSenderTest verifies outbound HTTP payloads and rejection of Telegram ok:false against an isolated local HTTP server. Live Telegram was not contacted; deployment requires the user-owned bot and a public HTTPS webhook.

The executable Spring Boot JAR was built by mvn clean package and launched separately on Java 21. Smoke checks passed: health, SQL initialization, session creation, CSRF rejection and TELEGRAM_NOT_CONFIGURED when no bot credentials are set. The deliverable JAR excludes test classes and reference in-memory implementations.

Production storage is now PostgreSQL with JDBC-backed Spring Session; earlier H2 verification below is historical. Docker files are provided; Docker itself is unavailable in the development environment and was not run.

The new responsive interface is served from `/`, with public same-origin JS and CSS. An HTTP integration test verifies HTML delivery, public assets and CSP while the owner API stays protected. Browser QA used a separate in-memory H2 instance and a test-only message sender outside the application sources. Verified: login with session persistence, list creation, text and marketplace items, guest share link, reservation hiding, own reservations, cancellation, price filtering, and a 390px viewport without horizontal overflow. Real Telegram credentials and the user's database were not used for browser QA. Node syntax checking passed for the browser script.

HTTPS verification (2026-11-04): `mvn package` passed all 151 tests. `scripts/check_https.py` additionally starts an isolated JAR with the `https` profile and a temporary CA. It verifies the real TLS certificate and hostname, HTTPS HTML/health/session endpoints, Secure owner and guest cookies, CSRF protection, rejection of an untrusted CA and rejection of plain HTTP on the TLS port. It also checks repeatable certificate setup and preservation of unrelated environment settings. No system certificate trust was modified by the check. Local macOS browser trust requires the owner's one-time administrator command in HTTPS.md. Docker TLS was not tested.

Wishlist corrections (2026-11-04): 157 tests passed. New contracts reject expiration before or on the occasion, accept the following day and unlimited lifetime, and keep the saved date unchanged after rejected updates. Real HTTP tests verify the same rule and public origin configuration without credentials. The integrated journey now archives on the day after its occasion. Browser QA in an isolated in-memory database verified invalid/same-day dates, next-day creation, the editing calendar minimum, clicking blank card padding, and public HTTPS invitation URLs generated from a local page.

Telegram wishlist features (2026-11-07): twelve isolated SQL tests cover notifications for both owners, idempotent booking, rejected booking, persisted retries, owner-only command access, private chat enforcement, cancellation status, pagination, message length, command deduplication, rate limiting, archives, transactional rollback and concurrent dispatchers. HTTP tests exercise authenticated webhook command routing and the text transport; the full restart test additionally delivers a notification persisted before restart. TelegramDeliveryWorkerTest verifies automatic scheduled delivery using a recording transport. All Telegram sending in these tests uses local mocks/recorders; live messages were not sent. At-least-once delivery can duplicate a message if the process fails after Telegram accepts it but before SQL acknowledgement.

PostgreSQL/logging change (2026-11-07): `mvn clean package` passed 176 fast tests.
The production JAR contains PostgreSQL JDBC and Flyway migrations; the H2 driver,
legacy H2 schema and contract-test factory are absent. PostgreSQL initialization
uses versioned Flyway migrations; Spring Session storage uses BYTEA. Docker Compose
YAML was parsed and its health dependency verified; Docker itself is unavailable.

Four logging tests verify route-template logging, redaction of request secrets,
safe error stacks, diagnostic IDs and preservation of HTTP 404. The actual rolling
log file was created and contains HTTP diagnostics. Tests with synthetic `.env`
settings verify that the PostgreSQL setup helper preserves Telegram/TLS and old H2
credentials, hides values, uses private permissions and preserves settings on repeat.
The migration unit test copies binary sessions and relational data between isolated
H2 databases, preserves source data and refuses a nonempty target. This is NOT a
substitute for the H2-to-PostgreSQL integration test.

A real PostgreSQL 17.11 test binary was downloaded only under `work/`. Both normal
and mmap-configured initdb failed because this macOS execution sandbox denies
System V shared memory (`shmget: Operation not permitted`). No production database
was contacted or migrated. `postgres-tests` is ready to rerun the service contracts,
full HTTP suite and H2 import on a disposable PostgreSQL database when Docker is
available (instructions in POSTGRES.md). Those PostgreSQL tests were compiled but
not executed. The original local `.env` database settings and H2 data remain untouched.

Compose also initializes a separate application role without SUPERUSER/CREATEDB/CREATEROLE, using psql environment variables rather than password arguments. The initialization script and container execution remain unverified until Docker is available.
