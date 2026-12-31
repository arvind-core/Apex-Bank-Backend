# Database Design

This document defines the initial PostgreSQL database design for the simulated banking system.

The database is designed around three main goals:

- Keep PostgreSQL as the source of truth for customer, account and financial data.
- Keep permanent financial history separate from temporary workflow data.
- Use database constraints and transactions to protect important business rules instead of relying only on application code.

The design is intentionally practical. It provides the structure needed for a reliable banking simulation without introducing tables or patterns that do not solve a real project requirement.

---

# 1. Database

**Database:** PostgreSQL

**Primary database provider:** Neon PostgreSQL

Important rules:

- Monetary values use `NUMERIC(19,2)`.
- Java maps monetary values to `BigDecimal`.
- PostgreSQL is the financial source of truth.
- Redis is not used as a financial source of truth.
- Financial records are not physically deleted as part of normal cleanup.
- Foreign keys are used where a permanent relationship should be enforced by the database.
- Application-level validation is still required for rules that depend on multiple states or workflows.

The final physical schema may use PostgreSQL-specific features where they make a business rule clearer or safer, while remaining straightforward to work with through Spring Data JPA and Spring JDBC.

## 1.1 Data Access Split (Spring Data JPA vs Spring JDBC)

Both data-access technologies share the same PostgreSQL connection pool and transaction manager, divided by operation type:

- **Spring Data JPA (`@Entity` + JPA Repositories):** Used for all transactional writes, state-machine transitions, row-level locking (`SELECT ... FOR UPDATE`), optimistic concurrency (`@Version`) and single-resource reads.
- **Spring JDBC (`NamedParameterJdbcTemplate` / `JdbcClient` DAOs):** Used for read-only queries that require dynamic SQL predicates, cross-table `UNION ALL` pagination, bulk row streaming or aggregate reporting. Specifically:
  - Unified, account-scoped and card-scoped transaction history filtering (`financial_transaction` joined with `transaction_account_effect` and `transaction_party`).
  - Asynchronous statement generation queries streaming historical transactions and balance snapshots into PDF/CSV files.
  - Aggregated Pending Requests (`customers/me/pending-requests`) and Manager Work Queue (`work-queue`) read models across the workflow request tables.
  - Admin and Manager financial dashboard summaries, branch customer-activity views and multi-filter `audit_log` search/export queries.

Spring JDBC queries are read-only and map directly to DTOs, bypassing the Hibernate persistence context so large result sets do not retain managed entities in memory.

Customer Pending Requests reads `account_closure_request`,
`branch_transfer_request`, `customer_profile_change_request`, `loan_application`,
`credit_card_application`, `card_limit_request`, `money_request` and
`scheduled_payment`. Ownership comes from each workflow's stored participant
or owner, with account and card joins for owned display hints and navigation.
The same active union with request-type and status predicates supplies the
global count and ordered page inside a repeatable-read transaction. Read-time deadline predicates apply even before
a cleanup job runs. The projection requires no schema changes.

The customer dashboard reads `account` and `upi` for effective account state,
active balances and default mapping, and reuses the unified transaction
history ownership joins for recent activity and the request union for pending
items. `credit_card.outstanding_amount` and `credit_balance` carry the recorded
card balances. Billed obligations use `credit_card_billing_cycle` remaining
principal and charges after payment allocations. Active loan principal comes
from `loan`, and remaining dues use unpaid `loan_emi` amounts and the late fee
and policy day stored with the contract. Collections use deterministic SQL
limits for activity, pending rows and the nearest dues. No dashboard tables
or migration are required.

---

# 2. Main Table Groups

The database is divided conceptually into these groups:

```text
Identity
├── user_account
├── customer
├── employee
└── customer_preferences

Organization
├── branch
├── branch_manager_assignment
└── branch_financial_position

Customer Banking
├── account
├── upi
└── beneficiary

Requests / Workflows
├── money_request
├── scheduled_payment
├── account_closure_request
├── branch_transfer_request
├── funding_request
├── customer_profile_change_request
├── loan_application
├── credit_card_application
└── card_limit_request

Financial / Accounting
├── financial_transaction
├── transaction_party
├── transaction_account_effect
├── branch_financial_movement
├── ledger_account
└── ledger_entry

Cards
├── debit_card
├── credit_card
├── credit_card_billing_cycle
├── credit_card_cycle_payment_allocation
└── credit_card_reward

Loans
├── loan_product
├── loan
└── loan_emi

Trust
├── trust_score
└── trust_score_history

Operations
├── notification
├── notification_delivery
├── statement_request
└── statement_request_account

Security / Audit
├── otp_challenge
├── telegram_link_challenge
├── telegram_update_checkpoint
├── idempotency_record
└── audit_log

Administration
├── bank_configuration
└── configuration_history
```

---

# 3. Identity Tables

## 3.1 `user_account`

Purpose: common authentication identity shared by customers and employees.

Key fields:

- `id` — internal primary key
- `login_id` — unique login identifier
- `password_hash`
- `role` — `CUSTOMER`, `MANAGER`, `ADMIN`
- `status`
- `created_at`
- `updated_at`
- `last_login_at`
- `auth_revision` — positive PostgreSQL `BIGINT`, default/backfill `1`, advanced by database triggers on authentication-relevant identity changes (V11).

Constraints:

- `login_id` is unique.
- Password is never stored in plaintext.
- A user has one active role at a time.

The table does not contain customer banking data or employee-specific fields.

The authentication-state revision advances on changes to login ID, password hash, role or account status. Changes to related customer email, employee email, employee status or employee deactivation deadline, and insertion/deletion/reassignment of role-specific identity records also advance the owning account revision. Initial identity association creation advances the new account from its initial revision of 1. Reverting a security-relevant field to its former value does not restore its former revision. Ordinary profile edits and `last_login_at` updates do not advance this revision. A rollback rolls back the revision change as well.

All application writers must lock the owning `user_account` before updating the related identity; when multiple owners are involved, lock them in UUID order. The triggers are a persistence integrity guard, not a replacement for lock ordering. Authentication readers use fresh authoritative state under the account lock; an already managed JPA entity must be refreshed after related-identity writes. LOGIN challenge issuance, resend, internal verification and consumption compare the durable revision, role, eligibility and authoritative email under the account lock before locking the challenge. No password-derived value is persisted in LOGIN context. Second-factor completion updates `last_login_at` and `updated_at` only in the transaction that freshly verifies and consumes the LOGIN challenge, records successful authentication and generates the token pair. These timestamp updates do not advance `auth_revision`. No new migration or token storage is required.

The approved employee provisioning design keeps the account and employee inactive
while a distinct pending provisioning record exists. The mandatory hash column
uses a supported Argon2id hash of a freshly generated random value discarded
at creation. Invitation acceptance establishes the employee-chosen credential and
consumes the invitation in the same transaction as eligibility changes and audit.
The employee milestone adds V27–V29. Versions V1–V26 are preserved. The V26
upgrade fixture checks existing employee roles, credentials, customer
identities, authentication revisions and customer OTP evidence before and
after all three migrations.

---

## 3.2 `customer`

Purpose: customer-specific identity and profile information.

Key fields:

- `id` — primary key
- `user_account_id` — unique FK to `user_account`
- other customer profile fields
- profile-photo object reference/metadata (when a photo is uploaded)
- `email` — primary communication email, normalized consistently and unique case-insensitively
- `phone_number` — required, non-null and unique simulated Indian mobile number
- `telegram_chat_id` — nullable unique Telegram private-chat ID when linked
- timestamps

Constraints:

- One customer maps to exactly one `user_account`, which stores the authoritative lifecycle status.
- Email is unique case-insensitively using a unique index on `LOWER(email)`.
- Phone number is `NOT NULL`, unique and validated in the form of exactly 10 digits beginning with 6, 7, 8 or 9.
- A non-null Telegram chat ID is globally unique among customer records so one Telegram account cannot be linked to multiple customers.

The phone number is used only for the customer's default UPI addressing requirement. It is never used for authentication or notification delivery.

V78 retains `customer.profile_photo_object_key` and adds an immutable active
revision, normalized byte size, media type and upload time. A separate
generation changes on each photo decision, including an empty removal, so
an upload cannot overwrite a decision made since its initial read. Existing
bare references survive the upgrade without invented metadata. Their values
are excluded from managed object cleanup.

`profile_photo_object` tracks provisional, active and retired revisions and
stores the normalized content digest. `profile_photo_storage` binds outstanding
objects to the configured account endpoint and bucket through a fingerprint.
Photo writes lock the eligible user and then the customer. Switching or
removing a photo commits the reference, audit and any idempotency receipt
together. Cleanup leases fence provisional uploads and inactive revisions
before provider deletion. A 24-hour receipt holds logical metadata only.

---

## 3.3 `employee`

Purpose: employee-specific identity for Managers and Admins.

Key fields:

- `id` — primary key (`UUID`)
- `user_account_id` — unique account association
- `user_account_role` — `MANAGER` or `ADMIN`, part of the FK to `user_account(id, role)`
- `employee_number` — unique immutable employee identifier
- `full_name` — required employee full name
- `email` — required employee communication email, normalized consistently and unique case-insensitively
- `status` — `ACTIVE`, `DEACTIVATION_SCHEDULED`, `INACTIVE`
- `deactivation_scheduled_at` — nullable timestamp for scheduled employee deactivation deadline
- `deactivation_schedule_id` — V24 UUID for the current schedule, present only while deactivation is scheduled
- `created_at`
- `updated_at`

Constraints:

- V19 validates existing employee ownership and backfills the role from the associated account. The composite foreign key rejects incompatible owners and role changes. Backfilling role metadata preserves authentication revisions.
- `employee_number` is globally unique and immutable. The employee's account association and role discriminator are also immutable.
- `email` is unique case-insensitively using a unique index on `LOWER(email)`.
- Only a Manager can have status `DEACTIVATION_SCHEDULED`, which requires a finite deadline. Active and inactive employee rows have a null deadline.
- Authentication-account status is stored separately. An account security lock can be applied independently of employee lifecycle status.
- V24 backfills UUIDs for existing schedules without changing the deadlines or authentication revisions. PostgreSQL generates a new UUID when a schedule starts or its deadline changes and clears it when the schedule ends.
- Managers and Admins do not have a phone-number field.

The local Manager worker queries scheduled rows in the order supported by
the V24 partial index `idx_manager_deactivation_due` on
`(deactivation_scheduled_at, id)`. It reads only the
employee ID, schedule UUID and deadline and does not lock employees during
the scan. The worker rechecks the generation and assignments in an
independent identity transaction that takes the account lock first. V80
records eligible completed generations in `manager_reactivation_eligibility`
with the resulting authentication revision. The local cursor has no
schema or durability requirement.

---

## 3.4 `customer_preferences`

Purpose: customer-specific application preferences.

Relationship:

```text
customer 1 ─── 0..1 customer_preferences
```

This remains a small 1:1 table so preference changes do not clutter the customer profile table.

---

# 4. Organization Tables

## 4.1 `branch`

Purpose: bank branch and its current operational state.

Key fields:

- `id`
- `branch_code` — unique and immutable. The application strips outer whitespace and uppercases 1–32 ASCII letters, digits, hyphens or underscores. The first character must be a letter or digit. PostgreSQL stores and enforces the canonical uppercase value.
- `name` and `address` — required, up to 150 and 255 characters, respectively
- `current_manager_id` — nullable role-aware FK to a Manager employee
- `status` — `ACTIVE`, `INACTIVE` or `CLOSED`
- timestamps

Important rule:

- Active branch → exactly one current manager.
- Inactive/closed branch → `current_manager_id` may be `NULL`.

`current_manager_id` is an intentional read optimization. Historical assignments are stored separately. V21 protects branch identity, creation time and closure in the database. Closed branch codes stay reserved.

---

## 4.2 `branch_manager_assignment`

Purpose: Manager-to-branch assignment history.

Key fields:

- `id`
- `branch_id`
- `manager_id`
- `assigned_at`
- `ended_at`
- `status` — `ACTIVE` or `ENDED`

V21 uses a partial unique index for one active assignment per branch and deferred foreign keys in both directions to enforce agreement between an active branch and its assignment at commit. A separate deferred foreign key requires the current Manager's employee lifecycle to be `ACTIVE`. User-account status is independent so a security lock takes effect immediately. A Manager may have active assignments for multiple branches.

Assignments use finite timestamps. An ended assignment must have an end time on or after its start. The only permitted historical update ends an active assignment. The branch and all ended assignments remain available for historical queries.

---

## 4.3 `branch_financial_position`

Purpose: current operational financial position of a branch.

A branch has separate positions for concepts such as:

- Branch Funds
- Branch Customer Deposit Position

This is current state. Historical changes belong to `branch_financial_movement` and the accounting ledger.

A branch has one current financial-position record, required at commit by V22. It stores the exact Customer Deposit Position and references the branch's own debit-normal Branch Funds ledger account. The account balance is the authoritative Branch Funds value. There is no duplicated funding balance. The position and its linked account track their own timestamps.

The ledger account uses code `BRANCH_FUNDS:<branch UUID>`. Its ownership is immutable. Both positions use `NUMERIC(19,2)` and start at zero before posting. V23 validates the allocation in the branch creation transaction. V26 requires every active branch, including a row transitioning to active, to reference its initial Central Ledger allocation through a deferred foreign key.

V25 adds indexes for branch status and code, branch and Manager assignment
timelines, current Manager assignments, and Manager employee-status filtering.

The Manager customer activity projection uses immutable `transaction_account_effect`,
`transaction_party`, `ledger_entry`, and the identity of the branch's
`CUSTOMER_DEPOSIT_LIABILITY` ledger account. Posting guards reconcile each
supported effect to the liability entry of the same direction and amount. This
preserves event-time scope without reconstructing branch ownership from today's
account row. Account relocations carry separate evidence and movement records.

The Manager queue projects the existing closure, branch-transfer, profile,
loan and card review records. It uses current branch routing and stored
review deadlines in a read-only snapshot. Queue and dashboard reads require no
separate queue rows or balance copies.

Branch read models use the branch-owned ledger asset for Branch Funds and
`branch_financial_position.customer_deposit_position` for customer deposits.
V31 validates a matching movement for each change in customer deposits. Its
funding-account foreign keys continue to require the operating asset
`BRANCH_FUNDS:<branch UUID>` when the branch has additional ledger accounts.

The Admin reports read these values directly across all branch statuses.
They aggregate successful `financial_transaction` rows by posting time and
aggregate `branch_financial_movement` rows separately by position and direction.
Unique origination and payment records supply the recorded loan branch and
repayment components. Funding and card flows use their corresponding posted
branch movements. Installment and cycle allocations do not enter the event
aggregate. The summary reports require no separate balance storage.

The Admin activity query uses permanent branch movements, liability ledger
accounts for posted transfers, recorded transfer IFSCs where available for
declines, loan payment branches, opening funding records, and funding attempts.
The same evidence relation determines branch filter membership and displays
the distinct participants on each paged transaction.
V81 adds a covering index ordered by status, timestamp and transaction ID.
It supports the count's bounded window and the feed's stable page order,
with transaction type available for filtering from the index.

## 4.4 `branch_initial_funding`

V23 gives each funded branch one immutable record linking the original active
assignment, branch name and address to a unique successful
`BRANCH_INITIAL_FUNDING` event. The original record and its event are the
source for idempotent creation replay.

Deferred constraints check that the branch and event share a recording
transaction, that the new deposit position is zero, and that the allocation has
the matching Central Ledger credit, Branch Funds debit, both movement snapshots
and both parties. A failed allocation has no entries or movements.

## 4.5 Branch decommission operations and settlement

`branch_decommission` retains the Admin request, original and current slot,
transition, attempt count and outcome. `branch_decommission_reservation`
uniquely reserves each affected branch while the operation is unresolved,
including a branch used as another operation's destination. A durable claim
stores the attempt and lease expiry. Completion must link the same-transaction
settlement and leave the source closed without any active assignment or live
servicing route. Closed sources retain their history and reject new account
openings, funding requests, individual transfers and branch ledger changes.

`branch_decommission_settlement` retains the exact opening and closing
central and destination positions, the source operating funds and deposits,
loan receivables, manifest size and the recorded financial event references.
`branch_decommission_account` retains one immutable row per live moved account
with its owner, unchanged balance, lifecycle state and previous routing revision.
The account routing guard requires evidence from the current transaction and
the reconciled positions before changing the branch and advancing its routing
revision.

A positive `BRANCH_FUNDS_RETURN` debits Central Funding and credits the source
Branch Funds asset. A positive `BRANCH_DEPOSIT_CONSOLIDATION` debits source
deposit liability and destination deposit backing and credits source deposit
backing and destination deposit liability. The deposit event has one aggregate
journal and no customer account effects. The manifest preserves evidence when
the aggregate is zero. Each zero phase has no financial event. PostgreSQL
matches event, journal and movement snapshots and checks the final positions
and preserved account balances inside the settlement transaction.

---

# 5. Customer Banking Tables

## 5.1 `account`

Purpose: actual customer bank account.

Key fields:

- `id`
- `account_number` — unique and immutable
- `customer_id`
- `branch_id`
- `account_type`
- `balance` — `NUMERIC(19,2)`
- `status` — `ACTIVE`, `SUSPENDED`, `CLOSURE_COOLING` or `CLOSED`
- `suspended_until`, `closure_cooling_ends_at`, `closed_at`
- `created_at`
- `updated_at`

V30 introduces the table and its constraints.

- PostgreSQL allocates the account number as a zero-padded 12-digit string from
  `customer_account_number_seq`. The sequence starts at 1 and stops at 999999999999.
  Account creation can leave gaps. The UNIQUE and format constraints apply to all records.
- `(customer_id, account_type)` is unique across non-closed accounts
  (`WHERE status <> 'CLOSED'`). Suspended and cooling accounts occupy the slot.
- Customer and branch foreign keys are required. The account UUID, number, customer,
  type and creation time are immutable. The branch can change only with reconciled relocation evidence.
- Balance is finite and nonnegative. New accounts begin at zero before financial posting.
- A lifecycle timestamp is required only for its corresponding state. Timestamps are finite
  and ordered. A final closure requires zero balance and permanently fixes the closing status
  and timestamp.
- PostgreSQL rejects physical deletion and truncation of account records.

V30 adds the persistence foundation. V31 adds opening funding and V32 adds
default phone UPI activation and the retained opening result. Account reads use
the stored lifecycle fields. Suspension, closure and relocation workflows are
deferred.

---

## 5.2 `upi`

Purpose: customer UPI address and its current account mapping.

Key fields:

- `id`
- `upi_address` — unique
- `account_id` — nullable when a default UPI is reserved before the customer has an account or has no eligible active destination
- `customer_id`
- `type` — `DEFAULT_PHONE` or `CUSTOM`
- lifecycle/status fields, including `RESERVED` and `ACTIVE` where applicable
- `custom_primary` — true only for a selected custom UPI
- timestamps

Rules:

- One UPI address maps to at most one account at a time.
- The default phone UPI is created during successful customer registration from `phone_number@bank-domain`; it cannot be independently deleted by the customer.
- The first eligible account becomes its receiving account. Until then, the default phone UPI remains reserved with `account_id = NULL` and cannot receive payments.
- Phone-number replacement removes the old default phone UPI and creates the new one in the same PostgreSQL transaction as the phone-number change. The phone number itself is always non-null.
- Default phone UPI is not counted against the custom UPI limit.
- Custom UPI maximum is enforced per account.
- Deleted custom UPI records are physically removed in V1, so an old identifier may later be reused.

The customer reference is useful for the default UPI because its identity belongs to the customer even when its current account destination is temporarily absent.

V32 preserves existing V9 reservations and allows only the two implemented
default phone UPI states. `RESERVED` requires a null account ID.
`ACTIVE` requires a mapped account. A composite foreign key from
`(account_id, customer_id)` to the owning account prevents cross-customer mappings.
The partial unique index keeps one default phone UPI per customer.
An `ACTIVE` UPI row identifies a current account mapping. Routing
eligibility also requires the destination account to be `ACTIVE`.
Remapping changes only the destination on the same UPI row. Final closure
reserves the default UPI if it still points to the closing account.

V39 adds `CUSTOM` rows with permanent account ownership, one optional
custom primary per account enforced by a partial unique index, and immutable
identity fields. Custom mappings require an account and persist through
suspension or cooling. Final closure deletes those custom rows in the same
transaction. `bank_configuration.max_custom_upis_per_account` is positive and
defaults to three. The current count excludes the default phone UPI.


---

## 5.2.1 `customer_upi_pin`

V40 stores a single credential per customer. `customer_id` is the primary key
and ownership foreign key, `pin_hash` holds the Argon2id hash of the
customer-scoped HMAC value, and `revision` changes on every successful PIN
update. `updated_at` records the most recent update. PIN rows have no
association with individual addresses or accounts.

The existing OTP challenge stores the PIN management purpose and the
customer, current credential generation and authentication revision. Its
fingerprint is keyed with a dedicated secret and binds the intended action
and new PIN. Credential mutation and proof consumption commit together.

## 5.3 `beneficiary`

Purpose: a customer's saved recipient account.

Key fields:

- `id`
- `customer_id` — owner of the beneficiary
- `recipient_account_id` — referenced recipient account
- beneficiary/cooling status
- `created_at`
- `updated_at`

The beneficiary represents an **account**, not a separate person or payment identity.

The UI can show the account holder's name and, in the details view, the account number and IFSC used to identify the recipient account.

Deleting a beneficiary does not affect the recipient account or financial history.

V38 stores one owner/recipient relationship. The 30-minute cooling deadline
is stored as `usable_at` and status is derived from it. Only the nickname can
be changed through the owner’s API after cooling. The effective maximum
comes from `bank_configuration.max_beneficiaries`. Recipient verification and
OTP proof reuse the existing expiring, customer-bound challenge record.


---

# 6. Temporary Request Tables

## `payment_quote` (V94)

The quote row holds a random UUID, a foreign key to the owning user, the
fingerprint of the reviewed instruction and pricing, the exclusive
`expires_at` timestamp, and a `used` flag. Quotes hold no plain-text recipient,
PIN, configuration or financial data. There is no foreign key from a
financial transaction, idempotency receipt or scheduled payment to a quote.

The posting or creation transaction marks a matching, unused and unexpired
quote as used before finalization. The expiry index supports bounded deletion
with `FOR UPDATE SKIP LOCKED` by the existing customer request cleanup worker
and its local fallback. Cleanup uses PostgreSQL time. An expired row cannot
authorize an instruction even if it remains in storage. Retained financial and
creation receipts replay independently of quote cleanup.

## 6.1 `money_request`

Purpose: temporary request for money from one customer to another.

Key fields:

- `id`
- `requester_customer_id`
- `payer_customer_id`
- `requester_account_id` — stable account UUID with an owner-aware foreign key
- `requester_upi_id` — nullable stable UPI UUID. The owner-aware foreign key clears this column on UPI deletion and preserves the requester, account and snapshots.
- `requester_upi_snapshot`, `requester_account_number_snapshot`, and `requester_display_name_snapshot`
- `payer_upi_snapshot` and `payer_display_name_snapshot`
- `amount` — positive, finite `NUMERIC(19,2)`
- `remark` — optional, up to 500 characters
- `created_at` and `valid_till` — finite PostgreSQL timestamps with `valid_till > created_at`
- `status` — `PENDING` for persisted rows

V41 adds this table, the positive `bank_configuration.money_request_validity_hours` setting, and the optional `idempotency_record.result_snapshot` column. Creation snapshots use the existing idempotency record retention and cleanup. There is no foreign key from that snapshot to the temporary request.

Important design decision:

The payer is **not bound to one payer account**. The request stores the payer customer/user identity, so the payer can choose any eligible active account when accepting the request.

The requester account number is retained because that account is the intended receiving account.

When accepted, payment and request deletion occur in the same database transaction. A retained acceptance result points to the permanent financial transaction. Decline and cancellation have independent idempotency scopes.

Incoming and outgoing indexes support participant lists ordered by `created_at DESC, id DESC`. The primary key supports scoped detail lookup. Cleanup uses the `(valid_till, id)` index to select and delete up to 100 due rows per transaction. It takes request row locks with `FOR UPDATE SKIP LOCKED`. The table and cleanup have independent lifetimes from financial transactions and retained idempotency records.

---

## 6.2 `scheduled_payment`

V42 creates the temporary future UPI payment instruction. The row stores
the source user, customer and account, receiver customer and account,
nullable source and receiver UPI foreign keys, original UPI UUIDs and
addresses, and the original receiver phone for phone-based instructions.
It also stores cent-exact `NUMERIC(19,2)` principal and authorized fee,
optional remark, PIN revision, authentication revision, OTP completion
evidence, status, and creation, update, scheduled and deadline timestamps.

Composite account and UPI foreign keys enforce ownership. The transaction
validates the source user/customer association against the locked identity.
Both UPI foreign keys use column-specific `ON DELETE SET NULL`. The original
UPI UUIDs survive deletion and must match any present foreign key. V42
checks monetary bounds, distinct accounts, finite and ordered timestamps
and the fixed deadline of scheduled time plus 10 minutes. An update guard
preserves the immutable instruction and permits status transitions and UPI
invalidation.

```text
SCHEDULED → PROCESSING → SUCCESS / FAILED
```

Processing and terminal deletion share one transaction. A successful or
insufficient-funds transfer event is permanent. PostgreSQL indexes cover
owner/time, source and receiver accounts, outstanding count, UPI foreign
keys, and due and missed scans.

The four V42 bank configuration values start unset. The lead-time range and
positive count are validated. `scheduled_payment_max_amount` uses
unconstrained `NUMERIC` with a cent-exact check so PostgreSQL rejects an
out-of-precision write before assignment can round it. The instruction
table carries no external scheduler registration or recovery state.

### `scheduled_payment_sync` (V43)

This outbox has one row per payment UUID and no foreign key to the temporary
instruction. It stores the scheduled time and deadline, a `PRESENT` or
`ABSENT` desired state, a revision, an attempt count and next-attempt time,
a lease token and expiry, a synchronization timestamp and a sanitized error
code. The migration backfills retained `SCHEDULED` instructions. An
insert/delete trigger records intent for every write path in the same
transaction. Deletion advances the revision and clears the previous result
while preserving any outstanding lease.

Recovery claims rows using `FOR UPDATE SKIP LOCKED`. Completion requires the
same revision and lease token and an unexpired lease. Registration claims
stop at the scheduled time. An absence confirmed early must be rechecked
after the execution deadline plus 15 minutes. Cleanup removes at most 100
unleased absences per batch after a post-recheck confirmation has aged more
than seven days. Pending and failed intents remain recoverable.

V44 adds nullable `execution_retry_at` to the outbox. Existing rows remain
eligible with a null timestamp. A failed recovery attempt sets the timestamp
one minute ahead while the corresponding desired state is still `PRESENT`.
Due and expired recovery scans exclude deferred instructions and order their
next eligible attempts by the retry timestamp. The field affects recovery
scans only. Individual execution still uses the original timestamps, locks
and financial checks. This field is independent of Scheduler retry metadata.

---

## 6.3 `account_closure_request`

Purpose: Manager-reviewed account closure request.

Key fields:

- `id`
- `account_id`
- requester/customer reference
- review Manager reference
- reason
- `valid_till` where applicable
- status
- timestamps

Constraint:

- Only one active closure request is allowed for an account.
- The request cannot be modified in place; it must be cancelled/deleted before another active request can be created.

The request is temporary. The Account itself is permanent historical data.

V34 adds the request table and a partial unique index for one pending request
per account. The account and customer pair must match the existing account
owner. Pending requests can be deleted by the owner. Manager reviews store
`APPROVED` or `REJECTED` with the reviewer, timestamp and optional reason.
Cleanup removes expired rows in batches, including resolved rows whose
original validity ended. The permanent audit record retains the account ID
and decision.

`bank_configuration.account_closure_request_validity_hours` is required for
new requests. `account_closure_cooling_days` defaults to 90. The request
stores `valid_till` at creation and the account stores the cooling end time
at approval. Final closure and clearing the matching default phone UPI
destination commit in the same transaction. Expiry checks use database
time after locking the affected row. A stale lifecycle job must match
the saved status, deadline and generation before applying a transition.


---

## 6.4 `branch_transfer_request`

Purpose: workflow for moving one account between branches.

The request references the original account and owner, immutable source and
destination branches, and the configuration-history version used to calculate
`valid_till`. Each review stores its Manager and historical branch assignment,
its time, and its optional note. Destination approval requires a different
Manager. A second approval saves the next window opening in `scheduled_at`.

A partial unique index covers both approval stages and scheduled or processing
requests. Account row locks serialize submission with closure. Cleanup deletes
only expired approval-stage rows and records an audit event. Rejections,
cancellations, and scheduled requests keep their review history and outcome.

The account number does not change during a branch transfer.

### `account_branch_relocation`

Each move retains the account, owner, original and destination branches,
execution time, account balance, and both branches' deposit positions before
and after. For a positive balance the evidence references a successful
`ACCOUNT_BRANCH_RELOCATION` financial event with two deposit movements and
four journal entries. A zero-balance account has relocation evidence without
a financial event. Database triggers require the evidence and deposit
positions to reconcile before accepting a branch change. Previous account
opening results and transaction snapshots keep their original branches.

The account routing revision advances on every move. Beneficiary proofs
bind the revision, so a return to a former branch does not restore a stale
proof. Saved beneficiaries retain the account ID and resolve the live IFSC.

Scheduled and processing requests are indexed by their execution time and ID.
The worker uses that index to scan due work. A completed request and its
relocation evidence must appear in the same transaction. The evidence records
the execution time. The financial journal retains its monotonic posting time.

Loan review routing uses a separate branch and relocation reference. Credit
applications retain a snapshot of their submission branch when rerouted.
Credit-limit routing uses a separate current branch on the card and on its
pending requests, leaving the issuance and submitted-branch foreign keys in
place. Resolved decisions retain their review branch.

---

## 6.5 `branch_funding_request`

This branch-owned permanent history records the originating Manager and
assignment, requested amount, reason, creation instant, and configuration
history version. A partial unique index allows one pending request per branch.
The request has no expiry. A retained digest prevents reuse of a successful
creation key after receipt cleanup. The independently configured funding
policy and its previous versions are stored in configuration history.
Branch opening allocations keep their original independent policy.

A request permits one transition from `PENDING` to `APPROVED` or `REJECTED`.
A successful approval records the deciding Admin, decision instant and reason,
actual amount, approval policy version and a unique financial event. A rejection
requires a reason and keeps its decision without a financial event. Each
approval attempt links its same-transaction event to the request, Admin and
policy through immutable `branch_funding_attempt` evidence. A shortfall attempt
retains the failed event and key digest while the request stays pending.

---

## 6.6 `customer_profile_change_request`

A request references its owner, review branch and the append-only
`profileChangeValidityPolicy` version used to compute its exclusive
`valid_till`. PostgreSQL stores typed proposed name and address values, a
comparison snapshot scoped to those same fields, the reason, creation time
and workflow state. The partial unique index applies across all branches
for a given customer.

Cancellation removes the pending row transactionally with its audit event.
Submitting after expiry removes the existing expired row under lock before
inserting the new request. Physical cleanup uses a bounded expiry
index scan with `FOR UPDATE SKIP LOCKED`. Submission receipts retain the
reference only and cannot return the contents of deleted requests.

A recorded decision includes the Manager and active assignment, the decision
timestamp and any decision reason. Its status and evidence are immutable.
Live routing changes reference the transaction's account relocation or branch
consolidation. A consolidation cannot complete if a live review remains at the
source. The expiry worker selects pending rows only.

### Customer request cleanup schedule

V93 adds `request_cleanup_hour_ist` (0–23, default 5) and
`request_cleanup_interval_days` (1–30, default 1) to `bank_configuration`.
It seeds only the separate `request_cleanup_schedule` singleton. The row
stores the last completed Asia/Kolkata date and, during an active pass, the
slot and two frozen UTC cutoffs at microsecond precision. The active fields
are set and cleared together. An active date must follow the completed
date, which can only advance.

One READ COMMITTED transaction claims the progress row with
`FOR UPDATE SKIP LOCKED`. The ordered scans each take up to 25 rows
by deadline and ID with `FOR UPDATE SKIP LOCKED`. Money requests, closure
requests, and payment quotes use the PostgreSQL cutoff. Branch transfer and
profile change use the application cutoff. Every scan includes deadlines
at or before its cutoff. Branch transfer and profile expiry audits commit
with their deletions and the progress update.
A full store keeps the pass active. A short batch across all stores
completes the pass, and locked rows can wait for the next slot.

---

# 7. Financial Transaction Tables

## 7.1 `financial_transaction`

Purpose: permanent finalized financial event.

Key fields:

- `id`
- `transaction_reference` — unique business/reference ID
- transaction type
- payment method/rail
- status
- amount — `NUMERIC(19,2)`, represented as `BigDecimal` in Java; all monetary values are in INR
- `fee_amount` — exact INR `NUMERIC NOT NULL DEFAULT 0`, constrained to two decimal places
- `applied_fee_rate` — exact `NUMERIC` percentage to four decimal places. Debit-card purchases store the applied percentage, including zero. Other implemented event types leave it null.
- `credit_balance_applied_amount NUMERIC(19,2) NOT NULL DEFAULT 0.00` — the card credit balance consumed by a credit-card purchase
- nullable `debit_card_id`, `credit_card_id`, `loan_id` and `credit_card_billing_cycle_id` references where the event relates to those resources
- `merchant_category` where applicable
- `is_international` where applicable
- transaction timestamp
- remark/reference fields where required
- failure reason where applicable
- created timestamp

Card purchase rows identify the exact debit or credit card used. A UPI transaction records the general `UPI` payment method/rail but does not store the particular UPI identifier used to initiate it. A card-linked fee is retained with the same permanent financial event as its purchase.

The table does not contain one overall customer-facing `DEBIT/CREDIT` direction because one transaction may contain both.

A finalized financial transaction is immutable.

Migration V15 introduces the permanent event and party tables. The initial
financial transaction type is `CENTRAL_FUND_INJECTION`. It represents an
administrative event and has a null payment method. V15 stores the final
`SUCCESS` and `FAILED` statuses and requires a reason for a recorded failure.
Card-specific and other resource-dependent fields are introduced with their
own workflows.

V51 adds `DEBIT_CARD_PURCHASE` with rail `DEBIT_CARD` and the exact
`debit_card_id` and `purchase_account_id`. A composite foreign key proves
the card belongs to the account. The row stores the merchant category,
online and international flags, base amount, fee and fee percentage. The
merchant display name is the `EXTERNAL_MERCHANT` party snapshot. A
partial index orders the exact card's history by transaction time and
ID. Another partial index covers account and date-range usage with the
base amount and international classification.

A deferred purchase check requires the account debit, matching branch
deposit movement, the exact set of ledger entries and balance changes
in the recording transaction. The existing immutable financial history
and balanced journal checks also apply.

Database triggers reject updates, deletes and truncation of financial history.
A party snapshot must be inserted within the same PostgreSQL transaction as its
parent financial event. PostgreSQL stamps the creating transaction's full ID
on the event for this purpose.

---

## 7.2 `transaction_party`

Purpose: participants in a financial transaction.

Key fields:

- `id`
- `financial_transaction_id`
- `party_type` — `ACCOUNT`, `BRANCH`, `CENTRAL_LEDGER`, `EXTERNAL_MERCHANT`, `DEBIT_CARD`, `CREDIT_CARD`, `LOAN`
- party reference
- display-name/reference snapshot

The snapshot keeps historical transaction details understandable even if an operational name later changes.

---

## 7.2A `central_ledger_movement`

V17 stores one immutable Central Ledger balance effect per applicable financial
event. The transaction foreign key is also the primary key. The row contains
the previous and resulting authoritative INR balances. The event provides the
amount, type, reason and timestamp.

For a successful injection PostgreSQL checks for the Central Ledger party, a
movement whose increase equals the event amount, and exactly one funding-asset
debit and one capital-equity credit for that amount. A failed outcome cannot
have a movement. The checks run before commit.

The injection's idempotency result identifies the financial transaction UUID.
The success audit references the business transaction reference and records the
old and new balances as canonical decimal strings in typed audit state. Cleanup
of expired idempotency records leaves the financial and audit records available.

V18 adds a partial financial transaction index on timestamp and UUID for
successful injection history. The movement primary key supports the join,
and the index supports ordered pages and date filtering. V31 adds the
`ACCOUNT_INITIAL_FUNDING` decrease and an index for successful account
funding history. Failed account openings have no Central Ledger movement.

---

## 7.3 `transaction_account_effect`

Purpose: record the effect of one transaction on one customer account.

Key fields:

- `id`
- `financial_transaction_id`
- `account_id`
- `direction` — `DEBIT` or `CREDIT`
- `previous_balance`
- `resulting_balance`
- `amount` — positive

V31 requires the recorded movement to match the balance delta. PostgreSQL
rejects changes to account balances without a matching effect in the same
transaction. Effects can be recorded only by the transaction finalizing the
successful event and are immutable afterward.

Customer-facing meaning:

- `DEBIT` = money left this account.
- `CREDIT` = money entered this account.

This is separate from accounting debit/credit used by the ledger.

Normal customer history exposes only the caller's account ID, direction
and amount on each effect. The two balances remain stored for internal
reads and statement rendering.

### `account_opening_funding`

V31 ties the event to its original customer and branch, and to its account
when successful. The account reference is unique and must share the event's
PostgreSQL recording transaction ID. The event and permanent parties retain
the original account number and branch name for the opening result. A
failed event keeps the customer and branch references for replay of the
failure, with an empty account reference.

The database permits one opening funding event per PostgreSQL transaction.
Deferred checks require four exact journal lines, one customer credit from zero,
one Central Ledger decrease and one branch deposit increase. It checks the
operational changes against the recorded effects before commit. A
transaction stamp on each ledger balance requires all four posted changes
to have actually updated their positions once in the recording transaction.
Failed events carry no effects, ledger entries or newly opened account.

### `account_opening_result`

V32 stores the original default phone UPI primary flag against the successful
funding event. PostgreSQL requires that the result be recorded in the posting
transaction and match the customer's mapping at commit. The primary flag is
immutable. Account number and type, original branch code and name, and opening
balance are reconstructed from permanent identity and financial records.
An idempotency result points to the finalized event. For an insufficient-funds
event the retained result is a failure and there is no successful opening snapshot.

---

## 7.4 `branch_financial_movement`

Purpose: historical branch-level effect created by a financial transaction.

Key fields:

- `id`
- `financial_transaction_id`
- `branch_id`
- affected position type
- `direction` — `INCREASE` or `DECREASE`
- positive `amount`, nonnegative `previous_position` and nonnegative `resulting_position`

A same-branch transfer normally creates no branch customer-deposit movement. A cross-branch transfer creates the required source and destination branch effects.

V22 allows one net movement per branch and position type for a financial transaction. The signed amount must equal the change in position. Movement history is immutable and can only be created in the transaction that records a successful event eligible to move a branch position. Central capital injection is ineligible.
V31 permits account funding to increase `CUSTOMER_DEPOSIT_POSITION`.
Initial branch allocations move `BRANCH_FUNDS`.

---

V35 allocates branch IFSC values from `APEX0000001` through
`APEX0999999`. The database backfills in creation-time and branch-ID order,
allocates future values from the bounded sequence, and enforces uniqueness
and immutability.

V36 allows `ACCOUNT_TRANSFER` financial events with `ACCOUNT_IFSC`,
`OWN_ACCOUNT` or `UPI` methods. The permanent parties identify the source
and destination and snapshot account identity, ownership and account number.
A successful transfer has two account effects. Within a branch, the
journal debits and credits the same deposit liability with no net branch
movement. Across branches, the journal moves both deposit backing and
liability, with one deposit movement on each side. Branch operating funds
and Central Ledger retain their balances.

The bank configuration sets the minimum and maximum, optional rail caps,
a daily monetary maximum, an optional daily count and the OTP threshold.
Principal counts toward the daily monetary limit. Database validation
rejects fractional cents in configuration. A rail fee is an exact fixed
amount and defaults to zero. Fees debit the source account and its branch
deposit liability and backing. The ledger credits bank-level `FEE_INCOME`
and debits the dedicated `TRANSFER_FEE_BACKING` asset. A same-branch fee
creates one deposit movement for the fee. The finalized event stores the
applied fee separately from the principal.

V37 binds transfer authorization to the existing OTP challenge lifecycle.
Account number, holder name and IFSC snapshots are recorded for newly
posted transfer parties. Rows recorded before V37 retain their previous
snapshot data. History reads authorized permanent events and per-account
effects directly. Both UPI and phone payments use the `UPI` method in the
permanent event and the same account party and effect rows. The original
UPI UUID and address are absent from the permanent financial records. The
temporary OTP fingerprint binds stable routing identity and credential
revision. V40 is sufficient for immediate UPI payments.

# 8. Double-Entry Ledger

## 8.1 `ledger_account`

Purpose: accounting accounts used by the bank's internal ledger.

Examples include:

- Central Ledger funding/capital accounts
- Branch Funds
- Customer Deposits
- Loan Receivables
- Credit-Card Receivables
- Customer Credit-Card Balance Liability
- Interest Income
- Fee Income
- Merchant Settlement Clearing
- Rewards Liability
- Rewards Expense

The exact chart of accounts can grow without changing the transaction model.

V16 initializes these two system positions. Both opening balances are `0.00`
INR and the migration creates no financial event or entry.

| Code | Type | Normal balance | Position |
| --- | --- | --- | --- |
| `CENTRAL_FUNDING` | Asset | Debit | Spendable Central Ledger funding |
| `SYSTEM_CAPITAL` | Equity | Credit | Capital source accounting counter-position |

A debit increases the funding asset and a credit increases equity. The reverse
side decreases the corresponding position. The database protects account codes
and IDs from edits and enforces a nonnegative `CENTRAL_FUNDING` balance.

V31 seeds the expense at zero. Finance opens the two branch-scoped positions
at zero when a branch first receives customer account funding. The branch UUID
suffix is required for branch-scoped codes.

| Code | Type | Normal balance |
| --- | --- | --- |
| `ACCOUNT_OPENING_EXPENSE` | Expense | Debit |
| `CUSTOMER_DEPOSIT_BACKING:<branch UUID>` | Asset | Debit |
| `CUSTOMER_DEPOSIT_LIABILITY:<branch UUID>` | Liability | Credit |

For account opening, both branch deposit ledger balances reconcile to the
Branch Customer Deposit Position. Individual customer balances reconcile
through account effects. Branch Funds retain their separate operating asset.

V51 seeds zero-balance bank positions `MERCHANT_SETTLEMENT_CLEARING`
(liability) and `CARD_PURCHASE_BACKING` (asset). A debit-card purchase
credits settlement clearing by the base amount and credits bank
`FEE_INCOME` by any fee. It debits Customer Deposit Liability by their
sum. The branch Customer Deposit Backing credit and bank Card Purchase
Backing debit reclassify the same sum and preserve branch reconciliation.

For manual and automatic credit-card repayments, debit the paying branch's
Customer Deposit Liability and the bank's `CREDIT_CARD_REPAYMENT_BACKING`
asset. Credit Credit-Card Receivables and the paying branch's Customer
Deposit Backing. All four entries use the payment amount. The paying
account, branch customer deposit position and card outstanding amount
decrease by that amount. Branch Funds and Central Ledger funding have
no repayment effect. `CARD_PURCHASE_BACKING` remains specific to debit-card
purchases.

Key fields:

- `id`
- account code — unique
- account name
- account type
- status
- current balance where maintained operationally
- timestamps

---

## 8.2 `ledger_entry`

Purpose: immutable accounting entry attached to a financial transaction.

Key fields:

- `id`
- `financial_transaction_id`
- `ledger_account_id`
- `entry_type` — `DEBIT` or `CREDIT`
- positive amount
- entry timestamp

### Double-entry rule

V16 rejects successful events without equal, positive debit and credit totals
and failed events with any accounting entries. PostgreSQL checks totals in
commit-time constraint triggers. Ledger entries can be added only by the
transaction that created the parent event. Updates, deletes and truncation
of ledger entries are rejected.

Every completed financial movement must balance:

```text
SUM(DEBIT amounts) = SUM(CREDIT amounts)
```

A transaction is not financially complete merely because an Account balance changed.

For example, a simple customer transfer may produce:

```text
Ledger Account A     DEBIT   ₹5,000
Ledger Account B     CREDIT  ₹5,000
```

A more complex transaction may require several ledger entries, such as a fee or interest component, while still keeping total debits equal to total credits.

Operational balances such as `account.balance` are kept for efficient reads. They are not recalculated from the entire ledger for every normal API request.

The ledger provides the accounting record that supports those operational balances.

Ledger entries are immutable and are never edited to correct a financial mistake. Corrections are represented by new compensating financial events.

---

# 9. Card Tables

## 9.1 `debit_card`

Purpose: debit card tied to one eligible account.

Key fields:

- `id`
- `account_id` — FK to `account` with a partial unique index (`WHERE status NOT IN ('REPLACED', 'EXPIRED', 'CLOSED', 'PERMANENTLY_UNUSABLE')`) so historical replaced/expired cards are retained while allowing at most one active/usable debit card per account.
- card number encrypted at rest
- `last_four`
- expiry
- activation/status fields
- limits/settings
- timestamps

Debit and credit card list and detail reads expose masked numbers. The
number reveal operation restores the original simulated number from its
authenticated envelope. CVV is derived on demand and PIN is never stored in
plaintext.

### V97 protected card revelation

`V97__bind_card_credential_revelation.sql` adds `cvv_key_version INTEGER
NOT NULL DEFAULT 1` to `debit_card` and `credit_card`. Both tables
require a positive version and guard it against updates with
`guard_card_cvv_key_version()`. Existing cards retain their identifiers,
owners, encrypted numbers and historical activity and receive version 1.
Issuance with valid, enabled CVV configuration uses its active version for
new cards, including debit replacements. Disabled or invalid configuration
uses version 1. Historical versions refer to protected configuration,
with no fallback to another version.

V97 extends the OTP purpose constraint with
`CUSTOMER_DEBIT_CARD_NUMBER_REVEAL`, `CUSTOMER_DEBIT_CARD_CVV_REVEAL`,
`CUSTOMER_CREDIT_CARD_NUMBER_REVEAL` and `CUSTOMER_CREDIT_CARD_CVV_REVEAL`.
Other OTP purposes retain their existing schema and behavior.
`chk_otp_card_reveal_binding` requires an owner, request fingerprint and
attempt digest, with string card, generation and auth-revision bindings on
pending and verified challenges. A consumed reveal row clears its context.
The partial unique index `ux_otp_card_reveal_attempt` scopes the attempt
digest to its user and purpose while the row is retained. The existing
`number_ciphertext` envelopes and number fingerprints are preserved.
CVV values, reusable CVV verifiers, key bytes and sensitive HTTP responses
have no database storage. Revelation never produces idempotency snapshots.

One eligible account can have at most one active debit-card relationship in V1.

V45 stores the simulated number as an AES-GCM envelope and enforces global
uniqueness on its keyed fingerprint. An account FK and update trigger
enforce the permanent card-to-account relationship. The partial unique
index includes issued and blocked cards. Terminal status is immutable.
The card row includes `expires_at`, `activated_at`, an optional Argon2id
hash and credential revision, the four exact INR limits, and an optimistic
row version. The online and international flags default to false. V46
adds the card-bound activation purpose to `otp_challenge`. The proof
records its card, account generation and owner authentication revision
and is consumed in the activation transaction. V47 adds the debit-card PIN
management purpose with the same card binding and a credential-revision
check. Redis holds temporary PIN attempts and blocks, outside the
PostgreSQL business transaction. V48 registers the debit-card servicing OTP
purpose and its card binding in `otp_challenge`. Blocking, unblocking, and
control changes use the existing status, control and row version fields.
The blocking reason is retained with the audit event.

V50 adds the permanent block reason and immutable `replaces_card_id`.
A unique constraint allows one successor per predecessor and a composite
FK keeps them on the same account. The partial current-card uniqueness
continues to apply during replacement. A partial expiry index covers
issued, active and blocked cards. The account closure transaction marks
the current card closed, or expired when the expiry boundary has elapsed.

---

## 9.2 `credit_card`

Purpose: customer-owned credit card.

Key fields:

- `id`
- `customer_id`
- card number encrypted at rest
- `last_four`
- expiry
- credit limit
- `outstanding_amount` — non-negative current amount owed
- `credit_balance NUMERIC(19,2) NOT NULL DEFAULT 0.00` — unused customer credit created only by excess reward redemption in V1
- `online_enabled` — separate online/e-commerce control, default `FALSE`
- `international_enabled` — separate international purchase control, default `FALSE`
- automatic payment account reference
- activation/status fields
- timestamps

Available `credit_balance` is applied first when a new purchase and its fee are posted. The remaining amount increases `outstanding_amount`. Credit-card bill overpayments do not create `credit_balance` in V1.

A credit card is owned by the customer, not permanently by its payment-source account.

---

## 9.3 `credit_card_application`

Purpose: Manager-reviewed credit-card application.

Key fields:

- `id`
- `customer_id`
- `branch_id` — branch whose Manager reviews the application
- requested/product information
- review Manager reference
- status
- `valid_till`
- decision/reason fields
- timestamps

The customer must have at least one active account in the selected branch when the application is submitted. An application may end without producing a card.

---

## 9.4 `card_limit_request`

Purpose: temporary request to change a debit-card or credit-card limit when the active card policy requires a review workflow.

Key fields:

- `id`
- target card reference
- requester
- requested limit
- decision
- `valid_till`
- timestamps

Exactly one card target is associated with a request. The implementation may use two nullable FKs with a database check constraint or another equivalent representation, but a request must never point to both a debit card and a credit card at the same time.

V49 implements the debit-card target. The card and account composite foreign
key fixes the request to the card used at submission. The account and
customer foreign key fixes its customer. Requests record the original and
approved amounts, limit type, submission branch, validity, status and any
Manager decision and decision branch. An exact numeric constraint bounds
the amounts and the partial unique index permits one pending request per
debit card and limit type. Expired, invalidated and decided rows are retained.
Manager reads and decisions use the linked account's current branch. Future
credit-card support may add its own target FK and active-request uniqueness
while preserving the invariant that exactly one target is present.

V52 adds the credit-card target, including a foreign key to the owning
customer and issuing branch. The credit-card partial unique index enforces
one pending limit request per card. The debit-card target and type-specific
pending limits continue to use their earlier constraints.

---

## 9.5 `credit_card_billing_cycle`

Purpose: permanent billing-cycle history.

Key fields include:

- `id`
- `credit_card_id`
- cycle start date
- cycle end/statement date
- opening outstanding
- spending
- closing outstanding/statement amount
- minimum due
- paid amount
- interest/fees
- payment due date
- status
- automatic-payment attempt timestamp
- overdue assessment timestamp
- timestamps

The statement date and payment due date are separate. Once the cycle is billed, its statement amount, minimum due and due date are frozen. The active cycle may be `OPEN`; a billed cycle can be unpaid, partially paid, paid or overdue according to the current minimum-due rules. Automatic-payment and overdue assessment state is retained so retries cannot apply a duplicate payment or fee.

Only one `OPEN` billing cycle is allowed per credit card, enforced with a partial unique index on `credit_card_billing_cycle(credit_card_id) WHERE status = 'OPEN'`. The statement-closing transaction locks the card and current open cycle, bills that cycle and creates the next open cycle atomically. A repeated or concurrent invocation cannot create a second open cycle.

Billing cycles remain historical financial records.

Store unpaid principal separately from interest and fees. Each charge has
one collectible cycle. Opening outstanding is a historical snapshot of
carried debt. It does not establish a new collectible obligation.

Keep the billed minimum-due policy, the due-date assessment inputs, the
applied interest rate and late fee, and the results of assessment. A cycle
can be assessed at most once. Newly assessed interest and fees are booked
into the open cycle and are excluded from subsequent interest bases.

V55 links each new charged assessment on the source billed cycle via
`assessment_transaction_id`. The journal event identifies the receiving
open cycle. PostgreSQL checks both links and reconstructs the cutoff values
from durable allocations. Pre-V55 assessed cycles retain their historical
values and may lack the source link. V55 can recover pre-existing open
cycle minimum-due terms only from dated policy history consistent with
their persisted dates. Missing or inconsistent terms abort the migration.
Already-billed statements are immutable and discrepancies require
authorized reconciliation before proceeding.

V56 adds `credit_card_settlement_account_id` to the permanent financial
event, with an ownership foreign key. Settlement verifies the complete
journal and the funding, branch deposit, destination balance, and card
credit effects in the same transaction. The journal debits Customer
Credit-Card Balance Liability and Branch Customer Deposit Backing and
credits Branch Customer Deposits and prefunded Central Ledger funding.

`closed_score_pending` marks a positive, fully settled, unassessed
statement when its card closes before cutoff. A partial index on
`(due_date, id)` supports the bounded maintenance scan. Completion clears
the pending flag in the same transaction as the score decision.
PostgreSQL checks that each new positive statement assessment or due
check after activation has a decision for the card owner and cutoff.

---

## 9.6 `credit_card_cycle_payment_allocation`

Purpose: record how one permanent credit-card payment financial transaction is allocated across one or more billed cycles.

Key fields:

- `financial_transaction_id` — FK to the permanent payment transaction
- `credit_card_billing_cycle_id` — FK to the affected billing cycle
- allocated amount
- created timestamp

Constraint:

- `(financial_transaction_id, credit_card_billing_cycle_id)` is unique.
- Allocated amounts must be positive and their sum must equal the portion of the payment allocated to billing cycles.
- A manual payment is allocated to the oldest unpaid billed cycle first and can continue to later cycles only after the earlier cycle's remaining amount is covered.
- The backend rejects a payment greater than the total remaining billed amount; it does not create a card credit from bill overpayment in V1.
- Auto-pay targets the full remaining balance of the statement whose due date is being processed and either posts the full amount or creates no payment movement.

V54 stores the principal and charge portions of each allocation separately.
The event timestamp is retained for cutoff reconciliation. The same
allocation table records reward redemptions applied to card debt. The sum
of allocations agrees with the payment amount or the debt portion of a redemption.

---

## 9.7 `credit_card_reward`

Purpose: reward earning/redemption history.

Key fields:

- `id`
- `credit_card_id`
- reward event type
- points/amount
- related transaction reference where applicable
- expiry/redemption data
- timestamp

An earning lot stores whole points and the earned INR value per point.
Redemption and expiry consume the lot's remaining points without updating
historical event amounts. Expiry debits Rewards Liability and credits
Rewards Expense at the original value of the expired points.

---

# 10. Loan Tables

## 10.1 `loan_product`

The current product stores an immutable canonical code, current version, activation state, descriptive fields, ordered principal and tenure bounds, annual nominal interest and fee percentages, flat overdue fee, age bounds and minimum Trust Score. Money uses `NUMERIC(19,2)` and percentages use scale four. Each successful insert or update appends its complete row to `loan_product_version`, keyed by product ID and version. The audit event identifies the actor and the version transition. Products are deactivated in place and version records are immutable.

The versioned `loanValidityPolicy` is stored in `bank_configuration` and `configuration_history`. It controls future request deadlines and starts at 14 days for applications and 7 days for revised offers in the simulation. No products are seeded.

---

## 10.2 `loan_application`

Purpose: customer loan request and Manager review workflow.

Key fields:

- `id`
- `customer_id`
- `loan_product_id`
- `branch_id` — branch whose Manager reviews the application
- temporary disbursement destination account reference (nullable until selected)
- requested amount/tenure
- offered/approved amount where applicable
- Manager decision
- customer acceptance/decline state
- `valid_till`
- timestamps

Submission records the immutable product version reference, submitted age and live Trust Score, validity policy version, requested principal and tenure, branch, and deadline. The immutable version row supplies the terms snapshot. The nullable destination is constrained to an owned account. When set, it carries the customer's verified mandate timestamp and destination revision. The active uniqueness index covers `PENDING_REVIEW`, `OFFER_PENDING` and `ACCEPTED_AWAITING_FUNDS`. Customer cancellation and Manager rejection are retained as terminal operational outcomes.
A revised offer records its own ID, deadline and validity policy version and retains the original
application deadline. The Manager decision and the customer response use separate timestamps.

One customer cannot have multiple active applications for the same product where the business rule prohibits it.

When a Manager approves a modified loan offer and the customer accepts that offer before `valid_till`, the application automatically triggers loan creation and disbursement without returning to the Manager review queue.

---

The local expiry use case deletes up to 100 expired pending reviews or open offers per call. It locks rows in deadline and ID order with `SKIP LOCKED` and records the expiry audit event in the same transaction. Resolved rows, accepted applications, product versions and any retained idempotency receipts remain available under their own retention rules.

Accepted-offer recovery selects up to 100 due rows ordered by next attempt time and application ID.
Each item uses a separate 10-second transaction after the 15-second remaining-time check. A rolled-back
candidate remains due for the next pass. Successful postings, contracts, installments
and audit events commit together. Discovery failure, cancellation or loss of database availability
stops the pass.

## 10.2A `loan_origination`

One immutable row ties the successful disbursement event to a unique application and loan ID.
It records the borrower, lending branch and destination account. The event records the gross
principal and withheld fee. The account effect credits the net proceeds and retains the
destination balance before and after posting.

Disbursement credits Branch Funds by the gross principal in the journal, reducing the branch's
available funding, and debits Loan Receivables by the same amount. Net proceeds debit Customer
Deposit Backing and credit Customer Deposit Liability. A nonzero withheld fee debits Loan
Processing Fee Backing and credits Fee Income. The branch movement records both the gross
funding decrease and the net deposit increase. PostgreSQL checks the exact parties, account
and branch effects, and journal entries in the transaction that records the event.

## 10.3 `loan`

Purpose: actual customer loan contract.

Key fields:

- `id`
- `customer_id`
- originating application reference
- loan product reference
- `branch_id` — current servicing branch
- final disbursement account
- `emi_payment_account_id` — current account used for automatic EMI deduction, nullable only where the workflow permits no linked account
- principal
- interest rate
- tenure
- EMI amount
- contractual fee/charge fields
- outstanding principal
- lifecycle status
- important contractual timestamps

The loan stores the frozen rates, fees, payment timing and origination facts. Its current servicing
branch and active EMI payment account are distinct from the historical origination branch and
disbursement destination. Later changes to the LoanProduct do not rewrite existing loans.
The origination event, application result, contract, schedule and audit entry must reconcile
before PostgreSQL commits the transaction. An active EMI account cannot enter suspension or closure.

---

## 10.4 `loan_emi`

Purpose: individual installment in a loan repayment schedule.

Key fields:

- `id`
- `loan_id`
- installment number
- due date
- EMI amount
- principal component
- interest component
- remaining principal
- status
- paid timestamp
- penalty/retry information where applicable

One loan has one stored reducing-balance schedule in installment order. The first and final
principal components reconcile to the original principal along with the intervening rows.
Due dates use calendar months anchored on the India-local origination date, clamped to the
last day in shorter months. The frozen collection schedule sets 09:00 India time on the due
day and again one and two days later. The overdue charge applies once from the first midnight
following the due day. Interest and charges are recognized on collection. Collection and active
mandate replacement are separate servicing operations.

### 10.5 `loan_payment`, `loan_payment_allocation`, `loan_mandate_change`

`loan_payment` links one permanent `LOAN_PAYMENT` event to the loan, owner, source account and
branches at posting. Successful events allocate principal, interest and charges by installment.
One allocation can satisfy an installment. Failed insufficient-funds events retain the requested
components with no allocation, balance change or journal. Source deposits and servicing Branch Funds
have independent branch movements. Loan interest uses the `LOAN_INTEREST_INCOME` position.

Repayment changes the outstanding principal and servicing version while preserving the originated
terms. The last regular allocation leaves zero principal and closes the loan at its posting time.
`loan_mandate_change` retains both account IDs, the consumed proof reference and the servicing
version. A mandate replacement carries no financial event. Permanent submission digests prevent
reusing finalized customer operations after the temporary response expires.

An early closure stores its contractual fee separately from the assessed installment charges.
Allocation rows retain collected principal, earned interest and assessed charges. The original
installment terms remain available, with `EARLY_SETTLED` for elapsed obligations satisfied by
closure and `WAIVED` for future obligations whose unearned interest is extinguished.

### 10.6 `loan_collection_slot` and `loan_emi_outcome`

Each installment has three distinct collection slots using the contract's frozen dates and debit time.
The pending-slot indexes support bounded current and elapsed scans. Each slot retains its terminal
outcome and, for a financial attempt, the event ID. Manual payment retires unused slots atomically.
An overdue or timely installment has one immutable deadline outcome. Misses use the first midnight
after the due date as their effective time and retain the contractual fee. Timely payments use the
financial event timestamp. Both kinds share the installment's score identity.

---

# 11. Trust Score Tables

## 11.1 `trust_score`

Purpose: current Trust Score for a customer.

Relationship:

```text
customer 1 ─── 1 trust_score
```

Key fields:

- `id`
- `customer_id` — unique
- current score
- timestamps

---

## 11.2 `trust_score_history`

Purpose: historical score changes.

Key fields:

- `id`
- `trust_score_id`
- previous score
- new score
- reason/source
- timestamp

Registration entries retain the original score and creation timestamp.
Statement decisions store the immutable source type and ID, outcome family,
reason, cutoff, recording timestamp, applied weight, configuration history
version, and before/after scores. A unique source and outcome-family key
also covers decisions whose weight is zero or whose score reaches a bound.
The score row serializes concurrent decisions for that customer.

---

# 12. Notification Tables

## 12.1 `notification`

V83 adds the temporary inbox. `recipient_id` references `user_account.id`.
`event_id` identifies the committed outcome, and the constraint on
`(event_id, recipient_id, type)` prevents a duplicate logical notice.
Category, priority, safe title and message, and an optional allowlisted
relative link are stored with `created_at`, `read_at` and `valid_until`.
`reference_type`, `reference_id` and `branch_id` are internal.

Indexes cover a recipient's newest-first page, unread items and expiry.
The retained Admin funding notice joins the durable funding request by
its internal reference. The notification retains its original expiry
when the request is decided. Cleanup leaves the funding history intact.

`bank_configuration.notification_retention_days` (default 10, range 1–365)
and `notification_cleanup_interval_hours` (default 24, range 1–168) use
the existing shared Admin version and audited change history.

## 12.2 `notification_delivery`

V84 adds one delivery per `(notification_id, channel)` for `EMAIL` or
`TELEGRAM`. The indexed channel queue stores status, a destination
revision, next due time or lease deadline, lease owner, publication and
submission counts, the last submission attempt and provider acceptance
timestamps, an ambiguity flag, and a bounded failure code. Deleting a
notification cascades only to its deliveries.

New UUID revisions on customer and employee email and customer Telegram
linkage rotate on changes. The prior revision stays invalid if an address
or a chat is later reused. Delivery rows carry revisions and resolve the
current address or chat only for a live owned attempt. The single-row
`notification_cleanup_schedule` serializes cleanup and retains the last
completed pass. The same local cleanup pass removes expired Telegram
challenges in a separate bounded batch. V87 permits intentional revision
rotation on an unlink even if no chat was set. V88 adds provider rejection
and rate-limit failure codes.

## 12.3 Reconciliation

V85 adds typed optional communication fields to the existing `audit_log`
and indexes the marked subset and relevant financial transaction types.
Each `notification_reconciliation_cursor` row stores the last committed
transaction-ID/UUID pair for a source. Its initial position is the
migration transaction. The checkpoint and generated notices are part of
one short database transaction. The checkpoint survives inbox expiry so
an old business outcome does not recreate a deleted notice.

---

# 13. Statement Tables

## 13.1 `statement_request`

V89 adds `statement_generation_hour_ist` and `statement_request_retention_days`
to the existing `bank_configuration` singleton. V90 adds temporary statement
work tables. V91 binds storage destination and expected size to upload
intents, with separate initial email attempts and resend submission state.
V98 adds the temporary artifact checksum. A request stores its owner, format,
India-local half-open date range, direction, UTC request time and cutoff, next slot, fixed execution
deadline, configuration version, hour and retention days. Criteria and
terminal state are immutable. A partial unique index permits one
`REQUESTED` or `PROCESSING` request per customer. Customer locking serializes
new requests with the transition that establishes the READY cooldown.

Each lease has an opaque token and deadline. Initial mail state and the
snapshotted V84 destination revision are stored separately from request
status. `READY` establishes `ready_at` and `expires_at` exactly 24 hours apart.
Both terminal outcomes set a separate metadata purge boundary. A failed
request does not affect cooldown. The general authenticated idempotency
store retains create and keyed resend receipts and their request fingerprints.

## 13.2 `statement_request_account`

The primary key is `(statement_request_id, account_id)`. A deferred constraint
requires a nonempty selection, and composite foreign keys enforce that both
the request and account belong to the same customer. Membership is inserted
with the request and can be removed through request cleanup.

## 13.3 `statement_object` and `statement_resend`

An object intent is committed before upload with the destination, expected
size and V98 `content_sha256 BYTEA`. The generated key uses an opaque UUID
and format inside the `statements/` prefix. A check constraint requires
exactly 32 digest bytes and a complete storage binding when a checksum is
present. The trigger requires the checksum on every insert and enforces
immutability across confirmation, retry, recovery and cleanup. A later
lease verifies bytes against the original persisted checksum when
recovering an interrupted upload.

V98 leaves the checksum null on pre-existing artifacts. The database
preserves existing request and resend state. Legacy bytes are unavailable
for reads and delivery. An exact legacy binding still allows cleanup, and
a reference without a complete destination remains ineligible for
automatic deletion. A matching cleanup lease records confirmed deletion.
Customers' email addresses and attachment bytes are outside these tables.

Each resend is a separate command with an opaque ID, destination revision,
lease, attempt state, and an exact reference to the READY artifact and expiry.
Only one resend per request can be active. After customer and request
locking, a new resend requires `expires_at > now + 105 seconds`. The
resend lease remains capped at the original expiry. Claims and retries
require strictly more than the 45-second execution budget after their
eligible start. A lease lost after submission begins is terminal and
ambiguous. The same submission rule applies to the initial attachment.
Metadata purge requires terminal delivery handling, completed object deletion,
and the stored retention boundary. Request deletion cascades to artifact
metadata, which removes the checksum. Confirmed missing keys count as
completed deletions. An unavailable or changed storage destination leaves
the durable cleanup record eligible for later retry.

---

# 14. Security and Audit Tables

## 14.1 `otp_challenge`

Purpose: durable OTP challenge record.

Key fields:

- `id`
- challenge ID/reference — unique
- `user_account_id` — nullable only for registration challenges created before an account exists and synthetic public recovery challenges for unknown accounts
- `purpose`
- `target_email` — destination used for OTP delivery where applicable
- `context_payload JSONB` — short-lived purpose-specific context such as the pending registration snapshot, including only the already-hashed password
- code hash
- `code_length` (V95) — issued digit count, with null for legacy challenges
- `recovery_suppressed` (V96) — set when a pending owned recovery challenge is found stale during resend
- status — `PENDING`, `VERIFIED` or `CONSUMED`
- `verified_at`
- `consumed_at`
- expires at
- attempt count
- created/updated timestamps and `last_code_issued_at` for the resend cooldown

A permitted rotation updates the verifier, issued digit count and
last-issuance time on the same pending row. V95 leaves pre-existing lengths
unknown. `expires_at` holds the verification deadline while pending and
the consumption deadline once verified. The UUID, expiry, attempt counter and purpose-specific
binding are preserved. Within cooldown the row and active code are reused.
Synthetic and suppressed recovery records advance the same metadata lifecycle
without sending email. V96 constrains suppression to pending owned customer
and employee recovery challenges. Suppression retains the owner, original
purpose binding and expiry. Setting it during cooldown leaves the last
issuance timestamp and length intact. A permitted rotation updates the
verifier, last issuance timestamp and length together. A check constraint
enforces the permitted nullable-user purposes. Registration snapshots do not create identity rows before OTP verification and are deleted during successful consumption or expiry cleanup.

The applicable policy supplies `max_attempts`. Customer rules come from bank
configuration and employee rules come from protected deployment configuration.

Redis contains the active fast-path OTP; PostgreSQL remains the durable record for status, expiry, consumption and fallback verification.

Customer LOGIN context uses the versioned JSON fields `version` (1),
`authRevision` (positive integral account revision), and `role`. Employee LOGIN
uses version 2 and adds the owning employee UUID in `employeeId`. The
`user_account_id` and `target_email` columns complete both bindings. Employee
challenges issued before version 2 require fresh credential verification.
Legacy unbound or malformed LOGIN rows are rejected by application verification, resend and consumption; fresh credential-verified initiation may delete an active stale row and create a new one in the same transaction, with an invalidation audit record. V11 does not rewrite legacy challenge contexts or add a new OTP status. The original expiry and attempt count remain unchanged on valid rotation. Expired rows remain subject to normal cleanup. Successful LOGIN completion performs both PENDING → VERIFIED and VERIFIED → CONSUMED in the same transaction as the account timestamp and successful authentication audit. A prior VERIFIED challenge cannot complete login; failed OTP attempts retain their durable count and audit before rejection.

Customer recovery binds a real challenge to its purpose, owner, authoritative
email and positive authentication revision. Its context contains
`recoveryBindingVersion` (currently 1), `authRevision`,
`recoveryIdentityDigest` and `recoveryRateLimitDigest`. The digests represent
the canonical lookup binding and the case-folded abuse-limit identity.
Synthetic challenges use the digest fields with no owner or destination.
When a binding changes, fresh initiation can create a new challenge while
the superseded row remains eligible for ordinary expiry cleanup. V12 indexes
active recovery lookups by purpose, binding digest and expiry.

V13 adds `recovered_login_id_delivery`. Each intent references the consumed
Forgot User ID challenge and stores the owning account, expected authentication
revision, deadline, lease and bounded attempt count. Workers resolve the login
ID and destination from the current eligible account at submission time. The
intent stores neither value. Deleting the expired challenge also deletes its
delivery intent. The due-work index excludes completed and exhausted intents.

`CHANGE_PASSWORD` context contains `passwordChangeBindingVersion` (currently 1),
`authRevision` and `passwordBinding`. The latter is an HMAC over the challenge
reference, owning account, revision and exact proposed password in a dedicated
domain. Consumption clears the context while the OTP's audit events remain available.

V14 adds a partial unique index on the owning user account for the
`CUSTOMER_EMAIL_CHANGE_CURRENT` and `CUSTOMER_EMAIL_CHANGE_NEW` purposes
in `PENDING` or `VERIFIED` state. An expired or stale binding can be
replaced under the account lock. A successful first-stage verification consumes
the current-email challenge and inserts the new-email challenge in one
transaction. The new challenge's JSON context signs the consumed reference,
owner, customer association, role, revision, and exact email addresses.
Completion updates the customer email and consumes the verified challenge in
the same transaction as the audit. V11 advances the authentication revision.

### Admin provisioning step-up

V27 adds `ADMIN_CREATE_MANAGER`, `ADMIN_CREATE_ADMIN` and
`ADMIN_REISSUE_INVITATION` OTP purposes. Each requires an account owner,
a request fingerprint and an idempotency-key digest. The active challenge
context stores a binding version, current Admin authentication revision,
target role and HMAC. A reissue challenge also stores the target employee UUID.
The HMAC binds the challenge, Admin account and employee identity,
authoritative Admin email, purpose, request fingerprint and key digest.
For reissue it also binds the current pending instance, generation and target
identity state. Consumption clears the context and retains the digests.

V27 creates `pending_employee_provisioning` with a UUID instance, one unique
employee reference, and a positive generation. The instance is the durable
marker for initial credential establishment. The employee and owning account
must both be inactive to authorize reissue. Provisioning creates the instance
and credential establishment will remove it. The employee identity and its
history survive invitation expiry and pending-record removal.

### Employee invitations

V28 adds `employee_invitation`. Each row holds a public reference, pending
instance ID, generation, employee/account/role identity, authoritative email,
authentication revision, protected secret digest, issuance and expiry, and
nullable consumption or revocation metadata. A composite foreign key ties the
employee, account and role to the same employee record. The pending instance
ID is retained in invitation history after the pending marker is removed, until authentication cleanup removes the
expired temporary invitation.
Unique indexes enforce one invitation per pending instance and generation
and at most one open invitation per employee. Usability also requires the
invitation to be unexpired and bound to current identity and pending state.

The digest is a keyed HMAC over the subject, generation, public reference and
a randomly generated 32-byte setup credential. The raw credential is held in
memory for post-commit email. The independently generated placeholder for the
mandatory account password column is persisted as an Argon2 hash. The inactive
account and employee, pending marker, invitation digest, creation audit,
consumed proof and completed idempotency record commit together.

Acceptance locks the account, employee, pending marker and invitation, then
rechecks the binding and expiry. It consumes the invitation, removes the pending
marker, and persists the password and eligible identity state with the audit.
Manager acceptance writes `DEACTIVATION_SCHEDULED` with the configured deadline.
The V24 trigger supplies the scheduling UUID. V11 advances the authentication
revision for both account and employee changes.

Reissue increases the pending generation and revokes any open invitation in the
same transaction as the replacement digest, step-up consumption and audit.
V29 indexes expiry for bounded authentication cleanup. Cleanup skips locked
rows and deletes expired invitation records only. The pending marker, employee
and audit history are preserved.

### Authentication cleanup schedule

V92 adds `authentication_cleanup_hour_ist` (0–23, default 4) and
`authentication_cleanup_interval_days` (1–30, default 1) to
`bank_configuration`. V92 seeds the operational singleton
`authentication_cleanup_schedule`. It stores the last completed India-local
slot date and, during a pass that needs another batch, the active slot date
and frozen UTC cutoff at microsecond precision. Schedule progress and the
ordered deletes commit in the same transaction. Stored expiry deadlines
remain authoritative for OTP, recovery delivery, invitations and idempotency.
Cleanup deletes in this order: expired idempotency records, expired recovery
delivery intents, eligible expired OTP challenges, then expired invitations.
A remaining delivery intent protects its challenge. Batches skip locked
rows. A short batch across all stores completes the slot even when locks
left some rows for a later pass. A database failure leaves the schedule and
eligible data in their pre-batch state.

### Employee password-change challenges

V29 adds the dedicated `EMPLOYEE_CHANGE_PASSWORD` OTP purpose and enforces a
single pending or verified row per owning account. Its versioned context holds
the revision, employee UUID, role and keyed password binding. The HMAC scope
also includes authoritative email, account and challenge reference. Consumption
clears the context. The account hash, consumed challenge and actor audit commit
together, and V11 invalidates prior refresh credentials by revision.

### Employee recovery

V79 adds `EMPLOYEE_FORGOT_USER_ID` and `EMPLOYEE_FORGOT_PASSWORD` to
`otp_challenge`. An owned challenge requires an email and a versioned context
containing the employee UUID, role, positive account authentication revision,
and recovery identity digests. A synthetic employee challenge has no owner
or destination, holds the recovery digests, and stays `PENDING`. The existing
recovery identity index serves lookups by purpose, digest, and expiry. Rotation
retains the challenge reference, deadline, and attempts.

Verified employee ID recovery uses the existing `recovered_login_id_delivery`
table. The worker reads the persisted challenge purpose to select the audience.
For employee delivery it checks the consumed challenge binding against the
eligible employee and current revision. Cleanup uses the same bounded expiry
batches for employee challenges and delivery intents.

### Manager re-enrollment

V80 adds `ADMIN_REACTIVATE_MANAGER` to the OTP purposes. Its provisioning
binding extends the existing Admin, target, and idempotency binding with the
target authentication revision and completed deactivation generation. The
normalized reason is part of the bound request fingerprint.

`manager_reactivation_eligibility` holds one current employee reference,
deactivation schedule UUID, and post-transition authentication revision.
Only due processing of an established, unlocked, unassigned Manager writes
this marker. V80 leaves historical inactive rows without provenance. A
successful re-enrollment request consumes the marker and sets the Manager
access generation on the account. The generation persists after acceptance
and is independent of ordinary password changes.

`pending_employee_provisioning.reenrollment_generation` identifies the new
workflow and matches the owning account's Manager access generation. Initial
provisioning keeps that field null. The existing invitation records keep
their generation, revision bindings, expiry, and bounded cleanup.

---

## 14.2 `telegram_link_challenge`

Purpose: durable, short-lived challenge for linking a customer's Telegram private chat to the authenticated bank account.

Key fields:

- `id`
- `customer_id` — FK to `customer`
- `proof_reference`, `auth_revision` and `linkage_revision` — the consumed proof and identity/linkage versions
- `token_hash` — unique hash of the random Telegram deep-link token; the raw token is not stored in PostgreSQL
- `status` — `PENDING`, `MATCHED`, `CONSUMED` or `EXPIRED`
- `matched_telegram_chat_id` — nullable until a valid `/start` update is processed
- `expires_at` — 30 minutes after creation
- `created_at`, `updated_at` and `consumed_at`

Rules:

- Only one unexpired active link challenge is allowed per customer. A repeated link request reuses the active token when the Redis token cache is available. If Redis has lost the raw token, the backend expires the prior unmatched challenge and creates a new challenge rather than storing or reconstructing a raw token from its hash.
- A challenge matches only a valid bank-issued start parameter and is bound to the customer whose authenticated request created it.
- Only the first valid `/start` update for a `PENDING` unexpired challenge can set `matched_telegram_chat_id`; later updates for that challenge cannot replace the first matched chat.
- A matched chat ID is persisted before the global update checkpoint advances.
- The authenticated customer must explicitly verify the match; only then is `customer.telegram_chat_id` updated and the challenge consumed.
- Expired challenges cannot be consumed and are removed by cleanup after expiry.

---

## 14.3 `telegram_update_checkpoint`

Purpose: durable singleton checkpoint and lease for the shared Telegram `getUpdates` queue.

Key fields:

- singleton checkpoint key
- `next_offset` — nullable until the first non-empty batch has been processed
- `last_nonempty_at` — database time of the last committed nonempty batch
- `lease_owner` — nullable poll-invocation identifier
- `lease_expires_at` — nullable time after which a crashed poll invocation can be replaced
- `updated_at`

A singleton checkpoint row with a fixed singleton key is inserted during database migration/bootstrap; `next_offset` starts as `NULL`. Every poll attempt acquires the lease on this same row, including the first poll before an offset exists. Recognized link matches and the next offset are committed in the same transaction. Redis mirrors the offset and first-match markers after commit with bounded expiry. PostgreSQL remains authoritative when the cache is missing, stale or unavailable. The first poll and polls at least 5 days and 23 hours after the last
committed nonempty batch omit `offset`. The next nonempty batch replaces
the checkpoint, including when Telegram has selected a lower update ID
after inactivity. Poll invocations are serialized through the database
lease and use its owner to fence the batch commit.

---

## 14.4 `idempotency_record`

Purpose: database-level protection against duplicate critical requests.

V10 stores a key digest, operation type, request fingerprint, status, optional
result reference and retention timestamps. The uniqueness constraint scopes a
key digest to its operation and either an authenticated account or a
registration challenge. A registration completion uses
`registration_challenge_reference` with no account owner, so a retry can find
the original result after the challenge is consumed. An expired retained
record rejects reuse until cleanup removes it. Committed results retain their
stored deadline independently of the OTP row. Synchronous processing writes
the claim and business result in one transaction, so there is no committed
in-flight claim for cleanup to remove.

---

## 14.5 `audit_log`

Purpose: historical record of important operational, administrative and security actions.

Key fields:

- `id`
- actor `user_account_id` where applicable
- actor role
- branch context where applicable
- action
- `entity_type`
- `entity_id`
- old state/details where appropriate
- new state/details where appropriate
- reason
- timestamp

The audited object is identified using:

```text
entity_type + entity_id
```

rather than adding a nullable foreign-key column for every possible audited table.

Audit logs and application logs are separate concerns.

V82 adds an index on `(created_at, id)` for timestamp bounds and stable
ordering. Search and detail use JDBC projections and preserve the historical
actor, branch and entity references.

## 14.6 `audit_export` and `audit_export_selection`

V82 stores a temporary job with the requester UUID, expiry, row count,
processing state, attempt count, optional lease deadline and fixed failure code.
The selection stores up to 5,000 ordered references to `audit_log.id`. Its
foreign key protects referenced audit events while selected. The job,
selection, idempotency result and acceptance audit commit atomically.

The worker atomically claims one pending job using `FOR UPDATE SKIP LOCKED`.
The attempt number and lease deadline fence completion. Bounded cleanup
deletes expired job rows and cascades only to their selections. Source audit
events and accepted idempotency results follow their existing lifecycle.
The durable audit receipt provides requester-scoped expiry status after job
cleanup. Export byte generation uses the selected events in ordinal order.

---

# 15. Administration Tables

## 15.1 `bank_configuration`

Purpose: current global Admin configuration.

The singleton stores typed card and workflow policies plus scalar rules
for OTP, transfers, UPI, accounts, requests, branches and registration
scoring. The Admin catalog projects these sources into typed API values.
Nullable required inputs remain unset until authorized setup. Optional
per-rail transfer maximums use the global maximum and the daily transfer
count may be null for no count cap.

V20 adds two nullable organization policies to the existing singleton.

- `initial_branch_funding` is a positive `NUMERIC(19,2)` INR amount when configured. Validate exact precision with `Money` before writing a value, because PostgreSQL applies the column scale on assignment.
- `manager_deactivation_grace_days` is an integer from 15 to 90 inclusive when configured.

Both values start unset. Changing either setting applies to future branch
creation or newly scheduled deactivation deadlines. Existing allocations and
deadlines retain the values applied when they were created.

V30 adds nullable `initial_savings_account_funding` and
`initial_current_account_funding` to the same singleton. PostgreSQL checks
each supplied amount against the positive `Money` range and exact cent
precision. The columns use unconstrained `NUMERIC` with explicit bounds
to reject amounts that would require rounding on assignment. Both settings
start unset. Policy readers handle the two types independently, and changes
apply to future openings.

V45 adds `debit_card_policy` and `configuration_version` to the singleton.
The typed policy starts unset and the version starts at zero. Admin policy
changes update the version and append a `configuration_history` row and
an audit event in the same transaction. Changes leave stored card expiry
and limits intact.

The typed setting includes Manager approval for increases, the pending
request lifetime in hours, the purchase OTP switch and the international
purchase fee percentage. The fee starts at zero. Older JSON remains
readable with Manager approval and purchase OTP enabled. Admin supplies
request validity before a review-required increase can be submitted.

---

## 15.2 `configuration_history`

Purpose: historical record of configuration changes.

Key fields:

- `id`
- configuration version/reference
- changed by Admin
- changed values/details
- reason where required
- timestamp

The migration creates the first `trustScorePolicy` history entry at its
actual activation time. It carries a configuration version and a migration
reason with a null Admin actor. Later revisions identify the authorized
Admin. The cutoff lookup orders by effective timestamp and configuration
version. Trust Score policy revisions and recorded decisions are immutable.

The primary key is the global version. The Admin history query selects
only catalog keys and uses version as the exclusive descending cursor.
Migration activation rows keep their existing null actor and prior value.
An Admin-authored revision requires its actor foreign key. Typed updates
use the existing schema. A previous value can be null when an Admin sets an
uninitialized policy, and earlier partial objects retain their stored
fields. The active row, history, audit and retained response commit together.

Configuration changes generally affect future operations and do not silently rewrite valid existing data.

---

# 16. Foreign-Key Delete Policy

The stored UPI foreign keys on `money_request.requester_upi_id`, `scheduled_payment.source_upi_id` and `scheduled_payment.receiver_upi_id` use `ON DELETE SET NULL`. Physical deletion of a custom UPI is therefore not blocked by a pending workflow. As part of the confirmed source-UPI deletion flow, future scheduled payments using that UPI as the source are explicitly deleted. Scheduled payments that reference the deleted UPI as the receiver remain in the database and fail deterministic validation at execution time; money requests whose requester-UPI reference is cleared fail validation at acceptance. Reuse of the same textual UPI address must never redirect an existing workflow.

The default approach is **not** to use broad `ON DELETE CASCADE` across financial/domain tables.

Examples:

- Deleting a Customer must not cascade-delete financial transactions.
- Closing an Account must not delete the Account.
- Decommissioning a Branch must not delete historical financial data.
- Ending a Manager assignment must not delete the Manager or branch work.
- Deleting a Beneficiary only removes that saved recipient relationship.
- Deleting a temporary Money Request does not affect the Customers or Accounts involved.

For temporary child records, explicit application-level deletion is preferred where the lifecycle has business meaning.

---

# 17. Important Database Constraints

The following constraints should be enforced at database level wherever practical.

## Identity

```text
user_account.login_id                 UNIQUE
customer.user_account_id              UNIQUE
customer.phone_number                 NOT NULL, UNIQUE
UNIQUE INDEX ON LOWER(customer.email)
customer.telegram_chat_id              UNIQUE WHERE NOT NULL
employee.user_account_id              UNIQUE
employee.employee_number              UNIQUE
UNIQUE INDEX ON LOWER(employee.email)
```

## Accounts

```text
account.account_number                UNIQUE
(customer_id, account_type)           UNIQUE WHERE status <> 'CLOSED'
```

## UPI

```text
upi.upi_address                       UNIQUE
customer.phone_number                 NOT NULL
customer.phone_number                 CHECK 10 digits, first digit 6-9
one DEFAULT_PHONE UPI per customer    UNIQUE WHERE type = 'DEFAULT_PHONE'
```

Custom UPI format restrictions that require business logic remain service-layer validation.

## Cards

```text
debit_card(account_id)                 UNIQUE WHERE status NOT IN ('REPLACED', 'EXPIRED', 'CLOSED', 'PERMANENTLY_UNUSABLE')
credit_card.credit_balance             CHECK credit_balance >= 0
credit_card.outstanding_amount          CHECK outstanding_amount >= 0
financial_transaction.fee_amount        CHECK fee_amount >= 0
financial_transaction.applied_fee_rate  CHECK applied_fee_rate >= 0.0000
financial_transaction.credit_balance_applied_amount CHECK credit_balance_applied_amount >= 0.00
credit_card_billing_cycle(credit_card_id) UNIQUE WHERE status = 'OPEN'
```

Credit-card ownership is not unique because one customer may own multiple credit cards.

## Trust Score

```text
trust_score.customer_id               UNIQUE
```

## Notification delivery

```text
(notification_id, channel)             UNIQUE
```

## Statement selection

```text
(statement_request_id, account_id)    PRIMARY KEY
```

## Financial integrity

Amounts should have appropriate positive-value constraints where the column represents an amount rather than a signed movement.

Balances should have non-negative constraints where the corresponding business rule requires it.

---

# 18. Active Request Uniqueness

Several workflows require one active request at a time.

The application must enforce these rules, and PostgreSQL should provide the final integrity protection where a partial unique index can represent the rule cleanly.

Examples:

```text
One active closure request per account
One active branch-transfer request per account
One active profile-change request per customer
One active unexpired Telegram link challenge per customer
One active funding request per branch
One pending debit-card limit request per card and limit type
```

A typical PostgreSQL approach is a partial unique index on the active state, for example:

```text
UNIQUE(account_id) WHERE status = 'PENDING'
```

The exact status predicate will follow the final state model.

This prevents two concurrent requests from both becoming active even if two API requests arrive at almost the same time.

---

# 19. Double-Entry Financial Integrity

The application transaction that changes financial state must also create the required accounting records.

A normal financial operation should conceptually perform:

```text
1. Validate business rules
2. Lock/recheck affected financial state where required
3. Update operational balances
4. Create FinancialTransaction
5. Create TransactionAccountEffect rows
6. Create BranchFinancialMovement rows where required
7. Create balanced LedgerEntry rows
8. Commit
```

If any required financial step fails, the database transaction must roll back the complete operation.

The database should never contain:

```text
Account balance changed
BUT
ledger not recorded
```

or:

```text
Ledger posted
BUT
account balance not changed
```

for a completed financial operation.

The exact locking strategy is an implementation detail, but PostgreSQL transaction boundaries are mandatory for the financial write.

---

# 20. Concurrency Rules

Database constraints alone are not enough for financial concurrency.

Important operations may require row-level locking or equivalent transaction-safe rechecking.

Examples:

- Two transfers from the same account at the same time
- Two customers attempting to accept/cancel the same request
- Manager approval vs customer cancellation
- Two attempts to create an active request
- Automatic EMI deduction vs manual EMI payment
- Scheduled job retry vs a previous successful execution
- Concurrent branch-manager replacement

The general rule is:

> Re-read and validate the authoritative state inside the transaction before applying a critical state change.

Do not rely on a value read earlier in the request if another transaction could have changed it.

The account and ordered branch locks used for closure, relocation and
decommission settlement protect the rows until commit or rollback. The
recording-transaction checks and deferred journal and settlement constraints
verify matching account effects, routing, branch positions and balanced
ledger entries. A final closure requires zero balance. Decommission manifest
rows record the moved accounts and preserve their pre-move balance and
lifecycle state. A rollback discards the associated postings and audit
events. A decommission claim can outlive its rolled-back settlement
transaction and be recovered after its lease expires.

---

# 21. Indexing Strategy

Indexes are added for actual query patterns, not for every column.

The main categories are:

## High-value indexes

Examples:

```text
user_account(login_id)
customer(phone_number)
account(account_number)
account(customer_id)
account(branch_id)
upi(upi_address)
upi(account_id)
financial_transaction(transaction_reference)
transaction_account_effect(account_id, created_at)
ledger_entry(ledger_account_id, created_at)
notification(user_account_id, created_at)
notification_delivery(notification_id, channel)
otp_challenge(user_account_id, purpose, created_at)
telegram_link_challenge(token_hash, status, expires_at)
telegram_link_challenge(customer_id, status)
telegram_update_checkpoint(singleton_key, lease_expires_at)
credit_card_billing_cycle(credit_card_id, status, due_date)
audit_log(entity_type, entity_id, created_at)
```

## Query-driven composite indexes

Composite indexes should match real backend queries.

For example, customer transaction history commonly needs:

```text
(account_id, created_at DESC)
```

rather than separate indexes on both columns if the combined query is the important access pattern.

## Avoid over-indexing

Large financial tables are write-heavy. Every extra index increases storage and write/update cost.

Do not index:

- every status column automatically
- every foreign key without a query/use case
- low-selectivity columns only because they exist

The final index list should be validated against actual repository queries and query plans during implementation/testing.

---

# 22. Retention and Deletion

## Permanent / historical

These should not be removed by normal cleanup:

- Accounts
- Financial transactions
- Transaction account effects
- Transaction parties
- Branch financial movements
- Ledger accounts with financial history
- Ledger entries
- Loan contracts
- EMI history
- Credit-card billing cycles
- Reward history
- Trust score history
- Historical Manager assignments
- Audit records according to the configured audit-retention policy

## Temporary / operational

These can be cleaned according to their lifecycle:

- Money requests
- Scheduled payments
- Closure requests
- Branch-transfer requests
- Customer profile-change requests
- Funding requests after resolution where appropriate
- Loan/card applications after their retention policy
- Notifications after `valid_until`
- Notification deliveries with their parent notification
- Statement requests
- Expired OTP challenges, including registration snapshots and recovery context
- Expired recovered User ID delivery intents
- Telegram link challenges after expiry/consumption
- Telegram update receipts are not retained separately in V1; the durable checkpoint and atomic challenge update provide retry safety
- Idempotency records after their required retention period
- Other temporary workflow records

Cleanup timing must not determine business validity. For example, an expired request is invalid because its `valid_till` has passed, even if the cleanup job has not removed it yet.

---

# 23. Data Integrity and Source of Truth

The system uses the following authority model:

```text
PostgreSQL
    ↓
Customer / Account / UPI / Financial / Workflow truth

Redis
    ↓
Cache / rate limiting / OTP fast path / short-lived accelerator

R2
    ↓
Profile pictures and temporary statement files (`profile-photos/`, `statements/`)
```

Redis failure must not create incorrect financial state.

R2 failure must not affect unrelated financial or customer APIs.

The frontend never becomes the source of truth for balances, limits, ownership, permissions or financial state.

---

# 24. Database Transaction Boundaries

The following operations should normally be completed in one PostgreSQL transaction where they represent one atomic business operation:

### Account creation

```text
Account creation
+ initial funding
+ required financial records
+ ledger entries
```

### Financial transfer

```text
Validation
+ account balance changes
+ transaction
+ account effects
+ branch effects
+ ledger entries
```

### Money request acceptance

```text
Validate request
+ perform payment
+ create financial records
+ delete request
```

### Customer phone-number change

The customer, old default UPI, account and related payment locks protect the
phone replacement. The OTP row binds the authenticated owner, revision, verified
email destination, old mapping, proposal and accepted outgoing instruction set.
On success the old default is deleted, the required globally unique phone is
replaced, and a new default row is inserted. An eligible original mapping is
restored. Scheduled source removals, proof consumption and the audit and receipt
commit with the replacement. Receiver UPI foreign keys clear without replacing
the saved receiver identity. Each removed schedule leaves ABSENT intent for the
existing synchronization worker.

### Telegram update batch

```text
Acquire global polling lease
+ fetch bounded Telegram update batch
+ store matches to active link challenges
+ advance checkpoint to max(update_id) + 1
```

Challenge matches and checkpoint advancement occur in the same fenced PostgreSQL transaction. A best-effort Redis write follows commit and mirrors the checkpoint and opaque first-match markers. A later poll can rebuild the cache from the checkpoint and active matches without using cached offsets to select Telegram updates.

### Registration completion

```text
Lock verified registration challenge
+ recheck login ID/email/phone uniqueness
+ create user_account and customer
+ create preferences, initial Trust Score/history and reserved default phone UPI
+ consume OTP challenge
```

All steps commit atomically.

### Manager replacement

```text
End old assignment
+ create new assignment
+ update branch.current_manager_id
```

### Loan disbursement

```text
Loan activation/disbursement state
+ account balance
+ branch position
+ ledger
+ transaction
```

External notifications are intentionally outside these financial transactions. Notification failure must never roll back a successful financial operation.

---

# 25. Schema Evolution

Database changes should be introduced through versioned migrations.

The project should not rely on Hibernate automatically changing production schema.

A migration tool such as Flyway or Liquibase can be selected during backend setup; the choice does not change the logical schema in this document.

Schema changes should be:

- versioned
- reviewable
- repeatable in new environments
- safe to deploy in the expected application rollout order

Destructive schema changes should be handled carefully when historical data is involved.

---

# 26. Final Design Principles

The database follows these practical rules:

1. PostgreSQL is the source of truth for financial and business state.
2. Financial history is permanent and immutable after finalization.
3. Temporary workflows are separate from permanent financial records.
4. Account/customer/branch relationships are explicit and constrained.
5. Current Manager lookup is optimized with `branch.current_manager_id`, while assignment history remains separate.
6. Customer-facing transaction direction is stored on `TransactionAccountEffect`, not on the transaction header.
7. Accounting debit/credit is kept separate from customer-facing debit/credit.
8. Double-entry accounting is required for completed financial movements.
9. Database constraints protect simple invariants; service logic handles rules requiring workflow/context.
10. Active-request uniqueness is protected against concurrent duplicate creation.
11. Indexes are query-driven and kept selective.
12. Notification delivery is channel-independent through `NotificationDelivery`.
13. Redis and R2 are supporting services and never replace PostgreSQL as the source of financial truth.
14. Historical records are retained when operational objects become inactive or closed.
15. The schema should remain understandable and maintainable rather than introducing complexity only for architectural appearance.

### Phase 3A worker persistence

No schema migration is required. External invocations reuse existing PostgreSQL claims,
deadlines, retention cutoffs, notification receipts and polling checkpoints. Redis remains
a mirror for Telegram polling and statement lookup. Keep private `profile-photos/` and
`statements/` destinations stable. Statement reads still require SHA-256 verification.
Drain outstanding uploads and exact-key deletions before retiring bucket access.

### UPI PIN status read

Use the eligible customer ID from AccountAccess in a read-only repeatable-read transaction.
`SELECT EXISTS (SELECT 1 FROM customer_upi_pin WHERE customer_id = :customer)` uses the
existing customer key. No account join, hash, revision, attempt counter, business audit
write, notification, schema change or migration is required. Session validation remains
separate from credential existence.

### Demand dispatch V99

V99 adds `worker_wake` and transaction-local change hints on producer tables.
V100 keeps all existing UUIDs and deadlines, adds coalescing and repair state,
and installs deferred coverage checks. Neither migration registers external
work or backfills wakes for existing domain records.

The opted-in JPA transaction manager assigns a transaction-local flag on
begin. ORM flushes, JDBC, native SQL, bulk writes and cascading row changes
reach the PostgreSQL triggers. The listener flushes JPA and handles table
changes after Spring's before-commit and before-completion synchronizations.
A savepoint rollback discards local changes and hints. A `REQUIRES_NEW`
transaction gets independent hints, visibility and registration. Audit export
updates and profile photo repair/cleanup writes use managed transactions.
The listener clears processed hints before commit. Deferred checks reject later
writes that leave an uncovered hint. Startup migrations run separately with
the guard off. Enable the database-level guard during a controlled cutover to
fail closed for unsupported autocommit writes and alternate managers. A
connection deliberately allowed to bypass the guard requires controlled repair
and remains outside the managed scheduling contract.

A partial unique index coalesces unclaimed immediate work by family and slot.
Future work coalesces by family, due time and slot. Per-family transaction
advisory locks serialize confirmation, receipt claim and repair. The revision
advisory lock protects a receipt that arrives before its insert is visible.
Claims move revisions out of the pending index. Business workers run outside
the claim transaction. Completion requires the exact live lease token, then
retires the revision and confirms any successor in the same transaction.
An unconfirmed mandatory registration aborts its transaction. Unconfirmed
notification reconciliation, publication or cleanup instead keeps the
durable business or channel intent and an exhausted wake for that deadline.
It can require manual repair even when no new request arrives. No transport
payload carries identifiers other than opaque wake or channel receipts.
Duplicate and orphan receipts are fenced before work.

An exhausted row is durable evidence for manual repair. See the
[operator procedure](architecture.md#manual-wake-recovery) for lease expiry,
failure capture, provider outages and V98–V101 cutover. Keep V98 statement
artifact integrity checks in force.


### External submission fences in V101

V101 preserves existing business deadlines, wake UUIDs and channel receipts.
It adds `submission_started` to `notification_delivery` and
`recovered_login_id_delivery`, and terminal `acceptance_uncertain` to
recovery email. The sender commits the marker while checking the current
lease, destination and eligibility. SMTP and Telegram calls execute after
locks are released. The owning lease fences completion. Confirmed acceptance
ends delivery. Explicit retryable refusals may use the remaining application
budget. Ambiguous results and expired leases with the marker are retired
without another provider send. A crash before the marker can still leave a
safe retry. Recovery reaps up to ten elapsed marked leases per pass.

Legacy in-flight send claims are conservatively marked as potentially
submitted. Previously uncertain active notifications become terminal FAILED.
Keep notification and recovery writers quiesced during migration. Run the
forward migration with the managed wake guard disabled on the migration
connection. The new writer and consumer must be deployed together for any
future cutover. A pre-V101 consumer would bypass the new submission fence.
