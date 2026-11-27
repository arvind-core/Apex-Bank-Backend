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
- **Target Cloud Runtime:** AWS Lambda (via AWS Lambda Web Adapter), Amazon API Gateway HTTP API, Amazon EventBridge Scheduler, Amazon SNS, Amazon SQS, AWS CloudWatch

## Local Development Prerequisites

- **JDK:** Java 25 (`25.0.4` or compatible)
- **Containers:** Docker (required for local PostgreSQL and Testcontainers integration tests)
- **Build Tool:** Use the committed Maven Wrapper (`./mvnw`)

## Repository Structure

This repository is the root of the Spring Boot Maven project:

```text
Apex-Bank-Backend/
├── .mvn/
├── src/
│   ├── main/
│   └── test/
├── .gitignore
├── mvnw
├── mvnw.cmd
├── pom.xml
└── README.md
```

## Secure First Admin Bootstrap

The first administrator must be provisioned through an explicitly
invoked, non-web CLI operation.

Normal application startup, including AWS Lambda startup, never
automatically provisions an administrator.

### Prerequisites

- Java 25 and a successfully built executable JAR.
- Access to the intended PostgreSQL database.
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
| APEXBANK_BOOTSTRAP_LOGIN_ID | Administrator login ID |
| APEXBANK_BOOTSTRAP_PASSWORD | Administrator password |
| APEXBANK_BOOTSTRAP_FULL_NAME | Administrator full name |
| APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER | Unique employee number |
| APEXBANK_BOOTSTRAP_EMAIL | Unique employee email address |

The ADMIN role is assigned internally and cannot be supplied by
the operator.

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
