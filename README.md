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
