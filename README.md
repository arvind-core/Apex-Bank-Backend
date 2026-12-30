# Apex Bank — Backend

Backend application for **Apex Bank**, a simulated banking platform modeling customer accounts, intra-account transfers, UPI, beneficiaries, money requests, scheduled payments, debit and credit cards, loans and EMIs, branch operations, manager review queues, double-entry accounting, and bank-wide administration.

> **Simulation Notice:** This system is a learning and engineering portfolio project. It does not connect to real banking infrastructure, card networks, or real money.

## Technology Stack

- **Language & Runtime:** Java 25
- **Framework:** Spring Boot 4.x
- **Architecture:** Feature-first modular monolith (`com.apexbank`)
- **Primary Database:** PostgreSQL (Neon PostgreSQL)
- **Persistence:** Hybrid Spring Data JPA (transactional writes, state transitions, concurrency locking) + Spring JDBC (dynamic multi-filter reads, cross-table read models, statement streaming)
- **Schema Migrations:** Flyway
- **Mapping & Boilerplate:** MapStruct + Lombok
- **Supporting Services:** Upstash Redis (cache, rate limiting, active OTP/token accelerator), Cloudflare R2 (profile photos and temporary statement files)
- **Email Infrastructure:** Spring Boot Mail, Jakarta Mail, Mailpit (local development and integration testing), authenticated SMTP with mandatory STARTTLS (production)
- **Target Cloud Runtime:** AWS Lambda (via AWS Lambda Web Adapter), Amazon API Gateway HTTP API, Amazon EventBridge Scheduler, Amazon SNS, Amazon SQS, AWS CloudWatch

## Local Development Prerequisites

- **JDK:** Java 25 (`25.0.4` or compatible)
- **Containers:** Docker and Docker Compose (required for local PostgreSQL, Redis, Mailpit and Testcontainers integration tests)
- **Build Tool:** Use the committed Maven Wrapper (`./mvnw`)

## Verify application liveness locally

On a running local backend, run `curl -fsS http://localhost:8080/actuator/health/liveness`
or use **Actuator Liveness (Root Context)** in the Postman infrastructure
folder. A healthy instance returns HTTP 200 with `{"status":"UP"}`.
See the [liveness route and frontend startup contract](docs/api.md#21-application-liveness).

## Repository Structure

This repository is the root of the Spring Boot Maven project:

```text
Apex-Bank-Backend/
├── .github/
├── .mvn/
├── docs/
├── src/
│   ├── main/
│   └── test/
├── .gitignore
├── compose.yaml
├── mvnw
├── mvnw.cmd
├── pom.xml
└── README.md
```

## Local notifications

Use Java 25 and the direct `local` profile with
`SERVER_ADDRESS=127.0.0.1` and `SERVER_FORWARD_HEADERS_STRATEGY=none`.
The routes and workers also support the `test` profile and are disabled
whenever `prod` is active. The following flags default to `false`.

| Environment variable | Set to `true` to |
|---|---|
| `NOTIFICATION_HTTP_ENABLED` | Enable the five inbox routes with `JWT_ENABLED=true`. |
| `NOTIFICATION_RECONCILIATION_ENABLED` | Create notices and eligible deliveries from committed outcomes. |
| `NOTIFICATION_DELIVERY_ENABLED` | Run local email delivery through unauthenticated loopback SMTP. |
| `NOTIFICATION_TELEGRAM_DELIVERY_ENABLED` | Run optional Telegram delivery with the general delivery flag and an active bot. |
| `NOTIFICATION_CLEANUP_ENABLED` | Run bounded notification and Telegram challenge cleanup at the Admin-configured interval. |
| `TELEGRAM_LINK_HTTP_ENABLED` | Enable the three customer linkage routes with `CUSTOMER_PROFILE_HTTP_ENABLED=true`, `JWT_ENABLED=true` and `OTP_CRYPTO_ENABLED=true`. |
| `TELEGRAM_BOT_LIVE_ENABLED` | Allow live requests to a dedicated development bot. Set `TELEGRAM_BOT_USERNAME` without `@` and supply `TELEGRAM_BOT_TOKEN` privately. |

### Isolated Mailpit and Telegram smoke test

Use a new disposable PostgreSQL database and Redis instance. On a machine
with free loopback ports, the following containers use isolated state and
leave the standard Compose data volume alone. Run each command once in
Terminal. Mailpit's browser UI is at `http://127.0.0.1:18025`.

```zsh
docker run -d --rm --name apex-m41-pg -e POSTGRES_DB=apex_m41 -e POSTGRES_USER=apex_m41 \
  -e POSTGRES_PASSWORD=apex_m41_local -p 127.0.0.1:15432:5432 postgres:17-alpine
docker run -d --rm --name apex-m41-redis -p 127.0.0.1:16379:6379 redis:7.4-alpine
docker run -d --rm --name apex-m41-mailpit -p 127.0.0.1:11025:1025 \
  -p 127.0.0.1:18025:8025 axllent/mailpit:v1.33.1
docker exec apex-m41-pg pg_isready -U apex_m41 -d apex_m41
docker exec apex-m41-redis redis-cli ping
curl -fsS http://127.0.0.1:18025/readyz
```

Start from a fresh shell without production configuration and use the
executable JAR from the verified build. Set `SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:15432/apex_m41`,
`SPRING_DATASOURCE_USERNAME=apex_m41`, `SPRING_DATASOURCE_PASSWORD=apex_m41_local`,
`SPRING_DATA_REDIS_HOST=127.0.0.1`, `SPRING_DATA_REDIS_PORT=16379`,
`SPRING_MAIL_HOST=127.0.0.1`, `SPRING_MAIL_PORT=11025`,
`APEXBANK_EMAIL_FROM=no-reply@apexbank.example`, and `UPI_BANK_SUFFIX=apexbank-local`.
Keep local Redis SSL and SMTP authentication/TLS disabled. Use separate disposable
`OTP_HMAC_KEY`, `OTP_RATE_LIMIT_HMAC_KEY`, `JWT_ACCESS_SIGNING_KEY`,
`JWT_REFRESH_SIGNING_KEY` and `LOGIN_RATE_LIMIT_HMAC_KEY`. Configure all
rate-limit and registration settings from [Local registration activation](#local-registration-activation)
and [Customer login APIs](#customer-login-apis). Use a new private YAML file
outside the checkout for those overrides. Set `SPRING_CONFIG_LOCATION` to
`classpath:/application.yml,file:` followed by that file's absolute path.
Set `APEXBANK_LOG_DIRECTORY` to a private directory outside the checkout.
Start on `http://127.0.0.1:8080` with
`SPRING_PROFILES_ACTIVE=local SERVER_ADDRESS=127.0.0.1 SERVER_FORWARD_HEADERS_STRATEGY=none java -jar target/apex-bank-backend-0.0.1-SNAPSHOT.jar`.
Flyway applies migrations through V88 on the first startup. Initialize the
disposable database using the SQL in [Local bank policy initialization](#local-bank-policy-initialization)
with `docker exec -i apex-m41-pg psql -U apex_m41 -d apex_m41 -v ON_ERROR_STOP=1`
as the SQL command.

Restart with the same database settings and local secrets. Set
`OTP_CRYPTO_ENABLED`, `OTP_HTTP_ENABLED`, `LOGIN_ENABLED`, `LOGIN_HTTP_ENABLED`,
`JWT_ENABLED` and `CUSTOMER_PROFILE_HTTP_ENABLED` to `true`. For the
Telegram smoke test enable the linkage, live bot, notification HTTP,
reconciliation, general delivery and Telegram delivery flags above. Keep
`NOTIFICATION_AWS_PUBLISHER_ENABLED=false`, `NOTIFICATION_AWS_CONSUMER_ENABLED=false`
and `AWS_SCHEDULER_ENABLED=false`. Leave the AWS ARNs unset. Use a dedicated new bot with no webhook or
other polling client and supply its token only to the local backend process.

Use these routes under `/api/v1` or the matching Postman requests.

1. Register a synthetic customer using `POST /auth/register` (202).
   Submit the Mailpit code to `POST /auth/challenges/{challengeId}/verify`
   (200). Complete using `POST /auth/verify-registration` with the verified
   challenge ID and an `Idempotency-Key` (201).
2. Use `POST /auth/login` (202) and the Mailpit login code at
   `POST /auth/verify-second-factor` (200). Use the returned customer
   access token in the bearer header for subsequent routes.
3. With consent, send `{"nonCriticalTelegramEnabled":true}` to
   `PATCH /customers/me/preferences` (200). Start with
   `POST /customers/me/telegram-link` and an empty body (202).
   Verify the new Mailpit code at `POST /auth/challenges/{challengeId}/verify`
   (200, purpose `TELEGRAM_LINK`). Resubmit the link request with
   `{"verificationChallengeId":"<verified challenge UUID>"}` (201).
4. Open the returned `botLink` privately and press **Start**. Send an
   empty `POST /customers/me/telegram-link/verify` (200 when linked,
   otherwise 202 while pending). The successful link is the event that
   creates a generic Telegram confirmation, a security email in Mailpit,
   and a `TELEGRAM_LINKED` item in `GET /notifications`. The separate
   OTP emails precede these notifications. The other inbox routes are
   `GET /notifications/{notificationId}`, `POST /notifications/{notificationId}/read`,
   `POST /notifications/read-all`, and `GET /notifications/unread-count`.
5. To unlink, start `POST /customers/me/telegram-link/unlink` with an
   empty body (202). Verify the new Mailpit code (200, purpose
   `TELEGRAM_UNLINK`) and resubmit the verified UUID to the same unlink
   route (204). `GET /customers/me` reports `telegram.linked=false`.

For an SMTP-only check, leave all Telegram flags off and update a synthetic
customer's nickname using the **Update Customer Nickname** Postman request
to produce a `PROFILE_CHANGED` notice. Keep tokens, codes and bot links out
of exported Postman data and shared test evidence.

Run the focused tests with Java 25 and Docker. The provider adapters use
synthetic transports and isolated containers.

```zsh
./mvnw -B -Dtest=CustomerTelegramHttpIntegrationTest,TelegramPollingIntegrationTest,TelegramHttpBotTest,NotificationQueueTest,NotificationDeliveryIntegrationTest,NotificationInboxIntegrationTest,NotificationHttpActivationTest,DeploymentArtifactsTest package
```

The Admin configuration category `notifications` exposes retention and
cleanup settings through the existing policy controls. See the
[API](docs/api.md#144-notification-api-overview) and
[event matrix and deployment contract](docs/architecture.md#13-notification-architecture).

## Account Branch Transfer Requests

With the account and organization HTTP features enabled in the local profile,
a customer can submit and track one request per active account through
`/api/v1/branch-transfer-requests`. Use the customer and Manager branch-transfer
requests in the Postman collection with two distinct assigned Managers. The
source Manager reviews first. The destination Manager's approval schedules
the account for the next 02:00 Asia/Kolkata window. The customer can cancel
while either approval is pending.

The local worker runs due moves during 02:00–04:00 Asia/Kolkata, with
04:00 excluded. If it misses a window, it saves the next opening and an
audit event. The customer request shows the scheduled time or final outcome.
Run the local PostgreSQL integration tests to exercise the window without
waiting for wall-clock time.

```bash
./mvnw -B -Dtest=BranchTransferHttpIntegrationTest,RelocateAccountIntegrationTest test
```

The scheduled-jobs ZIP recognizes
`{"type":"BRANCH_TRANSFER_EXECUTION","plannedSlot":"2028-01-01T20:30:00Z"}`.
`plannedSlot` is the UTC instant of a 02:00 Asia/Kolkata opening. Production
schedule creation, permissions and external notification adapters require
separate deployment setup.

## Branch decommissioning

With direct local organization HTTP enabled, use an eligible Admin bearer
token and send `POST /api/v1/admin/branches/{branchId}/decommission`.
Send a fresh `Idempotency-Key` and a JSON body with a distinct active
`destinationBranchId` and a reason of up to 500 characters. Resolve any
pending source funding and open individual transfers involving the source
first. The destination needs an eligible current Manager.

The response is `202 Accepted`. Poll its `Location` with an eligible Admin
token to see the current schedule, outcome and settlement references. The
local worker polls PostgreSQL and executes at 02:00–04:00 Asia/Kolkata.
A missed slot is audited and deferred. A terminal blocked or failed operation
releases the reservations. After correcting the precondition, submit a new
request with a new key.

Run the focused tests with local Docker:

```sh
./mvnw -B -Dtest=BranchDecommissionHttpIntegrationTest,BranchSettlementIntegrationTest,ScheduledJobsHandlerTest,LoanServicingHttpIntegrationTest,CreditCardHttpIntegrationTest test
```

The scheduled jobs ZIP includes the existing `ScheduledJobsHandler`, which
accepts this payload for manual invocation in a separately authorized staging
environment. Set `plannedSlot` to the stored UTC opening.

```json
{"type":"BRANCH_DECOMMISSION_EXECUTION","plannedSlot":"2028-01-01T20:30:00Z"}
```

Cloud scheduling, manual invocation and staging verification remain pending.
In staging, use synthetic branches and verify a missed slot, a duplicate
delivery, rollback under contention and post-closure Manager access. Durable
audit records retain the operation and settlement references. External
notification delivery remains unintegrated.

## Verify critical write isolation locally

Run the focused tests with local Docker and synthetic fixtures. They exercise
both closure and transfer lock orders, scheduled credit after closure,
relocation versus posting, and settlement versus destination opening, funding
approval and individual relocation.

```sh
./mvnw -B -Dtest=AccountTransferIntegrationTest,BranchTransferHttpIntegrationTest,BranchSettlementIntegrationTest test
```

The tests check committed reads during contention, the existing business
errors, and reconciliation after a retry. The loan servicing integration
tests cover collection that waits on an account lock past its scheduled
cutoff.

## Email Infrastructure

The backend provides a reusable, provider-independent `EmailSender`
contract under `com.apexbank.shared.email`.

The SMTP implementation uses Spring Boot's managed `JavaMailSender`
and supports synchronous plain-text email submission.

### Local development

Start the local supporting services:

```bash
docker compose up -d
docker compose ps
```

Mailpit is available at:

| Service | Address |
|---|---|
| SMTP | `127.0.0.1:1025` |
| Web interface | `http://localhost:8025` |

Both ports are bound to the local loopback interface.

Verify Mailpit readiness:

```bash
curl -fsS http://127.0.0.1:8025/readyz
```

If a local configuration file does not already exist, create it
from the committed example:

```bash
cp -n src/main/resources/application-local.yml.example \
    src/main/resources/application-local.yml
```

Activate the `local` Spring profile when running the application:

```bash
SPRING_PROFILES_ACTIVE=local ./mvnw spring-boot:run
```

The Maven run goal loads the local profile from the source resources on disk.
The packaged JAR and scheduled-jobs ZIP contain production resources. For a
direct Java or IDE launch that needs your private local settings, set
`SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:./src/main/resources/`
from the repository root and activate `local`.

The local sender address is `no-reply@apexbank.example`.

SMTP authentication and TLS are disabled in the local and test
configurations.

Mailpit captures simulated emails without delivering them to
real recipients. Captured messages are temporary and are not
stored in a persistent Docker volume.

### Production configuration

The `prod` profile requires the following runtime configuration:

| Environment variable | Purpose | Required |
|---|---|---|
| `SMTP_HOST` | SMTP provider hostname | Yes |
| `SMTP_PORT` | SMTP provider port | No, defaults to 587 |
| `SMTP_USERNAME` | SMTP authentication username | Yes |
| `SMTP_PASSWORD` | SMTP authentication password | Yes |
| `SMTP_FROM` | Authorized sender email address | Yes |

Production SMTP requires:

- Authenticated SMTP submission.
- Mandatory STARTTLS.
- Certificate hostname verification.
- The JVM's standard certificate trust mechanism.
- Positive SMTP socket timeouts.
- Disabled SMTP debug and authentication debug logging.

Custom SMTP socket factories and certificate trust overrides
are prohibited.

Missing required configuration or detected unsafe production
settings prevent application startup.

SMTP credentials must be supplied through the runtime environment
or deployment secret-management mechanism.

Never commit production SMTP credentials to source control.

The production SMTP provider is not yet selected. No real-world
production email delivery has been verified.

### Timeouts and failure isolation

The following socket timeouts are configured:

| Timeout | Duration |
|---|---|
| Connection timeout | 3000 milliseconds |
| Read timeout | 3000 milliseconds |
| Write timeout | 3000 milliseconds |

These are individual socket timeouts, not a guaranteed
end-to-end email submission deadline.

SMTP connectivity is not tested during application startup.

Email connectivity is excluded from aggregate application health.

An unavailable SMTP provider must not prevent application startup,
PostgreSQL operations or First Admin provisioning.

Valid SMTP configuration is still required, even when the
provider is temporarily unavailable.

### Delivery contract

The `EmailSender` interface exposes the following operation:

```java
void send(String recipient, String subject, String body);
```

The adapter accepts exactly one recipient email address, a subject
and a plain-text message body.

Recipient and sender addresses are validated for syntax.
Address validation does not establish mailbox existence or
ownership.

Recipient lists, display names and email address groups are
not supported.

Control characters in recipient and subject inputs are rejected
to prevent header injection.

Multiline plain-text message bodies are supported.

The delivery contract provides the following outcomes:

| Outcome | Behavior |
|---|---|
| Valid submission accepted by SMTP provider | Returns normally |
| Invalid message inputs | Throws `IllegalArgumentException` |
| SMTP submission failure | Throws `EmailDeliveryException` |

Successful submission indicates SMTP provider acceptance,
not guaranteed delivery to the recipient's inbox.

A submission failure does not necessarily establish that the
provider never accepted the message.

The adapter does not automatically retry failed submissions.

### Security and architecture

The email infrastructure is registered through explicit Spring
bean configuration.

Feature application services consume the provider-independent
`EmailSender` interface rather than depending directly on the
SMTP implementation.

The concrete SMTP adapter remains package-private.

Domain classes and HTTP controllers must not access the email
infrastructure directly.

Feature modules must not bypass the shared email adapter by
directly depending on Spring Mail, Jakarta Mail or Angus Mail.

The adapter does not log:

- Recipient addresses.
- Email subjects.
- Message bodies.
- OTPs or verification codes.
- SMTP credentials.
- Raw SMTP provider exception details.

Provider failures are translated into a sanitized
`EmailDeliveryException` without retaining the original
provider exception as its cause.

SMTP debug and authentication debug logging must remain disabled.

Email submission must not occur inside an open database
transaction.

### Testing

Run the email infrastructure tests:

```bash
./mvnw '-Dtest=com.apexbank.shared.email.*Test' test
```

Integration tests use isolated Mailpit Testcontainers with
dynamically assigned ports.

They do not depend on the local Docker Compose Mailpit instance.
Emails submitted by integration tests do not appear in the
local Mailpit inbox.

The tests cover:

- Spring-managed mail sender and adapter registration.
- Configured sender validation.
- Plain-text message construction.
- Recipient, subject and body validation.
- Header injection prevention.
- SMTP submission and authentication failure handling.
- Sensitive-data protection.
- Production configuration and TLS requirements.
- Rejection of unsafe production configuration overrides.
- Mailpit Docker Compose configuration.
- Actual SMTP submission and received message verification.
- Unavailable SMTP provider handling.
- SMTP read timeout behavior.
- Rejection of SMTP servers without STARTTLS support.
- Rejection of untrusted TLS certificates.

Architecture tests enforce email infrastructure dependency
boundaries.

Application process tests verify that normal startup, application
health and First Admin provisioning remain functional when
Redis and SMTP providers are unavailable.

Connection and write timeout settings are verified through
configuration tests. SMTP read timeout behavior is verified
through an actual unresponsive TCP server.

Certificate hostname verification is configuration-tested.
A separate runtime hostname-mismatch scenario has not been
tested.

### Scope

This infrastructure does not implement:

- OTP generation or verification.
- Account recovery.
- Notification workflows.
- HTML email templates.
- Email attachments.
- Automatic retries.
- Asynchronous email processing.
- Message queues.
- Email delivery persistence.

These responsibilities belong to future application increments.

## Secure First Admin Bootstrap

The first administrator must be provisioned through an explicitly
invoked, non-web CLI operation.

Normal application startup, including AWS Lambda startup, never
automatically provisions an administrator.

### Prerequisites

- Java 25 and a successfully built executable JAR.
- Access to the intended PostgreSQL database.
- Valid production Redis and SMTP configuration. Provider connectivity is not required for First Admin provisioning.
- An authorized operator in a trusted execution environment.
- No existing ADMIN account, regardless of its status.
- A strong, unique administrator password.

### Build

```bash
./mvnw clean verify
```

### Required runtime configuration

| Environment variable | Purpose |
|---|---|
| `APEXBANK_BOOTSTRAP_LOGIN_ID` | Administrator login ID |
| `APEXBANK_BOOTSTRAP_PASSWORD` | Administrator password |
| `APEXBANK_BOOTSTRAP_FULL_NAME` | Administrator full name |
| `APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER` | Unique employee number |
| `APEXBANK_BOOTSTRAP_EMAIL` | Unique employee email address |

The ADMIN role is assigned internally and cannot be supplied by
the operator.

The `prod` profile also requires the following supporting-service
configuration:

| Environment variable | Purpose | Required |
|---|---|---|
| `DB_URL` | PostgreSQL JDBC URL | Yes |
| `DB_USERNAME` | PostgreSQL username | Yes |
| `DB_PASSWORD` | PostgreSQL password | Yes |
| `REDIS_HOST` | Redis hostname | Yes |
| `REDIS_PORT` | Redis port | No, defaults to 6379 |
| `REDIS_USERNAME` | Redis username | No, defaults to `default` |
| `REDIS_PASSWORD` | Redis password | Yes |
| `SMTP_HOST` | SMTP provider hostname | Yes |
| `SMTP_PORT` | SMTP provider port | No, defaults to 587 |
| `SMTP_USERNAME` | SMTP authentication username | Yes |
| `SMTP_PASSWORD` | SMTP authentication password | Yes |
| `SMTP_FROM` | Authorized sender email address | Yes |

### Secure invocation on Linux

Run the following commands from the repository root in a trusted
Bash session.

```bash
(
    set +x
    export SPRING_PROFILES_ACTIVE=prod

    IFS= read -r -p "Database JDBC URL: " DB_URL || exit 2
    IFS= read -r -p "Database username: " DB_USERNAME || exit 2
    IFS= read -rs -p "Database password: " DB_PASSWORD || exit 2
    printf '\n'

    export DB_URL DB_USERNAME DB_PASSWORD

    IFS= read -r -p "Redis host: " REDIS_HOST || exit 2
    IFS= read -rs -p "Redis password: " REDIS_PASSWORD || exit 2
    printf '\n'

    export REDIS_HOST REDIS_PASSWORD

    IFS= read -r -p "SMTP host: " SMTP_HOST || exit 2
    IFS= read -r -p "SMTP username: " SMTP_USERNAME || exit 2
    IFS= read -rs -p "SMTP password: " SMTP_PASSWORD || exit 2
    printf '\n'
    IFS= read -r -p "SMTP sender address: " SMTP_FROM || exit 2

    export SMTP_HOST SMTP_USERNAME SMTP_PASSWORD SMTP_FROM

    IFS= read -r -p "Admin login ID: " APEXBANK_BOOTSTRAP_LOGIN_ID || exit 2
    IFS= read -r -p "Admin full name: " APEXBANK_BOOTSTRAP_FULL_NAME || exit 2
    IFS= read -r -p "Employee number: " APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER || exit 2
    IFS= read -r -p "Employee email: " APEXBANK_BOOTSTRAP_EMAIL || exit 2
    IFS= read -rs -p "Admin password: " APEXBANK_BOOTSTRAP_PASSWORD || exit 2
    printf '\n'

    export APEXBANK_BOOTSTRAP_LOGIN_ID
    export APEXBANK_BOOTSTRAP_PASSWORD
    export APEXBANK_BOOTSTRAP_FULL_NAME
    export APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER
    export APEXBANK_BOOTSTRAP_EMAIL

    java -jar target/apex-bank-backend-0.0.1-SNAPSHOT.jar \
        --bootstrap-first-admin
)
```

Non-default Redis usernames, Redis ports and SMTP ports can be
supplied through their corresponding environment variables.

Inspect the exit code immediately afterward:

```bash
echo $?
```

The subshell limits the lifetime of exported credentials.
The password prompts disable terminal echo and prevent entered
passwords from being recorded as shell commands.

Do not embed credentials in JDBC URLs.

### Exit codes

| Exit code | Meaning |
|---|---|
| 0 | First administrator successfully provisioned |
| 1 | Bootstrap rejected or operational failure |
| 2 | Invalid invocation or bootstrap input |

The bootstrap flag must be the sole application argument.

### Transactional guarantees

A successful bootstrap creates:

- One ACTIVE UserAccount with the ADMIN role.
- One associated ACTIVE Employee.
- One FIRST_ADMIN_BOOTSTRAPPED system audit event.

All three records are created within a single PostgreSQL transaction.

Passwords are hashed using Argon2id with:

- Memory: 19456 KiB
- Iterations: 2
- Parallelism: 1
- Salt length: 16 bytes
- Hash length: 32 bytes

Concurrent bootstrap attempts are serialized using a PostgreSQL
transaction-level advisory lock.

The reserved lock key is `0x4150455841444D31`, representing
the ASCII identifier `APEXADM1`.

Every First Admin bootstrap attempt must acquire this lock before
checking administrator existence.

Any existing ADMIN account prevents further bootstrap attempts,
including LOCKED and INACTIVE accounts.

Persistence or audit failures roll back the provisioning
transaction and release the advisory lock.

### Security and credential cleanup

- Never supply passwords as command-line arguments.
- Never commit bootstrap credentials to source control.
- Never store bootstrap credentials in application configuration files.
- Never configure bootstrap as an automatic startup operation.
- Never enable shell tracing during bootstrap.
- Do not enable verbose configuration or JDBC parameter logging.
- Do not enable SMTP debug or authentication debug logging.
- Use verified TLS connections for remote databases.
- Do not override `logServerErrorDetail` to `true` in the JDBC URL.

Bootstrap mode disables detailed JDBC server errors, Hibernate SQL
output, and JDBC bind/extract logging.

PostgreSQL server logs and database-provider diagnostics are separate
from application logs. Before operational bootstrap, ensure that
database diagnostics do not expose sensitive row values or parameters.

Relevant PostgreSQL settings include:

- `log_error_verbosity = terse`
- `log_parameter_max_length = 0`
- `log_parameter_max_length_on_error = 0`
- `log_statement = none`

Verify the effective database logging policy with the database
administrator or managed database provider.

Environment variables are not a secret vault. Privileged processes
may be able to inspect them while the application is running.

Do not retain bootstrap environment variables in persistent shell
configuration, deployment configuration, or AWS Lambda configuration.

The invocation above uses a subshell, so credentials entered there
are discarded when that subshell exits. Remove any independently
exported or externally stored temporary credentials as well.

### Limitations

The advisory lock coordinates cooperating bootstrap operations.
It does not prevent arbitrary database writes that bypass the
application's provisioning protocol.

Bootstrap validates password presence but does not enforce a
finalized password-strength policy.

First Admin bootstrap is not an administrator recovery mechanism.
If an administrator already exists, bootstrap must remain disabled.

No HTTP endpoint is provided for First Admin provisioning.

## Application logging and observability

Start with the normal `local` profile to enable human-readable console and
`logs/apex-bank.log`. Files append across process restarts and roll only by size,
not date. Five gzip archives are kept; the default 10 MB threshold is a rollover
trigger, not a strict file-size cap. Override with environment variables:

```bash
export APEXBANK_LOG_DIRECTORY=logs
export APEXBANK_LOG_MAX_FILE_SIZE=10MB
```

`prod` uses structured Logstash JSON on stdout and no local rolling files. The
Lambda runtime must collect stdout in CloudWatch; configure 30-day log retention
as the initial operational recommendation and verify UTC JVM timestamps during
deployment. `test` and the default profile use only console logging. Test takes
precedence over prod, which takes precedence over local. The first-admin CLI
retains its existing text status messages and exit codes.

Use `event`, `operation`, `outcome`, `traceId`, `durationMs`, `httpStatus`, and
`errorCode` where applicable. HTTP logs use framework route templates rather than
raw URLs. Sensitive values are excluded from application events; avoid passing
secrets as trace IDs. Diagnostic SQLState/approved constraint names remain
available, but raw database error details, JDBC URL logging, SQL/bind/extract
logging, and mail debug logging are excluded by the configured safeguards.
Review third-party log output whenever adding integrations. Audit history is
separate and remains transactional.

Run the complete regression and observability tests with:

```bash
./mvnw clean verify
```

The isolated logging tests use temporary directories and subprocesses and do not
write into the developer's normal `logs/` directory. No cloud deployment or
CloudWatch provisioning is performed by this application change.

## Central Ledger

The Admin injection endpoint is disabled by default. Direct `local` and `test`
profiles can enable it with `JWT_ENABLED=true`, `CENTRAL_LEDGER_HTTP_ENABLED=true`,
valid JWT key configuration and `server.forward-headers-strategy=none`.
Configure `apexbank.finance.central-ledger.injection-retention` explicitly. The
committed local configuration example uses `PT24H` and accepts a local override
through `CENTRAL_LEDGER_INJECTION_RETENTION`.

`POST /api/v1/admin/ledger/central/injections` requires a current Admin bearer,
a positive INR amount, a reason and an `Idempotency-Key`. A retained matching
key replays the original transaction reference and resulting balance. Reuse
after expiry and cleanup can create a new injection. The Postman Admin group
contains the request and keeps its bearer variable blank.

For a local Postman verification, bootstrap the First Admin and complete
**Start Employee Login** and **Verify Employee Login OTP** in the
**Employee Authentication** folder. The completion request stores the genuine
Admin bearer in the local `adminAccessToken` variable. Follow this sequence in
the Admin group while the token is current.

1. Send **Get Central Ledger Position** and record the balance.
2. Clear `pinnedIdempotencyKey` and send **Inject Simulated Central Ledger Funds**.
3. Read the position again and check that it increased by the injected amount.
4. Send **Get Central Ledger Movements** and record the total and new reference.
5. Copy `centralLedgerLastInjectionKey` to `pinnedIdempotencyKey` and repeat the
   identical injection before the retention window expires.
6. Check that the original response is returned and the position and history
   total are unchanged. Clear the pinned key before sending a new injection.

## Funded Branch Creation

`POST /api/v1/admin/branches` assigns an eligible Manager and transfers the
configured initial Branch Funds from Central Ledger in one transaction.
Customer deposits start at zero. Central Ledger movement history exposes
branch allocations as `BRANCH_INITIAL_FUNDING`.

The route is disabled by default. For a direct local or test run, configure JWT,
set `ORGANIZATION_HTTP_ENABLED=true`, set
`ORGANIZATION_BRANCH_CREATION_RETENTION` to an explicit positive duration, and
use `server.forward-headers-strategy=none`. Configure
`initialBranchFunding` through [Admin bank configuration](#admin-bank-configuration)
with the exact positive INR allocation for new branches and ensure Central
Ledger can cover it.

In Postman, use **Create Branch (With Manager & Initial Funding)** after the
Manager accepts their invitation. Use the Admin bearer obtained through
employee login and the Manager's employee UUID in `managerId`. Keep the same
body and set `pinnedIdempotencyKey` to the original key to verify the replay.
See [the API contract](docs/api.md#1303-create-branch).

## Manager Replacement and Deactivation

The organization HTTP activation also enables Admin Manager replacement and
deactivation scheduling. Assigning a new Manager preserves branch assignment
history. If the outgoing Manager loses their final active branch, the same
transaction applies the configured grace period. Configure
`managerDeactivationGraceDays` from 15 to 90 days.
Repeated scheduling returns the original deadline.

The internal due processor checks the stored schedule UUID, deadline and
active assignments before deactivating a Manager. To reconcile due work
automatically in a local servlet, set `MANAGER_DEACTIVATION_LOCAL_ENABLED=true`
alongside `ORGANIZATION_HTTP_ENABLED=true`, `JWT_ENABLED=true` and
`server.forward-headers-strategy=none`. The default is false. The timer
starts after 60 seconds and runs with a 60-second fixed delay. It processes
up to 25 candidates per pass and rotates past failed rows until it wraps.
Missed work is read from PostgreSQL on restart. Active `test` or `prod`,
including mixed profiles, or a non-web context prevent registration.
Unset the flag or set it false and restart to disable future ticks.
A committed transition remains in effect and normal access checks still
use the stored deadline. Production scheduling remains Phase 16. Use the Admin group in Postman with local test
credentials. See the [replacement contract](docs/api.md#1306-assign-or-replace-manager),
[deactivation contract](docs/api.md#1315-manager-deactivation), and
[Manager re-enrollment](#manager-re-enrollment).

## Organization Reads and Branch Details

The organization HTTP activation also enables the Admin branch and Manager
read APIs, Admin branch profile PATCH, and Manager assigned-branch selection.
Admin views support paginated search, current Manager lookup, and assignment
history. PATCH accepts a name, a location address, or both, and audits material
changes. Manager branch selection returns the active branches assigned to the
authenticated Manager.

Use the Admin and Manager groups in Postman with the role-specific bearers
saved by employee login. See
the [Admin Branch API](docs/api.md#130-admin-branch-apis),
[Admin Manager API](docs/api.md#131-admin-manager--employee-apis), and
[Manager assigned branches API](docs/api.md#1091-list-assigned-branches).

The organization integration tests run against PostgreSQL Testcontainers and
reconcile Central Ledger, System Capital, and Branch Funds against ledger
entries. They also verify that the database rejects an unfunded active branch
whether the branch is inserted as active or transitions to active.

## Manager Branch Customers and Activity

Use `JWT_ENABLED=true`, `ORGANIZATION_HTTP_ENABLED=true`, and
`server.forward-headers-strategy=none` under the direct `local` or `test`
profile. Use an eligible Manager bearer and an active branch ID returned by
`GET /api/v1/manager/branches`. In the Manager Portal Postman folder, try the
relative paths below the selected `/api/v1/manager/branches/{branchId}`.

| Example | Result |
| --- | --- |
| `GET /customers?q=Example&pageSize=10` | Current local customers by literal name prefix |
| `GET /customers/{customerId}` | Minimal profile, masked local accounts, and branch-owned pending review references |
| `GET /customers/{customerId}/accounts` | Masked current accounts in this branch |
| `GET /customer-activity?activityType=ACCOUNT_TRANSFER&pageSize=10` | Posted local deposit-account effects, newest first |

Use synthetic customer and account IDs. With an assigned branch and a customer
from another branch, both customer drill-downs return a scoped `404`. Activity
remains with the posting branch after a move. See the
[customer lookup](docs/api.md#110-manager-customer-search-and-details-apis) and
[activity](docs/api.md#120-manager-branch-customer-activity-apis) contracts.

## Manager Work Queue and Dashboard

Use the same direct organization activation and an assigned branch ID. With
synthetic requests, use these paths below `/api/v1/manager/branches/{branchId}`.
Enable `CUSTOMER_ACCOUNT_HTTP_ENABLED=true` to follow account, loan and card
review links in the direct local profile.

| Example | Result |
| --- | --- |
| `GET /work-queue?type=BRANCH_TRANSFER&pageSize=10` | Filtered oldest-first page with full branch counts |
| `GET /financial-position` | Separate Branch Funds and Customer Deposit Position in INR |
| `GET /dashboard` | Up to three pending decisions and five recent financial movements with links to both lists |

The Manager Portal Postman requests check paging, separate positions and
preview limits. An unassigned branch returns `403`. See the
[Manager queue and dashboard contract](docs/api.md#121-manager-work-queue-api).

## Customer Account Metadata

Enable JWT and set `CUSTOMER_ACCOUNT_HTTP_ENABLED=true` for a direct local or
test connection with forwarded headers disabled. Sign in as a customer, then use
**List Available Account Types** and **List Active Branches for Account Opening**
in Postman. Type availability depends on the customer's current accounts and the
Savings and Current amounts in `openingFundingPolicy`. For local testing,
set explicit positive `savings` and `current` amounts and create a funded
branch through the Admin API. See the [account metadata contract](docs/api.md#34-account-metadata-apis).

## Funded Customer Account Opening

On the same direct local or test profile, set
`CUSTOMER_ACCOUNT_OPENING_RETENTION` to an explicit positive duration, such as
`PT1H` for a local session. Sign in as a registered customer and use **Create
Customer Account** in Postman with a configured account type and the ID of an
eligible funded branch. The first funded opening activates the existing default
phone UPI. A replay with the same pinned idempotency key and request returns the
original result. See the [account opening contract](docs/api.md#37-create-account).

## Customer Account Reads

With the same direct local or test activation, use **List Customer Accounts**
and **Get Account Details** with the customer bearer. The list supports
`status`, `accountType`, `page` and `pageSize`. Details uses the
`accountId` saved by Postman's create request, or an owned UUID from the list.
Both return live balances, the current branch, and the current default-phone
UPI indicator. Suspended, cooling and closed accounts remain readable.
See the [customer account read contracts](docs/api.md#35-customer-account-list).

### Verify funded accounts locally

1. Start the local PostgreSQL, Redis and Mailpit services. Enable the direct
   local authentication, Central Ledger, Organization and Account HTTP switches
   described above and set the retention variables for the workflows under test.
2. [Bootstrap the First Admin](#secure-first-admin-bootstrap). Sign in through
   **Start Employee Login** and **Verify Employee Login OTP** using Mailpit.
   Set positive test amounts for `initialBranchFunding` and `openingFundingPolicy`
   and inject simulated funds covering the branch allocation and both openings.
3. [Provision and onboard a Manager](#verify-manager-onboarding-and-branch-scope-locally).
   Have the Manager accept the invitation and sign in. Use the Admin bearer
   to create the funded branch with that Manager's employee UUID.
4. Register and sign in as a customer through Mailpit. Use **List Available
   Account Types** and **List Active Branches for Account Opening**, then open
   Savings and Current with distinct idempotency keys. Check both account
   details and confirm the first account remains primary for the default phone UPI.
5. Compare the Central Ledger balance and the branch details with their values
   before the openings. The decrease in Central Ledger and the increase in
   customer deposits each equal the sum of the two opening amounts. Branch Funds
   retain their original balance. Filter **Get Central Ledger Movements** by
   `ACCOUNT_INITIAL_FUNDING` and replay an opening with its original pinned key.
   The replay returns the original account result and leaves the movement count
   unchanged. Sign in as a second customer and request each original account UUID
   to verify the ownership response is `404 ACCOUNT_NOT_FOUND`.

## Account Lifecycle and Default Phone UPI

Use the direct local activation above. Customer lifecycle verification also
uses `OTP_CRYPTO_ENABLED=true`; Manager actions use
`ORGANIZATION_HTTP_ENABLED=true` and the bearer for the Manager currently
assigned to the account’s branch. Set `accountClosurePolicy` in the local Admin
configuration, for example with `{"requestValidityHours":72,"coolingDays":90}`
as its complete value.

1. After genuine customer sign-in, set Postman’s `accountId` to the Savings
   account and `secondaryAccountId` to the Current account. In **Accounts,
   Closure & Branch Transfer**, start lifecycle verification with
   `lifecycleOperation=SUSPEND`. Enter the Mailpit code in `lifecycleOtpCode`
   and verify it. Submit **Suspend Customer Account** with the same idempotency
   key and duration. The account stays visible in the account list and details.
2. Run **Change Default Phone UPI Destination** in **UPI Management & PIN**.
   Details now show Current as primary. Clear `lifecycleIdempotencyKey` for
   the new action, set `lifecycleOperation=REACTIVATE` and repeat verification
   before submitting **Reactivate Customer Account**. Savings becomes active
   and the selected destination stays Current.
3. An eligible Manager can use **Suspend Account as Branch Manager** and
   **Reactivate Account as Branch Manager** in **Manager Portal**. Review a
   pending closure request from the assigned branch queue using the same
   Manager bearer.
4. For closure, use an owned, active zero-balance account in your local test
   data. Set `closureAccountId` and run **Create Account Closure Request**.
   To approve, use **Decide Branch Account Closure Request** with the saved
   `closureRequestId`. Approval starts cooling. A customer can reactivate an
   account in cooling through the same verified lifecycle operation before the
   deadline. The automated workflow below supplies a zero-balance fixture and
   exercises both early reactivation and final closure, followed by a funded
   opening of the same account type.

```bash
./mvnw -Dtest=LoginHttpLifecycleIntegrationTest test
```

The local worker polls stored PostgreSQL deadlines for suspension expiry
and final closure. It also polls closure request cleanup when scheduled
request cleanup is off. Tests can invoke the same
processor directly. The local inbox uses committed lifecycle outcomes.
Production EventBridge delivery is separate. Closure requires an active,
zero-balance account with no open branch transfer, configured card
automatic-payment link or active loan EMI mandate. Manager approval
rechecks these conditions and removes outgoing scheduled payments in the
same transaction.

## Core Transfers and Beneficiaries

Use the same direct local Account and OTP activation and a genuine customer
bearer. Set `maxBeneficiaries` to 5 and `transferPolicy` to the
following value for local fixtures. Amounts are INR and daily limits use
midnight in Asia/Kolkata.

```json
{
  "minimum": 0.01,
  "maximum": 100.00,
  "dailyMaximum": 200.00,
  "dailyCount": null,
  "otpThreshold": 2.00,
  "accountIfsc": {"maximum": null, "fee": 0.00},
  "ownAccount": {"maximum": null, "fee": 0.00},
  "upi": {"maximum": null, "fee": 0.00}
}
```

1. Open funded accounts and use the destination account details to populate
   `recipientAccountNumber` and `recipientIfsc` in Postman. The simulated
   IFSC comes from the destination’s current branch. Run **Verify Account +
   IFSC Recipient**, then submit a transfer using the source `accountId`.
2. For a `202` result, enter the Mailpit code in `transferOtpCode`, verify it,
   and repeat the same transfer with its existing key. Clear
   `transferIdempotencyKey` for a new transfer. **Execute Own-Account Transfer**
   uses the customer’s `secondaryAccountId`. The unified and account-scoped
   history requests show finalized activity and the caller’s account effects.
3. In **Beneficiaries**, verify the recipient, submit the Mailpit code with
   **Verify Beneficiary OTP**, and create the beneficiary. It is visible
   immediately and can be selected for transfers or renamed after 30 minutes.
   Sending directly using an account number and IFSC follows the normal
   transfer rules. Deletion removes the saved relationship.

The Mailpit-backed integration test above covers same-branch, cross-branch
and own-account transfers, exact OTP binding, cooling and reconciliation.
Local transfer notifications are reconciled from committed transactions.

Both customer transaction-history lists use `INCOMING` or `OUTGOING`
and return counted pages. All three normal history responses expose
`accountId`, `direction` and `amount` on owned effects. Account statements
carry the balance snapshots. To select a card, use its purchase-history
route. [History filters and pagination](docs/api.md#56-customer-transaction-history)

For disposable scheduled UPI testing, enable direct local Account and OTP
HTTP and set `apexbank.account.scheduled-payment-local-enabled=true`.
The default-off servlet poll checks due and missed instructions every
30 seconds. It does not require registering an AWS schedule. Production
execution and recovery use the separate non-web entry points described in
[scheduled job architecture](docs/architecture.md#12-scheduled-job-architecture).

## Custom UPI Management

Use the same local Account HTTP activation. In Postman, select an owned,
active `accountId` and run **Create Custom UPI ID** with `customUpiPrefix`.
The backend appends the configured suffix. The response saves `customUpiId`
for **Set Custom Primary UPI** and **Delete Custom UPI ID**. Clear
`customUpiIdempotencyKey` before starting a new creation request.

**List Customer UPI IDs** includes the default phone identity and the
customer’s custom addresses. Each account can have up to three custom
addresses by default and can select one as custom primary. The default phone
mapping remains independent. Final account closure releases its custom
addresses. When an outgoing schedule still refers to a custom address,
deletion returns `409 SCHEDULED_PAYMENT_DELETION_CONFIRMATION_REQUIRED`.
After customer confirmation, retry with `confirmScheduledPaymentDeletion=true`.
Mobile-change confirmation uses the separate
`SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED` code.

## UPI PIN Management

Enable the local Account and OTP HTTP stack described above. Provide
`UPI_PIN_PEPPER` as a separate Base64-encoded random 32-byte secret through
the environment. The default block activates after five wrong PINs and
lasts 900 seconds. Local overrides use `UPI_PIN_MAX_ATTEMPTS` and
`UPI_PIN_BLOCK_SECONDS`.

In **UPI Management & PIN**, enter a six-digit string in `upiNewPin`. For a
change, also enter the current PIN in `upiCurrentPin`. Run the appropriate
setup, change, or reset request, enter the Mailpit code in `upiPinOtpCode`,
and run **Verify UPI PIN OTP**. Repeat the same operation with the stored
challenge UUID to complete it. A new operation starts with a blank
`upiPinChallengeId`.

## UPI and Phone Payments

The **Transfers & Transactions** Postman group supports recipient
verification by address or phone. Set `recipientUpiAddress` to an active
custom or default UPI address, or set `recipientPhoneNumber` to the
recipient’s bank-registered 10-digit number. Verify the recipient, then
submit with the owned `accountId`, `transferAmount`, and current
`upiPaymentPin`. Both routes use the configured UPI fee and daily limits.

For a `202` response, run **Verify Transfer OTP** with the Mailpit code and
repeat the same request with its saved idempotency key and challenge UUID.
Clear `transferIdempotencyKey` to begin a new payment. Filter transaction
history with `transferMethod=UPI` to see both types of payment.

The genuine-login test exercises account, own-account, UPI and phone
payments, beneficiary cooling, and reconciliation across accounts and branches.
Production scheduling and external delivery adapters require separate setup.

## Money Requests

Enable local Account HTTP and JWT as for the UPI management routes. Set
`moneyRequestValidityHours` to 24 in the Admin configuration for a local
24-hour request window.

Open accounts for two customers and verify the intended payer through the
existing UPI or phone recipient verification request in Postman. From **List
Customer UPI IDs**, copy the requester's selected receiving UPI UUID to
`moneyRequestReceivingUpiId`. In **Money Requests**, use the matching create
operation with the payer's address or phone. Creation saves `moneyRequestId`
for **Get Money Request**, and both participants can use **List Money
Requests**. The same idempotency key and normalized input replay creation for
24 hours. The stored deadline determines when the request leaves the lists.

To pay, sign in as the intended payer, select an eligible source `accountId`
and supply `upiPaymentPin`. Enable the same local OTP and PIN configuration
as for UPI transfers. A `202` result uses **Verify Money Request OTP** with
`moneyRequestOtpCode` from Mailpit. Repeat **Accept Money Request** with its
saved key, source and proof. Clear the saved acceptance key and challenge
variables before starting another payment. Paid requests
disappear from both lists and the ordinary UPI transfer appears in both
participants' transaction histories.

For **Decline Money Request**, sign in as the payer. For **Cancel Money
Request**, sign in as the requester. Both operations return `204` and use
the idempotency key supplied by the collection.

An expired request stops appearing in lists immediately. Its participants
can still read `active=false` until cleanup, and attempted resolution
returns `409 MONEY_REQUEST_EXPIRED`. With direct Account HTTP enabled in
the `local` profile and scheduled request cleanup off, the lifecycle worker
runs every 30 seconds and removes up to 100 expired money requests per pass.
Creation and resolution feed local notifications.

The Mailpit-backed `LoginHttpLifecycleIntegrationTest` covers genuine
sign-in, UPI PIN setup, threshold OTP, both parties' history, reconciliation,
payment replay, decline, cancellation and expiry. The focused
`MoneyRequestsIntegrationTest` suite covers PostgreSQL locking and bounded
cleanup.

## Customer card credential revelation

Set the reveal options in the environment of the local Java 25 process.

| Variable | Local configuration |
|---|---|
| `CARD_NUMBER_REVEAL_ENABLED` | Defaults to `false`. Set `true` to enable OTP-protected full simulated number disclosure. |
| `CARD_CVV_REVEAL_ENABLED` | Defaults to `false`. Set `true` to enable OTP-protected simulated CVV disclosure. |
| `CARD_CVV_ACTIVE_KEY_VERSION` | Positive decimal integer in the signed 32-bit range. Use `1` for the initial setup. |
| `CARD_CVV_DERIVATION_KEYS` | Comma-separated `version:padded-standard-base64` entries with no whitespace. Each entry must decode to an independent, nonzero 32-byte key. Supply every needed version exactly once. |

1. Start the local PostgreSQL, Redis and Mailpit services with
   `docker compose up -d postgres redis mailpit`. Apply the normal local
   startup configuration and initialize the bank and card policies. Flyway
   applies V97 at startup.
2. Set `CUSTOMER_ACCOUNT_HTTP_ENABLED=true`, `JWT_ENABLED=true`,
   `OTP_CRYPTO_ENABLED=true` and `SESSION_ENABLED=true`. Enable
   `LOGIN_ENABLED=true` and `LOGIN_HTTP_ENABLED=true` to sign in locally,
   and `SESSION_HTTP_ENABLED=true` for the refresh and logout routes. Use
   the JWT, login, OTP and session keys and budgets described in the
   [local authentication setup](#customer-login-apis) and
   [refresh setup](#refresh-and-logout), and configure email delivery to
   local Mailpit. Number disclosure uses the original
   `DEBIT_CARD_ENCRYPTION_KEY`. Normal issuance and servicing use the existing
   distinct `DEBIT_CARD_FINGERPRINT_KEY` and `DEBIT_CARD_PIN_PEPPER`.
3. Supply the enabled reveal flags and keys through the protected process
   environment. Keep the CVV keys distinct from encryption, fingerprint,
   PIN, JWT, OTP and rate-limit keys. Start with
   `SPRING_PROFILES_ACTIVE=local SERVER_FORWARD_HEADERS_STRATEGY=none ./mvnw spring-boot:run`.
4. Sign in or renew after activation, then select an activated owned
   synthetic card in the local Postman environment. Initiate the chosen
   field, use Mailpit to enter the code, verify the challenge and submit
   the same attempt and verified challenge once. Verify the timing and
   the single-field response shape. Repeat with a fresh attempt for the
   other field.

Existing cards and issuance while CVV disclosure is disabled or misconfigured
use version 1. To rotate, securely back up the current mapping, add a newly
generated key under a new version, retain all referenced historical versions,
set the active version to the new one and restart. Only new issuance and
replacements take the new version. Removing a referenced version disables
CVV disclosure for those cards. Replacing a secret under its existing
version changes the simulated CVV and is outside normal rotation.

Disabled features leave ordinary masked details and card operations
available. Invalid CVV configuration leaves CVV disclosure unavailable.
Redis is required for the protected flow. See the
[card reveal API contract](docs/api.md#941-reveal-a-simulated-card-number-or-cvv).

## Credit cards

Credit-card HTTP routes use the existing direct local and test activation.
Enable `JWT_ENABLED`, `CUSTOMER_ACCOUNT_HTTP_ENABLED`, and
`ORGANIZATION_HTTP_ENABLED` for application and Manager review. Enable
`OTP_CRYPTO_ENABLED` and configure local Redis and email delivery to verify
credit-card security changes.

Both card types use `DEBIT_CARD_ENCRYPTION_KEY`,
`DEBIT_CARD_FINGERPRINT_KEY`, and `DEBIT_CARD_PIN_PEPPER` for the shared
card credential implementation. Configure three distinct Base64-encoded
32-byte secrets. Credit cards use their own credential bindings, challenge
purposes, and PIN attempt keys.

Initialize bank configuration and set `creditCardPolicy` in the
`credit-cards` Admin category. An eligible customer with an active account
at the selected branch and a persisted Trust Score can apply. The branch's
current Manager can approve or reject. Approval creates an unactivated
card and its first open cycle. The customer activates the card and sets
its PIN before attempting a purchase.

Keep the same `Idempotency-Key` when resubmitting a purchase with a verified
OTP challenge. Verify the card's purchase history and billing-cycle reference
after posting. The paying account is independent of card ownership and card
purchases create no customer-deposit movement.

Local card expiry processing records elapsed card expiry and removes expired
pending credit-card applications and limit requests in bounded batches.
Operations check deadlines independently of the cleanup schedule.

See the [credit-card API and configuration contracts](docs/api.md#86-credit-card-api).

### Admin bank configuration

Use an eligible Admin bearer with `JWT_ENABLED=true` and
`ORGANIZATION_HTTP_ENABLED=true` in the direct `local` or `test` profile
with `server.forward-headers-strategy=none`.

- `GET /api/v1/admin/configuration/categories` lists the available groups.
- `GET /api/v1/admin/configuration/categories/accounts/settings` shows
  account opening and closure policies with their current version, field
  constraints, workflow effects and setup state.
- `GET /api/v1/admin/configuration/settings/transferPolicy` shows the
  global and per-rail transfer rules.
- `GET /api/v1/admin/configuration/history?category=trust-score` returns
  a raw array of up to 100 revisions in descending global version order.
  Keep the same filters and use the last returned version as exclusive
  `beforeVersion` to continue. Fewer than 100 rows ends enumeration.

Use `configurable` to identify policies that accept PATCH. For example, GET
`/api/v1/admin/configuration/settings/initialTrustScore`, then PATCH the
same path with a fresh `Idempotency-Key` and
`{"value":57,"expectedVersion":12,"reason":"Set the local simulation starting score"}`
using the version you read. After a stale-version conflict, reread the
setting and submit the reviewed value with the current version and a
fresh key. Reuse the same key and equivalent request to replay an accepted
update within one day. Complete PATCH values can initialize unset policies
after singleton setup. See the
[Admin configuration API](docs/api.md#136-admin-configuration-center-apis).

### Customer account statements

The five statement routes require `STATEMENT_HTTP_ENABLED=true`,
`CUSTOMER_ACCOUNT_HTTP_ENABLED=true` and `JWT_ENABLED=true` with direct
`local` or `test` and `server.forward-headers-strategy=none`. Production also requires the Phase 3B boundary. Generation, delivery, cleanup and storage have separate opt-ins.
Redis accelerates access when available. The Admin
`statements` category sets the India-local generation hour and the
temporary metadata retention for future requests.

Use a distinct set of owned account IDs, a create idempotency key, and ISO
dates in Asia/Kolkata with inclusive `from` and exclusive `until`. The persisted
cutoff filters posted event timestamps. Each effect uses its posted
amount and balances. The 24-hour execution window starts at the saved
slot, and the separate download and cooldown window starts at READY.
PostgreSQL stores a temporary SHA-256 checksum with the upload intent.
Upload confirmation, recovery, downloads and email use the original
verified bytes. Resends preserve the original expiry and cooldown. A new
resend requires more than 105 seconds remaining. HTTP 422
`STATEMENT_RESEND_WINDOW_CLOSED` leaves download eligibility in place
until expiry. See the [statement API](docs/api.md#153-statement-api-overview)
for safe errors and replay rules.

#### Planned upgrade to V98

1. Pause admission of new statement generation requests and let the existing
   workers finish. Where practical, wait for existing downloadable artifacts
   to expire naturally.
2. Stop old statement writers before applying V98. Start the updated writers
   together after migration.
3. Keep the original storage destination configured so cleanup can delete
   legacy objects with a complete stored binding.

V98 preserves existing metadata, expiry, cooldown and retained receipts.
An unexpired legacy file has no trusted checksum and returns HTTP 503
for download or fresh resend preflight until expiry. The upgrade does
not read existing R2 bytes to establish checksums.

#### Isolated statement smoke

Run this from the repository root with Java 25 and local Docker.

```sh
./mvnw -B '-Dtest=StatementIntegrationTest,StatementMigrationIntegrationTest,StatementWorkerProfileTest,StatementHttpActivationTest,StatementFilesTest,R2StatementStorageTest,SmtpAttachmentEmailSenderTest' test
```

[StatementIntegrationTest](src/test/java/com/apexbank/modules/statement/StatementIntegrationTest.java)
creates synthetic customers, opens and funds an account through the real
posting path, invokes both worker events, parses Mailpit MIME and checks
PDF and CSV downloads and resends byte-for-byte. It enables HTTP,
generation, delivery and cleanup in the `test` profile. PostgreSQL
17, Redis (6379), and Mailpit (SMTP 1025 and HTTP 8025) use Docker-assigned
host ports. The S3-compatible stub binds `127.0.0.1` on an ephemeral port
and MockMvc opens no listening socket. A test-scoped clock advances to the
stored slot. The fixture and Testcontainers close the stub and containers.
The suite covers corruption, resend admission and worker timing, retries,
SMTP ambiguity, and cleanup recovery. It verifies S3-compatible
operations against the loopback fixture.

#### Optional private development check

Use a disposable local database, synthetic recipients, the existing loopback
Mailpit, and the private development R2 bucket. In direct `local`, configure
the existing `R2_ENABLED` and R2 account, bucket and credential settings
through your local secret configuration. Enable the HTTP prerequisites
above with `STATEMENT_STORAGE_ENABLED=true`,
`STATEMENT_GENERATION_ENABLED=true`, `STATEMENT_DELIVERY_ENABLED=true` and
`STATEMENT_CLEANUP_ENABLED=true`. The local worker scans once per minute
and honors each saved slot. Check the attachment through the authenticated routes and
Mailpit. Let cleanup finish deleting synthetic expired artifacts before
shutting down the local dependencies. See the
[local development R2 configuration](#local-r2-configuration) and
[local email setup](#email-infrastructure).

### Credit-card billing and scheduled jobs

Repay an issued card from any eligible active account you own. Manual
repayments apply to the oldest billed balance first. Use the automatic
payment setting to select or remove a source after email OTP verification.
Resolve that link before suspending or closing the selected account.
Cards with debt, unassessed overdue statements, unused credit, or unconsumed
reward liability remain open.

For unused card credit, submit an all-or-nothing settlement to an active
account you own. Use the full positive balance, verify the settlement
email challenge, and retry with the original idempotency key. Expired cards
remain eligible. If Central Ledger backing is insufficient, the card
balance is preserved. An authorized operator must restore prefunding
through the existing funding process before the customer can retry.
The settlement itself does not inject funds or change Branch Funds.

A positive billed statement contributes one Trust Score decision after
the due-date cutoff in India. The default weights are +1 for full
settlement, 0 for meeting only the minimum, and −5 for a missed minimum.
Eligible reward allocations and payments count when allocated before the
cutoff. The worker uses the policy revision effective at the cutoff,
even when it runs later. A fully settled statement on a card closed before cutoff is
still eligible. Score-only checks create no financial transaction.

To verify locally, use the Postman Trust Score Policy folder with an
eligible Admin session to read the weights and history. Use the existing
credit-card requests to bill and settle a positive statement before
cutoff, then let local credit maintenance process it. Verify the saved
decision in local `trust_score_history` by the billing cycle UUID. The
migration initializes weights and history for future cutoffs. Registration
continues to use `initial_trust_score`. Loan servicing records Trust Score
outcomes for timely installments, missed deadlines, and clean payoffs.
Score notification delivery remains a future integration.

The local card worker runs every 60 seconds with Account HTTP enabled.
For the production scheduled job, use the following manual setup.

1. Apply Flyway through V58 through the project's approved migration
   owner. Set the bank's credit-card policy, including statement dates,
   the due offset, earning rates and expiry for categories that earn
   rewards. Keep migration credentials separate from runtime credentials
   when the environment provisions those roles separately. Before upgrading
   a populated V53 or V54 database, confirm the original policy history is
   present and run the upgrade against an isolated copy. V55 aborts on
   missing or inconsistent historical terms. Escalate the discrepancy for
   authorized reconciliation before attempting the deployment again.
2. Run `./mvnw -B clean verify` on Java 25. Use
   `target/apex-bank-backend-0.0.1-SNAPSHOT-scheduled-jobs.zip` for the
   scheduled Lambda. The ZIP exceeds the direct upload limit, so upload it
   through an approved existing artifact bucket in the Lambda's Region.
3. Use a non-web Lambda with runtime `java25` and handler
   `com.apexbank.modules.account.infrastructure.scheduling.ScheduledJobsHandler`.
   Configure `SPRING_PROFILES_ACTIVE=prod`, `DB_URL`, `DB_USERNAME`,
   `DB_PASSWORD`, `REDIS_HOST`, `REDIS_PORT` (default `6379`),
   `REDIS_USERNAME` (default `default`), `REDIS_PASSWORD`, and the existing
   `SMTP_FROM` prerequisite for shared Spring startup. Use credentials and
   endpoints for the actual environment. If its shared SMTP configuration
   is enabled, use the existing `SMTP_HOST`, `SMTP_PORT`,
   `SMTP_USERNAME`, and `SMTP_PASSWORD` settings.
4. Create one recurring EventBridge Scheduler rule, such as
   `apexbank-credit-card-maintenance`, with `cron(0 0,3,6,9,12,15,18,21 * * ? *)` in
   `Asia/Kolkata` and its flexible time window off. Target the scheduled
   function or its environment alias with the payload
   `{"type":"CREDIT_CARD_MAINTENANCE"}`. Use a Scheduler execution role
   trusted by `scheduler.amazonaws.com` that grants `lambda:InvokeFunction`
   on that target. The Lambda execution role needs CloudWatch Logs
   permissions and the network access required by the configured data
   services. The credit-card job does not create per-card AWS schedules.
5. Start with a 120-second Lambda timeout. Set Scheduler delivery retries
   and Lambda asynchronous function retries separately to two retries and
   a one-hour maximum event age each. Configure a Scheduler delivery DLQ or
   the approved equivalent and a separate Lambda failure destination. An
   SQS destination requires `sqs:SendMessage` on its queue ARN for the
   respective role. The Lambda requires PostgreSQL 17 or later for its
   per-transaction timeout. An incomplete run returns an error so a retry
   starts another bounded scan of pending work. The last planned invocation
   is at 21:00 India time. Automatic debits stop at the next midnight in
   India time, even when a delivery or retry runs late. A missed window is
   recorded without a debit. Manual repayment remains available. The
   cadence provides eight opportunities per day and cannot guarantee that
   a sustained outage or oversized backlog clears before the cutoff. Each
   scan can wake a scaled-to-zero Neon instance.
6. In staging, invoke the exact payload twice. Verify function completion
   in CloudWatch and confirm that one statement rollover, one due-date
   attempt and one assessment were recorded for each eligible item.
   Test a funded and an unfunded source, then verify the branch and card
   reconciliation and the absence of Central Ledger or Branch Funds
   changes. Add CloudWatch Logs metric filters for
   `event=CREDIT_CARD_MAINTENANCE_INCOMPLETE` and
   `event=CREDIT_CARD_AUTOMATIC_PAYMENT_MISSED_WINDOW`. Alarm on missed
   windows and failures, and monitor Lambda errors, throttles and async
   event age, and messages in the failure queues. An incomplete or absent
   21:00 run requires an operator to inspect due statements with no attempt
   recorded. After resolving the fault, invoke the same payload before
   midnight where possible. A later invocation records missed windows and
   catches up statements, assessments, and expiry. Verify these alerts and
   recovery in staging before enabling the production schedule.

   To inspect the outstanding due-day backlog, use a read-only connection
   and query the current business date and pending billed cycles.

   ```sql
   SELECT count(*) AS pending_due_day_repayments
   FROM credit_card_billing_cycle cy
   JOIN credit_card c ON c.id = cy.credit_card_id
   WHERE cy.due_date = (CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Kolkata')::date
     AND cy.billed_at IS NOT NULL AND cy.automatic_payment_attempted_at IS NULL
     AND cy.remaining_principal + cy.remaining_charges > 0 AND c.status <> 'CLOSED';
   ```

   [Scheduler timing](https://docs.aws.amazon.com/scheduler/latest/UserGuide/schedule-types.html) ·
   [Lambda asynchronous retries](https://docs.aws.amazon.com/lambda/latest/dg/invocation-async-error-handling.html) ·
   [Scheduler delivery DLQ](https://docs.aws.amazon.com/scheduler/latest/UserGuide/configuring-schedule-dlq.html)

The scheduled archive and local integration tests exercise the same
application entry points. Live AWS delivery and production HTTP activation
require the project's separate deployment verification.

## Verify loan products and EMI previews locally

With local organization and account HTTP enabled, use an Admin bearer token and `Idempotency-Key` to create an active simulated product at `POST /api/v1/admin/loan-products`. The create request in [the API contract](docs/api.md#1343-create-loan-product) supplies the lending bounds. Use a CUSTOMER bearer token to list available products and post `{"amount":1200.00,"tenureMonths":12}` to `/api/v1/loan-products/{productId}/emi-preview`. With a 0% annual rate and 0% processing fee the regular and final installments are both INR 100.00.

Patch the product with its `expectedVersion`, a fresh idempotency key and `{"active":false}` among the requested fields to deactivate it. The Admin can still read it, and customer reads and previews return `404 LOAN_PRODUCT_NOT_FOUND`. The Admin Loans configuration category exposes the versioned validity periods. Disbursement is capped by available Branch Funds and any applicable configured lending restrictions. Customer deposits are excluded from origination funding.


To verify applications, sign in as a customer with an active account in an active managed branch and an eligible Trust Score. Submit the selected product, branch, amount and term to `POST /api/v1/loan-applications` with an idempotency key. To verify a destination on submission, enable local OTP, Redis and Mailpit and follow the challenge and verification requests in [the application API](docs/api.md#991-create-loan-application). The same key is used for the challenge and final submission. The pending request can be read by its owner and cancelled before its deadline.

To set a destination later, run the destination challenge, verify the Mailpit code and submit the account change with the original key. Open a fresh proof for a different account or changed terms. The direct `local` profile runs loan application expiry every 30 seconds when customer account HTTP and JWT are enabled. Tests and later scheduling can call `LoanApplicationExpiry.removeExpiredBatch()` directly. Local notification reconciliation uses the committed review outcomes. Production cleanup scheduling is separate.

A Manager with a current branch assignment can open the loan review queue using
`GET /api/v1/manager/branches/{branchId}/loan-applications`. Append the application UUID to view its
frozen terms, EMI preview and review history. Use a Manager bearer token and the branch selected for
review. See the [branch review API](docs/api.md#114-manager-loan-application-apis) for filters and response rules.

## Verify loan approval and disbursement locally

Use a funded local branch and a verified application destination. Submit a Manager decision with
an idempotency key. An ordinary approval returns the disbursed application and its loan ID.
A revised amount returns an offer ID and deadline. Use the customer offer challenge, email code
and response requests in Postman with the same key to accept. Read the loan and EMI schedule using
the owner’s bearer token. Review the customer transaction to see gross principal, fee and net credit.

The local recovery job retries accepted offers awaiting funds. Ordinary shortages remain pending
for a new Manager review. Each recovery candidate commits independently. If an item fails, the pass
continues within its time budget and reports a failed-candidate count. A later pass can retry the
failed item. Repeated failures among the first 100 due offers can delay later offers because each
pass starts with the same ordered scan.

The scheduled-jobs handler supports `LOAN_ORIGINATION_RECOVERY` in local and test runs and through the Phase 3A production allowlist. Staging cadence and retries remain unverified.

To replace an active loan's automatic payment account, use the loan mandate requests in Postman.
Choose an active owned account, start the challenge, verify the Mailpit code and submit the account
with the verified challenge ID. Retain the same idempotency key across the requests. The owner can
read permanent loan payment records at `GET /api/v1/loans/{loanId}/payments`.

For a manual payment, use the EMI challenge, verification and debit requests with the same
`Idempotency-Key`. Select `DUE` for the oldest payable installment or `ADVANCE` with a positive
`numberOfEmis` for future installments. Only the owner's eligible source account is debited.

Local mode checks EMI collection every 30 seconds. The non-web scheduled jobs handler accepts
`{"type":"LOAN_COLLECTION"}` and derives all eligibility from PostgreSQL and the current India-local
time. The default windows open at 09:00 on the due date and on each of the next two calendar days.
Configure the production trigger separately to invoke the handler regularly within those windows.
Notification facts are durable. Delivery requires a separate integration.

For early closure, request a quote at `GET /api/v1/loans/{loanId}/early-closure-quote`. Use its
`asOf` and `servicingVersion`, an eligible source account, and a fresh idempotency key with the
Postman closure challenge, verification and settlement requests. A date or loan state change requires
a new quote and verification. Verify the permanent payment history after settlement.

## Private customer profile photos

Run with Java 25, PostgreSQL 17, Redis, and the direct `local` profile. Start
from `application-local.yml.example` and supply the existing local JWT and login
configuration. Enable `JWT_ENABLED=true` and
`CUSTOMER_PROFILE_HTTP_ENABLED=true`. Use
`server.forward-headers-strategy=none`. PHONE verification also requires
`CUSTOMER_ACCOUNT_HTTP_ENABLED=true` and a configured `UPI_BANK_SUFFIX`.

| Route | Successful result |
| --- | --- |
| `GET /api/v1/customers/me` | `200` with photo metadata |
| `POST /api/v1/customers/me/profile-photo` | `201` for a new photo |
| `PUT /api/v1/customers/me/profile-photo` | `200` for a replacement |
| `DELETE /api/v1/customers/me/profile-photo` | `204`, including when absent |
| `GET /api/v1/customer-profile-photos/view/{token}` | `200 image/jpeg` |
| `POST /api/v1/transfers/verify-recipient` with `PHONE` | `200` with recipient photo metadata |

Use the **Private Profile Photos** Postman folder with a customer bearer and a
synthetic JPEG, PNG or WebP. Select one file for the `photo` part. The file limit
is 2,097,152 bytes. Use a new idempotency key for each logical upload,
replacement or removal, and keep that key when retrying. Open a returned
relative URL with the same bearer within five minutes. After replacing or
removing the photo, the prior URL should return `404`. Verify PHONE with two
synthetic customers and an eligible default UPI account.

### Local R2 configuration

`R2_ENABLED=false` by default. For a manual local smoke test, provide
`R2_ACCOUNT_ID`, `R2_BUCKET`, `R2_ACCESS_KEY_ID` and `R2_SECRET_ACCESS_KEY` in
the local process environment. Keep the bucket private and scope its
credentials to that bucket with object read, write and delete access. Use a
dedicated standard-jurisdiction bucket and no public endpoint. The app derives
the endpoint from the account ID and performs no startup R2 probe. Keep all
values outside the repository and out of shared logs and Postman exports.

Statement storage also requires `STATEMENT_STORAGE_ENABLED=true` and a
direct, unmixed `local` profile. Keep the configured destination stable
through upload recovery and exact-key cleanup. The trusted statement
checksum lives in PostgreSQL.

To run local object recovery, set `PROFILE_PHOTO_CLEANUP_ENABLED=true`. It
uses persisted object records and retries after provider failures. Keep the
same bucket configured while active or pending records exist. Production photos require Phase 3B and private storage. External cleanup requires the Phase 3A opt-ins. Automated tests use local
containers and an HTTP stub for S3 requests. A live provider smoke test must
be performed separately. See [the API contract](docs/api.md#339-profile-photo-apis).

## Customer Registration

The backend implements customer registration through four HTTP operations:

| Method | Endpoint | Success |
|---|---|---|
| POST | `/api/v1/auth/register` | 202 Accepted |
| POST | `/api/v1/auth/challenges/{challengeId}/verify` | 200 OK |
| POST | `/api/v1/auth/challenges/{challengeId}/resend` | 200 OK |
| POST | `/api/v1/auth/verify-registration` | 201 Created |

Request and response contracts are documented in [docs/api.md](docs/api.md), Sections 28.10–28.12.

### Local registration activation

Registration HTTP access is disabled by default.

Both `OTP_CRYPTO_ENABLED` and `OTP_HTTP_ENABLED` must be set to `true`. The `local` or `test` profile must be active without the `prod` profile, and the forwarding strategy must be `none`.

Start the local supporting services:

```bash
docker compose up -d
docker compose ps
```

Create the ignored local configuration file if it does not already exist:

```bash
cp -n src/main/resources/application-local.yml.example \
    src/main/resources/application-local.yml
```

Generate two independent local HMAC secrets:

```bash
openssl rand -base64 32
openssl rand -base64 32
```

Use one secret for OTP hashing and the other for rate-limit identity hashing. Preserve these secrets across local restarts while existing challenges remain active.

Never commit these secrets or reuse local secrets in production.

Merge the following configuration into the existing `apexbank` section of `application-local.yml`. Do not create a duplicate top-level `apexbank` YAML key.

```yaml
apexbank:
  email:
    from: no-reply@apexbank.example

  upi:
    bank-suffix: apexbank-local

  auth:
    otp:
      hmac-key: REPLACE_WITH_LOCAL_OTP_HMAC_KEY

      rate-limit:
        hmac-key: REPLACE_WITH_INDEPENDENT_RATE_LIMIT_HMAC_KEY

        issue-identity:
          max-requests: 5
          window: 15m

        issue-ip:
          max-requests: 30
          window: 15m

        verify-challenge:
          max-requests: 10
          window: 15m

        verify-identity:
          max-requests: 20
          window: 15m

        verify-ip:
          max-requests: 120
          window: 15m

        resend-challenge:
          max-requests: 3
          window: 15m

        resend-identity:
          max-requests: 5
          window: 15m

        resend-ip:
          max-requests: 30
          window: 15m

        public-recovery-identity:
          max-requests: 5
          window: 15m

        public-recovery-ip:
          max-requests: 20
          window: 15m

    registration:
      initial-marketing-email-enabled: false
      initial-non-critical-telegram-enabled: true
      idempotency-retention: 10m
```

These values apply to disposable local development. Configure all OTP rate-limit
scopes, including those used for public recovery.

Retain the direct-connection forwarding configuration:

```yaml
server:
  forward-headers-strategy: none
```

### Local bank policy initialization

Registration requires a `bank_configuration` singleton with customer OTP
settings and an initial Trust Score. Manager onboarding reads the grace duration
from the same row. Funded branch creation reads the initial funding amount.

For a fresh local database, start the application once to apply the Flyway migrations:

```bash
SPRING_PROFILES_ACTIVE=local \
SERVER_ADDRESS=127.0.0.1 \
OTP_CRYPTO_ENABLED=false \
OTP_HTTP_ENABLED=false \
./mvnw spring-boot:run
```

Stop the application after successful startup.

For the disposable local development database only, insert an example bank policy:

```bash
docker compose exec -T postgres \
    psql -U apexbank -d apexbank -v ON_ERROR_STOP=1 <<'SQL'
INSERT INTO bank_configuration (
    id,
    otp_length,
    otp_validity_seconds,
    otp_max_attempts,
    otp_consumption_seconds,
    otp_resend_cooldown_seconds,
    initial_trust_score,
    manager_deactivation_grace_days,
    initial_branch_funding,
    created_at,
    updated_at
)
VALUES (
    1, 6, 300, 3, 120, 60, 47, 30, 25.00,
    CURRENT_TIMESTAMP,
    CURRENT_TIMESTAMP
)
ON CONFLICT (id) DO NOTHING;

SELECT
    id,
    otp_length,
    otp_validity_seconds,
    otp_max_attempts,
    otp_consumption_seconds,
    otp_resend_cooldown_seconds,
    initial_trust_score,
    manager_deactivation_grace_days,
    initial_branch_funding
FROM bank_configuration
WHERE id = 1;
SQL
```

The insert preserves any existing configuration. After local singleton
setup, use [Admin bank configuration](#admin-bank-configuration) to fill
unset settings or submit versioned changes.

### Run with registration enabled

```bash
SPRING_PROFILES_ACTIVE=local \
SERVER_ADDRESS=127.0.0.1 \
OTP_CRYPTO_ENABLED=true \
OTP_HTTP_ENABLED=true \
./mvnw spring-boot:run
```

Use the registration endpoints through the local backend and retrieve simulated OTP emails from Mailpit:

http://localhost:8025

Use synthetic customer information only.

Do not supply a real password, real customer personal information or production secrets in test requests.

### Customer login APIs

After initializing the local bank policy above, enable `LOGIN_ENABLED`,
`OTP_CRYPTO_ENABLED`, `JWT_ENABLED` and `LOGIN_HTTP_ENABLED` for the `local`
profile. Registration uses its own `OTP_HTTP_ENABLED` switch. Configure independent
32-byte Base64 keys for `JWT_ACCESS_SIGNING_KEY`, `JWT_REFRESH_SIGNING_KEY` and
`LOGIN_RATE_LIMIT_HMAC_KEY` using the same local secret generation command above.
Keep the OTP and login rate-limit secrets independent.

The following synthetic settings are suitable for a disposable local environment.

| Environment variable | Example |
|---|---|
| `LOGIN_RL_REQUEST_IP_MAX` / `LOGIN_RL_REQUEST_IP_WINDOW` | `30` / `5m` |
| `LOGIN_RL_REQUEST_IDENTITY_MAX` / `LOGIN_RL_REQUEST_IDENTITY_WINDOW` | `10` / `4m` |
| `LOGIN_RL_FAILURE_IP_MAX` / `LOGIN_RL_FAILURE_IP_WINDOW` | `15` / `10m` |
| `LOGIN_RL_FAILURE_IDENTITY_MAX` / `LOGIN_RL_FAILURE_IDENTITY_WINDOW` | `5` / `8m` |
| `LOGIN_RL_BLOCK_DURATION` | `20m` |

### Protected employee security foundation

The local configuration example lists the approved employee settings under
`apexbank.auth.login.employee-otp` and `apexbank.auth.employee-security`.
For an internal local or test run, enable both policy groups alongside login
and OTP and provide a dedicated Base64-encoded 32-byte
`EMPLOYEE_INVITATION_HMAC_KEY`. Keep it independent of the existing authentication
secrets. The example supplies the approved local/test values and leaves both
policy groups disabled. The working configuration belongs in the ignored
`application-local.yml`.

### Employee login and sessions

In your ignored `application-local.yml`, set `enabled: true` in both employee
policy groups and keep `server.forward-headers-strategy: none`. Supply the
existing JWT, login, OTP and Redis settings described above. Enable
`JWT_ENABLED`, `OTP_CRYPTO_ENABLED`, `LOGIN_ENABLED`, `SESSION_ENABLED` and
`EMPLOYEE_AUTH_HTTP_ENABLED` and configure the independent session HMAC key and
limits described below. Customer HTTP switches are independent.

1. Bootstrap the First Admin using the bootstrap instructions above. Keep the
   credentials in local configuration or a local Postman environment.
2. Send the Admin login ID and password to `POST /api/v1/auth/employee/login`.
   Read the eight-digit code from the local Mailpit inbox.
3. Submit the returned challenge ID and code as JSON strings to
   `POST /api/v1/auth/employee/verify-second-factor`. Send the access token to
   `GET /api/v1/auth/me` to check the role before using Admin requests.
4. Send the refresh cookie with `X-ApexBank-Session: 1` to
   `POST /api/v1/auth/employee/refresh` or `POST /api/v1/auth/employee/logout`.
   Use the cookie jar over HTTPS loopback if the client withholds
   `Secure` cookies over HTTP. Signing into another account may replace the
   browser's current refresh cookie.

The Postman **Employee Authentication** folder saves the current employee
bearer and the Admin or Manager bearer for the matching portal requests.
To resend a pending OTP, use **Resend Employee Login OTP**, which preserves
the challenge expiry and attempts.

### Admin provisioning authorization

Use the **Admin Provisioning Step-Up** Postman folder after genuine First Admin
login. Enter the current Admin password and target fields locally. Choose a fresh
`provisioningIdempotencyKey` per intended operation and keep it for matching
retries. Use the Admin email OTP from Mailpit to verify the returned
`provisioningChallengeId`. The verified proof has the configured consumption
window. Send **Create Manager** or **Create Admin** from the same folder with
the same target, key, and verified challenge. A successful request returns
`201 Created` with the new employee and user IDs, role and
`PENDING_CREDENTIALS` status. Open Mailpit using the target employee email to
find the invitation. The creation response confirms the database commit.
A matching retry within the 24-hour retention window returns the same result.
In **Employee Authentication**, use **Accept Employee Invitation** with the
reference and setup credential from the employee's Mailpit message. Set a new
password of 16–128 Unicode code points. A successful `204` establishes the
credential. Sign in normally using the employee's login ID and new password.
A newly activated Manager is eligible for assignment during the configured
15–90-day deactivation grace period. Configure that policy before onboarding.

When delivery is unconfirmed or the invitation expires, an Admin can use
**Start Invitation Reissue Step-Up**, **Verify Admin Provisioning OTP**, then
**Reissue Employee Invitation**. Set `provisioningEmployeeId` to the pending
employee UUID and use one fresh key throughout the reissue workflow.

### Verify Manager onboarding and branch scope locally

1. Enable Central Ledger and Organization HTTP for the direct local profile.
   Configure the local bank policy above. Complete First Admin login in Postman
   and confirm the role with **Get Current Employee Identity**.
2. Read the Central Ledger position and inject enough simulated funds to cover
   the configured branch allocation. Check the increase in the ledger position.
3. Complete the Manager provisioning and invitation steps above, then sign in
   as that Manager with the newly established credential.
4. Use the Admin bearer to create a funded branch with that Manager's employee
   UUID. **Create Manager** saves the UUID in `managerId` in the local
   environment. Record the branch UUID from the creation response.
5. Send **List Manager Assigned Branches** with the Manager bearer and check
   that its list contains the new branch and excludes branches assigned to
   another Manager. Reauthenticate if the role-specific bearer has expired.

The automated flow uses disposable PostgreSQL, Redis and Mailpit containers
and exercises the same HTTP routes with genuine JWTs. The production branch
authorization service enforces cross-branch scope. Branch-specific Manager
banking endpoints are outside this milestone.

### Employee password change

With the employee's bearer, use **Start Employee Password Change** and
**Verify Employee Password Change OTP**. Get the OTP from the employee's
Mailpit inbox. Use **Complete Employee Password Change** with the same current
and new passwords and verified challenge. A successful `204` requires a fresh
employee login to obtain a new session. An existing access token can remain
valid until its five-minute expiry, subject to current identity eligibility.

### Manager re-enrollment

Set `MANAGER_REACTIVATION_HTTP_ENABLED=true` in a direct local run with
employee authentication and `ORGANIZATION_HTTP_ENABLED=true`. Use an
established synthetic Manager whose unassigned deactivation process has
completed and an eligible synthetic Admin.

1. In **Admin Provisioning Step-Up**, set a fresh `provisioningIdempotencyKey`,
   the Manager employee UUID, and a synthetic reason such as
   `Return to the Manager pool`. Send **Start Manager Reactivation Step-Up**
   with the current Admin password, then verify the Mailpit OTP through
   **Verify Admin Provisioning OTP**.
2. Send **Request Manager Reactivation** with the same Manager, reason, and
   key. The response is `200 PENDING_CREDENTIALS`. The Manager remains
   ineligible while the invitation is pending.
3. Retrieve the new invitation from the Manager's Mailpit inbox and use
   **Accept Employee Invitation** with a synthetic new password. Acceptance
   completes reactivation and starts the current grace period. Sign in
   normally before using Manager endpoints. Admins can reissue a pending
   re-enrollment invitation using the existing invitation reissue workflow.

The focused integration test advances its injected clock to run the existing
due-deactivation workflow in isolation. Historical inactive Managers without
current provenance are ineligible.

### Employee ID and password recovery

With the employee login prerequisites enabled for direct loopback, set
`EMPLOYEE_RECOVERY_HTTP_ENABLED=true` for your local run. The separate flag
defaults to off. Use synthetic Manager or Admin credentials and local Mailpit.

Use the **Employee Recovery** Postman folder. Run **Start Employee User ID
Recovery** with the employee email or **Start Employee Password Recovery** with
the login ID. Both return challenge metadata. Read the code in Mailpit and run
**Verify Employee Recovery OTP**. For ID recovery, read the login ID in the
subsequent Mailpit message. For password recovery, set a synthetic 16–128
code-point password and run **Reset Employee Password** within 60 seconds of
verification. Both completion responses are empty. Sign in with the ordinary
employee password and OTP flow to obtain a session.

**Start Employee Recovery for Unknown Email** exercises the neutral response
with a generated address. **Reject Unknown Employee Recovery Proof** checks the
uniform rejection. See [API §28.17](docs/api.md#2817-employee-id-and-password-recovery).

### Customer login

Use `POST /api/v1/auth/login` with the registered customer credentials, retrieve
the code from Mailpit, and submit it to `POST /api/v1/auth/verify-second-factor`.
Send the returned bearer token to `GET /api/v1/auth/me`. The refresh credential
is issued in a Secure session cookie. Browser cookie behavior on HTTP loopback
depends on the client. In the Postman local environment, set `currentPassword` to
the customer's synthetic password and update `otpCode` for each challenge.
Registration uses its own `registrationPassword` variable.

### Current customer profile

Set `CUSTOMER_PROFILE_HTTP_ENABLED=true` and `JWT_ENABLED=true` in the direct
`local` profile with `server.forward-headers-strategy=none`. The profile route
defaults off and requires Phase 3B in production.

Send the customer access token to `GET /api/v1/customers/me` to read the
customer's own profile. The response uses the immutable login ID as `userId`
and includes `Cache-Control: no-store`. The Postman profile request uses
`customerAccessToken` from the login flow. Registration-created profiles report
the default avatar state. With profile photo storage enabled, photo
metadata exposes a private API content URL for an uploaded revision. The
API serves authorized content. There is no public object URL.

Use `PATCH /api/v1/customers/me` with `{"nickname":"Arvind"}` to set a
nickname, or `{"nickname":null}` to clear it. The same profile switch and
customer bearer token apply. The Postman profile folder includes both requests.

Use `GET /api/v1/customers/me/preferences` to read the current communication
preferences. Use `PATCH /api/v1/customers/me/preferences` with one or both JSON
boolean fields, `marketingEmailEnabled` and `nonCriticalTelegramEnabled`.
Both routes use the same profile switch and customer bearer token. The Telegram
preference applies independently of account linkage. Critical notifications
remain mandatory.

### Consolidated customer pending requests

Enable `JWT_ENABLED=true`, `CUSTOMER_PROFILE_HTTP_ENABLED=true` and
`CUSTOMER_ACCOUNT_HTTP_ENABLED=true` in direct `local` with
`server.forward-headers-strategy=none`. With a synthetic customer's bearer,
use the Postman Customer & Profile folder to list pending requests and verify
filter validation. For a filtered view, use
`GET /api/v1/customers/me/pending-requests?requestType=MONEY_REQUEST&pageSize=10`.
Use each row's `navigation.detailPath` for details. The owning workflow
handles cancellation when `cancellationAllowed` is true.
See [Customer Pending Requests](docs/api.md#3381-customer-pending-requests).

### Customer dashboard

With the same direct local activation, use a synthetic customer's bearer to
send `GET /api/v1/customers/me/dashboard`. The Postman Customer & Profile
folder includes the snapshot and negative authorization and query checks.
The snapshot includes masked savings and current summaries, five recent
activities, the pending count and preview, UPI availability, card balances
and active loan obligations, with separate overdue totals. Follow the
returned detail paths for payment and servicing context.
See [Customer Dashboard](docs/api.md#3382-customer-dashboard).

### Reviewed profile changes

With the customer profile routes enabled, submit a legal name or complete
address change against an active owned account branch using
`POST /api/v1/customer-profile-change-requests` and an `Idempotency-Key`.
The Postman customer profile folder includes submit, read and cancel requests.
The request remains pending until review and has an exclusive deadline.
The direct local profile removes expired pending requests in bounded batches.
The Admin configuration setting `profileChangeValidityPolicy` applies to new
requests.

Enable `ORGANIZATION_HTTP_ENABLED=true` and use a Manager token for the
selected branch to list, inspect and decide requests. The Postman Manager
Profile Change Reviews folder uses the request ID saved by customer submission.
Verify the result by reading the request and the current profile with the
customer token. An account move or branch consolidation keeps the same review
request and deadline.

### Replace a simulated mobile number

Enable `CUSTOMER_PROFILE_HTTP_ENABLED=true`, `JWT_ENABLED=true` and
`OTP_CRYPTO_ENABLED=true` in the direct local profile. In the Postman customer
profile folder, use the Mobile Number Replacement requests with a customer
token and a synthetic ten-digit number. Start the challenge, enter the code
from the current email's Mailpit message, verify, then complete with the same
key. If the API reports outgoing instructions using the old default UPI,
confirm their removal before starting the challenge. Refresh the current
profile and UPI details after completion. See [the mobile-number API](docs/api.md#334-mobile-number-change).

### Primary email change

Set `CUSTOMER_EMAIL_CHANGE_HTTP_ENABLED=true` with `JWT_ENABLED=true` and
`OTP_CRYPTO_ENABLED=true` in the direct `local` profile with
`server.forward-headers-strategy=none`. Use a customer bearer token for
initiation, both challenge verifications, resend, and completion.

The Postman **Primary Email Change** folder contains the sequence. Set
`emailChangeNewEmail` to a disposable address, then enter
`emailChangeCurrentOtp` and `emailChangeNewOtp` as they arrive in Mailpit.
Completion returns `204`, releases the former address, and invalidates
refresh credentials from the earlier revision. Sign in again with the same
login ID when a new session is needed.

### Customer recovery

Set `OTP_CRYPTO_ENABLED=true` and `RECOVERY_HTTP_ENABLED=true` in the direct
`local` profile. Use synthetic identities and retrieve recovery OTPs from
Mailpit. Submit the code to `POST /api/v1/auth/challenges/{challengeId}/verify`.
Forgot User ID sends the recovered login ID through Mailpit after verification.
For Forgot Password, send `challengeId` and `newPassword` to
`POST /api/v1/auth/reset-password`, then sign in with the replacement password.

### Authenticated password change

Set `OTP_CRYPTO_ENABLED=true`, `JWT_ENABLED=true` and
`PASSWORD_CHANGE_HTTP_ENABLED=true` in the direct `local` profile. Use the
customer's access token on both submissions to `POST /api/v1/auth/change-password`
and on shared OTP verification. Start with the current and proposed passwords,
verify the Mailpit code, then repeat the password fields with
`verificationChallengeId`. Completion returns `204` and invalidates earlier
refresh credentials.

### Authentication cleanup

`AuthenticationDataCleanup.runBatch(batchSize)` runs one transactional batch
of expired idempotency records, recovery delivery intents, eligible OTP
challenges and employee invitations. The batch size accepts 1 through 100
rows per store. Replay receipts keep their stored retention deadline even
after the associated OTP row is deleted.

Set `AUTHENTICATION_CLEANUP_ENABLED=true` only against disposable local data.
An explicitly opted-in `local` servlet application checks PostgreSQL
eligibility once a minute. The flag defaults to false. Tests and non-web
processes have no automatic tick. An isolated `local` or `test` process can
invoke the existing scheduled handler with exactly
`{"type":"AUTHENTICATION_CLEANUP"}` and at least 15 seconds remaining.
Production execution requires the Phase 3A allowlist.

The Admin authentication category exposes `authenticationCleanupHourIst`
(0–23, default 4) and `authenticationCleanupIntervalDays` (1–30, default 1).
The first pass is due at today's configured Asia/Kolkata hour. Later slots
are calculated from the last completed slot date with the current settings.
After a gap, one pass covers the latest due slot. The pass uses the UTC
cutoff captured on its first batch. A store that reaches 100 deletions leaves
the pass active for a later tick. Locked rows may wait for a future pass.
Database failures roll back both the deletions and progress. Stored expiry
and replay deadlines still apply immediately.

Use the Maven tests for synthetic fixtures and the local Postman Admin
Configuration Catalog to inspect or edit the timing settings. This workflow
requires no cloud resources. A future cloud trigger would incur invocation
and database costs even when it finds no eligible work.

### Customer request cleanup

The Admin `request-cleanup` category exposes `requestCleanupHourIst` (0–23,
default 5) and `requestCleanupIntervalDays` (1–30, default 1). In the Postman
Admin Configuration Catalog, list the request cleanup settings first and
then run the hour and interval updates in order. Each successful update
supplies the expected version for the next one. Refresh the list after a
conflict or an intervening configuration change.

Set `REQUEST_CLEANUP_ENABLED=true` for disposable local or test data. It
defaults to false. The opted-in `local` servlet worker checks once a minute
without requiring HTTP routes. The scheduled-job handler accepts exactly
`{"type":"REQUEST_CLEANUP"}` with at least 20 seconds remaining. No automatic
tick runs in test, production or non-web processes. Scheduled mode replaces the four legacy request polls while
suspension and closure lifecycle polling continues. The flag off preserves
the existing direct local fallback.

The first pass waits for today's configured Asia/Kolkata hour. Later passes
follow the calendar-day interval from the last completed date and claim the
latest due date. A tick deletes up to 25 rows each from expired money and
closure requests, expired approval-stage branch transfers, and expired
pending profile changes. The first claim freezes PostgreSQL time for money
and closure and the application clock for branch transfer and profile
changes. A full store continues in a later tick with the same cutoffs.
The deadline itself is expired. Delayed removal never extends validity.

The scope excludes funding and its notifications, loans, cards, financial
and lifecycle actions, statements, authentication, invitations,
notifications, idempotency and photos. Future cloud activation requires
separate approval and a cost review for the trigger, invocations and
database access, including idle ticks.

### Refresh and logout

Login issues revision-bound refresh credentials. To enable local session HTTP,
set `SESSION_ENABLED=true`, `SESSION_HTTP_ENABLED=true` and `JWT_ENABLED=true`
in the `local` profile with forwarding disabled. Generate an independent 32-byte Base64
`SESSION_RATE_LIMIT_HMAC_KEY`. Set `SESSION_RATE_LIMIT_MAX_REQUESTS` and
`SESSION_RATE_LIMIT_WINDOW` explicitly. For example, use `30` and `1m` for a
disposable local environment.

Use a bodyless `POST /api/v1/auth/refresh` or `POST /api/v1/auth/logout` with
`X-ApexBank-Session: 1`. Let the client send the cookie from login and omit
`Authorization`, particularly after the access token expires. Send browser
requests from the same local backend origin, typically `http://localhost:8080`.
The Postman requests use the cookie jar and include the required header. If the
client withholds Secure cookies over HTTP, use HTTPS loopback or supply the
synthetic login cookie in the request for isolated local testing.

### Registration lifecycle

1. Submit the registration details to `/api/v1/auth/register`.
2. Retain the returned challenge identifier and expiry.
3. Retrieve the simulated OTP from Mailpit.
4. Verify the OTP through the challenge-verification endpoint.
5. Complete registration using the verified challenge identifier and a stable `Idempotency-Key`.
6. Reuse the same key when retrying the same logical completion.

Registration completion does not authenticate the customer or create a bank account.

### Security and failure behavior

- Direct local/test requests use the servlet connection's remote IP address.
- Client-supplied forwarding headers are not trusted for OTP rate limiting.
- Redis-backed abuse protection is mandatory and fails closed.
- SMTP failures are sanitized and mapped to HTTP 503.
- Challenge persistence occurs before email submission.
- Registration completion and OTP consumption are atomic.
- PostgreSQL constraints protect against concurrent duplicate identities.
- Idempotent completion replay remains subject to rate limiting.
- Passwords, OTP values, password hashes, registration context, raw idempotency keys and sensitive customer identifiers are excluded from application logs.
- Sensitive registration responses prohibit caching.

### Registration testing

Run the targeted registration suites:

```bash
./mvnw -Dtest=RegistrationHttpActivationTest,RegistrationHttpBoundaryIntegrationTest,RegistrationHttpLifecycleIntegrationTest test
```

The lifecycle tests use isolated PostgreSQL, Redis and Mailpit Testcontainers. Local Docker Compose service instances are not used for these tests.

The suites cover request validation, password preservation, OTP expiry and resend behavior, challenge-purpose isolation, atomic identity creation, idempotent replay, concurrency, uniqueness constraints, abuse protection, infrastructure failures, security activation and sensitive-data protection.

SMTP timeout coverage uses a real local TCP socket that intentionally does not provide an SMTP greeting. Mailpit remains available for normal delivery and recovery assertions.

Run the complete project verification:

```bash
./mvnw clean verify
```

### Production activation restrictions

Keep registration off until the Phase 3B proxy and gateway have been deployed and verified.

Before production activation, verify:

- Trusted client-IP extraction and forwarding-header sanitization.
- Prevention of direct backend access that bypasses the trusted ingress path.
- Network-level HTTP framing and ambiguous-header handling.
- Request-size limits and protection against resource exhaustion.
- Production Redis, SMTP and HMAC secret configuration.
- Operational registration policy and idempotency retention.
- Database-provider logging and sensitive-data protections.

MockMvc tests establish application-level HTTP boundary behavior, not network-level request-smuggling resistance.

Employee HTTP authentication is available with explicit direct local or test
opt-in. Production requires the authenticated proxy and the corresponding feature switches.
Verify Redis durability, eviction and failover before activating session
endpoints in production. Production SMTP and scheduled
cleanup infrastructure require separate deployment.

### Verify Admin financial summaries locally

Use a current eligible Admin token with `JWT_ENABLED=true`,
`ORGANIZATION_HTTP_ENABLED=true`, `CENTRAL_LEDGER_HTTP_ENABLED=true`, and
`server.forward-headers-strategy=none` under the direct `local` profile.
The Admin Portal Postman folder includes bank and branch reports, filtered
activity, and parameter validation examples. Set `branchId` to a synthetic
branch UUID.

```http
GET /api/v1/admin/dashboard/financial-summary
GET /api/v1/admin/dashboard/branches/{branchId}/financial?from=2026-12-01&until=2026-12-20
GET /api/v1/admin/dashboard/financial-activity?transactionType=BRANCH_INITIAL_FUNDING&page=0&pageSize=20
```

The date window uses Asia/Kolkata. The reports show current balances as of
the response snapshot. The activity feed defaults to successful events and
supports an explicit `status=FAILED` filter for stored declines. See the
[financial dashboard API](docs/api.md#135-admin-financial-dashboard-apis).

```sh
./mvnw -B -Dtest=FinancialDashboardHttpTest,FinancialDashboardHttpActivationTest test
```

### Verify Admin audit search and temporary CSV exports

Use a synthetic local database, a current eligible Admin bearer, and the
direct `local` profile. Set `JWT_ENABLED=true`,
`ORGANIZATION_HTTP_ENABLED=true` and `server.forward-headers-strategy=none`.
Enable the local worker with the application argument
`--apexbank.audit.export-worker-enabled=true` when checking downloads.

In Postman, open **Admin Portal (Bank-Wide) → Audit Search & CSV Exports**.
Search and open a synthetic audit event. Request a CSV with a fresh
idempotency key and a date range around the synthetic events. Check the
returned status path until it is `READY`, then download with the same Admin.
Access expires 15 minutes after acceptance. See the
[Admin Audit APIs](docs/api.md#137-admin-audit-apis) for filters and errors.

Run the focused PostgreSQL 17 integration and CSV tests with local Docker.

```sh
./mvnw -B -Dtest=AuditSearchIntegrationTest,AuditExportHttpIntegrationTest,AuditExportMigrationIntegrationTest,AuditCsvTest test
```

### Verify branch funding requests locally

Enable JWT and `ORGANIZATION_HTTP_ENABLED` under the direct local profile.
Use an assigned Manager bearer token and a fresh `Idempotency-Key` to submit
a request from the Manager Portal folder in Postman. List branch history using
the same Manager token. Use an Admin token to list requests across branches or
filter by branch and status. A Manager replacement transfers branch visibility
to the incoming Manager. Use the Admin Portal decision requests to approve an
explicit amount or reject with a reason. Compare Central Ledger movement history
and Manager branch financial movement history using `BRANCH_FUNDING_APPROVAL`.
A central shortfall keeps the request pending. Submit a new idempotency key
for a fresh approval attempt after funds are available. Notification delivery
remains a separate integration. See the [Manager funding API](docs/api.md#118-manager-funding-request-apis)
and [Admin funding API](docs/api.md#133-admin-funding-request-apis) for filters
and replay rules.

## Phase 3A production configuration

Use only `SPRING_PROFILES_ACTIVE=prod` and explicitly set `APEXBANK_PRODUCTION_ENABLED=true`.
The default is false. Set `APEXBANK_PRODUCTION_JOBS` to the exact comma-separated event names
needed by each scheduled Lambda. It defaults to empty and has no wildcard. For example,
`APEXBANK_PRODUCTION_JOBS=ACCOUNT_EXPIRY,REQUEST_CLEANUP` also needs
`REQUEST_CLEANUP_ENABLED=true` for the second job. See the
[worker inventory](docs/architecture.md#production-worker-inventory) for the full contract.
Provider activation alone grants no HTTP access.

Supply the existing database and TLS Redis settings and inject secrets privately into each runtime.
The following provider settings are independent of HTTP activation.

- Use `R2_ENABLED=true`, `R2_ACCOUNT_ID` (32 lowercase hex), `R2_BUCKET`,
  `R2_ACCESS_KEY_ID` (32 hex) and `R2_SECRET_ACCESS_KEY` (64 hex). Provision a private
  bucket with scoped object access and no public domain. Use a 3–63 character lowercase
  alphanumeric bucket name with only internal hyphens. Add `STATEMENT_STORAGE_ENABLED=true`
  for statements. Keep the destination stable until cleanup has drained both prefixes.
- The production mail bean requires `SMTP_HOST`, `SMTP_PORT` (default 587), `SMTP_USERNAME`,
  `SMTP_PASSWORD` and `SMTP_FROM`. Use authenticated SMTP with mandatory STARTTLS,
  trusted certificates and hostname verification. Connect, read and write timeouts each
  default to 3000 ms and must be positive and at most 3000 ms in Phase 3A. Attachment
  delivery additionally requires `STATEMENT_DELIVERY_ENABLED=true`. Ambiguous submissions
  stay unconfirmed. Never automatically replay them.
- Set `TELEGRAM_BOT_LIVE_ENABLED=true`, `TELEGRAM_BOT_USERNAME` (without @, ending in bot)
  and `TELEGRAM_BOT_TOKEN`. Disable HTTP client diagnostics and competing pollers or webhooks.
  Linking polls only on demand. HTTP linking and OTP require their own switches and Phase 3B in production.
- For payment schedule synchronization set `AWS_SCHEDULER_ENABLED=true`,
  `APEXBANK_SCHEDULER_REGION`, `AWS_SCHEDULER_GROUP_NAME`, `AWS_SCHEDULED_JOBS_LAMBDA_ARN`
  and `AWS_SCHEDULER_EXECUTION_ROLE_ARN`. Use scoped runtime roles and restrict invocation
  to approved sources. Enabling synchronization can create per-payment schedules at runtime.
- For SNS publication set `NOTIFICATION_AWS_PUBLISHER_ENABLED=true` and
  `NOTIFICATION_AWS_TOPIC_ARN`. For SQS consumers use `NOTIFICATION_AWS_CONSUMER_ENABLED=true`,
  `NOTIFICATION_AWS_EMAIL_QUEUE_ARN` and `NOTIFICATION_AWS_TELEGRAM_QUEUE_ARN` with distinct
  queues, channel filters, raw delivery and partial batch failure reporting. Telegram requires
  `NOTIFICATION_TELEGRAM_DELIVERY_ENABLED=true` and a configured bot on the consumer.
  `NOTIFICATION_DELIVERY_ENABLED` controls local polling only.

This is implementation support. No infrastructure, credentials, schedules or provider accounts
are supplied. Validate IAM, destination privacy, connectivity, certificate trust, bot identity,
delivery outcomes, cold-start budgets, retries, alarms and dead-letter handling in an authorized
environment before enabling traffic.

## Phase 3B production HTTP

Both `APEXBANK_PRODUCTION_ENABLED` and `PRODUCTION_HTTP_ENABLED` default to false.
With HTTP off, either master setting leaves banking HTTP closed and minimal liveness
public. Workers need no ingress secret or public origin. In prod, requesting HTTP with
the master off fails startup. Enable both only on the HTTP runtime. This grants no
job authorization. Keep `APEXBANK_PRODUCTION_JOBS` empty there and configure worker
allowlists and provider prerequisites separately. For production HTTP use only
`SPRING_PROFILES_ACTIVE=prod`, keep `server.forward-headers-strategy=none` and supply
`APEX_PUBLIC_ORIGIN` as one exact HTTPS browser origin, for example `https://bank.example`.
Generate 32 independent random bytes with a cryptographically secure generator and encode
as 64 lowercase hexadecimal characters for `APEX_INGRESS_TOKEN`. Inject privately into the
backend and server-side proxy only. Never use a VITE_ variable, client storage or Postman
collection for this secret. Set `PRODUCTION_HTTP_ENABLED=true` only on the HTTP runtime.
Invalid enabled production settings fail startup. Keep workers separately configured.

Follow the [proxy handoff and release checks](docs/architecture.md#production-http-ingress).
Existing direct local/test instructions, Vite and individual feature flags still apply.
Production uses the same feature prerequisites behind authenticated ingress. Public startup
uses only GET `/actuator/health/liveness`. The customer app should read
[UPI PIN status](docs/api.md#upi-pin-configuration-status) before offering setup or change/reset.
No live gateway, proxy or provider verification is implied.

### Phase 3B regression checks

Run with Docker available. The disabled and enabled HTTP suites load `prod` alone.
The enabled lifecycle suite reuses synthetic portal journeys and replaces outbound
mail with a disposable Mailpit sender. Production transport tests use service doubles behind
the installed security chain and controllers. Separate test-profile fixtures exercise
real card, statement and photo services.

```bash
./mvnw -Dtest=ProductionIngressTest,ProductionHttpDisabledIntegrationTest,ProductionMasterOnlyIntegrationTest,ProductionHttpLifecycleIntegrationTest,ProductionTransportIntegrationTest,RegistrationHttpActivationTest,LoginHttpLifecycleIntegrationTest,SessionHttpIntegrationTest,SecurityFoundationTest,ProfilePhotoHttpIntegrationTest,StatementIntegrationTest,CreditCardHttpIntegrationTest,DebitCardHttpIntegrationTest,ArchitectureTest,LoginRateLimitIntegrationTest,OtpRateLimiterIntegrationTest,OtpSecurityPipelineIntegrationTest,ScheduledJobsHandlerTest,StatementWorkerProfileTest,AuthenticationDataCleanupIntegrationTest test
./mvnw clean verify
```
