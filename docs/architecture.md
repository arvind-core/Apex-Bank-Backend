# System Architecture

This document defines the V1 system architecture for the simulated banking system.

The architecture connects the frontend, backend, database, external AWS services and supporting infrastructure into one system. It also defines the main data boundaries, communication patterns, reliability rules and responsibilities of each component.

The design is intentionally practical. The project is a learning/resume-grade banking simulation, so the architecture should demonstrate good backend engineering without introducing distributed-system patterns that are not justified by the project.

---

# 1. Architecture Goals

The architecture is designed around these goals:

- Keep PostgreSQL as the source of truth for business and financial data.
- Keep financial operations strongly consistent within database transaction boundaries.
- Keep the backend authoritative for authentication, authorization and business rules.
- Separate permanent financial history from temporary workflow data.
- Support asynchronous work without making notifications or other non-critical processing part of financial transactions.
- Make scheduled operations retry-safe and idempotent.
- Keep the system inexpensive to operate.
- Keep the architecture understandable for a solo developer.
- Allow individual components to fail without unnecessarily taking down unrelated parts of the application.
- Keep frontend and backend independently deployable.

The architecture does not attempt to reproduce the infrastructure of a real production bank. Real banking rails, real card networks, real payment processors and real regulatory infrastructure are outside the project scope.

---

# 2. Architecture Overview

The system consists of a browser-based frontend, a serverless Spring Boot backend, a PostgreSQL database and a small number of supporting managed services.

```text
                         User
                           │
                           ▼
             ┌───────────────────────────┐
             │          Vercel           │
             │ React / React Router      │
             │ Redux / Axios             │
             │ Tailwind CSS              │
             └─────────────┬─────────────┘
                           │ HTTPS / JSON APIs
                           ▼
                ┌─────────────────────┐
                │ AWS API Gateway     │
                │ HTTP API            │
                └──────────┬──────────┘
                           │
                           ▼
                ┌─────────────────────┐
                │ AWS Lambda          │
                │ Spring Boot 4.1.1   │
                │ Java 25             │
                └───────┬─────┬───────┘
                        │     │
             ┌──────────┘     └───────────────┐
             ▼                                ▼
   ┌─────────────────────┐          ┌─────────────────────┐
   │ Neon PostgreSQL     │          │ Upstash Redis       │
   │ Business/financial  │          │ Cache / rate limit  │
   │ source of truth     │          │ OTP fast path       │
   └─────────────────────┘          └─────────────────────┘

                        Supporting services

   ┌─────────────────────┐       ┌─────────────────────┐
   │ EventBridge         │       │ SNS                 │
   │ Scheduler           │       │ Notification fanout │
   └──────────┬──────────┘       └──────────┬──────────┘
              │                             │
              ▼                             ▼
        Lambda / API               ┌────────┴────────┐
        scheduled jobs             ▼                 ▼
                              SQS Email Queue   SQS Telegram Queue
                                    │                 │
                                    ▼                 ▼
                              External provider  Telegram provider

   ┌─────────────────────┐       ┌─────────────────────┐
   │ Cloudflare R2       │       │ AWS CloudWatch      │
   │ Binary objects      │       │ Application logs    │
   └─────────────────────┘       └─────────────────────┘
```

The backend is the central application boundary. Supporting services handle infrastructure concerns such as scheduling, notification delivery, object storage and logging.

---

# 3. Application Components

## 3.1 Frontend

**Technology:** React, React Router, Redux, Axios, Tailwind CSS

**Deployment:** Vercel

The planned Vercel deployment uses a same-origin authenticated server-side function to forward `/api/v1/**` to the AWS API Gateway HTTP API. The browser calls the Vercel origin; the frontend does not call PostgreSQL, Redis, R2 or other infrastructure directly.

The frontend is one application with role-based experiences for:

- CUSTOMER
- MANAGER
- ADMIN

The frontend is responsible for:

- Rendering the user interface.
- Collecting user input.
- Performing user-friendly validation.
- Calling backend APIs.
- Managing local UI state.
- Displaying loading, success, error and pending states.
- Hiding actions that are not relevant to the current role.

The frontend is not authoritative for:

- Authorization
- Financial balances
- Transaction success
- Account state
- Transfer limits
- Approval decisions
- Security-sensitive business rules

The frontend can improve the user experience by checking these conditions early, but the backend must always verify them again.

---

## 3.2 API Gateway

**Technology:** Amazon API Gateway HTTP API

API Gateway provides the public HTTP entry point for the backend.

Responsibilities include:

- Receiving HTTPS requests from the frontend.
- Routing requests to the backend Lambda function.
- Handling the public API boundary.
- Providing AWS-managed API infrastructure without requiring a continuously running server.

Business rules remain in the backend rather than in API Gateway configuration.

HTTP API is used instead of introducing a more complex API Gateway setup because the project primarily needs a straightforward HTTP API and does not require unnecessary gateway features.

---

## 3.3 Backend Application

**Technology:** Java 25 + Spring Boot 4.1.1

**Runtime:** AWS Lambda

The backend is the main application and business-logic boundary.

Its responsibilities include:

- Authentication and authorization.
- Request validation.
- Business rules.
- Account and customer operations.
- Transfer and payment processing.
- UPI operations.
- Card and loan workflows.
- Manager and Admin operations.
- Financial transaction creation.
- Double-entry ledger processing.
- Idempotency handling.
- Database transaction management.
- Scheduling coordination.
- Notification initiation.
- Audit logging.
- Application logging.

The backend should be structured internally into clear layers rather than treating the Lambda function as one large handler.

A practical internal structure is:

```text
API / Controller
      │
      ▼
Application / Service
      │
      ├── Domain/business rules
      ├── Transaction boundaries
      └── Coordination
      │
      ├───────────────────────────────┐
      ▼                               ▼
Spring Data JPA Repositories    Spring JDBC Read DAOs
(Writes, state transitions,     (Dynamic filters, UNION read models,
 locking, entity invariants)     statements, dashboard aggregations)
      │                               │
      └───────────────┬───────────────┘
                      ▼
                 PostgreSQL
```
---

## 3.3.1 Hybrid Persistence Approach (Spring Data JPA + Spring JDBC)
The backend uses both Spring Data JPA and Spring JDBC (NamedParameterJdbcTemplate / JdbcClient) against the same PostgreSQL data source, splitting responsibilities by workload type:

- **Spring Data JPA (Writes, State Transitions and Core Domain Logic):** Used for transactional mutations, entity lifecycle management, relationship integrity and concurrency control (pessimistic row locking and optimistic version checks). Operations such as account creation, balance transfers, card state changes, loan disbursements and workflow approvals use JPA repositories.

- **Spring JDBC (Dynamic Search, Cross-Table Read Models and Bulk Reads):** Used for read-heavy endpoints with dynamic filter combinations, cross-table UNION ALL read models and bulk row streaming. This includes unified and account-scoped transaction history filtering, statement generation queries, customer Pending Requests aggregation, Manager work-queue summaries, Admin financial dashboards and audit-log search/export.

Using Spring JDBC for dynamic read queries avoids complex JPA Criteria API builders and bypasses Hibernate first-level cache overhead, mapping result sets directly into lightweight read DTOs.

Supporting clients such as Redis, R2 and notification services remain outside the financial source-of-truth path unless they are explicitly required for that operation.

Customer Pending Requests is composed in the dashboard module. Its use case
reuses the customer account eligibility boundary before querying request
tables over JDBC. Identity checks, global count and bounded page reads share a
read-only repeatable-read transaction. The same type and status predicates
scope count and ordered rows before pagination. The projection has no workflow
writes or provider calls. Type-specific APIs own all transitions.

The customer dashboard uses the same combined profile and account activation
gate. It authorizes the eligible customer through the account access boundary
and composes minimal JDBC projections, transaction history ownership and the
Pending Requests preview inside one repeatable-read, read-only transaction.
The request captures one UTC instant for state and deadline rules. Query
round trips are bounded independently of account and transaction history.

---

# 4. Data Stores and Ownership

## 4.1 Neon PostgreSQL

PostgreSQL is the primary and authoritative data store.

It owns:

- Users and identity records.
- Customers and employees.
- Branches.
- Accounts.
- UPI records.
- Beneficiaries.
- Requests and workflows.
- Financial transactions.
- Account effects.
- Branch financial movements.
- Double-entry ledger records.
- Cards.
- Loans and EMIs.
- Trust scores.
- Notifications and delivery records.
- OTP challenge records and short-lived registration context.
- Telegram link challenges, current Telegram linkage and the durable global Telegram update checkpoint/lease.
- Idempotency records.
- Audit logs.
- Bank configuration.

Admin configuration discovery and history share an explicit typed
catalog. Discovery reads the singleton in a repeatable-read transaction.
History uses a parameterized key allowlist and the global version cursor.
Workflow policy readers retain their own effective-value, fallback and
snapshot rules. An unconfigured policy is visible independently of
other policy reads. Updates share the same allowlist and apply grouped
values through the singleton's domain methods. The write transaction
locks the eligible Admin before idempotency resolution and locks the
singleton before checking the shared version. It commits the requested
columns, revision, sanitized audit and retained response together.

If Redis or another supporting service disagrees with PostgreSQL, PostgreSQL wins.

---

## 4.2 Upstash Redis

Redis is an accelerator, not a source of financial truth.

Primary uses:

- Caching frequently requested non-financial data.
- Rate limiting.
- Active OTP fast path.
- Blocking rotated and revoked refresh token identifiers until each token expires.
- Storing the 24-hour statement cooldown and Cloudflare R2 file address for generated statements.
- Short-lived temporary data where appropriate.
- Five-minute profile-photo grants indexed by the digest of an opaque token.
  Grants bind the viewer, subject, revision and purpose. PHONE grants also
  bind the resolved default UPI identity and eligible account. Redis stores
  neither the image nor the storage location. View authorization is checked
  against PostgreSQL on each request.

Redis should not be used to store the authoritative account balance, transaction history, ledger state or other financial state.

If Redis is unavailable:

- Financial correctness must remain intact.
- Session renewal and revocation require Redis. An enforcement failure returns a sanitized temporary-unavailability response while unrelated operations continue.
- Cache-dependent reads and statement lookups should fall back to PostgreSQL where practical.
- Rate-limiting behaviour should fail according to the operation's safety requirements.
- OTP verification falls back to PostgreSQL when the active-OTP cache is unavailable or missing, provided mandatory Redis-backed rate-limiting enforcement succeeds.
- OTP generation, verification, resend and applicable public recovery requests fail closed when rate-limiting enforcement is unavailable, returning HTTP 503 without bypassing abuse protection.
- Telegram link challenges and matched Telegram chat IDs are recovered from PostgreSQL when their Redis cache entries are missing.
- A missing/stale Telegram update-offset cache is recovered from the durable PostgreSQL checkpoint; Redis loss must not cause the poller to jump to the newest Telegram update or discard pending messages.

---

## 4.3 Cloudflare R2

R2 is used for binary object storage separated into dedicated folders/prefixes:

- `profile-photos/` for customer profile pictures.
- `statements/` for temporary generated account statement files (PDF/CSV), with access ending 24 hours after READY and deletion by the exact-key cleanup worker.

R2 failure should not make unrelated banking operations fail.

Customer profile photos use a dedicated S3-compatible client and credentials,
with a validated HTTPS account endpoint, signing region `auto`, path-style
requests and bounded timeouts. It uses a single conditional PUT with
`Content-MD5`, avoiding automatic optional checksum features unsupported by
R2. The backend verifies downloaded bytes against the stored size and SHA-256
digest before serving them. The browser uses authenticated backend routes.

PostgreSQL records a pending object before upload and tracks inactive objects
until cleanup succeeds. R2 calls run outside database transactions. Recovery
claims known inactive objects in bounded batches and never enumerates a
bucket. Recovery is opt-in for direct local runs. A future scheduler can call
the same recovery use case after the deployment and operating schedule are
approved.

---

# 5. External Infrastructure Components

## 5.1 EventBridge Scheduler

Amazon EventBridge Scheduler is used as the external trigger for scheduled backend work.

It is used for operations such as:

- Account suspension reactivation.
- Account closure auto-close processing.
- Manager deactivation after the configured grace period.
- Scheduled UPI payment execution.
- Credit-card monthly statement closing and next-cycle creation.
- Credit-card due-date automatic payment and overdue assessment.
- Other critical scheduled jobs defined by the requirements.

The scheduler is only a trigger.

The database remains authoritative for whether the operation is still valid and whether it has already been completed.

The application must therefore treat every scheduled invocation as potentially duplicated or delayed.

There is no dependence on a permanently running application process.

---

## 5.2 Amazon SNS

SNS is used to fan out application notifications to the appropriate asynchronous delivery path.

The backend creates the logical notification in PostgreSQL and then initiates external delivery.

Notifications are not allowed to determine whether a financial transaction succeeds.

For example:

```text
Financial operation
       │
       ├── PostgreSQL financial commit
       │
       └── Notification initiation
                    │
                    ▼
                   SNS
```

A notification failure must not roll back a successfully completed financial operation.

---

## 5.3 Amazon SQS

SQS provides durable asynchronous queues for external notification delivery.

The V1 design uses separate delivery paths for different external channels:

```text
SNS
 ├── Email queue ───► Email worker/provider
 │       └── DLQ
 │
 └── Telegram queue ─► Telegram worker/provider
         └── DLQ
```

Separate queues prevent a problem with one external provider from unnecessarily blocking another notification channel.

Each queue has a dead-letter queue for messages that repeatedly fail processing.

---

## 5.4 AWS CloudWatch

CloudWatch is the central destination for application logs from AWS-hosted components.

Application logging uses:

- SLF4J
- Spring Boot's default Logback setup
- Lombok `@Slf4j`
- Structured JSON logging where practical

Logs should contain enough context to investigate an operation without exposing passwords, OTP values, card secrets, authentication tokens or other sensitive information.

Application logs and audit logs are separate concerns.

---

# 6. Communication Model

The system uses two main communication patterns.

## 6.1 Synchronous communication

Used when the caller needs an immediate result.

```text
Browser
   │
   │ HTTPS
   ▼
API Gateway
   │
   ▼
Lambda / Spring Boot
   │
   ▼
PostgreSQL
   │
   ▼
Response
```

Examples:

- Login.
- Customer profile reads.
- Account reads.
- Beneficiary management.
- Normal transfer requests.
- Account operations.
- Manager approvals.
- Admin configuration changes.

The response should communicate the actual backend result rather than assuming success from the request being accepted by the network.

---

## 6.2 Asynchronous communication

Used when work can safely happen after the main operation or needs independent retry handling.

```text
Backend
   │
   ▼
SNS
   │
   ├──► Email SQS ───► Worker ───► Provider
   │
   └──► Telegram SQS ─► Worker ───► Provider
```

Typical asynchronous work includes external notification delivery.

Scheduled work also uses an asynchronous trigger model:

```text
EventBridge Scheduler
          │
          ▼
     Backend endpoint
          │
          ▼
      PostgreSQL
```

The database decides whether the scheduled operation should actually be performed.

---

## 6.3 Lambda and Database Connection Management

AWS Lambda can create multiple concurrent execution environments, so the backend must not assume that one application instance owns one permanent database connection.

The application should use the connection configuration recommended for the selected Neon PostgreSQL setup and avoid creating unnecessary connections for every small operation.

Initial HikariCP baseline for the selected Neon pooled endpoint:

```yaml
maximum-pool-size: 2
minimum-idle: 0
idle-timeout: 30000
max-lifetime: 300000
connection-timeout: 10000
```

The JDBC URL should use Neon's pooled endpoint for the serverless workload. `prepareThreshold=0` is not assumed to be mandatory for every driver/pooler combination; it is used only if integration testing against the selected PostgreSQL JDBC driver and Neon pooled endpoint confirms that it is required. If used, it is appended to the JDBC URL rather than applied as a domain-level rule.

Important rules:

- Use the Neon connection endpoint/configuration appropriate for serverless workloads.
- Keep database connections scoped to the application/runtime rather than treating them as permanently available resources.
- Do not assume a warm Lambda execution environment will always be reused.
- Release connections back to the pool correctly when they are no longer needed.
- Keep database transactions short and focused on the business invariant they protect.

The values above are the initial deployment baseline and should be checked against the actual database connection limit and observed workload.

---

## 6.4 Telegram Short-Polling Integration

V1 uses client-triggered Telegram `getUpdates` polling instead of a webhook or a permanently running polling thread. The authenticated customer initiates polling by selecting Verify in the banking UI. Because Telegram exposes one shared update queue for the bot, only one backend poll invocation may consume it at a time.

The poller uses `limit=100` to fetch batches of up to 100 updates. `offset` is a Telegram update-ID checkpoint, not a count of messages. For each batch, the backend filters private-chat `/start` messages and accepts a token only when it matches an active, unexpired bank-issued link challenge. Ordinary messages, malformed parameters and unknown/expired tokens are ignored.

Recognized challenge matches and advancement of the next update offset are persisted in one PostgreSQL transaction. A bounded write queue mirrors the offset and opaque first-match markers in Redis after a successful fenced commit. Redis expires the checkpoint within 30 minutes and each marker by its challenge expiry. The checkpoint cache compares database write timestamps so a late writer cannot replace a newer checkpoint with an older one. An empty poll can restore the checkpoint and still-active match markers from PostgreSQL. Provider offsets and link decisions always come from PostgreSQL. If no checkpoint exists yet, the first poll omits `offset` and processes the earliest available unconfirmed updates. The backend never uses `offset=-1` for recovery because that can discard earlier updates.

A database-backed lease serializes poll requests and permits recovery after a crashed invocation. Each API invocation drains batches only up to a fixed batch/time budget. If updates remain, the API returns a pending result and the customer may retry verification; already-committed results remain durable and are not lost. A later `getUpdates` call advances Telegram's acknowledgement using the durable
`next_offset` after the previous batch is persisted. Telegram randomizes
IDs after seven days without updates and retains undelivered updates for
at most 24 hours. After 5 days and 23 hours since the last committed nonempty
batch, omit the offset so lower new IDs cannot be acknowledged by the old
checkpoint. The next nonempty batch atomically establishes a new checkpoint,
which may be lower. A previously processed batch can reappear and matching
remains idempotent. Telegram's retention still limits what can be recovered
after an extended outage.

After a valid start token is matched, the Telegram chat ID is stored against the challenge in PostgreSQL. The Redis marker identifies the matched challenge and carries no chat ID. Only the first valid match can be associated with a pending challenge. The customer's verify request consumes the matched challenge in one transaction and sets the unique `customer.telegram_chat_id`. The challenge is single-use and expires after 30 minutes. If Redis loses the raw active token, the previous unmatched challenge is expired and a new token is generated; the database stores only the token hash. Tokens and chat IDs are never written to application logs. Telegram notification delivery remains on the existing asynchronous delivery path and does not use a second independent `getUpdates` consumer.

---

# 7. Financial Operation Architecture

Financial operations receive the strongest consistency requirements in the system.

A typical financial operation follows this general flow:

```text
Request
  │
  ▼
Authentication
  │
  ▼
Authorization
  │
  ▼
Validation
  │
  ▼
Idempotency check
  │
  ▼
Business-rule checks
  │
  ▼
Database transaction
  │
  ├── Update account effects
  ├── Create FinancialTransaction
  ├── Create ledger entries
  ├── Update branch financial positions when required
  └── Persist idempotency result
  │
  ▼
Commit
  │
  ├── Response to caller
  └── Notification initiation
```

The exact tables involved depend on the operation.

The important architectural rule is that the financial state and its accounting records are committed together in the appropriate PostgreSQL transaction boundary.

Notifications, cache updates and other non-critical side effects must not be allowed to make a successfully committed financial operation appear unsuccessful.

---

# 8. Double-Entry Accounting Architecture

Financial accounting is represented separately from customer-facing transaction effects.

The `finance` module owns permanent financial transactions, their party snapshots
and accounting. Its monetary domain value represents exact INR amounts at two
decimal places and rejects fractional rounding and unsupported precision. It
checks positive amounts and nonnegative balances independently. Financial
transaction types describe business events. Payment methods identify payment
rails when the event uses one.

The main concepts are:

```text
FinancialTransaction
        │
        ├── TransactionParty
        ├── TransactionAccountEffect
        ├── BranchFinancialMovement
        │
        └── LedgerEntry
               │
               └── LedgerAccount
```

Customer-facing account effects use:

- `DEBIT` — money left the account.
- `CREDIT` — money entered the account.

Ledger entries use accounting debit/credit semantics.

For every finalized accounting transaction:

```text
Total Ledger Debits = Total Ledger Credits
```

Operational account balances are maintained for efficient reads. The application does not rebuild the complete ledger every time a customer opens an account page.

Finance owns branch financial positions and movement history. A branch position
reads Branch Funds from its own debit-normal ledger asset. The customer deposit
position is stored separately. Opening rows start at zero, and the schema
validates that all position and ownership rows exist before a branch commits.

Organization serves Manager customer discovery and activity through JDBC
projections. Each read checks identity and the selected branch assignment
inside the same read-only repeatable-read transaction used for the projection
and counts. Discovery follows current deposit accounts. Activity joins each
posted account effect and its own participant to the reconciled branch deposit
liability entry, which preserves the original branch after relocation. Transfer
sides remain distinct even when the branch deposit position does not move.

The Manager dashboard composes the branch position, the financial movement
reader and the work-queue projection within that same kind of snapshot. Counts,
queue pages, dashboard preview and customer-detail references use one pending
work projection. Decision endpoints retain ownership of workflow validation and
all writes.

Corrections are performed using compensating/reversal financial events rather than editing finalized financial history.

The initial ledger contains a debit-normal Central Ledger funding asset and a
credit-normal system capital equity account. Both begin at zero. The asset is
the spendable position. Equity tracks the source of the simulated capital.
PostgreSQL checks that successful events have positive, balanced accounting
entries before commit and prevents changes to committed history.

---

# 9. Transaction Boundaries

Database transactions are used where multiple records must change together to preserve a business invariant.

Important examples include:

### Central Ledger posting

The internal `CentralLedgerPosting` service accepts a typed capital injection
in an existing writable transaction. It locks both accounts in ascending UUID
order and checks their eligibility under lock. It validates positive balanced
entries and checks the new positions for precision and Central Ledger underflow.
It persists the event, party, entries and historical movement and updates the
operational balances within that same transaction. The calling use case owns
commit and can include idempotency and audit effects in its unit of work.

PostgreSQL verifies positive equal debit and credit totals and the required
injection accounts and movement before commit. The event, party, movement and
entries are finalized together at commit, and subsequent database transactions
cannot append effects. A rollback leaves no financial event or balance change.
A genuine finalized failed outcome can be recorded without entries or a movement.

The Admin injection use case owns the transaction and rechecks the authenticated
actor. It locks the user account before the employee identity, claims the
owner-scoped idempotency key, then acquires the posting account locks. A successful
posting records the Admin, reason, immutable transaction reference and the two
balance snapshots in the same transaction before marking idempotency complete.
The response reads the permanent movement snapshot. Redis is outside this path.

The position API reads the maintained asset balance through JPA. Movement
history uses a parameterized JDBC join, a stable UUID tie-break and a single
repeatable-read snapshot for authorization, total count and page data. The
asset balance is read without rebuilding the history.

The Admin financial summary and branch report use parameterized JDBC queries
inside one read-only repeatable-read transaction covering the Admin
eligibility check, current positions and flow aggregates. The injected clock
provides one UTC `asOf` per response. The date window applies only to posted
events. Separate transaction and movement aggregates preserve the difference
between a financial event and its branch effects. The dedicated summary
routes require both existing HTTP opt-ins.

The financial activity feed shares that activation and snapshot policy.
The count and page use the same transaction-ID scope, with branch evidence
applied as a membership filter. Branch IDs and drill-down identifiers are
projected in bulk after selecting the bounded page.

### Funded branch creation

Organization owns this transaction. The use case locks the Admin account and
employee, claims the Admin-scoped idempotency key, then resolves and locks the
Manager account and employee in that order. Admin actor locks precede Manager
locks. These roles are disjoint. Per Manager the account lock always precedes
the employee lock. The new branch and assignment are inserted before Finance
creates the opening position and locks both ledger accounts in ascending UUID
order. Central Ledger injection follows the same ledger lock order.

Finance credits the Central Ledger asset and debits the Branch Funds asset by
the configured amount. System Capital and customer deposits are outside the
posting. In the same transaction, Organization cancels any applicable Manager
deadline and writes the immutable creation snapshot and Admin audit. Idempotency
completes with the permanent financial event ID. Deferred constraints verify
the allocation at commit and require an allocation for the final active state.
A replay requires current Admin eligibility
and returns the original result without reapplying policy, eligibility or
financial effects to the original Manager or branch.

### Branch funding requests

Organization checks the active Manager identity and selected assignment before
claiming the creation receipt, including on replay. The existing branch and
assignment locks serialize submissions and assignment changes. PostgreSQL enforces
one pending request per branch. Creation records the accepted policy version and
writes the request, audit and receipt in one transaction. Reads use an
authorization-consistent repeatable-read snapshot, with bounded pages and an
allowlisted sort.

The Admin decision transaction locks the current Admin identity and the receipt,
then the active branch and request. Finance locks the branch financial position
before locking the Central Ledger and branch asset accounts in ascending ledger
UUID order. The shared branch lock prevents lifecycle changes while retaining
the established loan and account migration order. The Central Ledger and Branch
Funds assets carry equal and opposite movements, with a permanent journal,
request link and Admin audit in the same transaction. Deferred guards reconcile
both account changes with the exact entries and movement snapshots. A shortfall
retains an audited failed attempt and the request remains pending. No funding
decision calls the loan workflow.

The branch owns the request through Manager replacement. Notification
reconciliation references the durable funding request UUID. Pending notices
remain visible while the request is pending, including after ordinary
notification expiry. Resolution releases them to normal cleanup. Delivery
configuration is separate from the funding transaction.

### Account creation

Account owns the permanent banking account identity, type, customer ownership,
branch association and lifecycle. PostgreSQL allocates the account number during
insert and enforces permanent identity and one non-closed account per customer
and type. The domain initializes an account with zero balance. Configuration
reads the two effective funding amounts together and validates each with
`Money`. Increment 17A implements this persistence foundation.

Account owns the opening transaction. It locks the user account, then the
customer, claims idempotency, and locks the eligible branch through Organization.
It determines first-ever status from account history and locks the customer's
existing default phone UPI before posting. Finance locks the branch financial
position, then all existing posting accounts in ascending ledger UUID order.
The branch position lock serializes initialization of the two deposit ledger
positions. A new customer account row is private to the transaction that inserts it.

After checking the locked Central Ledger balance, Finance invokes a narrow
opening balance port implemented by Account. Account inserts the zero-balance
identity and applies the exact opening credit. Finance persists the four
journal lines, the permanent opening reference, parties and all three
movement snapshots. Finance's dependency is on its own port, and Account
implements it. An insufficient-funds outcome records a permanent failed event
before invoking the port. Unexpected exceptions roll back the transaction.

After successful posting, UPI activates the locked reservation if it is the
customer's first opening. Account stores the original mapping flag and writes
the success audit before idempotency completes. Retained keys are resolved
after current customer eligibility and ownership are checked. A replay uses
the original record and skips policy lookup, branch locking, posting and UPI
changes. A recorded insufficient-funds outcome returns its failure after commit.

### Customer account reads and authorization

Account resolves the eligible customer and scopes list and detail projections
to that customer inside a read-only repeatable-read transaction. JDBC returns
current account balances, branch details and the active default-phone UPI
mapping in a joined projection. The page count and items share the same
snapshot. Unknown accounts and foreign accounts use the same response.

For financial activity, the reusable authorization boundary requires the
caller's writable transaction and locks the user account, customer identity and
owned account in that order. It returns an immutable snapshot for an active
account. The caller retains the locks until its transaction ends. Account
opening and a concurrent identity change serialize on the user account lock,
so eligibility is checked against the locked row before any financial work.

### Account lifecycle and default phone UPI

Customer writes lock the eligible user, customer and owned account.
Lifecycle OTP issuance, verification and consumption use the current account
generation and authentication revision. Consumption and audit commit with
the state change. Manager writes use the current branch assignment, then
lock the account in that branch. Closure decisions lock the account before
the request and recheck the deadline, lifecycle and balance.

PostgreSQL time controls suspension expiry and closure. Each customer pending
list or dashboard, Manager queue or dashboard, and Manager customer detail uses
one PostgreSQL instant for closure eligibility. Counts, pages and previews
share that exclusive cutoff within the read-only repeatable-read snapshot.
Other workflows keep their existing time policies, and dashboard `asOf`
continues to report the application snapshot time. Local scheduling
polls bounded batches and matches each account’s stored generation before
applying expiry. Closure request cleanup removes expired temporary rows.
Approval, suspension, reactivation and final closure create no ledger
postings. The permanent account and transaction history remain readable to
the owner.

Remapping locks the eligible target account before UPI. Final closure
locks the closing account before clearing its matching UPI mapping. Both
operations preserve the default phone UPI identity. Account status governs
eligibility even when a suspended or cooling account remains mapped.
Local notification reconciliation reads committed lifecycle outcomes.
Production EventBridge registration and delivery are deployment work.

Customer suspension checks incoming and outgoing pending payment schedules
against the proposed end time. Manager suspension removes affected outgoing
schedules and retains incoming schedules with their senders.
While the account is locked, suspension and closure publish
`AccountPaymentSourceCheck` synchronously. Card servicing rejects a
configured automatic-payment source, and Loan servicing rejects the EMI
source of an active loan. Closure request creation and Manager approval
perform the same source checks. These checks are separate from balances,
the funding workflow and the historical account used for loan disbursement.

### Custom UPI management

Creation and primary selection lock the authenticated customer and the owned
account before changing UPI state. The existing address uniqueness and
ownership constraints cover both UPI types. Primary selection flushes the
previous custom selection before setting its replacement. Creation replays
resolve the original owner-scoped UUID. Final closure releases custom UPI
rows under the account lock that governs lifecycle changes.

### UPI PIN

Auth owns the customer payment credential and uses the existing customer
email OTP pipeline for setup, change, and reset. A dedicated external secret
keys the HMAC input to Argon2id and the separately scoped OTP intent binding.
A short transaction locks the eligible user and customer to validate the
current PIN. Redis records failed attempts independently of any payment
transaction. The user lock serializes attempts from every PIN-protected route.

Payment verification provides in-process evidence of the customer and both
credential and authentication revisions. The financial transaction checks
current revisions under the user lock before acquiring the affected account
rows. PIN updates acquire the same user lock.

### Transfer

Account locks the eligible user and customer, then the two eligible account
rows in ascending account ID order. The customer lock serializes outgoing
limits across the customer's source accounts. Finance locks branch positions
in branch ID order before locking ledger accounts in ledger ID order.
Account balance changes use the transaction-bound capability passed by
Account to Finance. PostgreSQL checks the actual balance writes against the
two account effects, branch effects and expected journal. The financial
event, audit and replay result commit in that same transaction.

UPI and phone payments use this posting path. A phone number resolves via
its generated default address. The service reads the candidate UPI
identity, locks both accounts in order and then locks and revalidates the
UPI row. Final closure and remapping hold the affected account lock before
the UPI row. The OTP fingerprint binds the UPI ID, destination account and
PIN revision alongside the existing amount, fee and request details.

Account and limit validation errors occur before financial finalization.
Insufficient available funds reached after authorization produces a
permanent failed event with zero balance effects. An unexpected error rolls
back the event and idempotency claim, allowing a safe retry.

An applied rail fee debits the sender in addition to the principal. Fee
backing moves from the source branch’s deposit asset into the dedicated
bank-owned Transfer Fee Backing asset and the bank credits Fee Income.
Central Ledger and Branch Funds keep their existing balances.

### Mobile number replacement

A dedicated customer workflow uses the existing email OTP and rate limits.
The challenge ties consent to the original UPI mapping and the outgoing
instructions observed for deletion. Completion locks the authenticated
identity, affected accounts, the old UPI and the payment rows in that order.
It consumes the proof and updates the phone, UPI identity and scheduled-payment
deletions transactionally. V43 synchronization handles ABSENT intent outside
the transaction. Recipient matching uses the saved UPI identity and account
mapping even after the number becomes available for reuse.

### Profile review

A Manager decision locks the current branch assignment, the owning identity
and eligible branch accounts, and the request before applying a reviewed name
or address. The approval and profile update commit with the audit and
idempotency receipt. Relocation uses the same branch-to-owner lock order and
changes only the live review route. The decision audit retains identifiers and
outcome, while the request holds the proposed values and decision reason.

### Account branch relocation

Relocation holds the two branch rows, the account, both financial positions
and the deposit ledger accounts in the same transaction. For a positive
account balance, the shared posting service debits the source deposit
liability and credits its backing. It debits destination deposit backing
and credits destination deposit liability. The account branch change,
posting, branch deposit movements, relocation evidence and audit commit
together. Central Ledger funds, Branch Funds and the account balance are
unchanged. A zero balance leaves an audit trail without journal entries.

The worker reads due requests in bounded pages and rechecks the stored
window after acquiring the branch, owner, account and request locks.
Processing and completion use one database transaction. An interruption
before commit leaves the move due for another delivery. A transient lock
conflict can be skipped while the worker processes other due accounts.

The relocation transaction also reroutes pending reviews. A loan with a
selected disbursement account follows that account. Reviews without a
selected account move when the customer has no other eligible account at the
source branch. This rule applies to pending credit-card applications and
credit-limit review. Credit-card issuance and submitted branch IDs remain
historical. Existing loans retain their servicing branch, and payment
accounts, mandates, and scheduled deadlines retain their identity.

Reviewed profile changes have a branch-scoped queue. Branch transfer
reroutes eligible pending profile requests as part of the account move.
The Manager decision rechecks the current route and request deadline.
Direct, verification-only profile operations have no branch review queue.

### Branch decommissioning

Organization records a scheduled Admin request and reserves both branches with
one row per branch. Account opening, funding creation and individual transfers
share the branch lock and respect the source reservation. Other branch work
can continue until execution. A valid replacement Manager can take over during
this period, and the worker rechecks the current assignments before closure.

The bounded PostgreSQL worker leases due operations at the next 02:00
Asia/Kolkata opening. The execution window ends before 04:00. It audits missed
windows, checks the fixed 24-hour trigger limit, and recovers expired leases.
Each operation has at most three execution attempts. The worker can hold up to
200 accounts or rows of each servicing kind in a single consolidation. A
precondition or capacity failure releases the reservations for a corrected
request.

The move locks the original Admin identity, affected Manager identities in
account ID order, both branches by ID, then affected customer identities,
accounts, servicing records, financial positions and ledger accounts. The
branch rows gate new entrants and the product and money locks serialize existing
writes. The worker rechecks after acquiring locks and checks the remaining
invocation time before committing. One transaction returns operating funds,
posts the aggregate deposit transfer and relocates accounts and live servicing
work. It then ends the assignment, clears the current Manager and closes the
source. A rollback leaves the pre-move records and balances intact.

Loan servicing routes and credit review routes retain their migration evidence.
Loan origination, original mandates and schedules, credit card issuance,
submitted branches, financial history and resolved decisions remain historical.
Debit-card and closure work follow the linked account. Pending profile
review work is routed inside the same relocation transaction. Later money
and review decisions recheck current routing and product eligibility.

### Customer payment quotation and confirmation

Account resolves the same source and destination used in settlement under the
existing customer, account, UPI and workflow locks. Quote issuance evaluates
effective account status without lifecycle reconciliation and reads the effective
rail fee from the existing transfer policy. It writes only a temporary
`payment_quote` row. The quote binds the normalized instruction, payer and
resolved recipient identities, reviewed recipient name and exact pricing.
Applicable Account + IFSC routing details and scheduled source UPI identity
are also bound.

New submissions revalidate the binding within the financial transaction using
the fee selected for that posting. The OTP binding includes the submitted quote
ID through the request fingerprint. Settlement consumes the quote after
authorization and after acquiring financial locks, before recording the event.
Insufficient funds uses the ordinary failed receipt and also consumes the
quote. Schedule creation consumes its quote before writing the instruction
and retains the authorized fee ceiling for worker execution. Any rollback
leaves the quote available until it expires. Completion replays use the
existing receipt before validating the temporary quote again.

### Saved beneficiaries

Account owns saved-recipient verification, lookup and cooling. Auth owns the
purpose-bound beneficiary OTP. The customer lock serializes creation,
deletion and transfer use. Creation revalidates the recipient under its
account lock and consumes the verified OTP in the same transaction as the
new row. Eligibility is calculated from the stored 30-minute deadline.

### Money request creation and reads

Account resolves both active UPI mappings through the UPI application service.
Creation locks the authenticated user and claims the scoped idempotency key.
It then locks both customer FK references, both accounts in UUID order and the
mapping rows in UUID order. After revalidation, it commits the request, its
retained creation response and the audit event together. PostgreSQL supplies the
timestamp used with the effective validity policy.

Participant list and detail queries use a repeatable-read snapshot. The
stored deadline controls visibility on lists and the `active` flag on
details. Receiving account numbers are visible to the requester.

### Money request acceptance

Account runs PIN authentication in the existing short transaction. Settlement
revalidates the PIN and locks the authenticated payer and customer. It checks
for a retained idempotency receipt before reading the temporary request.

For a new attempt, settlement reads the proposed destination and acquires both
accounts in UUID order. It locks the original receiving UPI by stable ID, then
locks the money request and rechecks ownership and expiry. UPI deletion can
update the request through its foreign key, so the request lock follows the
UPI lock. Decline and cancellation take only the actor and request workflow
locks. Acceptance reuses the ordinary transfer limit, OTP and financial
posting path. That path locks the OTP when needed, followed by branch
positions and ledger accounts.

The transfer OTP purpose distinguishes immediate payments and acceptance by
generation and fingerprint. Key reuse, resend, challenge verification and
consumption enforce the same intent. OTP delivery starts only after the
settlement attempt rolls back. Successful posting, OTP consumption,
idempotency, audit and request deletion commit together. An invalid original
UPI commits request deletion before the API returns its conflict. A failed
transfer receipt leaves a valid request pending.

### Money request expiry

A writable request action evaluates `valid_till` against PostgreSQL time
after taking its request lock. With scheduled request cleanup off, the local
account lifecycle worker invokes `MoneyRequests.removeExpiredBatch` every 30 seconds under the direct
local Account HTTP activation. Each call removes at most 100 expired rows
with the earliest deadlines first and skips rows already locked by another
transaction. The cleanup takes only request row locks. Account, UPI,
financial and idempotency records have independent lifetimes.

The customer request cleanup runner reuses the money request deletion path
with the pass's PostgreSQL cutoff and the scheduled batch limit.

### Manager replacement

Organization owns branch and Manager assignment persistence. Branch and assignment
rows reference Auth employee IDs. Deferred database constraints validate the active
assignment, current Manager and employee lifecycle at commit. The immediate unique
index means replacement must end the previous assignment before inserting its successor.
Account security locks are independent of assignment consistency.

Replacement locks the Admin account and employee first. It then locks the
affected Manager account/employee pairs in ascending canonical account UUID
order, followed by the branch and its active assignment. The initial assignment
observation is rechecked under those locks. A changed assignment forces a fresh
transaction and observation, with up to five attempts. Branch creation follows
the same order for its single Manager. Manager branch operations lock the
authenticated Manager before the branch and assignment.

Replacement ends the old assignment and inserts its successor atomically.
The transaction applies the unexpired cancellation for the incoming Manager
and checks how many active assignments the outgoing Manager retains while
holding their identity locks. It schedules a deadline only after their final loss.

### Manager deactivation

Explicit scheduling locks the Admin and target Manager before checking current
assignments. Due processing takes the target Manager's account lock followed by
the employee lock. The internal application entry point accepts the employee
ID, schedule UUID and deadline. It rechecks the schedule and absence of active
assignments in PostgreSQL, and Auth checks the deadline against the application
clock before changing identity state. Identity changes and the system audit
commit together. V11 authentication revisions invalidate earlier refresh
credentials and challenge evidence. Existing account security locks are
preserved while the employee becomes inactive.

The opt-in local servlet timer requires explicit `local`, Organization
HTTP activation, and `apexbank.organization.manager-deactivation-local-enabled`
(`MANAGER_DEACTIVATION_LOCAL_ENABLED`, default false). Any active `test` or
`prod` profile vetoes it. The first scan starts after 60 seconds and uses a
60-second fixed delay thereafter. Auth reads up to 25 due Manager schedules
under the V24 index in deadline and employee-ID order, with no row locks.
An in-memory cursor advances after each attempt and wraps when no later row
is due. Failed rows retain their schedule for retry after wrap or restart.
The scan uses a 12-second execution budget with three seconds reserved for
the last transaction. The processor runs through its Spring proxy in an
independent READ_COMMITTED transaction for each candidate. It rechecks the
current schedule and assignments before writing employee, account and audit
state and, when eligible, V80 re-enrollment provenance. Turning the timer
off stops future polls and leaves committed transitions and on-demand
eligibility checks effective. There is no public HTTP operation or
production scheduler registration for due processing.

### Organization queries and branch details

Admin organization queries authorize the Admin and use one repeatable-read
snapshot for the count, page, and any current branch summaries. JDBC
projections bind filter values and select sorting from an allowlist, with
stable ID tie-breakers. Manager pages load their current assignments in one
batch. Branch financial amounts come directly from the Finance-owned positions.

Branch profile updates lock the Admin identity and branch in that order and
commit material name or address changes with the audit event. Manager scoped
reads authorize against the same repeatable-read snapshot as the protected
read. Manager scoped writes hold the Manager, branch, and assignment locks
through the protected operation, serializing with Manager replacement.

### Loan disbursement

Loan disbursement records and associated financial movements are committed together according to the loan workflow.

### Loan collection

Loan payment locks the source account before the loan, then locks branch positions by branch UUID and
ledger positions by their stored order. Scheduler work rechecks its observed mandate after locking the
account and loan. Each bounded task commits independently. Loan scoring uses the effective policy
after acquiring the financial locks and commits with the assessment or repayment. Failed deductions
retain their financial attempt and notification facts. External delivery can be wired separately.

The exact transaction boundary is determined by the invariant being protected, not simply by the number of service methods involved.

---

# 10. Idempotency and Retry Safety

Critical operations must be safe against duplicate requests and repeated execution.

The architecture uses two levels:

```text
Request
  │
  ├── Redis early duplicate check where useful
  │
  ▼
PostgreSQL IdempotencyRecord
  │
  ▼
Final business operation
```

Redis can reduce unnecessary repeated processing, but PostgreSQL is the final guard.

This is especially important for:

- Financial operations.
- Scheduled payments.
- Scheduled state transitions.
- Notification processing where duplicate external delivery must be controlled.
- Other critical APIs defined by the API contract.

A scheduler retry must never blindly perform the operation again. It must first verify the current database state and idempotency information.

---

# 11. Concurrency and Consistency

The application must assume that two requests can attempt to change the same business object at the same time.

Examples include:

- Two transfers from the same account.
- Two users or processes attempting to accept the same money request.
- Two managers attempting conflicting approval actions.
- A scheduled job running while a user cancels the related request.
- A branch manager being replaced while another branch operation is in progress.

Concurrency protection is therefore implemented through a combination of:

- Database transactions.
- Appropriate row locking or optimistic concurrency where justified.
- Unique constraints.
- Partial unique indexes for active-request rules where suitable.
- Idempotency records.
- Current-state validation immediately before the protected update.

The database is the final consistency boundary.

### Critical financial writes

- **Final account closure.** The expiry processor locks the account and
  rechecks the stored status, deadline and lifecycle generation. The transition,
  UPI and card consequences, and audit event commit together. Immediate and
  scheduled transfers and account-backed card and loan writes obtain the account
  lock before checking eligibility. A late worker can finalize an expired
  cooling account without permitting any posting while it was in cooling.
- **Individual branch relocation.** The due worker locks both active branches
  in ID order, then the owner, account cohort and transfer request. A posting
  committed first contributes its final balance to the move. A posting that
  waits behind the move uses current account routing after acquiring its locks.
  A transfer to an old IFSC returns the normal destination-unavailable error.
  The worker checks the stored 02:00–04:00 Asia/Kolkata window before and after
  applying the move. A rollback leaves the request recoverable for the current
  or next permitted window.
- **Branch decommission and settlement.** The worker establishes a durable
  claim and locks the recorded Admin, relevant Managers, branch pair, active
  source assignment, affected owners and source accounts before settlement and
  servicing updates. Opening, funding approval, individual relocation and
  Manager reassignment lock the same branch rows and recheck their own
  preconditions. Before closing the source, decommissioning reconciles the
  settlement and rechecks assignments and the execution window. On contention the worker can retry after
  lease expiry, or defer to the next permitted window. Account moves, deposit
  consolidation, funds return, servicing and source closure commit together.

A scheduled decommission reserves the branch pair for consolidation and
protects its source from new openings, funding requests and individual
relocations. The destination remains eligible for otherwise valid work.
Reads use the committed view while write transactions hold resource locks.

---

# 12. Scheduled Job Architecture

Production scheduling targets external invocations. The direct local profile
has in-process timers for integration work. The timers and packaged handlers
read authoritative PostgreSQL state and use the same domain guards.

```text
EventBridge Scheduler
        │
        ▼
Backend invocation
        │
        ▼
Read current state from PostgreSQL
        │
        ├── no longer applicable → stop safely
        │
        └── applicable
               │
               ▼
        idempotent operation
               │
               ▼
          PostgreSQL commit
```

Important scheduled operations include:

- Suspension reactivation.
- Account closure completion.
- Manager deactivation after the configured grace period.
- Scheduled UPI payment execution.
- Cleanup jobs for temporary records.

### Implemented invocation paths

Unless stated separately, the local timers below require `local` with
neither `test` nor `prod`. Account, Organization and Profile activation
also require their direct HTTP gates and JWT. A packaged event identifies
work for a non-web handler and is not a public HTTP route.

| Work | Local invocation | Packaged path and recovery |
|---|---|---|
| Authentication and request cleanup | Independent default-off switches. Each polls every minute after the initial minute. Request cleanup replaces the local expiry sweeps for the covered request types and payment quotes. | `AUTHENTICATION_CLEANUP` and `REQUEST_CLEANUP` use saved cutoffs and bounded passes, with minimum remaining budgets of 15 and 20 seconds. Request cleanup removes up to 25 per store per pass. Permanent financial and audit rows are outside these sweeps. |
| Suspension and closure | Account servlet poll every 30 seconds. On-demand deadline checks also apply. | Stored generations, deadlines and idempotent state transitions govern completion. Use `ACCOUNT_EXPIRY`. |
| Individual branch transfer and decommission | Servlet polls every 30 seconds. Transfers require Account and Organization activation. Decommission requires Organization activation. | `BRANCH_TRANSFER_EXECUTION` and `BRANCH_DECOMMISSION_EXECUTION` carry a planned slot. PostgreSQL gates the India-local execution window and lease recovery. Funding approval remains a separate financial operation. |
| Manager deactivation | Organization servlet opt-in, every 60 seconds, up to 25 candidates | Use `MANAGER_DEACTIVATION` for the bounded scan. |
| Scheduled UPI payment | Default-off Account servlet poll every 30 seconds, up to 50 missed and 50 due IDs | `SCHEDULED_PAYMENT` carries the payment UUID. `SCHEDULED_PAYMENT_RECOVERY` reconciles execution and synchronization intent within the stored retry horizon. The local poll itself does not register a provider schedule. |
| Cards | Account servlet debit expiry every 30 seconds and credit maintenance every 60 seconds by default | `CREDIT_CARD_MAINTENANCE` covers credit expiry, billing rollover, due-date auto-pay, overdue assessments and reward expiry. Due-day and committed outcome checks prevent duplicate posting. |
| Loans | Account servlet application expiry, origination recovery and collection every 30 seconds | `LOAN_ORIGINATION_RECOVERY` and `LOAN_COLLECTION` retry from persisted work. Collection uses India-local slots, bounded reads and per-candidate transactions. Application expiry is separate from repayment. |
| Recovery mail | Recovery-enabled servlet, every second, with separate customer and employee worker switches which default to true behind default-off HTTP activation. The direct `test` profile can use disposable mail. | Claimed delivery intent is rechecked against current eligibility and its deadline. |
| Notifications and Telegram | Opt-in notification reconciliation and delivery poll every five seconds, and cleanup every minute. Notification scheduling can use `local` or `test` without `prod`. The separate opt-in SNS publisher also polls every five seconds. | Email and Telegram SQS handlers use distinct queues, persisted attempts and leases, and partial-batch failures (up to ten records). The consumer requires local/test opt-in or the Phase 3A production gates. Customer Telegram link polling is request-driven with a durable checkpoint, separate from notification dispatch. |
| Photos and profile review | Profile servlet cleanup every 30 seconds with the photo cleanup opt-in. Legacy profile request expiry uses the same cadence when request cleanup is off. | Provisional and retired photo objects have fenced cleanup. Profile requests stop being actionable at their deadline. |
| Statements | Separate minute ticks for generation and maintenance, with per-feature switches defaulting off | `STATEMENT_GENERATION` and `STATEMENT_MAINTENANCE` dispatch with invocation budgets. Recovery and delivery follow the stored windows below. |
| Audit exports | Organization servlet opt-in, every five seconds | Persisted export and delivery state is separate from retained audit rows. |

The executable JAR and scheduled-jobs ZIP are built by Maven.
`.mvn/DeploymentArtifacts.java` validates contents and exercises packaged
statement, authentication cleanup and request cleanup dispatch in an isolated
application context. Deployment and live provider verification remain outstanding.

The statement worker uses the next India-local generation slot and claims
work during the following 24 hours. PostgreSQL row locks and expiring tokens
govern claim, finalization and cleanup. A repeatable-read Spring JDBC
cursor streams successful financial account effects for the owned selection.
PDF and CSV share the same row model and enforce the 5,000-effect and 4 MiB
limits. PDF uses PDFBox with its bundled font.

The non-web handler accepts exactly `{"type":"STATEMENT_GENERATION"}` or
`{"type":"STATEMENT_MAINTENANCE"}`. Each invocation scans a bounded batch
using stored due times and checks the remaining invocation and lease budget
before external work. The direct local profile has separate minute ticks.
For demand dispatch, use the persisted eligible slot and immediate
maintenance after verified upload or accepted resend. See the [matrix](#production-worker-inventory).
The original 24-hour execution limit still applies.

The generation worker commits an upload intent containing the storage
destination, key, expected size and SHA-256 checksum of the final rendered
bytes before issuing a conditional PUT. Upload confirmation and recovery
after a lost acknowledgement verify the exact fetched bytes against that
persisted checksum and validate their destination, key, MIME type, binding
metadata, size and format. Recovery examines the original intent before
allocating a new opaque key. A confirmed mismatch fails the work before
submission. Transient storage failures keep the existing bounded retries.

Downloads, resend preflight, and both initial and resend attachment
retrieval perform the same verification. The verified bytes are the bytes
returned or attached. Downloads recheck ownership, expiry and artifact
identity after the read. Cleanup uses the exact stored destination and key,
including for corrupted and legacy objects with a complete binding.
Abandoned intents retain the two-minute quarantine beyond their upload
lease. Cleanup confirms deletion before metadata and its checksum can be
purged.

Initial attachments and resends have separate delivery attempts. Immediately
before SMTP submission the delivery transaction checks the eligible owner,
selection and V84 email revision, then commits the send intent. An explicit
temporary rejection can retry after one and then five minutes, for at most
three attempts. Uncertain acceptance or a lost lease after starting
submission is terminal and ambiguous. Email can change after the final
database check, and an SMTP acceptance can precede a crash before it is
recorded. The workflow cannot guarantee exactly-once delivery. A failed
resend preserves the original file and cooldown. After the customer and
statement locks are acquired, the API checks fresh time before a new
enqueue. Expiry must be strictly more than 105 seconds away, allowing for
the nominal 60-second maintenance interval plus 10 seconds for storage
and 35 seconds for SMTP. This admission rule provides a scheduling
opportunity. Pending receipts can coalesce and authorized retained receipts
can replay without a new send. Workers use the actual 45-second processing
budget with a strict lease deadline capped by file expiry. Retries must
fit their delay and processing budget. Maintenance retires impossible
queued work and resolves expired leases according to submission state.

R2, SMTP and Redis calls run outside database transactions. Redis expiry
uses the database deadline. PostgreSQL governs ownership, the stored key,
the deadline and the checksum. Redis only caches address and cooldown
information. V98 preserves legacy metadata with a null checksum. Legacy
content fails closed, and cleanup remains available for exact bound keys.
For planned upgrades, pause new generation requests, drain existing work
and let downloadable artifacts expire where practical, then replace all
statement writers together. No external schedules are installed. Production statement HTTP requires authenticated ingress.

The scheduler itself is not treated as the source of truth. If a schedule fires late, twice or after a related request has been cancelled, the backend must safely evaluate the current database state.

### Scheduled UPI payment execution

`ExecuteScheduledPayment.execute(UUID scheduledPaymentId)` is the internal
entry point. It owns a transaction per invocation. The operation observes
immutable routing keys, then locks the source user, source customer, both
accounts by UUID, original UPI rows by UUID and the schedule. Finance locks
branch positions by branch UUID and ledger accounts by ledger UUID. Posting
uses one transfer policy snapshot and checks PostgreSQL time and shared
daily usage at the posting boundary after the financial locks. The same
source customer lock serializes scheduled, immediate and Money Request
transfers. A pre-posting business rejection commits terminal audit and
removal. An unexpected failure rolls back processing for retry.

Cancellation and source-identity cleanup lock the affected schedules in
their own transactions. UPI deletion and final closure acquire account and
UPI locks before locking all affected schedule rows in UUID order, including
incoming FK targets. Cleanup deletes the appropriate outgoing schedules.
The incoming rows retain the original identities for execution validation.
Mobile-number replacement locks the owner and affected accounts and checks
outgoing schedules on the old default UPI. With explicit confirmation it
removes those schedules through `ScheduledPaymentLifecycle` and retires the
old UPI in the same transaction. The mobile-change confirmation code is
separate from custom UPI deletion.

The servlet local poller requires the `local` profile, active customer
account HTTP support, and explicit
`apexbank.account.scheduled-payment-local-enabled=true`. It checks every
30 seconds and processes up to 50 missed and 50 due instructions per pass.
Tests can call the internal entry point directly with the local poller
disabled. There is no execution HTTP route.

V43 records Scheduler registration and removal intent in the same
PostgreSQL transaction as each instruction insertion or deletion. When AWS
integration is enabled, the HTTP path attempts synchronization after a new
creation or customer cancellation commits. Failure leaves durable work for
recovery and preserves the committed HTTP result. OTP verification only
verifies the challenge. A retained creation replay returns the original
response without attempting another registration. Automatic lifecycle
removals and terminal execution are reconciled by recovery.

The Scheduler worker claims a 90-second lease and checks the revision and
remaining lease before calling AWS outside the database transaction.
Registration uses `payment-<UUID>` and verifies the existing configuration
on a create conflict. The one-time UTC expression rounds up to a minute
boundary when needed. The schedule uses automatic deletion after completion,
flexible windows off, a 600-second maximum event age and three delivery
retries. Its payload has only `type: SCHEDULED_PAYMENT` and
`scheduledPaymentId`. The recovery payload has only
`type: SCHEDULED_PAYMENT_RECOVERY`.

Cancellation fences the old revision and preserves the outstanding lease.
A worker that observes a stale registration result makes absence pending
again. A timed-out create can still complete after the client has returned,
its lease has expired, or the process has terminated. Recovery rechecks
absence at or after 15 minutes past the execution deadline and keeps the
confirmed absence record for seven days. An external creation that completes
after the final observation can leave an orphan, including after record
cleanup. Scheduler and Lambda retries may also deliver old events.
PostgreSQL prevents these events from posting a cancelled, expired or
already completed instruction. The reconciliation horizon is finite.

The dedicated non-web handler validates the input JSON and dispatches to the
existing use cases. Recovery interleaves up to ten due, expired, registration
and deletion operations per invocation and performs one bounded cleanup pass
when time permits. It stops admitting work when the Lambda context reports
75 seconds or less. Recovery continues independent categories after a failed
step, then reports a sanitized invocation failure if any admitted operation
failed. Successful steps commit independently. An idle pass succeeds. A
failed payment execution is deferred for one minute when time and PostgreSQL
availability permit. Recovery orders eligible attempts by the later retry
time for deferred rows, allowing later instructions to move forward even if
the next invocation runs after the deferral expires. Individual payment
delivery independently checks the original execution window. Overlapping
passes can still contend for the same payment. Batch size, lock waits and
remaining time limit throughput, especially during an outage or a backlog.

Individual execution requires more than 45 seconds
before starting, including a second check after cold startup. These budgets
are admission checks. Database lock, statement, transaction, driver and
AWS API timeouts bound individual waits. Lambda termination and delayed AWS
side effects remain possible. Scheduler invokes Lambda asynchronously, so
Lambda's function retry settings also need deployment review.

AWS integration is disabled by default. The adapter, handler, recovery and
both archive layouts are implemented and tested locally. Local notification
reconciliation handles committed outcomes. AWS deployment and live
delivery verification, including bounded recovery and external
notifications, remain Phase 16 work.


### Credit-card purchase boundary

Submission and review lock the branch before the applicant and their
accounts. A Manager's current branch assignment is checked in the same
transaction as the review. Approval writes the card, its initial open
cycle, and the decision together. Issuance creates no financial event.

Purchases serialize on the customer and card rows before locking the open
cycle and the ledger positions. PIN counters are checked before the
financial transaction. The card's authorization revision and operation
fingerprint bind any OTP proof consumed during posting. A purchase cannot
use a cycle once its India-local statement date has arrived.

The purchase transaction applies the credit balance before increasing
receivables, updates the billing cycle, and records the ledger, audit and
idempotency result. Credit-card purchases create no account or branch
deposit effects.

### Credit-card billing and repayment

The open cycle records new principal and charges net of credits applied
before billing. Each statement freezes its own collectible amount and
minimum due. The opening-outstanding snapshot is for display. Cards
reconcile to the sum of remaining principal and charges across their cycles.
Payment and reward allocations reduce principal before charges within a
cycle. Repayment starts with the oldest billed obligation. Rewards can
also settle the open cycle before creating a card credit balance.

Manual debits lock the customer, source account, card, cycles, branch
financial position, then ledger accounts in UUID order. Automatic debits
observe the selected source, lock that account, lock the card, then recheck
the selection and target cycle. Billing, assessments, and reward settlement
lock the card before its cycle and lot records. The transaction that checks
an account suspension or closure owns the source account lock, which also
serializes payment-account selection.

V54 stores automatic attempts and assessments on the billed cycle. There
is one automatic attempt on the India-local due date. A job first reaching
an unpaid statement after that date records a missed window and does not
initiate a late debit. For a delayed assessment, the backend reconstructs
principal and payments as of the cutoff from the immutable allocations.
Interest and late fees post to the open cycle. Assessment records the
statement's Trust Score outcome in the same transaction as charges and
audit. It uses the frozen statement amount, total paid before the cutoff
and the minimum-due outcome. Qualifying reward allocations contribute to
the paid amount.

Assessment locks the card and its cycles before reading cutoff policy
history, posting any charges and locking the customer score. The score
operation acquires no card or account locks. Closing an eligible card
before cutoff leaves an indexed due check for each positive statement
already settled in full. Maintenance locks the closed card and queued
cycle in the same order, records the score at cutoff and clears the due
check atomically. Committed minimum-due misses are eligible for notification
reconciliation. Billing and Trust Score history remain durable independently
of delivery.

The `CREDIT_CARD_MAINTENANCE` event handles statement rollovers,
due-date attempts, assessments, closed statement score checks, and
expiry. The Lambda and local worker call the same use cases. PostgreSQL
deadlines and completion records are
authoritative. The job processes due-day repayments first and scans
pending work in pages of 100 ordered by deadline and resource ID. Each
financial candidate commits separately. Failures leave that candidate
eligible for a later invocation while the scan continues through unrelated
work. A pass stops admitting work before the invocation deadline and uses
PostgreSQL transaction, statement, and lock timeouts. An incomplete pass
signals a failure to the caller. Recover pending work from its deadline and durable queue receipt.
The old three-hour cron is withdrawn pending review of retry coverage.
Purchase processing can close elapsed cycles
before posting in the current one.


---

# 13. Notification Architecture

The inbox stores one notice per durable event, recipient and type. Each
external channel has its own delivery row. Customers and employees see their
own inbox. A branch-scoped Manager item requires the current assignment.
Read state lives on the inbox row and has no effect on delivery.

### Event matrix

Audience is evaluated when reconciliation creates the notification. Each
security or financial notice creates a mandatory email delivery. The titles
and bodies use fixed templates. The inbox may link to a relative application
path which performs its own access checks.

| Committed outcome | Audience | Type and sensitivity | Durable identity |
|---|---|---|---|
| Password change or recovery completion, UPI PIN update, primary email or mobile replacement | Account owner | `PASSWORD_CHANGED`, `UPI_PIN_CHANGED`, `EMAIL_CHANGED`, `MOBILE_CHANGED` · security | Typed audit row UUID per successful change |
| Nickname, preferences, profile photo, profile request decision | Customer | `PROFILE_CHANGED`, `PROFILE_REQUEST_DECIDED` · security | Typed audit row UUID per actual mutation or review |
| Telegram linkage or unlinkage | Customer | `TELEGRAM_LINKED`, `TELEGRAM_UNLINKED` · security | Typed audit row UUID. Link confirmation also binds to the committed Telegram destination revision. |
| Suspension, reactivation and closure decision or completion | Customer | `ACCOUNT_SUSPENDED`, `ACCOUNT_REACTIVATED`, `ACCOUNT_CLOSURE_DECIDED`, `ACCOUNT_CLOSURE_COMPLETED` · financial | Typed audit row UUID per transition |
| Transfer completion, transfer decline with a durable failed transaction | Distinct customer owners for success, source owner for failure | `TRANSACTION_SUCCESS`, `TRANSACTION_FAILED` · financial | Financial transaction UUID and typed participant rows |
| Money request creation, approval, decline, cancellation or destination invalidation | Payer on creation, affected counterparty on resolution | `MONEY_REQUEST_CREATED`, `MONEY_REQUEST_RESOLVED`, `MONEY_REQUEST_RECIPIENT_INVALID` · financial | Typed audit row UUID per transition. It retains the audience if the request is deleted. |
| Scheduled creation, success, failure, missed execution, changed recipient or removal | Sender. A distinct receiver gets the committed transfer notice on success. | `SCHEDULE_CREATED`, `SCHEDULE_SUCCEEDED`, `SCHEDULE_FAILED`, `SCHEDULE_MISSED`, `SCHEDULE_RECIPIENT_INVALID`, `SCHEDULE_REMOVED` · financial | Typed audit row UUID and schedule UUID. The schedule can be deleted in the same business transaction. |
| Card purchase or payment success or decline, minimum due missed, automatic source unavailable | Cardholder | `CARD_PURCHASE_SUCCEEDED`, `CARD_PURCHASE_FAILED`, `CARD_PAYMENT_SUCCEEDED`, `CARD_PAYMENT_FAILED`, `CARD_PAYMENT_OVERDUE`, `CARD_PAYMENT_SOURCE_UNAVAILABLE` · financial | Financial transaction UUID for posted attempts, typed audit row UUID for billing and unposted automatic outcomes |
| Loan payment success or decline, overdue assessment, failed automatic collection, application decision or revised offer | Borrower or applicant | `LOAN_PAYMENT_SUCCEEDED`, `LOAN_PAYMENT_FAILED`, `LOAN_PAYMENT_OVERDUE`, `LOAN_COLLECTION_FAILED`, `LOAN_APPLICATION_DECIDED`, `LOAN_OFFER_REVISED` · financial | Financial transaction UUID and repayment row for success, typed audit row UUID for the committed decline, installment/slot outcome or review |
| Branch transfer review, completion or terminal failure | Customer | `BRANCH_TRANSFER_DECIDED`, `BRANCH_TRANSFER_COMPLETED`, `BRANCH_TRANSFER_FAILED` · financial | Typed audit row UUID per decision or execution result |
| Funding request pending or decided | Eligible Admins and responsible Manager with current branch authority | `FUNDING_REQUEST_PENDING`, `FUNDING_REQUEST_RESOLVED` · financial | Typed audit row UUID plus permanent funding request UUID. Admin notices are pinned only while the request is pending. |

Debit-card purchase validation, PIN or balance rejections occur before
posting and leave no durable purchase to notify on. Persisted credit-card
declines and failed transfers can generate a notice. A transient deferral
does not produce a notice until a durable outcome is recorded.

UPI PIN change notices are emitted after successful setup, change or reset.
Failed PIN attempts and throttling remain audit-only. Previously mistyped
attempt and block audits are excluded from reconciliation, and eligible
delivery workers suppress any queued notice tied to those exact audit IDs.
Existing inbox history and messages already accepted by a provider remain
as recorded.

### Recovery and retention

The ledger supplies immutable transfer and repayment identities. For
workflows whose rows can change or disappear, the existing audit write
carries a typed communication outcome and internal recipient/reference UUIDs.
Reconciliation reads those fields directly. It does not interpret audit
reason, state JSON, transaction descriptions, OTP events or provider data.

Each source has an indexed transaction-ID/UUID cursor and a PostgreSQL
snapshot lower bound that holds the cursor behind any potentially late
commit. A pass examines up to 32 outcomes per source. The cursor,
notifications and delivery rows commit together in their own transaction.
A failed pass retains its checkpoint, and restart resumes from that
checkpoint. An old open database transaction can delay scan progress.
The migration initializes the cursors at rollout so older business history
does not generate notices. The cursor persists when inbox records expire.

Creation snapshots the retention days and eligible destination revisions.
Financial and security email ignores optional preferences. A linked,
opted-in customer can receive a generic Telegram link confirmation bound to
that exact link revision. Marketing email eligibility uses the existing
marketing preference, and the event matrix includes no marketing producer.
Optional preference changes affect eligibility, while existing notices
retain their content and expiry. The sender checks active identity, current
branch authority, destination revision and optional opt-in immediately
before provider submission. Changing an address or chat never redirects
queued work. Email and Telegram proof messages use the existing auth flows.

When an Admin notice is pinned, its inbox visibility survives expiry and
Manager replacement. The delivery still observes its original deadline and
is suppressed if the request has been decided. Cleanup holds a durable
schedule row while deleting up to 250 expired notices and cascading their
deliveries. The stored expiry becomes authoritative again after a decision.

### Local delivery and external adapter contract

Inbox HTTP, reconciliation, delivery, and cleanup are independent opt-ins in
direct local or test operation. Production excludes the HTTP routes and local timers. External dispatch uses the Phase 3A settings. The local email worker uses the existing
`EmailSender` with loopback SMTP for Mailpit. Optional Telegram delivery
requires a separate switch and an installed sender. There is no default
Telegram sender. See the [local flags](../README.md#local-notifications).

`NotificationDelivery` exposes the same claim and submission path for the
local worker and external adapters. The queue payload from
`reservePublication(Channel)` contains only the delivery ID and lease
owner. Carry the channel separately and pass the result of SNS submission
to `completePublication`. The channel-specific SQS consumer calls
`acknowledgeQueued(Channel, Receipt)`. An early receipt can acquire ownership before
publication completion. Stale receipts and prior owners cannot submit or
complete a newer attempt. The PostgreSQL delivery row remains the retry
source after a receipt is handled. Adapters should acknowledge a handled
or stale receipt, and allow retry if a database operation cannot settle it.

Claims use `FOR UPDATE SKIP LOCKED`. Publication and send leases last one
minute, and an accepted publication allows three minutes for receipt.
Publication has a five-attempt budget, provider submission a three-attempt
budget, and backoff starts at 30 seconds. The caller bounds the provider wait
at 12 seconds. `SENT` means acceptance by the final provider, which is
independent of delivery to the device or inbox. Losing a provider response
or a completion acknowledgement can result in another external submission.
The delivery records this uncertainty and retries within the same budget.

Telegram verify updates `customer.telegram_chat_id`, reads the new
`notification_telegram_revision` and records `TELEGRAM_LINKED` in the same
transaction. A completed unlink invalidates pending link challenges and
the delivery revision. Actual unlinkage records `TELEGRAM_UNLINKED`.
The only optional Telegram text is a generic confirmation of successful
linkage for a currently opted-in customer and the original destination.

### Dormant AWS notification adapters

The SNS publisher uses `NOTIFICATION_AWS_PUBLISHER_ENABLED` and
`NOTIFICATION_AWS_TOPIC_ARN`. The standard topic carries the raw JSON
envelope `version`, `channel`, `deliveryId` and `leaseOwner`. The last two
are opaque UUIDs used to fence the reservation. Configure message-attribute
filtering on `channel`, raw delivery, one standard SQS queue per channel
and a dedicated DLQ for each queue.

Use the root classes in the existing Lambda archive.

| Channel | Handler | Queue setting |
|---|---|---|
| EMAIL | `com.apexbank.modules.notification.infrastructure.queue.EmailNotificationHandler::handleRequest` | `NOTIFICATION_AWS_EMAIL_QUEUE_ARN` |
| TELEGRAM | `com.apexbank.modules.notification.infrastructure.queue.TelegramNotificationHandler::handleRequest` | `NOTIFICATION_AWS_TELEGRAM_QUEUE_ARN` |

Keep event source mappings disabled until a separate deployment. The
handlers require `NOTIFICATION_AWS_CONSUMER_ENABLED=true` and an approved
direct local/test configuration without `prod`. Use only disposable
settings for verification. The Telegram handler also requires
`NOTIFICATION_TELEGRAM_DELIVERY_ENABLED=true` and an active bot. Keep general
local delivery off when exercising the queue workers. Use a batch size up to 10,
`ReportBatchItemFailures`, a Lambda timeout of at least 60 seconds and
queue visibility of at least six times the Lambda timeout plus the batch
window. The handler starts a receipt only with at least 30 seconds
remaining and requires 45 seconds for a cold application start. Use
queue redrive with a bounded receive count such as five. Configure a
queue policy allowing delivery only from the designated SNS topic.
Scope the publisher's role to `sns:Publish` on that topic and each
consumer's role to receive, delete and obtain attributes only from its
designated queue. Do not add a second Telegram polling consumer.

Malformed or wrong-queue records remain eligible for SQS redrive. Valid
records held by a stale lease or already settled acknowledge without
submission. Work that was never admitted or whose database operation
failed is returned as a partial batch failure. A successfully handled
provider retry is recorded in PostgreSQL and acknowledges the receipt.
A later publisher sweep can replace a stranded publication lease. Its
new owner fences any delayed copies, including a later DLQ redrive.
Provider rejection ends the delivery. After a 429, the stored due time
honors the supplied delay within the configured bound and normal retry
budget.

---

# 14. Authentication and Authorization Architecture

Authentication identifies the user. Authorization determines what the authenticated user is allowed to do.

The architecture follows:

```text
Request
  │
  ▼
Authentication
  │
  ▼
Authenticated identity + role
  │
  ▼
Authorization
  │
  ▼
Business operation
```

Authorization is enforced on the backend.

Role checks alone are not always sufficient. Some operations also depend on:

- Customer ownership.
- Branch ownership/work scope.
- Account state.
- Manager assignment.
- Request state.
- Product eligibility.
- Financial rules.

The frontend may hide unauthorized controls, but this is only a usability measure and never a security boundary.

Session management uses a two-token stateless JWT model:

- **Access Token:** 5-minute JWT kept in frontend memory and sent via `Authorization: Bearer <access-token>`.
- **Refresh Token:** 2-hour JWT kept in an `HttpOnly` session cookie containing `userId`, a unique `tokenId` and the durable authentication-state revision. The cookie is host-only (no `Domain` attribute), `Secure`, `HttpOnly`, uses `Path=/api/v1/auth`, and omits `Max-Age` and `Expires`.
- **Refresh enforcement:** The approved session design validates the authoritative account revision and atomically claims refresh token identifiers in Redis for their remaining lifetime. Redis unavailability prevents renewal and prevents logout from reporting revocation.

## 14.1 JWT Authentication Foundation

The JWT foundation uses Spring Security OAuth2 Resource Server
and its managed JOSE/Nimbus dependencies for cryptographic
signing, verification and bearer authentication.

### Token contracts

| Property | Access token | Refresh token |
|---|---|---|
| Signing algorithm | HS256 | HS256 |
| Lifetime | 300 seconds | 7200 seconds |
| Issuer | apexbank | apexbank |
| Audience | apexbank-api | apexbank-session-renewal |
| Subject | Internal user account UUID | Internal user account UUID |
| Token purpose (`token_use`) | access | refresh |
| Additional claims | role | userId, tokenId, authRevision |

Both token types contain `iss`, `aud`, `sub`, `iat`, `exp`
and `token_use`.

Access tokens contain exactly one business role:
`CUSTOMER`, `MANAGER` or `ADMIN`.

Refresh tokens contain a `userId` matching the subject
a cryptographically generated UUIDv4 `tokenId`, and a positive integer
`authRevision` matching the authoritative account revision at issuance.
They do not contain a business role.

Tokens are signed, not encrypted. Passwords, password hashes,
OTP values, login identifiers, contact information and other
unnecessary personal information must not be included.

### Signing keys and activation

JWT functionality is explicitly enabled through:

- `JWT_ENABLED`
- `JWT_ACCESS_SIGNING_KEY`
- `JWT_REFRESH_SIGNING_KEY`

JWT functionality is disabled by default.

When enabled in a servlet application, both signing keys
must contain exactly 32 independently generated random bytes,
encoded using canonical standard padded Base64.

Missing, blank, malformed, incorrectly sized or identical
signing keys cause application startup to fail.

There are no default signing keys or fallback secrets.

Signing keys must be provided through environment configuration
or an approved secret-management mechanism and must never be
committed to source control.

For local development, generate each signing key independently
using `openssl rand -base64 32`.

JWT infrastructure is not activated in the non-web First Admin
bootstrap process, even when JWT configuration is enabled.

### Validation and authentication

Token validation enforces:

- HS256 signatures using the appropriate token-specific key.
- The expected JWT header type.
- The correct issuer, audience and token purpose.
- The exact permitted claim set for the token type.
- Canonical, non-nil user account UUIDs.
- Valid issuance and expiration timestamps.
- Exact token-specific lifetimes.
- Zero clock-skew tolerance.
- Valid business roles for access tokens.
- Matching subject and userId claims for refresh tokens.
- Valid UUIDv4 refresh token identifiers.

Tokens exceeding 4096 characters are rejected.

Only access tokens may authenticate protected HTTP requests.
Refresh tokens cannot be substituted for access tokens.

HTTP bearer credentials are accepted exclusively through the
Authorization header. Query parameters, form parameters and
cookies are not used as access-token authentication sources.

Malformed or duplicate Authorization headers are rejected.
Conflicting existing authentication contexts are also rejected.

Authentication remains stateless. Missing or invalid
authentication produces the centralized HTTP 401 response.
Insufficient authorization produces the centralized HTTP 403
response.

Role-based route restrictions and method-level authorization
remain enforced without implicit role inheritance.

The existing registration and OTP HTTP activation conditions
remain independent of JWT activation.

### Application boundaries

The authentication module owns token issuance and refresh-token
validation through the `TokenOperations` application contract.

JWT implementation details remain inside the authentication
module's security infrastructure.

Shared security configuration integrates the Spring Security
authentication components without depending on authentication
module implementation classes.

The immutable `AuthenticatedIdentity` contract exposes the
verified internal user account UUID and business role to
authorized application components.

Other business modules must not depend on JWT cryptographic
implementation classes or directly issue authentication tokens.

### Employee identity and organization policies

Auth owns employee identity and exposes a Manager summary with employee and
account statuses kept separate. It resolves the account ID from the employee
ID and acquires the account lock before the employee lock. Manager assignment
eligibility requires an active account and an eligible employee lifecycle.
A scheduled employee is eligible strictly before the stored deadline.

Auth's Manager lifecycle transitions participate in the caller's transaction.
Organization callers must check active assignments under the same locks and
own the scheduling instance and audit record. Reassignment cancels an
eligible Manager's deadline. The due identity transition preserves an existing
account security lock and makes the employee inactive.

Configuration owns the policies for positive initial branch funding and the
Manager deactivation grace period. Finance and Configuration share the exact
INR `Money` value type. Typed policy reads fail closed when a required value is
unavailable. Organization provisioning
and interactive operation depend on the approved employee authentication and
initial credential-delivery workflows.

### Confidentiality and observability

JWT credentials, signing keys, encoded payloads, signatures
and sensitive identifiers must not appear in operational logs
or authentication error responses.

JWT issuance failures, validation failures and bearer credential
rejections produce sanitized structured operational events.

Security-specific Logback appender filters suppress sensitive
OAuth2 and Nimbus diagnostics and Spring Security TRACE/DEBUG
events, including when logger levels are explicitly overridden.

Existing request trace correlation and centralized error
handling remain in effect.

### Authentication-state revision

V11 establishes a positive monotonic PostgreSQL `user_account.auth_revision`.
The revision is advanced transactionally when authentication-relevant account or
related identity state changes. See Database §3.1 for the precise mutation rules.
The credential-verification snapshot and process-local verified evidence compare
this revision as well as their existing state checks, including after an
intervening change that restores the former values. No credential-derived
fingerprint is persisted in challenge context.

The authentication email resolver uses the customer application boundary for
customer primary email and the employee identity for Manager/Admin email.
It rejects missing/ineligible identities and malformed destinations. Its caller
must acquire the authoritative account lock first. LOGIN issuance, resend,
internal verification and consumption lock account before challenge and compare
the durable revision, role, current eligibility and authoritative destination.
The `LoginInitiationService` orchestration remains in `application.login` and
uses the narrow `LoginOtpOperations` boundary. Its credential evidence interface
has only one production implementation, the verifier's privately constructed
`VerifiedIdentity`; ArchUnit enforces the dependency direction and implementation
ownership. Customer PostgreSQL JSON context stores version, revision and role.
Employee LOGIN version 2 adds the employee UUID resolved under the account lock.

Customer login uses the existing effective customer OTP settings. Manager/Admin
login OTP policy is disabled unless explicitly configured through trusted
`apexbank.auth.login.employee-otp` properties: `enabled`, `length`,
`validity-duration`, `max-attempts`, `consumption-duration` and `resend-cooldown`.
When enabled, all values are required and validated through `OtpPolicy`. Missing
employee policy fails closed, with no fallback to customer settings.
Increment 16A adds `apexbank.auth.employee-security` for deployment-owned
settings, including employee login admission, invitation validity
and digest key, and the limits for subsequent protected employee actions.
The policy requires the local or test profile, login and protected OTP settings.
Production employee HTTP activation requires a separate decision.

Login entry points fix the allowed audience before consulting account state.
They use dummy verification for unknown or out-of-audience identities. Employee
credential checks reserve and settle both global and employee capacity in a
single Redis script call per phase. Both scopes share a Redis hash slot and
use distinct HMAC key domains. Redis validates both groups before writing
either, including validating that both reservations belong to the current
failure windows. Admission and settlement occur outside the database
transactions. As with global admission, a technical failure leaves reserved
capacity charged until the relevant windows expire. Employee OTP issue,
verification and resend also enforce their dedicated limits together with the
corresponding global counters, in a separate HMAC key domain. Verification and
resend apply trusted-IP and reference admission before challenge lookup and
charge account-level limits before acquiring database locks.

Challenge creation and audit are atomic; valid reuse/rotation is serialized by
the account and challenge locks. Invalidated stale challenges are removed with
an audit record and their old cache entry is invalidated after commit. Password
verification, mandatory Redis admission and SMTP run outside the PostgreSQL
transaction. After cache publication, a short transaction rechecks the committed
binding and code generation before SMTP. A stale/superseded challenge suppresses
submission. A concurrent identity mutation during the external SMTP call cannot
be excluded without holding locks across the network; stale OTPs cannot verify
or be consumed, regardless of eventual email delivery.

The login password defensive boundary is 4096 UTF-16 code units and valid
Unicode; it is distinct from customer password creation policy. First Admin
bootstrap shares this bound while retaining its nonblank requirement. Existing
credentials created beyond the bound or with malformed Unicode may require an
approved administrative recovery procedure; do not truncate or normalize them.

### Admin provisioning step-up

A dedicated Admin boundary requires a current employee bearer and re-verifies
the Admin password under both global and employee credential limits before
issuing a purpose-specific challenge. Password matching and mandatory Redis
admission run outside PostgreSQL transactions. Locked account and authoritative
destination state are checked again before issue. The post-commit delivery
guard rechecks the durable binding and current OTP generation before SMTP.

The binding protects the Admin, normalized request fingerprint, intended role,
idempotency-key digest, and current pending generation for a reissue. Only the
dedicated Admin OTP routes may verify or resend these purposes. Account locks
precede pending and OTP locks. When the Admin and target account both exist,
account locks are acquired in canonical UUID order.

The final provisioning workflow calls the transaction-mandatory authorization
boundary inside its PostgreSQL transaction. The boundary checks current Admin
eligibility before the scoped idempotency check. A matching replay skips the
business callback. A new request verifies and consumes its exact bound proof,
applies the business callback, and completes idempotency in the same transaction.
The boundary handles proof and durable effects without contacting Redis or SMTP
inside that transaction.

### Manager and Admin provisioning

The two protected POST routes fix the target role and use the same identity
normalization as step-up. Redis applies the deployment's protected submission
limits to the Admin identity and trusted client IP before PostgreSQL work.
The creation callback writes the inactive account and employee, the pending
marker and the invitation digest, then records the Admin's action. The
authorization boundary commits proof consumption and the employee result
reference with those changes. A replay uses that reference to return the same
creation snapshot.

A new request generates a one-time setup credential for post-commit SMTP.
SMTP failure or an ambiguous result leaves the committed identity pending.
The creation response confirms the commit and replay performs no delivery.
Pending Managers remain excluded by the existing assignment eligibility check.

### Credential establishment and reissue

Acceptance charges the trusted client IP and invitation reference in Redis
before database lookup. It checks the digest before Argon2 work and checks it
again under account, employee, pending-marker and invitation locks. Invitation
consumption, password and eligibility updates, and audit commit together.
Auth reads the Manager grace duration through the Configuration application
service and uses the existing employee schedule operation and V24 trigger.
Organization owns assignment and deactivation processing. It rechecks Manager
eligibility and current assignment in the same transaction as a protected branch
operation. Assignment cancels the initial grace schedule and advances the
authentication revision. A refresh issued before that change becomes stale.

Reissue uses the same target account and employee locks before pending and
invitation locks. It consumes exact reissue proof, advances the generation and
changes the open invitation in a single transaction. Acceptance and reissue
can therefore commit only one effect against the previous generation.
Authentication cleanup selects expired invitations with `SKIP LOCKED` and
retains permanent identities, pending markers and audits.

### Employee password change

The employee HTTP routes use a distinct OTP purpose, the protected employee
policy, and the existing global and employee admission budgets. The current
password checker shares the protected login verification path. The password
binding covers the exact new value and authoritative employee identity,
including the current authentication revision. It is rechecked under account
and OTP locks after Argon2 hashing outside the transaction. The password
update consumes the proof and records audit atomically. V11 invalidates
prior refresh credentials and revision-bound challenges. Ordinary stateless
access-token expiry remains five minutes.

### Atomic second-factor completion

`LoginCompletionService` uses the login-only `LoginOtpOperations` boundary.
Mandatory distributed verification admission and advisory cache lookup precede
PostgreSQL locking. Under the account-before-challenge lock protocol, the
existing verifier revalidates the durable LOGIN binding and current policy.
Only a fresh PENDING-to-VERIFIED transition invokes consumption and the trusted
login action inside that transaction. The action updates `last_login_at`, writes
`LOGIN_SUCCEEDED` as an actor audit on the user account, and uses `TokenOperations`
for local signing. OTP verification/consumption audits and the actor audit commit
with the account update. Incorrect-code accounting commits before rejection;
any failure of successful completion rolls back its database changes and returns
no tokens. No tokens are returned before transaction commit. Active-cache
invalidation occurs outside the committed transaction; cache lookup failure may
fall back to PostgreSQL only after mandatory admission succeeds.

The durable code generation and binding, not the advisory cache or reference,
authorize the operation. Current role-specific attempt and consumption policy is
applied; the issued code's hash and stored expiry remain authoritative. A prior
VERIFIED or CONSUMED challenge is rejected, and a lost response after successful
commit requires fresh login. This revision binding does not provide immediate
revocation of already-issued stateless JWTs.

`RefreshTokenCookie` in `auth.api.security` builds the host-only session cookie
`apexbank_refresh_token`, with `Secure`, `HttpOnly`, `SameSite=Lax` and
`Path=/api/v1/auth`, no Domain, Max-Age or Expires on issuance. Clearing uses the
same attributes and Max-Age=0. Public customer login and current identity use a
separate disabled-by-default switch with local/test and direct-connection guards.
Shared customer resend checks the persisted purpose after early IP admission.
Customer and employee completion and resend enforce their respective audiences
under the account lock before changing OTP state. Employee HTTP activation
requires the employee security and OTP policies alongside JWT, login, OTP and
sessions in a direct local or test environment. The authentication filter chain
opens only the explicit employee routes. Only the completion endpoint can turn a
LOGIN challenge into credentials.

### Session rotation and revocation

`SessionService` enforces Redis-backed admission keyed by HMAC of the trusted
client address before decoding the refresh JWT. A Redis script atomically claims
a rotation or revokes the presented identifier. The Redis key holds a single
state until the signed token expiry. Scripts use the existing Lettuce replay
filter and reject unexpected Redis state.

A successful Redis claim determines the only rotation attempt allowed for a token.
After it succeeds, a PostgreSQL transaction locks the account, checks the current
revision, role, eligibility and token expiry, and signs both credentials locally.
Account writes protected by the same lock serialize with this validation. A
credential-state change after validation makes the resulting refresh credential
stale. Network calls happen outside the transaction, and credentials are released
after commit. An ambiguous Redis response, later failure, or lost response
can require fresh login.

Logout blocks only the presented identifier. If revocation wins the Redis race,
renewal fails. If rotation already claimed the identifier, logout cannot revoke
its successor. Existing stateless access tokens can remain valid for five minutes.

Redis data loss, eviction, or failover that loses acknowledged writes can remove
blocks before JWT expiry. Production activation requires verification of
persistence, eviction policy, failover and clock synchronization. Session
operations require opt-in for direct local/test access or authenticated production
ingress. Session HTTP and registration keep separate switches. The session controller requires a custom
header, checks browser origin and fetch metadata, and rejects ambiguous refresh
cookies. It relies on the standard bearer filter when a bearer credential is
present. The logout decoder verifies the signed identity of expired credentials
for client-side clearing only. The renewal decoder continues to enforce expiry.

---

### Primary email change challenges

The authentication application locks the owning user account before locking
any email-change challenge. PostgreSQL allows one pending or verified
email-change challenge per account across both purposes. Starting the same
target returns the existing stage and its expiry. An incompatible live target
is rejected. An expired challenge, or one invalidated by a change to the
authoritative identity, can be replaced with a fresh current-email challenge.

The first challenge binds the owner, customer association, role, revision,
current email, and normalized target. A correct current-email OTP verifies
and consumes that challenge and issues the new-email challenge in one
PostgreSQL transaction. Its tamper-evident context binds the new challenge to
the consumed first-stage reference and the same authorization. The binding
remains verifiable if cleanup removes the consumed record. Incorrect codes
commit their attempt count without creating a second stage.

Both stages require distributed admission and compare cached verification
against the locked PostgreSQL row. Code generation for the second stage is
admitted before the verification transaction. SMTP submission runs outside
the transaction after a fresh check of the account, binding, and code
generation. After failed delivery or a lost first-stage response, the same
target can be restarted to recover the new-email challenge metadata. Explicit
resend can rotate a pending code after cooldown while preserving the original
expiry and attempt count. Verified challenges are never rotated.

Completion locks the account, customer, and new-email challenge in that
order. It requires a live verified challenge bound to the same customer,
original email, target, and authentication revision. The customer email write,
OTP consumption, and actor audit commit together. PostgreSQL's case-insensitive
unique index resolves competing claims. The V11 trigger advances the revision,
and the managed account is refreshed after the customer write. New OTPs use
the current primary email, and refresh credentials from the earlier revision
are invalid. Stateless access credentials retain their original expiration.

The HTTP flow requires explicit opt-in, JWT and OTP activation, and direct
local/test connections. The shared challenge router requires a customer
bearer and a same-origin browser request for email-change purposes.

### Customer recovery

The recovery workflow validates and normalizes the submitted identifier. Redis
charges IP and identity scopes before any customer lookup. A PostgreSQL advisory
lock serializes issuance and resend for the bound recovery identity. A candidate
account is locked and rechecked against its current eligibility, identifier
and authoritative email before issuing a real challenge. Missing and ineligible
identities use synthetic challenges with the same response fields and expiry
policy. Initiation reuses a current challenge. Customer and employee resend
apply the same cooldown and metadata rotation to pending eligible, stale and
synthetic challenges. Resend marks a stale owned challenge as suppressed under
the challenge lock, including during cooldown. The marker blocks delivery and
verification on subsequent requests. At the cooldown boundary, suppressed and
synthetic challenges rotate a non-deliverable verifier and publish the committed
rotation through the existing Redis cache path. Cached matches remain advisory
to PostgreSQL, which checks suppression before allowing verification.

OTP email submission runs after commit, with a pre-dispatch check of the
generation, account revision and destination. SMTP failures preserve the accepted
response. Real and synthetic workflows can have different latency because of
identity reads and SMTP. Recovery HTTP requires its own opt-in in a direct
local or test environment.

Verification and reset lock the recovery identity, then the account and the
challenge. They check the persisted purpose and owner, current eligibility,
authoritative destination, revision and keyed identity binding. Password reset
hashes the password between two transactions and repeats the locked checks before
updating the account, consuming the challenge and recording the audit event.

Forgot User ID verification consumes the challenge and inserts one durable email
intent in the same transaction. The worker claims a bounded batch with PostgreSQL
leases, rechecks eligibility and revision, then submits SMTP outside the
transaction. An intent expires with the verified challenge and permits up to
three submission attempts. A timeout or crash after SMTP accepts the message can
cause duplicate submission. An identity change after the final database check
can race with SMTP acceptance. The local/test worker polls only when recovery
HTTP is activated. Future scheduled jobs can invoke `RecoveredLoginIdDelivery.processBatch()`.

### Employee recovery

The separate default-off employee recovery opt-in uses the employee HTTP
activation predicate. Initiation charges global and protected client and
identifier counters before resolving an account, then charges the protected
account counter when the account is known. Resend and verification charge
global and protected IP and reference budgets before loading the challenge.
Reset uses the global recovery limits and protected submission budgets.
Normalized identity counters apply to persisted decoys and real challenges.

Employee recovery purposes have versioned bindings to the employee, owning
account, current role, stored destination and authentication revision.
Issuance, rotation and verification serialize on the recovery identity, then
lock the account and challenge. The account lock follows the existing protocol
for employee mutations. The current Manager deactivation deadline is exclusive.
OTP email submission rechecks eligibility and the code generation after
commit. Password reset hashes outside the transaction between two locked
checks and consumes the proof, writes the credential, advances the revision,
and records audit atomically.

The existing bounded login-ID worker handles employee intents when employee
recovery is active. It checks the consumed purpose, employee, account, role,
stored destination, revision, and deadline before SMTP. The same lease, retry,
SMTP race, and cleanup semantics apply as for customer delivery.

### Manager re-enrollment

The completed due transition records provenance in the deactivation transaction
after flushing the employee and account changes. The marker carries the
completed schedule UUID and resulting authentication revision. The activation
workflow locks the Admin account before the Manager account and employee.
Assignment writers acquire the same Manager locks, which serialize the
no-current-assignment check with assignment and due deactivation. The
Manager eligibility query also checks current identity and pending state.

The Admin step-up fingerprint includes the normalized reason. Its binding
includes the Admin's current employee identity and revision plus the Manager's
identity, revision, and deactivation generation. Successful activation consumes
the verified proof and provenance, rotates the credential and access generation,
and commits the pending instance, invitation digest, outcome, and audit.
Matching authorized replays return the stored result without issuing mail again.

Re-enrollment invitations use the existing post-commit mail transport.
The sender rechecks the pending and invitation generations before submission.
Acceptance against that same pending generation starts the current grace
deadline and records completed reactivation. Reissue advances the invitation
generation under the same account and pending locks. After re-enrollment,
Manager access claims carry the current access generation and authorization
checks it with the live account state. The generation check is independent
of JWT timestamps and ordinary password changes.

### Expired authentication data

`AuthenticationDataCleanup.runBatch` uses one UTC cutoff and one READ COMMITTED
transaction per invocation. It deletes up to the requested limit of 100 rows
per store. Expiry indexes support selection, and `FOR UPDATE SKIP LOCKED`
leaves rows held by foreground requests or other workers for later runs.
The idempotency batch precedes OTP deletion, consistent with registration's
lock order. A challenge with a remaining recovery delivery intent stays in
place until the intent can be deleted within its own batch. Invitations run
last. Audit history is permanent, and Redis OTP cache entries expire through
their own TTL.

Registration replay lasts until its stored deadline independently of the
OTP row. If cleanup removes an expired idempotency record between a conflicting
insert and the replay lookup, that request returns an idempotency conflict
without executing the operation. Once an owner-scoped record has been removed,
a later use of the key is a new request and must satisfy that operation's
own business preconditions. Other operations sharing the idempotency store
also retain their own persisted replay deadlines.

The scheduled runner locks a PostgreSQL singleton with `FOR UPDATE SKIP LOCKED`
and reads the current cleanup policy after acquiring the lock. On first use
it waits for today's configured India-local hour. Later slots are anchored
to the last completed local date and spaced by the current interval. After
a gap the runner claims the latest due slot. The first batch fixes the
pass's UTC cutoff to the actual claim time. A full batch persists the slot
and cutoff for continuation. A short batch in all stores advances the completed
slot and clears active progress. Deletes and progress commit together in one
READ COMMITTED transaction per tick.

The existing scheduled-job handler accepts the single-field event
`{"type":"AUTHENTICATION_CLEANUP"}`. It publishes a typed application event
with a live remaining-time supplier. The handler checks for at least 15 seconds
both before and after obtaining the application context. The runner checks
again immediately before beginning its five-second transaction. A database
failure propagates from the handler so a later eligible tick can retry.
An opted-in local servlet scheduler uses the same runner once a minute.
The activation flag defaults to false. Use explicit local or test activation or the production handler allowlist.

### Scheduled customer request cleanup

The account application layer owns the request cleanup runner and its
independent PostgreSQL progress row. It calls the money, closure and branch
transfer application services, the public customer application boundary
for profile changes, and payment quotation cleanup. The shared typed event
carries a live time supplier.
The handler validates the one-field `{"type":"REQUEST_CLEANUP"}` event and
checks for 20 seconds remaining before and after getting the application
context. The synchronous listener checks again before starting one
five-second READ COMMITTED transaction with a local statement timeout.

The transaction skips a locked progress row, reads current policy and
claims the latest eligible Asia/Kolkata slot. The first batch freezes two
UTC microsecond cutoffs from PostgreSQL and the injected application clock.
The PostgreSQL cutoff applies to money requests, closure requests, and
payment quotes. The application cutoff applies to approval-stage branch
transfers and pending profile changes. Each deletion scan is capped at 25 rows in deadline and
ID order. Expiry audits for deleted branch and profile rows share the
transaction with deletion and progress. A full batch in any store leaves
the same slot and both cutoffs for a later invocation. A short batch across
all stores completes the pass even if some request rows were locked.

`REQUEST_CLEANUP_ENABLED` defaults false. Production requires the handler allowlist. Only opted-in local servlet processes
without test or prod tick automatically, once a minute without any HTTP
route dependency. Opt-in suppresses the local request and quotation sweeps
while the lifecycle worker still expires suspensions and finalizes closures.
Submission-time cleanup and stored-deadline checks keep their existing
locks and clocks. Funding and its notifications, loans, cards, payment,
lifecycle, statements, authentication, invitations, notifications,
idempotency and photos remain outside this worker.

### Authenticated password change

Before Argon2id work, the service admits the request through distributed IP and
account scopes. The eligible customer and current password are checked on both
submissions. The challenge binds the proposed password to the account, revision,
authoritative email and a versioned HMAC domain scoped to its unique reference.
Verification holds the account lock before the challenge lock. Completion
rechecks the credential evidence and challenge after hashing the replacement
outside the transaction. Challenge consumption, password mutation and the
audit event commit together. The existing database trigger advances the
authentication revision.

---

# 15. OTP Architecture

OTP challenges are durable in PostgreSQL while Redis provides the active fast path.

```text
OTP generation
      │
      ├── PostgreSQL challenge
      │
      └── Redis active OTP
```

On verification:

```text
Verification request
      │
      ▼
Redis active challenge
      │
      ├── valid → continue
      │
      └── invalid/expired → reject
```

The durable PostgreSQL challenge remains the authoritative challenge record and is cleaned up according to the OTP lifecycle.

A supported resend checks cooldown against the last code issuance. During
cooldown it reuses metadata without submitting mail. After cooldown it
rotates the code on the same pending row, preserves the challenge ID,
original expiry, failed attempts and binding, and invalidates the old
code. Redis rate-limit enforcement remains mandatory. See API §28.11 for
the supported routes and audiences. Response timing comes from the locked
challenge and the effective purpose-specific policy. The issued digit count
is persisted with the verifier, while the resend deadline uses the current
cooldown and stored last issuance. A cooldown result reports reuse. Public
recovery does not expose delivery, and Redis retains its existing role in
verification.

OTP values must never be written to application logs.

The backend decides whether a protected operation requires OTP verification, including when a transfer exceeds the active Admin-configured OTP threshold. If a verified `verificationChallengeId` is not supplied, the backend creates and sends a purpose-bound challenge and returns the required challenge state. The frontend only presents the verification flow and resubmits the operation after verification; it does not make the security decision.

---

# 16. API and Domain Boundaries

The backend should expose domain-oriented APIs rather than exposing database tables directly.

For example:

```text
Frontend
   │
   ▼
Account API
   │
   ▼
Account application/service logic
   │
   ▼
Account repository
   │
   ▼
PostgreSQL
```

The frontend should not know how a transfer is represented internally across:

- FinancialTransaction
- TransactionAccountEffect
- LedgerEntry
- BranchFinancialMovement

It should receive a stable API response that represents the business result.

Similarly, database schema changes should not automatically become API contract changes unless the externally visible behaviour actually changes.

Detailed endpoint definitions belong in the API contract documentation rather than this architecture document.

---

# 17. Security Architecture

Security is treated as a backend responsibility first.

Core principles:

- HTTPS is used for client-to-backend communication.
- Passwords are stored using strong adaptive hashing.
- Authentication credentials and tokens are not logged.
- OTP values are not logged.
- Card secrets are protected at rest.
- Ordinary debit and credit card APIs display masked identifiers. Dedicated
  credential disclosure is covered below.
- Card PINs are never stored in plaintext.
- Backend authorization is mandatory for protected operations.
- Customer ownership and branch scope are verified server-side.
- Input validation is performed on the backend even when the frontend validates the same input.
- Sensitive information is not returned unnecessarily through APIs.
- Audit records are separate from normal application logs.

The project does not claim PCI compliance or real banking regulatory compliance.

## Customer card credential disclosure

The card module owns reveal eligibility and credential preparation.
Authentication supplies the current Customer identity, authentication
revision, expiry and session reference, and checks revocation through Redis.
The existing OTP service issues or resends a purpose-specific email code,
verifies it, then authorizes a separate final submission. The proof binds
the authenticated user and customer, session, auth revision, exact card,
product, field, security generation, request fingerprint and attempt UUID.
Debit proofs also bind the linked account lifecycle marker. Revalidation
and generation checks protect against state changes, including block and
unblock between requests.

The writable final transaction acquires the existing customer and card
locks, including the account lock before the debit card lock. PostgreSQL
time governs effective card expiry. The transaction checks the verified
proof, prepares one credential, consumes the proof, records the successful
disclosure audit event and commits before the controller returns it.
Cryptographic, authorization or audit failures prevent a success response.
There are no ledger, balance, rewards, notification or idempotency writes
from disclosure. OTP issuance and verification retain their usual
security audit and email behavior.

PostgreSQL stores OTP state and bindings, the existing authenticated number
envelope, and each card's immutable CVV key version. Number disclosure
authenticates the AES-GCM envelope against its original card and owner
associated data. The simulation-only CVV uses HMAC-SHA-256 with a separate
configured key, a domain and format version, product, card UUID and issued
expiry. Rejection sampling yields a three-character ASCII digit string.
Key selection uses the card's assigned historical version. A missing
version fails closed. Derivation does not require the full card number.

Redis enforces the session and OTP protections and admits at most five new
reveal attempts per customer in a rolling 15-minute window. The bounded
counter uses the Redis clock and a keyed identifier derived from the
authenticated customer identity. PostgreSQL locking distinguishes new
attempts from repeats before charging the independent quota. Missing
security infrastructure fails the protected workflow closed.

Disclosure DTO string representations are redacted. The success audit event
carries the actor, card UUID, action and timestamp through the existing
audit recorder. There is no credential payload in audit, Redis, notifications,
caches or replay snapshots. Temporary plaintext buffers are cleared where
possible. Java Strings and HTTP serialization buffers do not provide
guaranteed erasure. The HTTP responses use no-store. The 30-second display
and clearing behavior in API §94.1 are the client's responsibility.

The debit-card module owns card state. PostgreSQL protects the unique
current-card relationship and stores the policy values applied at issuance.
Card-number encryption authenticates the card and account identifiers as
associated data. A separate HMAC key supports number uniqueness, and a
card-bound, peppered input feeds the shared Argon2id encoder for card PINs.
Card writes lock the authenticated owner and linked account before locking
the card. PIN management and purchases use one Redis attempt counter per
card. Concurrent checks
serialize on the card lock. A database rollback leaves the Redis count
intact and Redis failures deny PIN operations.

Reversible debit-card blocking, unblocking, and usage-control edits use
the same owner, account and card lock order as activation and PIN
management. Servicing OTP evidence is bound to the action, request and
card revision. Consuming the proof, updating the card and recording the
audit event share one transaction. Unblocking leaves the Redis PIN
attempt counter intact.

Limit changes, permanent blocking and replacement use the same card
lock. The Manager decision holds the branch authorization, then locks
the linked account and card before validating the request and policy.
Manager reads use the current account branch in a repeatable-read
snapshot. Final account closure synchronously deactivates the card in
the account lifecycle transaction. The local expiry worker takes the
account lock before the card lock. Each operation also checks the stored
card expiry against server time.

Purchase settlement keeps the owner, account and card locks through
commit. Finance then locks the branch deposit position and the required
ledger accounts in the same order as existing postings. The final
posting timestamp determines the business month. The account lock
serializes the monthly aggregate with other debits, closure and
replacement. The balance, deposit position, balanced ledger, purchase
event, audit and idempotency receipt commit together with any consumed
OTP evidence. Card history reads the exact card identifier, while
monthly usage reads successful purchases by the immutable account
association. Both use permanent financial records.

---

# 18. Logging and Audit Architecture

Application logging and audit logging have different purposes.

```text
Application activity
       │
       ├── CloudWatch application logs
       │
       └── AuditLog for security/business history
```

### Application logs

Used for:

- Debugging.
- Operational investigation.
- Error diagnosis.
- Performance investigation.

Application logging uses SLF4J 2, Lombok `@Slf4j`, and the Spring Boot-managed
Logback configuration in `src/main/resources/logback-spring.xml`. Shared logging
infrastructure resides in `shared/logging`; feature services own their operational
business events. No additional logging dependency or direct CloudWatch client is
required.

- `local`: UTC text console output and append-only active `logs/apex-bank.log`,
  with size-triggered gzip rollover (default 10 MB, five archives). No calendar
  rollover. Directory and threshold are configurable through
  `APEXBANK_LOG_DIRECTORY` and `APEXBANK_LOG_MAX_FILE_SIZE`. The threshold is not
  an absolute byte cap. Logback's deprecated fixed-window policy is used for
  pure size-based rotation; revisit when a supported equivalent is available.
- `prod`: Spring Boot Logstash JSON to stdout; no file appender. Lambda/CloudWatch
  collection and 30-day recommended retention are deployment responsibilities.
  Configure and verify a UTC JVM timezone at deployment. The administrative
  bootstrap command retains its existing human-readable CLI output/exit codes.
- `test` and default: console only; test wins over prod, prod wins over local.
  Logging tests isolate file output in temporary directories.

Use stable event, operation and outcome fields, plus duration, error code and
exception class where useful. HTTP request completion records a safe method,
framework route template (or `UNRESOLVED`), known status, elapsed monotonic time,
and existing trace correlation. One completion event is emitted per request;
handlers attach safe error metadata instead of repeating request logs. If an
exception escapes the chain before the container sets a status, the status may
be omitted. Async completion/dispatch correlation is supported; arbitrary async
worker tasks are not automatically given MDC context.

Commit-dependent success events are emitted in transaction after-commit
callbacks. SMTP submission means the mail sender accepted the submission, not
that a recipient received it. Existing audit writes and business transactions
remain authoritative and unchanged. Cache fallback remains advisory; rate-limit
unavailability still fails closed.

Never log request bodies, raw URLs/query strings, credentials, authorization
headers, cookies, passwords or hashes, OTPs/verifiers, idempotency keys/digests,
registration context, personal identifiers, raw exception messages or SQL/bind
values. CR/LF in text messages/key-value fields are neutralized. Production JSON
omits stack traces. Known JDBC diagnostics are fail-closed filtered to SQLState
and named, allowlisted schema constraints; JDBC URL and Redis reconnect categories
are suppressed. Revisit the allowlist when migrations add constraints. Do not
assume this targeted filter sanitizes every message from arbitrary third-party
libraries: review new integrations and test confidentiality at their boundaries.
The existing API accepts syntactically valid client trace IDs for compatibility;
callers must not use sensitive values as trace IDs. Server-generated-only trace
IDs would require a separate API decision.
### Audit logs

Used for:

- Important administrative actions.
- Sensitive business changes.
- Approval/rejection actions.
- Configuration changes.
- Other auditable operations.

Audit records use a generic `entity_type + entity_id` reference so one audit table can cover different domain objects without creating many nullable foreign keys.

Sensitive values should not be copied into logs merely because they are available to the application.

The Admin audit module uses the existing Auth eligibility service and Audit
recorder. Admin search reads bank-wide metadata from `audit_log` within one
repeatable-read view. Detail applies explicit historical value allowlists.
Audit exports use a bounded PostgreSQL selection and an atomic acceptance
receipt. The direct local worker is opt-in and validates the sealed projection
without writing a file. Eligible requester checks and the download
authorization audit commit before the servlet streams the UTF-8 response.
Expiration applies independently of worker progress. Export processing has
no object storage or scheduled deployment dependency.

---

# 19. Failure Isolation

A failure in one supporting service should not unnecessarily bring down the entire system.

Examples:

| Component | Failure behaviour |
|---|---|
| Redis | Cache miss/fallback where possible; financial truth remains in PostgreSQL |
| R2 | Profile-picture/object operation may fail; unrelated APIs continue |
| Email provider | Email delivery retries through SQS; financial operation remains successful |
| Telegram provider | Telegram delivery retries through SQS; other channels continue |
| Notification queue | Financial operation remains independent; failed messages move through retry/DLQ handling |
| EventBridge invocation | Scheduled operation can retry safely because database state is authoritative |
| Frontend | Backend remains authoritative and independently deployable |

PostgreSQL failure is different because PostgreSQL is the system's business and financial source of truth. Operations requiring it should fail rather than silently invent or approximate financial state.

---

# 20. Data Consistency Rules

The following boundaries are fixed architectural rules:

```text
PostgreSQL
└── Business and financial truth

Redis
└── Cache / rate limit / short-lived accelerator

R2
└── Binary objects

Frontend
└── Presentation and client-side state
```

No supporting service may silently become an alternate source of truth.

In particular:

- Account balances are not authoritative in Redis.
- Transaction history is not authoritative in the frontend.
- Financial records are not reconstructed from notification records.
- Scheduled jobs do not become authoritative because EventBridge has a schedule.
- Object storage does not become the source of customer/profile business data.

---

# 21. Deployment Architecture

The [production HTTP ingress](#production-http-ingress) supersedes the former rewrite and framework forwarding design.

```text
Frontend repository
        │
        ▼
      Vercel

Backend repository
        │
        ▼
AWS deployment
 ├── API Gateway HTTP API
 ├── Lambda
 ├── EventBridge Scheduler
 ├── SNS
 ├── SQS + DLQs
 └── CloudWatch

External managed services
 ├── Neon PostgreSQL
 ├── Upstash Redis
 └── Cloudflare R2
```

The backend repository is the canonical location for system-level documentation.

The frontend repository should contain focused frontend documentation rather than maintaining a second complete copy of backend architecture and requirements.

---

# 22. Environment Separation

The project should keep deployment configuration separate from application code.

Environment-specific values include things such as:

- Database connection details.
- Redis connection details.
- R2 credentials/configuration.
- Notification provider credentials.
- JWT/authentication configuration.
- AWS resource identifiers.
- External service endpoints.

Secrets must not be committed to Git.

The exact V1 environment strategy can remain simple because this is a solo project. A practical setup is to maintain separate development and production configuration values without introducing a large configuration-management platform unless the project later needs it.

---

# 23. Cost and Resource Strategy

**Deployment blocked.** ₹0 applies after credits and trials. Forecasts, alarms,
usage dashboards and budgets cannot enforce it. The only approved demonstration
uses existing local resources, disposable PostgreSQL 17, Redis, Mailpit and
fake AWS, storage, Telegram and clocks. Never upgrade or route to a paid fallback.

### Thirty-day model

These are illustrative workloads, not measurements. Thirty days contain
2,592,000 seconds. Count all accounts, retries, other projects and retained
data when assessing quotas. A disabled local demo consumes zero cloud resources.
The following hypothetical live examples assume no ambient probes.

| Resource | Empty system for 30 days | Small synthetic example over 30 days |
|---|---|---|
| Work | Zero rules firing, schedules created, worker starts or HTTP traffic | One statement with resend, one scheduled payment and one two-channel notice. Assume 20 HTTP starts and 20 worker starts including 8 Scheduler deliveries (one direct payment, seven via queue), 17 wake receipts total and two notification consumers. Include deletion, sync recheck, retention and stale receipts in those starts. More deadlines increase counts. |
| Lambda | 0 GB-s | At 2 GiB, 60 s initialization plus 5 s work on every start, 40 × 2 × 65 = 5,200 GB-s. With 45 s initialization, 4,000 GB-s. A failed 180 s invocation adds 360 GB-s. Ten hypothetical cold preparations add 10 starts, 10 schedules and 1,200 GB-s at 60 s each. Actual preparation count is zero. |
| PostgreSQL | No active compute after any prior five-minute tail. Stored rows remain. | Union the actual SQL activity intervals extended by five minutes each. At most 40 disjoint 65+300 s windows in this example, 4.06 active hours or 1.014 CU-h at 0.25 CU (8.11 at 2 CU). Ten isolated preparations can add 1 hour at 60+300 s each. Budget 100 MB existing data plus 10 MB growth and 50 MB database egress. |
| Redis, logs and traffic | No commands or new logs. Existing storage, log retention and artifacts remain. | Assume 25 commands/start = 1,000 commands and 5 MB keys. At 20 KiB/start, 800 KiB logs before indexing, alarms and queries. Assume 20 MiB external traffic plus DB traffic. Count TLS, retries, downloads, inter-region traffic, gateway and artifact transfer separately. |
| Queues and SNS | Zero messages and publishes. Three active mappings can still poll as below. | 19 messages × send, receive and delete = 57 small requests plus polling, retries, visibility changes and DLQs. Two channel publications and two matching deliveries. Count payload chunks and unfiltered subscriptions separately. |
| Objects and mail | Existing object and deployment storage persist. | One 1 MiB object for one day ≈ 0.000033 GiB-month, one PUT, assume six GETs and one DELETE. Three SMTP messages (initial, resend, one notice) plus one Telegram send. Add OTP mail, MIME expansion, retry traffic and orphan retention if applicable. |

Three standard queue mappings at two concurrent long polls each with full
20 s waits model 3 × 2 × 129,600 = **777,600** empty receives. At five each,
1,944,000 receives exceed the million allowance by 944,000, before traffic.
These are scenarios, not bounds. Shorter waits or configured concurrency can
increase usage. See [Lambda scaling](https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-scaling.html)
and [SQS polling](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/best-practices-setting-up-long-polling.html).
A retry adds a receipt, compute, logging and possible provider operations.
A dead-lettered message may retain data and incur redrive costs. Payment schedules
auto-delete and may require explicit cancellation and a final absence check.
Budget schedule create/get/delete calls and failed registrations separately from invocations.

### Provider limits to recheck before any decision

* [Neon Free](https://neon.com/docs/introduction/plans) is preferred. The published plan lists 100 CU-h, 1 GB Postgres storage and 5 GB public transfer per project per month, five-minute scale to zero and up to 2 CU. Exhaustion can suspend compute and miss deadlines. Verify the actual account's allocation and never upgrade. [Supabase Free](https://supabase.com/kb/faqs/platform/free-postgres-for-side-projects) has 500 MB per project and can pause inactive projects. Migration would require PostgreSQL version, connection pool, transaction, backup and wake tests. It is unapproved.
* [Upstash Free](https://upstash.com/docs/redis/overall/billing) lists 500,000 monthly commands and 10 GB bandwidth. Check data size, inactivity and rate limits. Exhaustion can block security operations. Keep fail-closed behavior. Paid plans meter use.
* [Lambda](https://aws.amazon.com/lambda/pricing/) lists 1M requests and 400,000 GB-s monthly. Include [billed initialization](https://aws.amazon.com/blogs/compute/aws-lambda-standardizes-billing-for-init-phase/). [Scheduler](https://aws.amazon.com/eventbridge/pricing/) lists 14M monthly invocations. [SQS](https://aws.amazon.com/sqs/pricing/) and [SNS](https://aws.amazon.com/sns/pricing/) each list 1M standard requests. [CloudWatch](https://aws.amazon.com/cloudwatch/pricing/) lists 5 GB logs. Delivery, metrics, encryption, storage, network, S3 deployment objects and other account usage can be billable. [API Gateway](https://aws.amazon.com/api-gateway/pricing/) introductory allowances and the six-month AWS Free Plan are time limited. Pay-as-you-go overages disqualify this stack.
* [R2 Standard](https://developers.cloudflare.com/r2/pricing/) includes 10 GB-month, 1M Class A and 10M Class B operations monthly, with billable excess. No approved permanently capped SMTP, hosted frontend or outbound messaging arrangement is established. Keep local fake storage, local UI, Mailpit and fake messaging. Replacing managed queues with an always-on self-hosted broker adds hosting, durability and operational obligations. No provider switch is authorized.

## 23.1 Runtime and Performance Considerations

The serverless runtime introduces a few practical considerations that should influence implementation without changing the business architecture.

### Cold starts

Spring Boot on Lambda can have a startup cost when a new execution environment is created. The project should first measure actual behaviour rather than introducing native compilation or other optimization infrastructure prematurely.

### Request duration

Synchronous APIs should perform only the work required to produce their response. Long-running or retryable external work should use the asynchronous architecture where appropriate.

### Database access

Database queries should be kept focused and indexed according to real access patterns. Core transactional writes use Spring Data JPA, while multi-filter history searches, statement generation reads and cross-table summary views use Spring JDBC DTO projections to keep memory consumption and query execution fast inside Lambda. A Lambda-based backend does not remove the need for careful database design.

### Caching

Redis should be introduced only for reads or short-lived operations where repeated database access creates a real benefit. Cache invalidation must never be allowed to corrupt authoritative data.

---

# 24. Scaling Approach

The system uses services that can scale without requiring the application to maintain its own server fleet.

The first scaling priority is correctness, not maximum throughput.

If usage grows, scaling should happen in this order:

1. Identify the actual bottleneck.
2. Measure database, Lambda and external-service behaviour.
3. Optimize the relevant query or operation.
4. Add a cache only where repeated reads justify it.
5. Adjust service capacity/limits where necessary.
6. Introduce additional architecture only when a real problem requires it.

The project does not introduce microservices, Kubernetes, Kafka, DynamoDB or other infrastructure simply because they are common in large systems.

The V1 backend remains one modular Spring Boot application.

---

# 25. Why This Is a Modular Monolith

Although the application is deployed as a Lambda-based serverless backend, the business system remains one modular backend application.

Conceptually it contains modules such as:

```text
Backend
├── Identity / Authentication
├── Customer
├── Accounts
├── Transfers / Payments
├── UPI
├── Cards
├── Loans
├── Branches
├── Manager Operations
├── Admin Operations
├── Notifications
├── Statements
├── Audit
└── Configuration
```

These modules communicate inside the same application and share the PostgreSQL database through clearly defined domain responsibilities.

This is preferred over microservices for V1 because:

- The project is maintained by one developer.
- The domain is already large enough without adding deployment complexity.
- Financial consistency is easier to manage inside one application and database.
- Separate services would add operational overhead without a clear benefit at the expected scale.

The code should still maintain module boundaries so individual areas remain understandable.

---

# 26. Architectural Decisions and Explicit Non-Goals

The following choices are intentional.

| Decision | Reason |
|---|---|
| PostgreSQL as source of truth | Strong relational consistency and suitable financial data model |
| Hybrid Spring Data JPA + Spring JDBC | JPA handles transactional writes, locking and entity state cleanly; Spring JDBC handles dynamic multi-filter searches, cross-table read models and bulk statement reads without Criteria API complexity or persistence-context memory overhead |
| Lambda backend | Low operational overhead and suitable for a low-cost project |
| API Gateway HTTP API | Simple public HTTP boundary |
| Redis as accelerator | Useful for caching, rate limiting and OTP without becoming financial truth |
| EventBridge Scheduler | External reliable scheduling trigger without a permanent process |
| SNS + SQS | Decoupled notification delivery and retry handling |
| Separate notification queues | Failure isolation between delivery channels |
| R2 for limited objects | Simple low-cost object storage |
| CloudWatch for logs | Native AWS operational visibility |
| Modular monolith | Appropriate complexity for a solo developer and this project scope |
| No DynamoDB in V1 | PostgreSQL already satisfies the domain's data requirements |
| No Kubernetes in V1 | Unnecessary operational complexity |
| No Kafka in V1 | Notification/event volume does not justify it |
| No GraalVM Native Image in V1 | Not required for the initial architecture |
| No microservices in V1 | Would add complexity without a current business need |

These decisions can be revisited if actual project requirements change, but technology trends alone are not a reason to replace them.

---

# 27. Important Architectural Invariants

The following rules must remain true across the implementation:

1. PostgreSQL is the source of truth for business and financial state.
2. Redis must never become the financial source of truth.
3. Frontend validation never replaces backend validation.
4. Frontend role checks never replace backend authorization.
5. Finalized financial transactions are immutable.
6. Financial corrections use compensating events rather than editing history.
7. Double-entry ledger records must remain balanced.
8. Critical financial operations must be idempotent.
9. Scheduled operations must be safe to retry.
10. Notification delivery must not determine financial success.
11. Audit logging is separate from application logging.
12. Permanent financial history is not removed by normal operational cleanup.
13. Temporary workflow data must follow its defined lifecycle.
14. Supporting-service failures must not silently create incorrect financial state.
15. Database transaction boundaries must protect the business invariant they are intended to protect.

---

# 28. Architecture Boundary

This document defines the system architecture and major component responsibilities.

It does not define every API endpoint, database column or UI component.

Those details belong in their respective documents:

```text
requirements.md
    └── What the system must do

architecture.md
    └── How the major system components work together

database.md
    └── How persistent data is structured

api.md
  └── How clients communicate with the backend

```

---

# 29. Final Architecture

The V1 system can be summarized as:

```text
                         ┌───────────────┐
                         │     User      │
                         └───────┬───────┘
                                 │
                                 ▼
                    ┌─────────────────────────┐
                    │          Vercel         │
                    │ React / React Router    │
                    │ Redux / Axios           │
                    │ Tailwind CSS            │
                    └────────────┬────────────┘
                                │ HTTPS
                                ▼
                         ┌───────────────┐
                         │ API Gateway   │
                         │   HTTP API    │
                         └───────┬───────┘
                                 │
                                 ▼
                    ┌─────────────────────────┐
                    │ AWS Lambda              │
                    │ Java 25 / Spring Boot  │
                    │ Modular Monolith        │
                    └───────┬─────────┬───────┘
                            │         │
                 ┌──────────┘         └───────────┐
                 ▼                                ▼
       ┌──────────────────┐              ┌──────────────────┐
       │ Neon PostgreSQL  │              │ Upstash Redis    │
       │ Source of Truth │              │ JWT / OTP / cache│
       └──────────────────┘              └──────────────────┘

       Scheduled work                         Notifications
            │                                      │
            ▼                                      ▼
    ┌─────────────────┐                    ┌──────────────┐
    │ EventBridge     │                    │     SNS      │
    │ Scheduler       │                    └──────┬───────┘
    └────────┬────────┘                           │
             │                            ┌──────┴──────┐
             ▼                            ▼             ▼
         Backend                    Email SQS     Telegram SQS
                                          │             │
                                          ▼             ▼
                                       Provider      Provider

       ┌──────────────────┐              ┌──────────────────┐
       │ Cloudflare R2    │              │ AWS CloudWatch  │
       │ Photos / Statements│              │ Application Logs│
       └──────────────────┘              └──────────────────┘
```

The architecture keeps the financial core simple and strongly controlled while using managed services for the supporting concerns that benefit from them.

The most important design principle is that infrastructure should support the business model rather than define it: PostgreSQL protects the financial state, the Spring Boot backend enforces the rules, and supporting services handle caching, scheduling, notifications, objects and operational visibility without becoming alternate sources of truth.

### Production worker inventory

The [production setup](../README.md#phase-3a-production-configuration) supplements the local
invocation table. The non-web `ScheduledJobsHandler` validates each event, reuses its Spring
context and checks the exact job allowlist on each production dispatch. The following names
are case-sensitive. Each row requires the master switch and the selected job name.

| Event type | Additional requirements and scope |
|---|---|
| `STATEMENT_GENERATION` | `STATEMENT_GENERATION_ENABLED` and statement storage. Use the stored India-local generation slot. |
| `STATEMENT_MAINTENANCE` | On confirmed upload, resend, retry, lease expiry or removal due. `STATEMENT_DELIVERY_ENABLED` covers initial delivery and resend. `STATEMENT_CLEANUP_ENABLED` controls retention. Configure storage for object work. |
| `PROFILE_PHOTO_CLEANUP` | `PROFILE_PHOTO_CLEANUP_ENABLED` and R2. At most eight fenced exact-key attempts. |
| `AUTHENTICATION_CLEANUP`, `REQUEST_CLEANUP` | Respectively `AUTHENTICATION_CLEANUP_ENABLED` and `REQUEST_CLEANUP_ENABLED`. Continue active passes using one queue receipt per batch. Request cleanup includes closures, transfers, money requests, profile changes and quotes. |
| `PROFILE_CHANGE_EXPIRY` | Separate fallback only when request cleanup is off. |
| `ACCOUNT_EXPIRY`, `DEBIT_CARD_EXPIRY`, `CREDIT_CARD_MAINTENANCE` | Independent lifecycle, debit expiry and credit processing using current eligibility and stored deadlines. |
| `SCHEDULED_PAYMENT`, `SCHEDULED_PAYMENT_RECOVERY` | Single payment execution and bounded reconciliation respectively. Recovery requires the AWS Scheduler adapter. |
| `LOAN_APPLICATION_EXPIRY`, `LOAN_ORIGINATION_RECOVERY`, `LOAN_COLLECTION` | Independent expiry, recovery and collection batches. |
| `BRANCH_TRANSFER_EXECUTION`, `BRANCH_DECOMMISSION_EXECUTION` | Supply the original planned slot even on retries. |
| `MANAGER_DEACTIVATION`, `AUDIT_EXPORT`, `RECOVERY_EMAIL` | Due manager scan, sealed export validation (requires `AUDIT_EXPORT_WORKER_ENABLED`) and delivery of previously authorized customer and employee recovery intents, respectively. |
| `NOTIFICATION_RECONCILIATION`, `NOTIFICATION_CLEANUP` | Enable `NOTIFICATION_RECONCILIATION_ENABLED` or `NOTIFICATION_CLEANUP_ENABLED` respectively. |
| `NOTIFICATION_PUBLICATION`, `TELEGRAM_PUBLICATION` | SNS publisher opt-in. One email or Telegram receipt per invocation respectively. Telegram requires the channel opt-in. |

New maintenance events require at least 45 seconds remaining before and after initialization.
Listeners check live time before work and between independent claims. Existing specialized
workers retain their own admission checks, including 35 seconds for SMTP and 45 seconds for
statement delivery with retrieval. These checks reserve time and cannot cancel an in-flight
provider submission. Size external timeouts for cold starts and the intended batch.
Use Asia/Kolkata for business schedules. Do not substitute invocation time for a stored deadline.

`EmailNotificationHandler` and `TelegramNotificationHandler` consume SQS events separately
from the scheduled allowlist. Each checks queue identity and consumer activation, requires
45 seconds for cold initialization and 30 seconds per record, and reports unprocessed IDs.
The local SNS timer is excluded in production. Telegram linking retains its request-driven
five-second fenced polling budget, durable offset and Redis mirror.

### Demand dispatch matrix

**Local implementation under review. No live activation.** The inventory above
defines the exact Phase 3A prerequisites. Phase 3B HTTP never grants a worker
permission. No deployment evidence establishes that minute rules exist.
No production cron, local timer profile, readiness polling, recurring recovery,
warmup, provisioned polling or provisioned concurrency is authorized.

For every row except direct payment and existing channel consumers, an eligible
Spring write marks its source table. The earliest outstanding deadline in
that family arms one standard SQS receipt directly for due work or via
one-time Scheduler for future work. Within 120 seconds use only the actual
remaining delay rounded upward to seconds to avoid registering a past minute.
Longer delays round upward to a UTC minute with flexible windows off and
automatic deletion. The original timestamp stays authoritative. Claims
and changes re-evaluate work, including lease expiry. No receipt grants
authorization. A cancelled, superseded or terminal item is rechecked by the
worker. Shared schedules can outlive cancellation and cause one stale start.

| Job | Trigger and latest valid action | Recovery and retention |
|---|---|---|
| STATEMENT_GENERATION | Saved next 00–05 IST hour, e.g. 01:00. No early render. Finish before slot + 24 h. | Four per batch. Fenced two-minute claim, verified upload recovery, one/five-minute retries, three attempts. Keep original slot. |
| STATEMENT_MAINTENANCE | Verified upload or accepted resend immediately. Initial mail before execution deadline, resend with >45 s before READY + 24 h. | No automatic repeat after ambiguous submission. Expire abandoned claims, remove abandoned/stored objects at delete_after and metadata at terminal + saved 2–30 days, respecting pending sends. |
| AUTHENTICATION_CLEANUP | Eligible authentication data at configured IST hour and interval (default 04:00 daily). | Freeze cutoff, continue full batches of 100. Preserve replay retention and delivery dependencies. OTP, invitation and session validity remain enforced independently. |
| REQUEST_CLEANUP | Configured IST hour and interval (default 05:00 daily). | Resume frozen batches of 25 for money, closure, approval-stage transfer, profile and quote records. Expiry applies at access. No financial history deletion. |
| PROFILE_CHANGE_EXPIRY | Pending valid_till only when request cleanup is off. | Remove expired pending requests. Keep decisions. Do not enable both paths. |
| PROFILE_PHOTO_CLEANUP | Provisional or retired object due_at, never active photos. | R2 destination and key fences, two-minute claims, persisted backoff. Retain unresolved deletion records and escalate repeated failure. |
| ACCOUNT_EXPIRY | Suspension end or closure cooling end. Apply logical deadlines even on late execution. | Recheck current generation, account and closure prerequisites. Preserve closed accounts, postings and audit. |
| MANAGER_DEACTIVATION | Stored deactivation instant. No access beyond cutoff. | Recheck schedule UUID, eligibility and reassignment, up to 25. Preserve identity and audit. |
| BRANCH_TRANSFER_EXECUTION / BRANCH_DECOMMISSION_EXECUTION | Stored 02:00 IST opening, stop before 04:00. Preserve plannedSlot on retries. | Missed-window deferral and persisted lease/state checks. Keep settlement and audit. A claimed transfer wake can defer its exact stored slot after a longer outage. |
| SCHEDULED_PAYMENT | Existing payment-ID Scheduler → non-web Lambda. Never earlier than scheduled_at or beyond the inclusive ten-minute grace. | Unchanged create/conflict verification, DELETE on completion, three delivery retries within 600 s. Separate async failure handling required. Cancel via revisioned ABSENT. Keep posting and audit. |
| SCHEDULED_PAYMENT_RECOVERY | Sync due or lease, due/missed payment or execution_retry_at. Requires payment adapter. | Ten per category, >75 s budget, final absence check ≥deadline +15 min, prune confirmed absence after seven days. Existing posting locks apply to both paths. |
| DEBIT_CARD_EXPIRY | Issued, active or blocked card expires_at. | Live status check independently blocks use. Bounded expiry updates, retain history. |
| CREDIT_CARD_MAINTENANCE | Card, application, limit or reward expiry, cycle end, due-day midnight, next-midnight assessment IST. | Due-day only debit, no catch-up debit. Reconcile missing attempts, scores and rollover, retain financial outcomes. Review lost three-hour fallback opportunities. |
| LOAN_APPLICATION_EXPIRY | Review or offer validity end. | Delete eligible pending records only. Preserve accepted obligations. |
| LOAN_ORIGINATION_RECOVERY | Accepted awaiting funds at next_origination_attempt_at. | Recheck offer, funds and stored attempt policy. Keep origination identity. |
| LOAN_COLLECTION | Each persisted opens_at (default 09:00 IST on due and two retry dates), assess after due day. | Respect exclusive closes_at at midnight, record missed or satisfied slots, 64 per selection. Keep EMI and financial outcomes. |
| RECOVERY_EMAIL | Immediately at authorized intent or next_attempt_at, strictly before expires_at, for enabled customer or employee workers. | Revalidate challenge and identity revision, three attempts, cleanup by auth pass. A cold start can consume the usable window. |
| AUDIT_EXPORT | Pending sealed selection immediately, lease +30 s or expires_at. | Four per batch, three attempts, reap expired metadata and selection only. Retain original audit. |
| NOTIFICATION_RECONCILIATION | New eligible committed audit or financial outcome immediately. | Durable cursor and snapshot floor, 32 per source. Continue while outstanding. Preserve source events. |
| NOTIFICATION_PUBLICATION / TELEGRAM_PUBLICATION | Channel receipt due, including failed, abandoned and unacknowledged publications. | SNS per channel. One per call, one-minute claims, 30 s × publication count backoff, three-minute receipt recovery. Five publication attempts and three delivery attempts. |
| EmailNotificationHandler / TelegramNotificationHandler | Existing distinct channel SQS mappings, never Scheduler. Send promptly while destination, preferences and notice remain eligible. | Queue ARN and opt-in checks, partial failures, channel DLQs. At-least-once external delivery can duplicate after uncertain acceptance. Telegram linking remains user-triggered only. |
| NOTIFICATION_CLEANUP | Eligible valid_until or link expiry, subject to configured cleanup interval since last pass. | Up to 250 per store, continue full batches, preserve pinned pending Admin funding notices until resolved. |

No additional lateness allowance is implied. Logical expiry is independent.
Cleanup candidates derive from existing calendar completion dates, the current
policy and data expiry. With no completed pass, a reached slot can be used on
the same day. An already overdue arrival can use a reached slot under the
existing worker rules. Active passes preserve their frozen cutoffs. Idle empty
slots do not advance completion dates in demand mode, so the interval phase
after idle periods and policy changes needs owner review against the old timer.

Progressing backlogs can continue past 64 receipts. No progress uses at most five
attempts with 15, 30, 60 and 120 second delays, shortened when another candidate
has an intervening deadline. Exhaustion persists a repair marker. Notification
reconciliation can be blocked by an older PostgreSQL snapshot and require
manual repair after the blocking transaction ends. Repairing a branch transfer
whose planned window has closed dispatches the existing missed-window deferral
for that exact stored slot. Movement waits for the next authorized window.

### Future configuration prerequisites

Only for local rehearsal and design review. Use the sole `prod` profile, the
Phase 3A master and `APEXBANK_WAKE_ENABLED=true`. Each runtime shares the exact
comma-separated `APEXBANK_WAKE_JOBS` manifest of expected consuming families.
`APEXBANK_WAKE_PRODUCERS` selects the families produced by that runtime.
The non-web wake consumer also requires `APEXBANK_WAKE_CONSUMER_ENABLED`
and those families in `APEXBANK_PRODUCTION_JOBS`. Consumer execution rights
come from the manifest and runtime allowlist. The consumer declares producers
for downstream writes such as statement upload to maintenance and reconciliation
to enabled publication and cleanup. Request cleanup and standalone profile
change expiry are mutually exclusive. Existing family capability flags still
apply, including dedicated channel consumers.

The configuration binds the standard `APEXBANK_WAKE_QUEUE_ARN`, dedicated
`APEXBANK_WAKE_GROUP`, same-account `APEXBANK_WAKE_ROLE_ARN` and distinct
standard `APEXBANK_WAKE_SCHEDULER_DLQ_ARN` and `APEXBANK_WAKE_REDRIVE_DLQ_ARN`.
The queues must share a region and account. The region is derived from the
wake queue. Keep the channel queues separate. The redrive setting validates
the intended identity. Actual queue redrive, mapping and permissions require
independent infrastructure review. The ZIP entry point is
`com.apexbank.modules.account.infrastructure.scheduling.DemandWakeHandler`.
Use batch one and zero batching delay in the model. A claim fences the family
until the observed invocation budget (at most 180 seconds) plus five seconds
has elapsed. Require at least 90 seconds before and after initialization and
at dispatch. This assumes the runtime terminates invocation work within its
reported remaining time. Domain leases and SMTP submission markers still apply.

### Manual wake recovery

The worker ZIP also contains
`com.apexbank.modules.account.infrastructure.scheduling.WakeRepairHandler`.
Use a separate non-web operator identity. The event source and HTTP identities
have no invoke permission. Enable only for an authorized rehearsal with the
production master, wake switch and `APEXBANK_WAKE_REPAIR_ENABLED`. Restrict
`APEXBANK_WAKE_REPAIR_JOBS` to one or more specifically approved families
from the wake manifest. Give preview an identity without external write
permissions. Apply also requires `APEXBANK_WAKE_REPAIR_APPLY_ENABLED` and
an identity authorized for the configured destinations. Neither mode accepts
a target, record identifier or SQL.

`{"family":"AUDIT_EXPORT"}` previews and reports whether there is work or a
live claim. `{"family":"AUDIT_EXPORT","apply":true}` re-evaluates under the
same family lock as writers and claimers. A live claim is left alone. Each
call retires up to 128 obsolete revisions and confirms a replacement if
eligible work remains. The response gives work and claim indicators, the
retired count and whether registration occurred. Preview runs with migrations
and SQL initialization disabled. Apply keeps the previous rows on provider
failure; an accept with a lost confirmation can leave an orphan receipt.
Old UUIDs are harmless after their rows are retired. Repeating apply is
operationally safe but can create another provider registration, so preview
and inspect results first. Treat any older remaining revisions as stale hints
that still require eligibility and authorization checks.

Before rollout, quiesce legacy writers and consumers, including standalone
jobs. Apply the forward schema using a migration connection while the writer
guard is off. Preview every approved family for existing V98/V99 data and
rehearse apply against synthetic copies. Before allowing writers to resume,
ensure the new transaction hook and configuration on each writing process.
Enable the database-level `apex.require_wake_hook=on` for writer
connections, reconnect and verify coverage using disposable data first.
Use a separate controlled migration/repair role for exceptional SQL.
Check and quarantine both the Scheduler delivery DLQ and the wake queue
redrive DLQ. Inspect the email and Telegram DLQs separately for channel
failures. Use approve-and-repair by family after validation. Raw DLQ replay
does not establish current business eligibility.

If rollout fails, pause the mappings and quiesce writers again. Keep the
business rows and V100 schema. Rehearse any switch back to V99 writers with
the owner and a controlled guard change before resuming writes. A V99
binary does not satisfy the V100 managed-write checks. Turning producers
off leaves backlog requiring manual handling. Missing provider receipts
and exhausted wakes require operator detection, investigation and repair.
Latency is operator response plus repair, Scheduler/queue delivery and
initialization, without a guaranteed upper bound.

### Inactivity and initialization

Hikari maximum two, minimum idle zero, idle timeout 30 s and maximum lifetime
300 s. Production keepalive is explicitly zero. Connection checkout validation,
Flyway and Hibernate validation may touch PostgreSQL on startup. Keep validation
and integrity checks. Lambda freeze can delay pool retirement. Use only the
existing liveness path when required, never a scheduled aggregate DB health
probe. Redis and mail health contributors remain disabled. SPA source review
found visible online pending statement refreshes every 45 s and visible pending
audit export refreshes as often as every four seconds, plus focus/restore reads.
A visible pending statement page can generate 80 reads/hour and prevent sleep.
Review client behavior independently before Phase 4. No frontend changes here.

## Production HTTP ingress

Browser → Vercel React SPA and same-origin server function → HTTPS API Gateway HTTP API →
Lambda Web Adapter → Spring Boot. The [HTTP switch](../README.md#phase-3b-production-http)
requires `APEXBANK_PRODUCTION_ENABLED=true` plus `PRODUCTION_HTTP_ENABLED=true`.
Neither grants provider access or authorizes jobs. Worker-only runtimes leave HTTP off
and need no ingress credentials. Earlier direct-only HTTP
examples describe local/test use. The production chain requires sole `prod`, explicit
activation and complete settings before any banking route can run.

### Vercel function handoff

1. Accept only canonical `/api/v1/**` paths and GET `/actuator/health/liveness`.
   Reject absolute destinations, traversal, encoded separators and ambiguous framing.
   Preserve path and query against one fixed HTTPS gateway origin. Disable redirect
   following and caching. Never replay credentials or automatically retry mutations.
2. For direct Vercel hosting use the platform's
   [x-vercel-forwarded-for](https://vercel.com/docs/headers/request-headers#x-vercel-forwarded-for).
   Verify overwrite behavior in staging with spoofed headers and re-evaluate if another
   proxy is placed in front. Fail closed unless it supplies one numeric IPv4 or IPv6 address.
   Strip every inbound copy of both Apex headers, hop-by-hop and forwarding fields.
   Set exactly one `X-Apex-Client-IP` from that metadata and one `X-Apex-Ingress-Token`
   from private `APEX_INGRESS_TOKEN`. Never return either header to browsers.
3. Preserve method, exact JSON or multipart bytes and boundary, Accept, Content-Type,
   Authorization, Cookie, Idempotency-Key, X-Trace-Id, Origin, Sec-Fetch-Site and
   X-ApexBank-Session. Reject duplicate security fields before any combining. Recompute
   length (including zero for empty JSON, maximum 1 MiB for JSON with stricter route limits retained) and deliver unencoded bodies without Transfer-Encoding at the servlet boundary.
   Preserve absent Origin and fetch metadata. When supplied they must equal
   `APEX_PUBLIC_ORIGIN` and `same-origin` respectively. No credentials, wildcard, path,
   query or fragment belong in the origin. Refresh/logout still require
   `X-ApexBank-Session: 1`. Never synthesize browser proof.
4. Return original status and bytes, Content-Type, Content-Disposition, Cache-Control,
   X-Content-Type-Options, Retry-After, WWW-Authenticate, trace and security headers and
   every Set-Cookie separately. Preserve the host-only Secure HttpOnly SameSite=Lax
   refresh cookie at `/api/v1/auth`, including rotation and clearing.

Spring ignores generic forwarding headers. Before JWT authentication, the ingress filter
compares secret bytes in constant time, parses numeric literals without DNS and stores
the normalized address and configured origin on the request. Host, Forwarded, X-Real-IP,
X-Forwarded-* and the adapter peer cannot select a rate-limit key or origin. Missing,
combined or invalid assertions fail with 403 before dispatch. Existing Redis IP and
identity limits still apply. Only GET liveness bypasses ingress. Other actuator,
internal and unmatched routes are denied on this public runtime.

### Capability and release checks

| Surface | Additional dependencies retained |
| --- | --- |
| Registration, recovery, login, password and email changes | Individual HTTP flags, OTP, configured rate limits and delivery, JWT where required |
| Sessions and staff | JWT, session and Redis configuration, matching HTTP flag, employee OTP and security, separate recovery/reactivation flags and organization for reactivation |
| Profiles, photos, Telegram and dashboard | Profile and JWT, private R2 for photos, Telegram and OTP for linking, accounts for dashboard |
| Accounts, UPI, payments, beneficiaries, pending requests, schedules, cards and loans | Customer account and JWT, OTP for verified operations, existing PIN and card keys, separate session and disclosure gates |
| Statements, inbox, manager and admin operations | Statement plus account, notification, organization and central ledger switches as applicable, existing role checks, export and storage workers separately enabled |

The sole prod profile excludes the local recovery email timer even when HTTP recovery
is enabled. Configure the Phase 3A recovery worker separately. Production exposes only
health through Actuator, hides details and components and permits only GET liveness.
Keep fixtures, bootstrap, local timers, deferred features and worker entry points off the
public gateway. Restrict invocation permissions to intended gateway routes and authorized
worker sources, disable public Lambda Function URLs and require TLS on external hops.
Never log headers, credentials, OTPs, PINs, financial secrets or request bodies at any
layer. Validate direct gateway rejection, minimal liveness, browser cookies, limits and
duplicate header handling in staging. Check header and cookie coalescing and
Content-Length versus Transfer-Encoding across Gateway and Lambda Web Adapter.
The adapter supplies HTTP to the servlet, without a Java gateway event handler. Verify Vercel, Gateway, Lambda and adapter payload
ceilings, base64 overhead and byte fidelity for photos, statements and audit exports.
Keep endpoint-specific limits. Actual deployment and provider behavior remain unverified.
