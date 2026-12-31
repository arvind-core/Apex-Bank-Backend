# Apex Bank — Project Decisions & Development Planning Baseline

**Document type:** Decision register and implementation-planning reference  
**Project:** Apex Bank — simulated banking system  
**Last updated:** 10 December 2026

**Status:** Phases 8–10 architecture decisions finalized; implementation workflow decisions recorded.
**Purpose:** Architectural Decision Record (ADR) and engineering baseline for Apex Bank

---

## 1. Important operating rules

1. Use decisions in this file together with the existing requirements, database, API, and system-architecture documents. This file does **not** replace those documents or restate every domain/API contract from them.
2. Later architectural refinements supersede earlier baseline assumptions. In particular, the selected development order is **backend modules first, then frontend implementation and integration**.
3. Keep decisions practical for a solo developer. Do not add distributed-system patterns, tools, or layers unless they solve a real requirement.

## 2. Project baseline and authoritative companion documents

### 2.1 Project identity and scope

- Official bank name: **Apex Bank**.
- Project type: learning/resume-grade simulated banking system; it does not connect to real banking rails, real customers, real card networks, or real money.
- Development model: solo developer, with separate frontend and backend repositories.
- Backend Java package root: `com.apexbank`.
- The technology choices and business constraints already recorded in the project's existing documents remain authoritative unless explicitly changed through a later decision.

### 2.2 Existing project documents

The following documents remain the source of truth for their respective areas:

- `requirements.md` — requirements and business rules.
- `database.md` / `DATABASE.md` — PostgreSQL data model and integrity requirements.
- `api.md` / `API.md` — HTTP API architecture and endpoint contracts.
- `architecture.md` — overall system and infrastructure architecture.

### 2.3 Existing system baseline retained

- Frontend: React, React Router, Redux Toolkit, Axios, Tailwind CSS, deployed to Vercel.
- Backend: Java 25 and Spring Boot 4.1.1, deployed on AWS Lambda.
- API entry point: Amazon API Gateway HTTP API.
- Primary data store: Neon PostgreSQL; PostgreSQL is the source of truth for financial and business state.
- Supporting services already selected in the system architecture include Upstash Redis, Cloudflare R2, Amazon EventBridge Scheduler, SNS, SQS, and CloudWatch.
- Frontend and backend communicate through the established API boundary; the frontend does not connect directly to PostgreSQL, Redis, or R2.
- Backend authorization and validation remain authoritative. Frontend route protection and validation improve user experience but are not security boundaries.

---

# Part I — Phase 8: Frontend Information Architecture

## 3. Shared application model (Decisions 8.1–8.2)

### 8.1 — Shared shell with role-specific navigation: finalized

Use one React application and one shared application shell, with separate navigation and workspace experiences for `CUSTOMER`, `MANAGER`, and `ADMIN`.

- Reuse shared shell elements, UI primitives, layout conventions, common feedback patterns, notification entry, session controls, and logout where appropriate.
- Keep the three roles' navigation and core pages role-specific; do not expose unrelated role workflows simply because the shell is shared.
- The Manager workspace includes a branch selector where branch context is needed.
- A common notification component may be reused, but its notification data and available actions are role-specific.
- Frontend route guards and hidden actions are usability features, not authorization. The backend enforces role, ownership, branch scope, and operation permissions.

### 8.2 — Group related customer features: finalized

Use grouped navigation rather than making every feature a top-level item.

## 4. Customer workspace (Decisions 8.3–8.14)

### 8.3 — Post-login destination

After login, land on the role-specific Dashboard.

### 8.4 — Customer Dashboard

Show, in a clear hierarchy:

- Account summaries and balances.
- Quick actions.
- Recent transactions.
- Pending requests.
- Upcoming EMI/card dues and important alerts.

The snapshot includes masked owned products, five recent financial events,
three pending requests and up to three nearest unpaid obligations. It uses
the existing detail and payment flows. Overdue amounts follow Asia/Kolkata
dates. Availability and action hints come from the owning workflow's state.

### 8.5 — Accounts

Use one Accounts page listing the customer's accounts, with a separate details page for each selected account.

### 8.6 — Account actions

Place account-specific actions—such as suspension/closure requests and default-UPI mapping changes—inside the relevant account details page. Shortcuts may appear elsewhere where useful, but the account remains the natural context for its own operations.

### 8.7 — Payments & Transfers

Group payment features under Payments & Transfers with separate entries for:

- Bank transfers.
- UPI payments.
- Own-account transfers.
- Beneficiaries.
- Money requests.
- Scheduled payments.

### 8.8 — Transaction history and statements

Use one unified Transaction History page with supported filters, and a separate Statements page.

The history UI should support filters where the API/resource model allows them, including:

- Account.
- Incoming vs outgoing direction.
- Date range.
- Transfer/payment method, such as UPI or bank transfer.
- Debit-card vs credit-card activity.
- A specific debit or credit card.
- Applicable status and transaction-type categories.

**Statement delivery:** The statements page uses the local customer request
API and private attachments. The cutoff applies to posted event timestamps.
Selected account legs and balance snapshots appear in the attachment.
Customer account statements and credit-card billing use separate policy
settings.

**Temporary statement integrity:** V98 permits a SHA-256 checksum of the
exact PDF or CSV bytes. A same-length replacement can retain valid format
markers and R2 binding metadata. The checksum detects that change by
comparing fetched bytes against the original committed upload intent.
PostgreSQL holds the checksum as internal artifact metadata through
cleanup and removes it at the existing purge boundary. This decision
applies only to generated statement content. Request idempotency
fingerprints serve a separate purpose.

**Resend admission:** A new send requires strictly more than 105 seconds
remaining. The 60-second nominal maintenance interval and the 45-second
processing budget provide a scheduling opportunity. Already queued
work uses the actual processing budget and a lease capped by expiry.
Retained receipt replay and pending coalescing preserve the original
delivery and file deadlines. An HTTP 422 closure response preserves
download eligibility.

**API alignment:** the existing API contract defines a unified customer transaction-history endpoint and common filters. Use the exact transaction type and persisted method enums in API §§55–57. A specific card uses its dedicated purchase-history route. Use `INCOMING` and `OUTGOING` as history filters. `CREDIT` and `DEBIT` belong to account effects. The two balance snapshots appear in account statements and are omitted from normal customer history JSON. A user should not have to load every transaction at once; the frontend architecture separately specifies infinite scrolling backed by paginated API requests.

### 8.9 — Cards

Use one Cards navigation section, with a card overview and separate debit-card and credit-card details.

### 8.10 — Loans & EMIs

Use one Loans & EMIs section for loan products, applications, loan details, EMI schedules, and repayment actions.

### 8.11 — Pending Requests

Use one consolidated Pending Requests list with filters by request type and status, access to request details, and status/expiry/cancellation information where applicable. Only show cancellation controls when the backend permits cancellation, and confirm before sending the cancellation request.

The customer API supports request type and status filters together before
pagination. The active state and cancellation control follow the owning
workflow. [API §33.8.1](api.md#3381-customer-pending-requests)

### 8.12 — Notifications

Place a notification icon in the top navigation/header. It opens a preview and links to the full Notifications page.

### 8.13 — Profile & Settings

Use one grouped navigation area with:

- Profile.
- Security & Login.
- Preferences.
- Telegram Connection.

### 8.14 — Responsive navigation

Use a sidebar on larger screens; allow it to collapse when appropriate. On mobile, use a drawer/hamburger pattern. Adapt the layout to other display sizes rather than forcing desktop navigation into a narrow viewport.

## 5. Manager workspace (Decisions 8.15–8.18)

### 8.15 — Branch Work Queue

Use one Branch Work Queue with filters/categories for profile changes, account closures, loan applications, credit-card applications, card-limit requests, branch transfers, and other Manager review work.

### 8.16 — Branch selector and branch context

Display a persistent branch selector in the header wherever branch context applies. Branch-specific URLs include the branch ID, for example:

`/manager/branches/:branchId/work-queue`

The URL preserves selected branch context across refreshes and supports direct links. The backend must still verify the Manager's current authorization for the selected branch on every protected operation.

### 8.17 — Customer discovery

Provide a dedicated Customers & Search page, also reachable from relevant work-queue items.

### 8.18 — Manager Dashboard

The Dashboard should include:

- A compact pending-work panel showing the **top three requests**.
- A way to expand the panel or navigate to the full work queue without opening each request individually.
- Branch ledger transactions below the top-three pending-work preview.
- Additional useful branch financial summaries, branch activity, operational indicators, and alerts, arranged for clarity rather than crowding.

## 6. Admin workspace (Decisions 8.19–8.23)

### 8.19 — Admin navigation groups

Use the following top-level groups:

- Dashboard.
- Organization.
- Finance.
- Bank Configuration.
- Audit & Exports.

Notifications and Profile & Settings remain accessible through the shared shell as appropriate.

### 8.20 — Organization

Group Branches, Manager Accounts & Assignments, and Assignment History under Organization.

### 8.21 — Finance

Group the bank-wide financial dashboard, Central Ledger, branch funding, and branch financial activity under Finance. Keep Central Ledger visibly distinct from branch financial positions.

The financial summary and branch report show separate current balances and
posted flows. Branch attribution follows the immutable posting records.
Central capital injections are bank-only.

Activity shows all recorded branch participants on an event. A branch's
repayment summary credits the recorded loan servicing branch once.

### 8.22 — Bank Configuration

Organize settings into practical categories/subsections, with descriptions, current values, valid ranges/validation where applicable, clear explanations of what settings affect, and setting-change history. Avoid controls that do not represent genuine supported configuration.

The backend catalog uses explicit policy types and field constraints.
Several policies may share a category and each read uses the global
configuration version. Discovery distinguishes configured, partial,
unconfigured and invalid values. The Admin UI can use the configurable
flag to decide whether to render an update control. For scalar-backed
policies, submit the complete typed value with the version and a fresh
idempotency key. A conflict requires rereading and reviewing the current
policy before resubmission.

### 8.23 — Audit & Exports

Keep audit logs and audit exports in a dedicated section separate from ordinary configuration and financial operations.

For direct local and test activation, store temporary ordered audit event
references in PostgreSQL. A bounded local opt-in worker preflights CSV size
and format. Stream the sealed metadata for the same currently eligible
requester within 15 minutes. Store the acceptance and download authorization
as permanent audit events. The CSV itself has no retained artifact.

## 7. Global responsive/UI requirements (applies throughout Phase 8)

- The application must be responsive for mobile, laptop, desktop, and other display sizes.
- Layout, navigation, menus, and panels may be restructured dynamically to fit the available viewport.
- Use collapsible sidebars, drawers/hamburger menus, and compact panels as appropriate; this applies on desktop as well as mobile when it improves clarity.
- Mobile UI must be clean and organized. Do not merely shrink a desktop table/menu to fit.
- Collapsing panels must not make essential functionality inaccessible.
- The visual specifics can be decided during UI implementation; this phase does not prescribe pixel-level design.
- Reuse the UI states and API behavior already covered by the frontend requirements and `API.md` rather than duplicating those contracts here.

---

# Part II — Phase 9: Frontend Architecture

## 8. Language, tooling, and source layout (Decisions 9.1–9.8)

### 9.1 — Language

Use **JavaScript with JSX**, not TypeScript/TSX. Feature barrel files therefore use `index.js` (or another appropriate JavaScript extension), not `index.ts`.

### 9.2 — Build tool

Use **Vite** for the React single-page application.

### 9.3 — Feature-first structure

Organize code by feature. Each feature contains only the subfolders it actually needs; do not create empty boilerplate folders solely to match a template.

Illustrative shape:

```text
src/
├── app/
│   ├── router/
│   ├── store/
│   ├── providers/
│   └── config/
├── features/
│   ├── accounts/
│   │   ├── api/
│   │   ├── components/
│   │   ├── pages/
│   │   ├── hooks/       # only if needed
│   │   ├── utils/       # only if needed
│   │   └── index.js     # approved public exports
│   └── transfers/
│       ├── api/
│       ├── components/
│       ├── pages/
│       └── index.js
└── shared/
    ├── components/
    ├── layouts/
    ├── hooks/
    └── utils/
```

The exact set of feature folders can vary by feature.

### 9.4 — State toolkit

Use **Redux Toolkit**.

### 9.5 — Feature subfolders

Common candidates are `api/`, `components/`, `pages/`, `hooks/`, `utils/`, and `index.js`. Add only what is needed for that feature.

### 9.6 — Application-wide setup

Use `src/app/` for the store, router, providers, and application configuration.

### 9.7 — Shared code

Organize global reusable items under `src/shared/`, grouped by purpose—components, layouts, hooks, and utilities.

### 9.8 — Public feature boundaries

Features should import another feature through its public `index.js` exports rather than reaching into private implementation files. Enforce this convention with ESLint restrictions (for example, `eslint-plugin-import` restricted-path rules) so accidental boundary violations can be caught automatically.

## 9. Data fetching, state, and API handling (Decisions 9.9–9.16)

### 9.9 — API data and caching

Use **RTK Query integrated with Axios**. Implement an Axios-based RTK Query query adapter so the application uses centralized Axios configuration/interceptors while RTK Query manages server-data caching and query state.

### 9.10 — State ownership

- API/server data and its cache: RTK Query.
- Authentication and genuinely shared application state: Redux slices.
- Temporary form inputs and local UI state: React component state where appropriate.
- Do not put every temporary UI detail into global Redux state.

### 9.11 — API modules

Keep endpoint definitions feature-oriented, while using the shared API infrastructure described in Decision 9.13.

### 9.12 — Errors

Normalize common API errors centrally, then show a relevant feature-level message. Field validation errors should appear next to the relevant fields; important or persistent failures should use an appropriate page-level state.

### 9.13 — One shared RTK Query API slice

Create one shared RTK Query API slice for the backend and inject feature-specific endpoint definitions into it. This lets related feature mutations invalidate/refetch tags owned by other features when data is affected, such as a transfer invalidating account-balance data.

### 9.14 — Axios

Use one shared Axios instance for normal backend requests, including common configuration and interceptors.

### 9.15 — Refresh coordination

Coordinate refresh attempts centrally: only one refresh attempt should be in flight, subsequent requests that encounter an expired access token should wait for that attempt, and each original request should be retried at most once. A definitive refresh failure ends the authenticated session. The exact transient/network-error behavior must be consistent with the auth contract in `API.md`; never create an uncontrolled refresh/retry loop.

### 9.16 — Cache updates after mutations

Use RTK Query tags and targeted invalidation/refetching after confirmed successful mutations. Do not show a financial operation as successful until the backend confirms the result. Cache invalidation provides refresh consistency for active queries; it is not by itself a real-time cross-tab notification system.


## 10. Routing and rendering (Decisions 9.17–9.23)

### 9.17 — Role-prefixed URLs

Use role-specific route paths, for example:

- `/customer/accounts`
- `/manager/branches/:branchId/work-queue`
- `/admin/branches`

### 9.18 — Nested layouts

Use nested route layouts: public/authentication pages use their appropriate layouts; authenticated Customer, Manager, and Admin pages use their respective shells.

### 9.19 — Route guards

Implement centralized route guards with role metadata. Redirect unauthenticated or wrong-role users appropriately. Route guards are a UX layer only; backend authorization remains mandatory.

### 9.20 — Lazy loading

Lazy-load larger feature pages where appropriate to reduce the initial application bundle; keep essential application startup elements available.

### 9.21 — Manager branch context in URLs

Represent branch context in branch-scoped paths using the branch ID rather than relying only on Redux state. Browser tabs ordinarily have independent in-memory Redux stores; the URL decision is retained because it preserves context across refreshes and allows direct links.

### 9.22 — Route definitions

Keep centralized route configuration under `src/app/router/`, using nested layouts and feature pages.

### 9.23 — Rendering errors

Use a global error boundary plus route/feature boundaries where useful, so one failed area does not unnecessarily blank the entire application.

## 11. Shared UI implementation (Decisions 9.24–9.31)

### 9.24 — UI component foundation

Use **Tailwind CSS plus shadcn/ui** for customizable, accessible UI primitives such as dialogs, dropdowns and form controls.

### 9.25 — Icons

Use **Lucide React**.

### 9.26 — Forms

Use **React Hook Form with Zod** for form state and schema-based client validation. Backend validation remains final.

### 9.27 — Tables and large lists

Use reusable table components with server-driven pagination and filtering. On mobile, use a responsive layout or card-based rows when a conventional table does not fit.

**Transaction-history exception/behavior:** transaction history uses **infinite scrolling** to load additional pages as the user scrolls. It must not load all transaction history at once. Infinite scrolling is the UI behavior on top of the paginated API. Follow API §14 for the endpoint family. Counted pages end at `totalPages`, loan slices use `hasNext`, and configuration history passes the last global version as the exclusive `beforeVersion` cursor.

### 9.28 — Feedback messages

Use shared toast notifications for general success/error feedback, inline messages for field errors, and page-level states for important/persistent failures. Do not rely on browser-native `alert()`/`confirm()` for routine UX.

### 9.29 — Common conventions

Centralize reusable formatters (including INR currency and date/time), design tokens, and shared loading/empty/error states so features behave consistently.

### 9.30 — Status display

Create shared status mappings/components. A mapping should define a human-readable label and the relevant Tailwind classes/visual indicator for known backend business statuses. Include a safe fallback for unknown statuses so the UI does not crash or render undefined labels.

### 9.31 — Confirmation dialogs

Use reusable accessible confirmation dialogs for consequential operations. Submit the API request only after confirmation and display the actual result afterward; do not predict success before the backend responds.

## 12. Frontend environment configuration

### 9.32 — Frontend environment configuration

Use separate local and production configuration through environment variables. In production, the browser uses the same-origin `/api/v1` path via the authenticated Vercel server-side proxy. Never put secrets into frontend source or publicly exposed frontend environment variables. Frontend configuration is not a security boundary.

---

# Part III — Phase 10: Backend Architecture

## 13. Backend structure and module boundaries (Decisions 10.1–10.11)

### 10.1 — Architecture style

Use a **feature-first modular backend** with Clean Architecture / Domain-Driven Design-inspired boundaries. Keep a modular monolith unless a real requirement later justifies separating deployment units.

### 10.2 — Business modules

Organize code around the business domains: Authentication, Customer, Accounts, Transfers, UPI, Cards, Loans, Branches, Manager, Admin, Notifications, Statements, Audit, and Configuration. Combine closely related modules where that keeps the design practical; do not create artificial fragmentation.

### 10.3 — Layers inside modules

Use the following layers where applicable:

- `api/` — controller/HTTP contract boundary.
- `application/` — use cases and orchestration.
- `domain/` — business rules and domain concepts.
- `infrastructure/` — persistence and technical integrations.

A module need not contain an empty folder for every layer.

#### Functional subpackage organization

Within each architectural layer, organize related classes into
cohesive functional subpackages according to their primary
responsibility.

Examples include:

- `application/registration/` — registration use cases and
  workflow orchestration.
- `application/registration/context/` — registration context
  and normalized identity representations.
- `application/otp/` — OTP lifecycle operations, policy
  enforcement, abuse protection, verification, and consumption.
- `application/bootstrap/` — system bootstrap use cases.
- `domain/identity/` — identity-related domain concepts
  and invariants.
- `infrastructure/persistence/identity/` — identity persistence.
- `infrastructure/config/registration/` — registration-specific
  configuration and configuration properties.
- `api/security/` — security-related HTTP boundary components.

Apply the following principles:

- Organize classes according to responsibility and cohesion,
  rather than merely according to their technical dependencies.
- Keep business workflow orchestration separate from reusable
  supporting mechanisms.
- Access another functional subpackage's capabilities through
  narrow, explicitly defined boundaries where appropriate.
- Keep implementation details package-private wherever possible.
  Public visibility must be justified by a legitimate boundary
  or framework requirement.
- Do not introduce circular dependencies between functional
  subpackages.
- Avoid oversized classes that combine unrelated responsibilities.
  Extract cohesive components when separation improves
  maintainability, encapsulation, and testability.
- Do not introduce unnecessary interfaces, abstractions,
  architectural layers, or artificial package fragmentation.
- Organize tests according to the primary responsibility being
  verified. Preserve access to package-private implementation
  details without unnecessarily widening production visibility.
- Enforce important ownership, dependency, and visibility
  constraints through ArchUnit tests where practical.

Functional subpackages remain part of their existing architectural
layer and business module. They do not constitute separate business
modules or deployment units.

Package restructuring must preserve existing business behavior,
security guarantees, transaction boundaries, database integrity,
API contracts, and regression test coverage.

### 10.4 — Dependency direction

Maintain one-way dependency rules. Domain/business rules must not depend on controllers or provider-specific infrastructure. Application services orchestrate domain logic and technical interfaces through appropriate boundaries.

### 10.5 — Controllers

Keep controllers thin: accept/validate the HTTP input, call application services, and map the outcome to an HTTP response. Do not implement business workflows inside controllers.

### 10.6 — DTO/entity separation

Use dedicated request/response DTOs. JPA persistence entities must not be returned directly as public API responses.

### 10.7 — Mapping and boilerplate

Use **MapStruct** for DTO/domain/entity mapping. Pin a compatible dependency version and verify compilation against the selected Java 25 / Spring Boot stack during implementation; do not assume compatibility without a build check.


### 10.8 — Build tool

Use **Maven**.

### 10.9 — Migrations

Use **Flyway** with versioned SQL migrations committed to Git. Applied migrations are immutable; schema changes are made through new migrations.

### 10.10 — Hibernate schema behavior

Use `ddl-auto=validate` in production. Flyway migrations control schema changes; Hibernate must not auto-create or auto-update the production schema.

### 10.11 — Architecture tests

Use **ArchUnit** tests to enforce package/module dependencies and public-boundary rules. A feature should not import another feature's internal implementation directly when the dependency is meant to cross a public module boundary.

## 14. Application services, persistence, and financial invariants (Decisions 10.12–10.21)

### 10.12 — Validation

Use Bean Validation for request-structure constraints such as required values, lengths, formats, and basic numeric restrictions. Application/domain logic must independently enforce business rules; frontend validation is never authoritative.

### 10.13 — Use-case services

Use use-case-oriented application services such as `ExecuteTransferUseCase`, rather than oversized entity-oriented services that accumulate every operation in one class. Keep use cases focused and testable.

### 10.14 — Business-rule location

Represent domain invariants in domain policies/domain concepts where appropriate; application services coordinate the workflow and external dependencies. Keep controller and persistence concerns out of domain rules.

### 10.15 — Transaction boundaries

Place database transaction boundaries around the application operation that must succeed or fail as one database unit. Keep those transactions short. Do not keep PostgreSQL transactions/connections open while waiting for external network calls. External notification delivery must not reverse a successfully committed financial operation.

### 10.16 — Central financial posting

Use a centralized financial posting/application service to coordinate, where required, the financial transaction, account effects, double-entry ledger entries, branch financial movements, and idempotency result within the same PostgreSQL transaction. The exact unit of work must follow the requirements/database/API contracts.

For Central Ledger injection, `finance` owns the event, movement and ledger writes. The Admin use case owns the transaction and adds idempotency and the required audit to the same unit of work. PostgreSQL verifies balanced finalization and prohibits later changes to committed financial history.

### 10.17 — Concurrency protection

Use explicit database locking for balance-sensitive operations, combined with database constraints and suitable version protection for other mutable resources. Pessimistic locking (for example, `SELECT ... FOR UPDATE` / JPA `PESSIMISTIC_WRITE`) only protects an invariant when every relevant write path follows the locking protocol, the rows are locked before checking/updating balances, and the work occurs in the correct transaction.

### 10.18 — Data access

Use Spring Data JPA for normal persistence and transactional writes, state transitions, entity lifecycle management, and concurrency control. Use carefully scoped JPQL or native PostgreSQL queries when needed for locking, specialized queries, or database-specific guarantees.

Use **Spring JDBC** (`NamedParameterJdbcTemplate` / `JdbcClient`) for the read-only workloads identified in `architecture.md` and `database.md` that need dynamic filters, cross-table `UNION ALL` queries, aggregation, bulk reads, or streaming. Map these read models directly to DTOs where appropriate. Do not replace this documented JPA/JDBC division with a JPA-only approach, and do not use JDBC as the default path for transactional domain writes.

### 10.19 — Idempotency

Use a reusable idempotency service backed by PostgreSQL constraints/records and transaction-safe result persistence. Redis may accelerate duplicate checks, but PostgreSQL is the final integrity guard. The idempotency record/result must be persisted consistently with the corresponding critical operation as defined by the applicable API contract.

### 10.20 — Multi-account lock ordering

For operations that lock multiple accounts, acquire locks in a deterministic order using a stable account identifier (for example, ascending ID), then validate balances and perform the operation in one short transaction. This reduces avoidable deadlocks; it does not eliminate the need to handle database deadlock/serialization failures safely.

### 10.21 — Database retries

Use bounded retries only for classified transient failures and only when retrying the complete operation is safe. Preserve idempotency. Never automatically retry every database error or blindly repeat a financial operation.

## 15. Security, configuration, audit, and observability (Decisions 10.22–10.33)

### 10.22 — Error mapping

Use centralized exception handling, such as `@RestControllerAdvice`, to produce consistent error payloads matching `API.md`, including stable error codes, field errors where applicable, and trace/correlation IDs. Never expose stack traces, SQL details, credentials, or internal provider secrets to clients.

### 10.23 — Authorization

Use Spring Security for route-level authentication and role-level checks. Application services must enforce resource ownership, branch scope, and operation-specific permissions. Database constraints enforce applicable data invariants. Admin/Manager roles must not accidentally inherit Customer permissions.

### 10.24 — Bank configuration service

Use a centralized bank-configuration service to read typed effective settings from PostgreSQL. Cache only where safe, and snapshot applied values where necessary to preserve historical results. Configuration changes must follow the non-retroactive behavior defined in existing project requirements unless a particular rule explicitly says otherwise.

The debit-card policy is updated as one typed setting because expiry,
eligibility, PIN policy and the four limit ranges must form a complete
configuration. V45 leaves the setting unset until authorized setup. The
configuration version guards the write and the history stores the old and
new policy.

Credit-card settings use the same configuration version and history.
Eligibility, issuance, credit-limit and security settings are explicitly
configured. The approved initial financial values are 0% international
purchase fee, 5% minimum due, 3% monthly interest, ₹500 late fee, and ₹0.25
per reward point. Earned reward lots keep the point value established when
they were created.

Delayed statement and due-date work uses the effective historical policy at
the original business boundary. Credit balance settlement moves existing
prefunded Central Ledger backing and uses an independent, purpose-bound
OTP. Manual repayment OTP remains opt-in. The credit reward rate and point
value must fit the supported point and money limits at the configured
credit limit. No additional reward percentage cap is defined in V1.

### 10.25 — External integrations

Use dedicated adapters/clients for Redis, Cloudflare R2, Telegram, notification services, and other external integrations. Give them explicit configuration, timeouts, and appropriate failure handling; avoid coupling domain logic directly to provider-specific APIs.

Profile photos use private immutable R2 objects and PostgreSQL revisions.
Grant issuance and optional rendering failures are isolated from profile and
payment verification transactions. Verify the R2 adapter against a local HTTP
stub, the storage upgrade and lifecycle against PostgreSQL, and multipart
behavior against embedded Tomcat. Separately verify the configured private
bucket using synthetic customers and images before relying on a live setup.

### 10.26 — Scheduled work

EventBridge Scheduler should directly invoke dedicated scheduled-job Lambda handler(s), which call the same application use cases as normal application operations. Do not copy business logic into scheduled jobs or require them to call the public HTTP endpoints. Every scheduled invocation must re-check authoritative database state and be safe against duplicate/delayed invocation. Whether scheduled handlers reuse the same built application artifact or a separate deployment unit is a packaging/deployment detail to verify later.

### 10.27 — Audit logging

Use a dedicated audit service and separate audit records for required security-sensitive/administrative/business operations. Where applicable, capture actor, role, branch context, action, entity type/ID, old/new state, timestamp, and reason. Audit writes must respect the operation's transactional requirements; audit history is not a substitute for application logs.

### 10.28 — Application logs

Use structured logs with trace/correlation IDs and useful failure context. Redact passwords, OTPs, tokens, card secrets, and other sensitive information. Keep operational application logging separate from permanent audit records.

Implementation details for Decision 10.28: use Spring Boot-managed Logback and
SLF4J structured key-value events without a custom logger facade or a direct
CloudWatch client. Local size-only rolling files default to 10 MB and five gzip
archives; production emits JSON stdout for platform collection; test/default are
console-only. See Architecture §18 for profile precedence, retention guidance,
fixed-window policy trade-off, request metadata, safe diagnostic allowlisting,
and confidentiality limitations. Preserve audit semantics and emit state-change
success only after transaction commit. No business/API/schema change is implied.

### 10.29 — Typed configuration

Use typed Spring `@ConfigurationProperties` classes with validation for required settings. Fail startup when mandatory configuration is missing/invalid rather than silently operating with unsafe defaults.

### 10.30 — Secrets

Supply secrets through environment variables or secure runtime configuration; never hard-code or commit secrets to Git. Restrict access and encrypt sensitive configuration. A dedicated secrets service may be introduced if rotation/operational needs justify its cost. The final secret-storage choice must be reviewed before deployment.

### 10.31 — Time

Persist/represent absolute timestamps using UTC instants. Inject a shared Java `Clock` into time-sensitive business logic so it can be tested deterministically. Use `Asia/Kolkata` for Indian business-local schedule/cutoff decisions, statement/date presentation, and end-of-day calculations where the relevant policy is India-local. Do not mix the stored instant with the local wall-clock representation.

### 10.32 — Health/readiness endpoints

Expose minimal and deliberately secured health/readiness endpoints using Spring Boot Actuator where appropriate. Do not expose detailed diagnostics or sensitive environment/configuration publicly.

### 10.33 — Integration failure policies

Use explicit timeouts, bounded retries where safe, and a clear failure policy for each integration. Let SNS/SQS delivery retries and DLQs handle asynchronous notification delivery. Do not apply the same retries/circuit-breaker policy mechanically to every operation; financial operations and provider delivery have different safety requirements.

## 16. Backend build/runtime packaging decisions (Decisions 10.34–10.35)

### 10.34 — HTTP runtime on Lambda

Use **AWS Lambda Web Adapter** to run the standard Spring Boot HTTP application. Verify the selected adapter, Java 25, Spring Boot 4.1.1, startup behavior, and deployment artifact together before finalizing deployment. AWS Lambda Web Adapter is selected; **the final ZIP-versus-container packaging choice is deferred** to deployment planning. Do not assume Docker packaging is mandatory solely because the adapter was selected.

### 10.35 — Scheduled invocation path

EventBridge Scheduler invokes dedicated scheduled-job Lambda handler(s) directly, rather than calling internal/public HTTP endpoints. Handlers reuse application use cases and remain idempotent. Final wiring and deployment packaging are deferred to Phase 16.

Milestone 22 uses a dedicated non-web Spring entry point. With Java 25,
`./mvnw clean package` builds both the executable HTTP JAR and
`target/apex-bank-backend-0.0.1-SNAPSHOT-scheduled-jobs.zip`. Maven verifies
the application resources and runtime layout, then builds and verifies the
ZIP with application classes at the archive root and runtime JARs under
`lib/`. The artifacts include production configuration and Flyway migrations.
Local settings are loaded externally by `spring-boot:run` and test profile
settings live in the test resources. A local `prod` startup exercised both
event types against disposable PostgreSQL through V44.
This configuration starts the shared production beans and requires the
usual database, Redis and SMTP settings, including `SMTP_FROM`, even though
scheduled payments send no mail. The ZIP exceeds the direct Lambda upload
limit. Reusing an approved artifact bucket or reducing package size are
deployment options. The final delivery path, Flyway migration owner, Lambda
asynchronous retry settings, production HTTP activation, recovery cadence
and live AWS verification remain open. Each recurring recovery scan queries
PostgreSQL even with no pending work, which can prevent Neon from scaling to
zero. Artifact delivery and recovery scheduling require review against the
₹0 out-of-pocket target.

Milestone 25 adds the `CREDIT_CARD_MAINTENANCE` event to the same non-web
handler and archive. Use stored India-local deadlines for statement
rollover, due-date repayment, assessment and expiry. Automatic repayment
is eligible during the stored due date. Delayed invocations reconcile
remaining work from PostgreSQL. The demand dispatch matrix supersedes earlier setup instructions.

## 16A. Authentication abuse protection (Decision 10.36)

### 10.36 — OTP rate limiting

Use Redis-backed fixed-window counters for distributed OTP abuse protection. Enforce counter updates and expiration atomically using Redis Lua scripts and Redis TTL.

Apply independent rate limits for OTP generation, verification, resend and applicable public recovery requests, using challenge, stable identity and trusted client IP scopes where appropriate.

Rate-limit violations return HTTP 429 with `RATE_LIMIT_EXCEEDED`. If authoritative rate-limiting enforcement is unavailable, affected OTP operations fail closed with HTTP 503.

PostgreSQL remains authoritative for OTP challenge state, expiry, verification attempts and consumption. PostgreSQL verification fallback is permitted only when mandatory rate-limiting enforcement succeeds.

Do not introduce independent in-memory or PostgreSQL fallback rate-limit counters.

## 16B. JWT authentication foundation (Decisions 10.37–10.41)

### 10.37 — JWT signing and key separation

Use HS256 JWT signing through Spring Security's managed
JOSE/Nimbus implementation.

Use independent access-token and refresh-token signing keys,
each containing exactly 32 randomly generated bytes encoded
using canonical standard padded Base64.

Reject missing, malformed, incorrectly sized or identical keys
when JWT functionality is enabled in a servlet application.

Do not provide default signing secrets or fallback keys.

JWT functionality is disabled by default and remains independent
of the non-web First Admin bootstrap process.

Replacing a signing key invalidates previously issued tokens
signed using that key. Multi-key rollover is not implemented
in the initial JWT foundation.

### 10.38 — JWT token contracts and validation

Retain the approved five-minute access-token lifetime and
two-hour refresh-token lifetime.

Use `apexbank` as the issuer and distinct audiences:

- Access tokens: `apexbank-api`.
- Refresh tokens: `apexbank-session-renewal`.

Use the internal user account UUID as the subject.

Distinguish token purposes using the `token_use` claim.

Access tokens carry one business role. Refresh tokens carry
the userId and a unique UUIDv4 tokenId without a business role.

Enforce exact claim allowlists, token-specific signing keys,
issuer, audience, purpose, timestamp and identifier validation.

Use zero clock-skew tolerance and whole-second UTC timestamps.

Reject tokens exceeding 4096 characters.

Access tokens and refresh tokens must not be interchangeable.

### 10.39 — Bearer authentication and authorization

Use Spring Security's bearer authentication filter and JWT
authentication provider rather than implementing a custom
cryptographic authentication filter.

Accept access-token authentication exclusively through the
Authorization header.

Reject malformed or duplicate Authorization headers and
conflicting existing authentication contexts.

Maintain stateless authentication, centralized 401 and 403
responses, route-level restrictions and method-level
authorization.

Do not introduce implicit business-role inheritance.

JWT activation must not change the existing registration
and OTP HTTP activation requirements.

### 10.40 — JWT application and infrastructure boundaries

The authentication module owns the TokenOperations
application contract and JWT implementation.

Keep JWT library dependencies inside authentication security
infrastructure and shared security integration code.

Expose verified identity through an immutable shared
AuthenticatedIdentity contract containing the internal
user account UUID and business role.

Other modules must consume verified identities without
accessing cryptographic implementation details or issuing
authentication tokens directly.

Enforce these boundaries through architecture tests.

### 10.41 — JWT confidentiality and deferred session lifecycle

Do not log raw JWTs, Authorization headers, signing secrets,
JWT payloads, signatures or sensitive identity information.

Use sanitized structured events for issuance failures,
validation failures and rejected bearer credentials.

Apply security-specific diagnostic filtering to configured
Logback appenders as defense in depth.

At the initial foundation milestone JWT did not perform database-backed
account-status checks, refresh-token rotation, replay detection,
logout revocation or persistent session management.

The existing approved session-cookie and Redis failure policies
were implemented in subsequent increments. API §§28.1–28.17 define the current eligibility checks, authentication revisions, refresh-cookie rotation, replay controls, logout revocation and protected employee HTTP flows.

Do not expose a public token-issuance endpoint solely for
development or testing.

### 10.42 — Organization and funded branch creation

Auth owns role-bound employee identity and lifecycle state. Organization
coordinates branch and assignment changes. Finance owns the Branch Funds asset,
deposit position, and both types of Central Ledger posting. Initial allocation
uses a positive configured amount and leaves System Capital and customer
deposits outside the posting. PostgreSQL requires a recorded allocation before
any branch commits as active. Retained creation requests replay the immutable
funding event and original branch snapshot.

Organization locks the Admin before the affected Manager identities, and the
Manager identities before the branch and assignment. Finance acquires ledger
locks in ascending account UUID order. The Manager schedule UUID identifies
one durable deadline instance. Due processing preserves account security
locks and records its system audit in the identity transaction. Production scheduling remains a Phase 16 decision. The Manager due use case now has a default-off local servlet poll. Employee login and recovery HTTP flows were added after this decision and use their dedicated local/test activation (§28.13 onward).

## 16C. Login initiation design

This section records the original internal login increment. Current customer
and employee login, recovery and OTP resend follow API
§§28.1, 28.11, 28.13 and 28.17. Production activation and policy remain
deployment decisions.

The approved design uses a dedicated positive PostgreSQL authentication-state
revision, with versioned LOGIN challenge context containing the revision and
role. The challenge owner and target email complete the binding. V11 uses
transactional database triggers to advance the revision, including related
identity changes and change-and-restore sequences. Application mutations must
acquire account locks before touching associated identity or challenge rows.
No password-derived value is persisted in LOGIN context.

Persist the issued OTP length on the pending row. Report that length and a
server-time sample with the effective resend deadline. An unknown legacy
length stays absent until rotation. Public recovery uses the same cooldown
and rotation metadata for eligible, stale and synthetic challenges. V96 keeps
a stale owned challenge suppressed once resend detects it. Rotation continues
without delivery or restored eligibility. Keep the existing resend statuses
and make cooldown reuse explicit without exposing delivery outcomes.

Approved continuation behavior: valid pending challenges may be reused within
cooldown measured from the last code issuance. A permitted rotation changes the
code on the same challenge, preserving its UUID, expiry, attempts and binding.
Stale LOGIN challenges are invalidated transactionally, with an audit
record, and replaced only after fresh credential verification and mandatory
rate-limit enforcement. Resend must revalidate the current binding, eligibility
and destination; it is not an authentication token. Employee OTP policy must
come from explicit protected runtime configuration, never the customer control
center; production values are unresolved and employee public login is not
activated. SMTP remains post-commit; even a pre-dispatch recheck cannot rule out
an identity change during the SMTP call, so stale challenges must never be able
to authorize authentication.

Implementation scope: V11, credential-state evidence, authoritative email,
login initiation and internal resend use the approved design. Internal OTP
verification and consumption reject legacy/stale LOGIN binding and lock account
before challenge. The existing LOGIN_CREDENTIALS_ACCEPTED audit is historical
first-stage acceptance, not authentication. Stale challenge replacement writes
LOGIN_CHALLENGE_INVALIDATED in the same transaction as removal and new issuance.
Existing registration/JWT HTTP boundaries remain unchanged.

Employee OTP policy uses explicit, validated, deployment-owned configuration
under `apexbank.auth.login.employee-otp`; default is disabled. No production
thresholds are set. Existing deployment-owned Redis rate limits remain mandatory;
any additional role-specific restrictions and final employee authentication
policy must be approved before public employee login. The post-cache pre-SMTP
recheck suppresses stale deliveries where detectable, without holding a database
transaction across Redis or SMTP. The residual delivery race does not authorize
stale verification or consumption. Completion still requires passing local tests
and green CI; no public login endpoint or second-factor completion is activated.

---

## 16D. Atomic login second-factor completion

The login application completes only a freshly verified PENDING LOGIN challenge.
The login-only OTP boundary reuses the existing cryptographic and lifecycle
mechanisms. Mandatory distributed rate admission and cache access occur outside
the PostgreSQL transaction. Under the account-before-challenge lock order,
completion validates the persisted owner, role, revision, email, eligibility,
expiry, attempts and effective role-specific policy. Verification, consumption,
last-login update, local JWT signing and actor audit `LOGIN_SUCCEEDED` (entity
`USER_ACCOUNT`) commit together. Wrong-code attempts and their audit commit before
rejection. No result containing tokens may be returned before successful commit.
The trusted in-transaction callback is restricted to the login completion
workflow; registration and recovery verification retain their standalone behavior.

The original OTP generation and stored expiry remain authoritative; current
role-specific attempt and consumption policy applies. Cache invalidation occurs
after the transaction; missing cache never bypasses distributed rate enforcement.
Previously VERIFIED or CONSUMED challenges cannot authenticate and lost responses
require fresh login. No persistent token replay, session storage or immediate JWT
revocation is introduced. The HTTP-only cookie name is `apexbank_refresh_token`;
issuance and clearing use the existing approved scope and security attributes.
Public customer login requires a separate opt-in alongside login, OTP and JWT
activation. The HTTP boundary is limited to direct local or test connections.
Employee authentication policy remains unresolved.

## 16E. Mandatory refresh enforcement

Refresh rotation and revocation require Redis. This supersedes signature-only
fallback. The session implementation must bind refresh credentials to the
durable authentication-state revision and reject credentials without it.
Activation depends on verifying Redis durability, eviction and failover behavior.
Password changes and resets invalidate earlier refresh credentials through the
revision. Stateless access credentials can remain valid until expiry.

## Employee security and provisioning policy (Increment 16A)

Approved for explicit opt-in in direct `local` and `test` environments. JWT,
OTP, login, session enforcement and the protected employee policy are required
for employee HTTP activation. Production HTTP activation is a separate decision.
The local/test employee recovery and Manager re-enrollment policies are recorded below.

An eligible authenticated Admin can create a Manager or another Admin or
reissue a pending invitation. Each action requires current Admin password
verification, a dedicated OTP sent to the authoritative Admin email, and an
idempotency key. The action fixes the role. The OTP binds the current Admin
identity and authentication revision to the exact normalized operation and
target. Consuming the verified OTP, applying the business effect and recording
audit and idempotency outcomes form one PostgreSQL transaction. A matching
idempotent replay still requires current authorization. Employee creation uses
new identities with a fixed role and excludes account conversion and promotion.

Store pending provisioning separately from ordinary employee inactivity. The
pending employee and account are inactive. To satisfy the mandatory hash
column, use the supported Argon2id encoder on an independently generated
256-bit random value and discard that value. Neither login nor branch
assignment is available until credential establishment. Email the one-time
invitation only after provisioning commits. It expires after 24 hours and
contains at least 256 bits of cryptographically secure random secret material.
Store its HMAC-SHA-256 digest using a distinct deployment-owned 32-byte key.
Bind the invitation to the employee, account, role, authoritative email and
authentication revision. Secrets are confined to delivery and acceptance and
are excluded from URLs, API results, audit and logs. Reissue requires a fresh
authorized operation and supersedes the previous generation. Invitation expiry
preserves employee history.

The employee chooses a nonblank, valid Unicode password of 16–128 code points.
Preserve the exact string and use the supported Argon2id encoder. This applies
to first credential establishment and employee password changes. First Admin
bootstrap retains its existing rules. Login retains the defensive limit of
4096 UTF-16 code units. Invitation acceptance establishes the credential and
requires subsequent ordinary login with password and email OTP. It starts the
existing configured 15–90-day deactivation grace period for an unassigned
Manager. Eligible assignment cancels the deadline. Admins have no Manager
deactivation schedule.

The approved employee OTP values are 8 digits, 3 attempts, 180 seconds
validity, a 60-second verified consumption window and a 60-second resend
cooldown. The policy is deployment-owned and independent of customer settings.

| Employee action | Per trusted IP | Per identity or reference |
|---|---:|---|
| Password check for login, step-up or password change | 10 / 5 min | 5 / 15 min per normalized login ID |
| Failed password check | 10 / 15 min | 3 / 15 min per normalized login ID |
| OTP issue | 10 / 5 min | 3 / 15 min per account |
| OTP verification | 20 / 5 min | 6 / 15 min per account and 3 / 3 min per challenge |
| OTP resend | 5 / 5 min | 3 / 15 min per account and 3 / 3 min per challenge |
| Invitation acceptance | 10 / 5 min | 5 / 15 min per invitation reference |
| Provisioning, reissue or password-change submission | 10 / 5 min | 5 / 15 min per authenticated account |

Credential failure thresholds trigger a 15-minute block. The employee password
check reserves and settles capacity in the existing global and protected scopes
atomically. The server selects the audience before credential lookup and applies
the protected limiter even to unknown identities on the employee path. Each
audience uses dummy verification for accounts outside that audience. Employee
limits supplement the applicable global protection. Security keys use bounded
HMAC-derived identifiers. Mandatory Redis unavailability fails closed.

Employee sessions use the approved five-minute access credential, two-hour
refresh credential and secure, HttpOnly, host-only refresh cookie. Role and
eligibility are backend decisions. Employee authentication evidence is bound to
the durable revision. Refresh routes reject a wrong audience before claiming a
rotation and revalidate durable state under the account lock before issuance.
Refresh rotation and revocation continue to require Redis.

Increment 16A implements the configuration, password policy and internal
credential admission boundary. Increment 16B exposes the explicitly enabled
employee login, resend, completion and session routes and applies the protected
employee OTP limits. Employee LOGIN version 2 binds the employee UUID alongside
the original account, revision, role and email binding. Version 1 employee
challenges require fresh login. The single browser cookie represents the most
recent successful login on that origin. Increment 16C adds three dedicated
Admin provisioning step-up purposes, operation-bound authorization, and the
pending-instance lookup needed for reissue. Proof consumption runs with the
idempotency claim and business effect. Increment 16D uses the boundary for
Manager and additional Admin creation. The creation result retains the
employee reference for a 24-hour matching replay. The transaction creates
the inactive identity, pending marker and invitation digest. SMTP receives
the credential after commit. Increment 16E implements reissue and acceptance,
applies the existing Manager grace schedule on first activation, and adds the
employee-only password-change OTP purpose. Acceptance and password change
return empty `204` responses and require ordinary login for new credentials.
Reissue also returns an empty `204` for a committed result. Matching retained
retries perform no delivery. Expired invitation rows are eligible for deletion
by the existing bounded authentication cleanup service.

The employee milestone uses the existing direct local/test activation for
credential endpoints and keeps the Central Ledger and Organization switches
independent. The supported local verification path starts with the approved
First Admin bootstrap and real employee password and Mailpit OTP verification.
Production activation still requires a verified ingress chain, trusted
client-IP extraction, and HTTP framing and request-size validation.

### Scheduled authentication cleanup (Milestone 43)

Use the existing scheduled-job handler and a dedicated PostgreSQL progress
row for authentication cleanup. The Admin authentication category controls
when rows are physically removed. The domains retain ownership of their
expiry deadlines and replay rules. Idempotency cleanup includes expired
receipts from non-authentication workflows.

Enable the runner explicitly for isolated local or test work. Any active
production profile vetoes it. Only the opted-in local servlet application
ticks automatically. This preserves the zero-spend development setup.
Cloud activation requires a separate decision about the trigger, invocation
and database costs, including idle ticks.

### Scheduled customer request cleanup (Milestone 44)

Use a separate Admin `request-cleanup` category and PostgreSQL progress row.
The four bounded operations remove temporary money and closure requests,
branch transfers awaiting either approval, and pending profile changes.
They retain their established deadlines, deletion predicates, and audit
behavior. Reuse PostgreSQL time for money and closure and the application
clock for branch transfers and profile changes. Freeze both cutoffs for a
whole pass so that retries and policy edits cannot extend that pass.

Accept a typed request cleanup event through the shared scheduled-job handler.
Enable the worker explicitly in local or test and veto any active prod.
The opted-in local servlet timer replaces only the legacy request polls.
Funding, other workflows and authentication cleanup retain their own
lifetimes. Any cloud trigger needs separate approval and a review of
trigger, invocation and database costs, including idle ticks.

### Employee recovery policy (Milestone 35, Part A)

Employee ID and password recovery have a separate default-off direct local/test
opt-in on top of employee login and its mandatory dependencies. Employees with
established credentials must pass current employee eligibility checks at every
stage. Recovery uses distinct OTP purposes and the approved eight-digit,
three-attempt, 180-second policy with 60-second resend and consumption windows.
The existing protected issue, verify, resend, and submission settings supply
the same ceilings. Deployment may choose stricter admission limits.

Ineligible and unknown identifiers use expiring decoys. Both real and decoy
requests require global and protected admission. ID recovery consumes proof
and creates a bounded delivery intent transactionally. The login ID goes only
to the verified stored address. Password recovery consumes its proof with the
password update, authentication revision advance, and audit. Recovery requires
ordinary employee login for a new session and preserves the documented lifetime
and current eligibility checks for existing access tokens.

### Manager re-enrollment policy (Milestone 35, Part B)

Manager reactivation requires a separate direct local/test opt-in, employee
authentication, and Organization HTTP. An eligible Admin authorizes a fresh
invitation with current password, employee OTP, a reason, and an idempotency key.
The completed due deactivation records provenance for established Managers
whose accounts were active and whose assignments had ended. A current marker
must match the inactive identity and durable revision. Historical inactive
identities without reliable provenance require a separate decision.

The activation request removes that provenance marker, invalidates old
credentials, and issues a pending invitation while preserving permanent IDs.
Acceptance sets a new password and completes reactivation. A separate Manager
access generation invalidates earlier access credentials across re-enrollment
while leaving the ordinary password reset lifetime policy in place. The current
15–90 day grace period begins at acceptance.

## Customer account opening policy (Increment 17A)

- Account numbers are immutable 12-digit strings allocated by a bounded
  PostgreSQL sequence. Gaps are allowed. Final closure retains the account
  identity and releases the customer and type slot.
- Savings and Current each require separate positive, cent-exact funding
  settings. Missing or invalid values make the corresponding type unavailable.
  Funding amounts are supplied through configuration for future openings.
- Organization supplies eligible active branches in stable code and UUID order.
  Selection exposes branch ID, code, name, stored address and active status.
  The simulated IFSC is separate from the branch code and remains tied to
  the branch. The account number remains permanent after a branch change.
- Finance records one `ACCOUNT_INITIAL_FUNDING` event for amount X. It debits
  the branch deposit backing asset and bank-wide account-opening expense by X
  each, and credits `CENTRAL_FUNDING` and the branch deposit liability by X each.
  Branch Funds and System Capital stay at their existing balances.
  The branch liability reconciles to the Branch Customer Deposit Position and
  aggregate account balances. Account-level reconciliation uses permanent
  account effects. A future movement between branches can reassign the backing
  and liability positions while preserving spendable Central Ledger funding.
- Validation and authorization failures end before posting. Insufficient Central
  Ledger funding found insufficient under lock produces one permanent `FAILED` event and a
  replayable failure result, with no account, UPI change, ledger entries or
  balance movements. A fresh attempt uses a new key. Unexpected persistence
  failures roll back. Successful replay comes from an immutable opening
  snapshot. Replay retention requires explicit deployment configuration.
- First-ever successful opening activates the existing reserved phone UPI.
  Later openings preserve the mapping or the historical unassigned state.
  Missing or inconsistent reservation data blocks the operation. Customers
  retain read access to their own suspended, cooling and closed accounts.
- Opening attempts acquire the user account and customer locks before claiming
  idempotency, then lock the eligible branch, default UPI, branch financial
  position and posting accounts. Current eligibility is rechecked under the
  user account lock. Read APIs use a repeatable-read snapshot for balances and
  ownership.

## Account lifecycle and default phone UPI (Increment 18)

- Use the permanent account row for active, suspended, cooling and closed
  states. Keep the OTP engine and Manager branch authorization in their
  existing modules. Temporary closure requests use their own table and
  permanent decisions remain in audit.
- Set request validity at creation and cooling at approval. Use PostgreSQL
  deadlines with bounded local scheduling. Local notification reconciliation
  now consumes committed outcomes. Production EventBridge scheduling and
  external delivery activation remain deployment work.
- Keep a mapped destination during suspension or cooling unless the
  customer selects a different eligible account. Final closure clears
  only a mapping that still references the closing account. Replacements
  after closure require an explicit destination selection when the phone
  UPI is reserved.
- Suspension and closure leave balances and ledger entries unchanged.
  Subsequent payment, card and loan modules added the applicable scheduled
  payment, automatic card source and active loan EMI mandate checks.

## Core banking transfers and beneficiaries (Milestone 19)

- Allocate an immutable simulated IFSC to every branch. An account takes
  its IFSC from its current branch.
- Share one financial posting engine. Charge configured fixed rail fees
  into Fee Income and place their backing in the bank-owned Transfer Fee
  Backing asset. Calculate daily principal and count limits by customer
  using Asia/Kolkata.
- Bind above-threshold OTPs to the transfer and idempotency key. Read
  customer transaction history from permanent records and return only
  balances for the caller’s accounts.
- Reuse the expiring OTP challenge for recipient verification and consume
  it with beneficiary creation. Derive eligibility from the stored cooling
  deadline and apply configured limits only to new beneficiaries.

## Custom UPI management (Increment 20A)

- Use the existing UPI table and owner-aware account foreign key. Generate
  addresses with the configured suffix and a lowercase ASCII prefix.
- Identify each resource by UUID. Creation replay resolves that UUID or
  reports removal. An address reused after deletion receives a fresh UUID.
- Derive routing eligibility from account state. Final closure releases the
  account’s custom addresses in the same transaction. The default phone UPI
  keeps its independent reservation and mapping.

## Customer UPI PIN (Increment 20B)

- Use one six-digit payment credential per customer. The existing Argon2id
  encoder hashes a customer-scoped HMAC value under a dedicated external
  secret. A separate HMAC purpose binds the new PIN intent to the OTP.
- Reuse the email challenge for setup, change and reset. Require the current
  PIN for each change submission. The credential revision advances when
  verified proof is consumed.
- Apply one Redis failed-attempt window across every current-PIN operation.
  A successful OTP reset leaves the temporary block on its configured expiry.
  Payment proof is request-local and checked against the latest credential
  revision under the user lock.

## Immediate UPI and phone payments (Increment 20C)

- Send UPI and phone requests through the shared Account transfer flow,
  daily limits and ledger posting. The permanent rail for both is `UPI`.
- Lock and compare the current mapping after locking the accounts. Bind
  the stable UPI UUID, matched account and current PIN revision to the
  existing transfer OTP. Keep outstanding verification required for the
  same payment key if the threshold is lowered.
- Resolve retained results by the same request fingerprint and the
  finalized event. Store permanent participant account snapshots and
  present the counterparty name for UPI payments.

# Part IV — Phase 11: Implementation and development workflow decisions

## 17. Implementation workflow (Decisions 11.1–11.12)


### 11.1 — Implementation starting point

Start with the backend foundation: Maven project, configuration, Spring Security foundation, exception handling, Flyway, database integration, and core infrastructure.

### 11.2 — Increment size

Build complete, testable backend feature increments rather than trying to implement the entire application in one large batch. Finish a feature's relevant database integration, business logic, API behavior, and focused tests before moving on.

### 11.3 — First business domain

After the foundation, implement Authentication and Identity first: registration, login, OTP, session handling, and authorization foundations before customer banking operations.

### 11.4 — Package root

Use `com.apexbank`.

### 11.5 — Environments

Maintain separate `local`, `test`, and `prod` configuration, with database URLs and secrets supplied externally. Use local development infrastructure where practical and test compatibility against the selected managed services.

### 11.6 — Implementation-first development and mandatory verification

Follow an implementation-first development workflow instead of mandatory strict test-driven development (TDD).

Before writing production code, analyze the approved requirements, existing implementation, architectural constraints, database integrity requirements, and security implications.

Implement production code in logical, independently verifiable batches, followed by comprehensive unit, integration, regression, security, and concurrency tests wherever applicable.

Test-first development may be used selectively when it provides clear technical value, particularly for complex business rules, security-sensitive behavior, concurrency guarantees, and defect reproduction.

Testing remains mandatory. Existing tests must not be weakened, removed, or bypassed merely to make an implementation pass. Unexpected test failures must be investigated and resolved before further implementation proceeds.

No development increment is complete until all applicable tests pass locally and the corresponding CI workflow succeeds.

Phase 13 will define and execute the broader integration, end-to-end, concurrency, regression, and release-verification strategy.

### 11.7 — Migration workflow

Maintain versioned, domain-oriented Flyway SQL migrations. Applied migrations are immutable; create a new migration for each subsequent schema change.

### 11.8 — Git commits

Initialize Git before implementation and make commits after verified logical milestones. Keep the main branch in a working state.

### 11.9 — Feature branches

Use feature branches for substantial work units, such as `feature/authentication`; merge only after verification. Keep `main` stable.

### 11.10 — Definition of done for a feature

A backend feature is ready to be treated as complete when its relevant code, migration, API behavior/contracts, validation, error handling, and tests are complete and locally verified. A complete end-user feature also requires its applicable frontend integration to be verified later.

### 11.11 — Backend-first development order

**This is the selected cross-application sequence:** implement all backend modules first; then implement the frontend and integrate it against the completed backend APIs. This decision refines the earlier preference for feature-sized increments: backend modules are still developed and verified incrementally, but the main frontend build/integration phase follows backend completion rather than alternating frontend/backend vertical slices.

### 11.12 — Progress log

Use Git history and source as implementation checkpoints. The implementation agent can edit, test and commit locally. Each push requires explicit approval for the identified commit, and the next increment starts after the reviewer confirms green CI.

## 18. Agreed development flow

1. **Planning gate:** approve the backend-foundation plan and the initial testing/CI approach before starting. Plan and review each later phase before entering it; Phases 12–17 do not all need fully completed plans before the foundation can begin.
2. **Existing repository and environment:** clone and continue using Apex Bank GitHub repository; do not create a replacement repository. Inspect the repository, current branches, and existing files before making changes. Configure safe local/test settings and ensure secrets are not committed.
3. **Backend foundation:** Maven project, app/bootstrap configuration, Spring Security foundation, error mapping, logging/trace IDs, Flyway, PostgreSQL integration, typed configuration, module boundaries, and required base tests. Add a minimal GitHub Actions workflow at this stage to run the Maven build and tests on pushes and pull requests. Run relevant checks locally before pushing, and require passing CI checks before merging into `main`; expand the pipeline in Phase 15.
4. **Authentication and identity:** implement first, as specified in the existing requirements and API contracts.
5. **Remaining backend modules:** implement one module/feature-sized unit at a time. For each unit: review requirements/API/database relationships; add/adjust migrations; write focused tests; run the agreed verification commands; fix issues; commit the verified milestone.
6. **Backend completion gate:** verify all planned backend modules and API contracts are implemented and tested sufficiently to proceed to frontend work. Broader testing and security/reliability work remains governed by Phases 13–14.
7. **Frontend foundation:** Vite + React JavaScript/JSX setup, app/router/store/providers, feature/shared structure, Tailwind/shadcn/ui setup, Axios instance, RTK Query adapter/shared API slice, token-refresh coordination, route guards, shared errors/statuses, responsive shell.
8. **Frontend features:** implement pages and modules incrementally, aligned with the Phase 8 information architecture and the finished backend `API.md` contracts. The frontend should not invent or silently change API behavior.
9. **Integration:** complete the planned frontend/backend and supporting-service integration checks in Phase 12.
10. **Testing and hardening:** execute the broader test strategy (Phase 13) and security/reliability review (Phase 14), fixing issues before release.
11. **Documentation and CI/CD:** finish operational/developer documentation and expand/harden the CI automation introduced during the backend foundation (Phase 15).
12. **Deployment setup and release:** perform cloud setup and deployment only after the relevant plans and release gates are approved (Phase 16).
13. **Production verification:** run the defined smoke tests, financial-integrity checks, monitoring and acceptance criteria (Phase 17).

---

## Money request creation and reads (Increment 21A)

- Require the requester to select an owned receiving UPI resource. Resolve the
  requested payer through the existing UPI or phone address resolver. Persist
  the payer's customer identity and the original receiving account and UPI.
- Use the explicitly configured database validity period and the PostgreSQL
  clock. Persist only pending rows and derive visibility from the deadline.
- Retain the normalized creation outcome in the existing idempotency record
  for 24 hours. Replay works after deletion of the temporary request.

## Money request resolution (Increment 21B)

- Reuse the existing UPI transfer orchestration for payment and preserve the
  financial transaction type, posting, fees and limits. Use a dedicated
  acceptance idempotency scope with the permanent transfer as the replay result.
- Keep the shared transfer OTP purpose and isolate acceptance by generation
  and fingerprint. Use a separate acceptance verification route.
- Lock accounts and the original UPI before the money request. Commit valid
  payment and deletion together. Invalid receiving UPI deletion commits
  before returning its conflict.
- Require scoped idempotency keys for both decline and cancellation. Delete
  and audit a valid resolution together.

## Money request expiry (Increment 21C)

- Enforce the exclusive PostgreSQL deadline under the request lock. The local
  account lifecycle worker removes at most 100 due requests each pass with
  `FOR UPDATE SKIP LOCKED`. Reuse the application operation for future
  external scheduling.
- Keep financial records and 24-hour idempotency outcomes independent of
  temporary request deletion.

## Customer payment quotations

- Reuse payment eligibility and pricing for review. Store a five-minute
  customer-bound quotation separately from financial and scheduled records.
  Cap validity at an earlier money-request deadline when applicable.
- Validate an exact fee match at customer confirmation. For scheduled
  payments, store that fee as the existing authorization ceiling and let
  the worker apply a lower fee.
- Make a quote single-use for each finalized attempt. Include the quote ID
  in OTP and idempotency bindings so a retained replay stays independent
  of quote expiry and cleanup.
- Keep the original submission contract for clients that omit the quote ID.
  Require the review flow for the new frontend.
- Expire quotes using PostgreSQL time and include them in the bounded
  customer request cleanup worker and local fallback.

## 19. Decisions intentionally deferred

These are not silently settled by this file and must be handled in the relevant planning phase or during implementation where appropriate:

- Completion of planning for Phases 12–17.
- Actual AWS/cloud resource setup and deployment.
- Final AWS Lambda Web Adapter packaging/wiring (ZIP versus container) and compatibility verification for the selected Java/Spring Boot versions.
- Final implementation-specific dependency versions, including a MapStruct version verified against Java 25.
- Exact transaction-history query parameter names for card-specific/payment-method filters where `API.md` still requires final alignment with resource contracts.
- UI visual details, breakpoints, typography, and pixel-level design; responsive behavior and navigation requirements are already fixed above.
- Any later business/architecture change must be explicitly discussed and recorded rather than assumed.

---

## 20. Change-control rule

When a decision changes, record:

1. The decision ID being changed.
2. The previous decision.
3. The newly approved decision and rationale.
4. Any affected requirements, database, API, frontend, backend, testing, security, or deployment documents.

## Debit-card secret configuration

Set three independently generated Base64-encoded 32-byte secrets in the
local runtime environment or the ignored `application-local.yml` under
`apexbank.card.debit`. Future deployments inject the same settings through
the runtime environment. Generate each secret independently with
`openssl rand -base64 32`.

| Runtime environment variable | Local YAML key | Purpose |
|---|---|---|
| `DEBIT_CARD_ENCRYPTION_KEY` | `encryption-key` | AES-256-GCM number encryption |
| `DEBIT_CARD_FINGERPRINT_KEY` | `fingerprint-key` | HMAC-SHA-256 number uniqueness |
| `DEBIT_CARD_PIN_PEPPER` | `pin-pepper` | Card-bound HMAC input for Argon2id |

Configure all three together. With all three unset, card credential and
number operations return a service-unavailable error. A partial, malformed
or duplicate configuration fails startup. Preserve the active keys across
restarts and back them up according to deployment policy. Key rotation
requires a coordinated data migration or credential reset strategy before
replacing any key. Ordinary debit and credit card responses display masked
numbers. Dedicated simulated credential revelation is governed by the
customer card revelation decision below.

Authenticate as an eligible Admin to initialize the typed policy through
the configuration API after the standard bank-configuration setup. Use
the `local` profile with `server.forward-headers-strategy=none` and
enable `JWT_ENABLED`, `CUSTOMER_ACCOUNT_HTTP_ENABLED`,
`ORGANIZATION_HTTP_ENABLED` and `OTP_CRYPTO_ENABLED`. Use the existing JWT
and OTP keys and reachable PostgreSQL, Redis and email services. Local
email delivery can use the project's Mailpit service.

The existing direct-connection HTTP activation supports local and test
profiles. A future production release needs HTTP activation for its
deployment profile, the card keys and supporting services, and database
migrations through V51. The existing production archive allowlist
requires the card PIN-attempt script and includes all SQL migrations.
The configured PIN block duration also sets the pre-threshold counting
window. A block lasts for that duration starting with the threshold
failure. Rejected requests and successful PIN changes leave any active
block in effect. Retain Redis state for at least its configured TTL to
preserve this protection across an infrastructure restart.

23A–23D cover issuance, masked reads, activation, PIN management,
reversible blocking and unblocking, and online and international usage
controls. Blocking, unblocking and turning a control on use the existing
customer email OTP policy. Turning a control off requires the
authenticated session. Control changes require an active card. These
rules apply independently of the Admin activation setting.

## Debit-card limit changes (Increment 23E)

Every customer limit change uses verified email OTP bound to the customer,
card, operation, limit type, exact requested amount, card revision and
idempotency key.
`requireManagerApprovalForLimitIncrease` controls all four limit types.
Enable it during initial setup and configure `limitRequestValidityHours`.
An earlier policy without the new fields treats approval as enabled and
requires Admin to configure validity before accepting increases for review.
Decreases use direct application. A submission equal to the effective
amount produces a receipt without a limit-change audit event.

One request per card and limit type can be pending. An expired request or
one made incompatible by another limit change ends its pending lifecycle
and remains available for historical review. Approval requires both the
original request and approved amount to qualify under current policy. The
approved amount must exceed the effective limit and cannot exceed the
request. Review authority follows the current account branch. The stored
submission and decision branch IDs preserve the historical context.

## Debit-card replacement and account lifecycle (Increment 23F)

Replacement follows the existing new-card defaults for a new issuance.
The successor uses the current expiry and limit defaults. Both controls
start off and the customer activates the successor and sets its PIN.
Replacement is available to the latest active, reversibly blocked, expired
or permanently unusable card on an eligible account. It uses email OTP
and a retained idempotency result. Terminal cards retain their original
terminal status once replaced. The successor stores its predecessor.

Lost and stolen reports use the block OTP and preserve the reason on the
card and in audit. Permanent card transitions invalidate open requests.
Closure cooling prevents card use through eligibility checks. Final
closure deactivates the current card in the account's transaction. Local
expiry processing persists elapsed status. Request-time checks apply the
expiry boundary independently of that job. Manager review follows the
current linked-account branch. The card association and submission branch
are preserved when that branch changes.

A balance-only posting can complete while the owner holds verified
evidence to report or replace the card. That evidence binds the card
revision and account identity. The application still checks current
lifecycle and replacement eligibility after locking the account and card.

## Simulated debit-card purchases (Increment 23G)

The Admin debit-card policy has a purchase OTP switch enabled by default.
Every new purchase still verifies the current debit-card PIN. The purchase
challenge also binds the merchant, category, amount, flags, idempotency key,
fee rate and card revision. The successful idempotency receipt stores the
business result and the fingerprint omits the PIN and verification proof.

The card's per-transaction and monthly limits apply to the base purchase in
INR. The account must cover both the base and the fee. Monthly usage includes
successful purchases by account, separated by domestic or international
classification for the calendar month in `Asia/Kolkata`. Use the timestamp
chosen after locking the financial positions to select that month.

Use half-up rounding to two decimal places for international purchase fees.
To preserve deposit backing and liability reconciliation, the purchase
journal also credits the branch's Customer Deposit Backing and debits bank
Card Purchase Backing by the total debit. Merchant Settlement Clearing is a
bank liability. Bank Fee Income receives any fee credit. These positions
do not move Branch Funds or Central Ledger funding.

## Debit-card history and deployment scope

The specific card history remains available to its owner after expiry,
replacement and account closure. Current-card details show used and
remaining amounts. Historical-card details show account-wide usage and
omit remaining capacity. The business month, successful-event
definition and base amounts are shared by the read and purchase paths.

Normal idempotency receipts for limit changes, decisions, replacement and
purchases are retained for 24 hours. Pending request and permanent
financial histories are retained independently of those receipts.
Scheduled expiry processing uses the existing local scheduling profile.
There is no additional deployed scheduler in this milestone.

At this debit-card milestone credit-card workflows were deferred. Simulated
credit-card application, servicing, billing, payments and rewards are now
covered in API §§86–97. Real payment networks, gateway integrations, foreign
exchange and card tiers remain deferred.

## Protected customer card revelation

The original V1 card decisions deferred full-card-number and CVV revelation.
This decision supersedes those deferrals for protected customer disclosure
on simulated cards. Ordinary card reads remain masked. The customer card
details contract includes separate capabilities for full simulated number
and simulated CVV. Both require fresh email OTP, a current
customer bearer, ownership and effective card eligibility. Disclosure is
single-use and its audit and proof consumption commit atomically. Debit
eligibility includes the linked account lifecycle. Credit eligibility is
independent of an automatic-payment account.

The number uses its existing AES-GCM format and original identity binding.
The CVV uses a dedicated HMAC-SHA-256 key with versioned inputs and rejection
sampling for an unbiased three-digit string. Historic cards retain the
key version assigned at issuance. Invalid or unavailable key configuration
makes CVV disclosure unavailable. Existing card issuance uses version 1
when CVV disclosure is unavailable due to missing or invalid configuration.
The dedicated versioned keys are independently generated, and the CVV is
never stored. The client may display the selected credential for at most
30 seconds after disclosure. Existing simulated payment and purchase
workflows keep their current inputs and authentication. Real card-network
integration remains deferred.


## Trust Score policy activation

Flyway records the initial Trust Score weights as an effective policy
revision at migration time. Admin updates use the bank configuration
version and append audited revisions. An outcome uses the revision effective
at its business cutoff. The customer score lock serializes decisions as
they commit, and history retains each original cutoff. Registration
continues to use its separately configured initial score.

## Notification creation and external acceptance

Reconcile immutable financial events and explicitly typed audit outcomes.
For outcomes that can be overwritten or deleted, capture the internal
audience and business reference on the existing audit event. Use a durable
checkpoint per indexed source to make restart and expiry independent of
the inbox rows. Keep the banking transaction independent of notification
creation and provider submission.

Treat the external provider's acceptance as the delivery's success
boundary. Publication and provider submission use distinct ownership
transitions on the same delivery row. Record possible acceptance after an
interruption, use destination revisions to fence obsolete work, and bound
retries. See the [event and adapter contracts](architecture.md#13-notification-architecture).


### Telegram checkpoints after inactivity

Persist each batch's matches and next offset under the database lease. A
higher offset acknowledges lower Telegram update IDs, so an idle bot using
an old offset could discard a new update after Telegram randomizes its ID.
Omit the offset after 5 days and 23 hours without a committed nonempty
batch. This allows for Telegram's 24-hour update retention and leaves an
hour of margin before the seven-day ID threshold. The next nonempty batch
establishes the new offset. The first-valid-match rule makes replay of
unconfirmed starts safe. Keep provider requests short and customer-triggered.

### Phase 3A production providers and external workers

The production opt-in and exact job allowlist supersede earlier local-only worker
restrictions. They keep provider credentials independent of permission to execute a job.
Reuse private R2 adapters, authenticated SMTP and the existing Telegram client. Preserve
the statement submission boundary and Telegram's request-driven polling across Lambda
freezes. Dispatch maintenance synchronously through the existing handler so worker
transactions and leases remain authoritative. External infrastructure and live provider
verification are pending. Phase 3B owns trusted ingress, client-IP extraction and HTTP gates.

### Phase 3B authenticated HTTP ingress

Supersede the external rewrite and framework forwarding proposal. A private proxy token
authenticates one client-IP assertion before bearer processing. Disable forwarded-header
interpretation and compare browser metadata with a fixed public origin. Require the Phase 3A master opt-in
before enabling production HTTP. The separate HTTP switch grants no worker authorization.
Job allowlists, provider gates and feature checks still apply. See the [deployment contract](architecture.md#production-http-ingress).
Use credential existence for PIN status independently of accounts and temporary blocks.
With session enforcement, customer login and refresh bind access tokens to the refresh
identifier and authentication revision for status reads even when card disclosure is off.
Older unbound tokens require renewal. Rotation and logout invalidate the old status read.

### Pre-Phase 4 demand dispatch

**NO-GO for cloud activation.** The current code admits a synthetic
production-profile rehearsal through provider doubles. It blocks real prod
wake, notification and payment client construction. This supersedes the
three proposed queue mappings and the historical recurring job schedules.
Use the local synthetic profile and disposable data. The [worker matrix](architecture.md#demand-dispatch-matrix)
is the current routing and deadline contract.

Due work uses Lambda asynchronous invocation with explicit 202 acceptance.
Future work uses a deterministic, one-time UTC Scheduler registration and
the same dedicated wake alias. Emails and Telegram are published only to
their respective Lambda aliases, under distinct durable channel leases.
The SNS managed endpoint retry policy can attempt delivery 100,015 times
over 23 days and cannot take a custom HTTP/S retry policy. The accepted
design excludes SNS. [SNS delivery policy](https://docs.aws.amazon.com/sns/latest/dg/sns-message-delivery-retries.html)

There is no distributed atomic commit between AWS and PostgreSQL. A
mandatory wake registration failure aborts its producer transaction.
A confirmed registration followed by DB rollback can leave one stale
invocation. Revision and family locks protect delivery before visibility,
concurrent claims and repair. For notification reconciliation, publication
and cleanup, unconfirmed registration leaves an exhausted wake and
commits the durable source or receipt state. It cannot guarantee later
autonomous delivery. Database integrity errors still propagate. Revocation,
authorization, audit and ledger writes retain their transaction boundaries.
The provider call may still consume time before that transaction completes.
See [bounded operator recovery](architecture.md#manual-wake-recovery).

An external provider refusal, confirmed acceptance and uncertain acceptance
lead to different outcomes. V101 marks the submission boundary before
SMTP or Telegram runs. Unknown acceptance, a timeout or an elapsed lease
after the marker can suppress a message that never left the application.
This is the deliberate privacy and duplicate-avoidance trade-off for
operator and owner review. Expired, revoked and stale-destination work
must fail the last eligibility check. Provider submission runs outside SQL
locks, so concurrent revocation after the committed check can overlap an
already-starting send. Operator repair never authorizes a repeat of a terminal
uncertain submission.

#### Scheduled payment and statement budgets

Payment synchronization and direct Scheduler callback retain revisioned
`scheduled_payment_sync` and the current payment ID. Replacement instructions
use new IDs, and a cancelled or superseded callback must pass the current DB
state and financial locks before it can do anything. The family recovery wake
is the independent second opportunity. It follows the earliest actual due
or persisted retry and may share one registration across payments. Do not
add a third per-payment copy or rely on the old 1,080 s SQS visibility
period. Direct execution and recovery use the same inclusive 600 s grace.
Once the cutoff is crossed, only the missed-outcome path is allowed.

For a deadline at a fractional minute, round up by less than 60 s, then
allow up to approximately 60 s of Scheduler precision. The wake path can
also move a boundary up to five seconds later to leave registration time
before rounding. An illustrative 50 s queue wait, 60 s cold start, 5 s DB
resume and 3 s lock wait leaves around 362–422 s of the business grace
after zero-to-60 s rounding and 60 s of target precision. If either
provider stage retries or initialization is too slow, even both paths may
run too late. The 60 s cold start is a model input. The function's remaining
invocation time is a separate gate. Maintain >45 s direct, >75 s recovery
and ≥90 s wake. A job may be unable to enter even within business grace.
Live activation stays blocked without a defensible measured timing envelope
and owner sign-off. [Scheduler precision](https://docs.aws.amazon.com/scheduler/latest/UserGuide/schedule-types.html),
[Lambda async behavior](https://docs.aws.amazon.com/lambda/latest/dg/invocation-async-error-handling.html)

A statement retains its 01:00 IST example slot and the persisted deadline,
private artifact and original 24-hour retention. Use the existing >105 s
resend admission and the 45 s retrieval/delivery budget
and persisted send cutoff. An ambiguous statement submission is terminal.
Branch transfer and decommission keep the exact stored 02:00–04:00 IST
window and missed-window deferral. Loans keep the original EMI slots
and credit card automatic debit stays on its due day. Review cleanup
interval phase after idle days and the reduced repeated opportunities
for credit card due-day maintenance before cloud approval.

#### Cost and capacity model — reviewed 31 December 2026

AWS Free account plan closes after six months or exhausted credits,
whichever comes first. Eligibility, account age and services available
vary, and AWS documents automatic upgrade triggers. Paid accounts can
charge beyond credits and monthly allowances. Budgets, alarms, rate
limits, shared free meters, concurrency settings and API rejection
do not impose an account-wide provider charge limit. Consider Mumbai
(`ap-south-1`) only after checking the exact payer's terms, all service
regions and indirect taxes. AWS India lists applicable GST on cloud
service sales. No paid or unknown-plan deployment is eligible.
[AWS account plans](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/free-tier-plans.html),
[Free Tier FAQ](https://aws.amazon.com/free/free-tier-faqs/),
[AWS India tax](https://aws.amazon.com/tax-help/india/)

The old three-mapping sensitivity uses full 20 s receives with 2 or 5
concurrent receives per mapping. That models 777,600 or 1,944,000
empty calls in 30 days and 803,520 or 2,008,800 in 31 days, before
application traffic. Actual AWS scaling and waits vary. The push path
has zero empty receives, Lambda starts, Scheduler deliveries and
app-driven DB work with no traffic or pending work, after any prior
DB connection and inactivity tail. It can still retain artifacts, logs,
failure records, database rows and objects. [SQS pricing](https://aws.amazon.com/sqs/pricing/)

The demo inputs per day are 20 HTTP invocations, 10 total family wakes,
5 email and 2 Telegram receipt starts, and 2 direct payments. Eight
Scheduler deliveries comprise six future family wakes and the two payments.
Four due-now family wakes and seven channel receipts are direct async push.
The publication family work is included among the ten wakes. Retry,
repair, additional business deadlines and failed schedule operations
are excluded from the first-pass scenario.

| Meter | 30 days empty / demo | 31 days empty / demo |
|---|---:|---:|
| HTTP API calls and corresponding Lambda starts | 0 / 600 | 0 / 620 |
| Family wake starts | 0 / 300 | 0 / 310 |
| Email and Telegram receipt starts combined | 0 / 210 | 0 / 217 |
| Direct payment starts | 0 / 60 | 0 / 62 |
| All Lambda starts | 0 / 1,170 | 0 / 1,209 |
| Scheduler deliveries included above | 0 / 240 | 0 / 248 |
| Direct async Invoke accepted events included above | 0 / 330 | 0 / 341 |
| Lambda GB-s, 2 GiB and 5 s work per start, all cold with 10 s init | 0 / 35,100 | 0 / 36,270 |
| Same sizing with 60 s init | 0 / 152,100 | 0 / 157,170 |
| Neon disjoint 365 s windows, at 0.25 CU / 2 CU | 0 / 29.66 / 237.25 CU-h | 0 / 30.64 / 245.16 CU-h |
| Redis at 25 commands per start | 0 / 29,250 | 0 / 30,225 |
| Application logs at 20 KiB per start | 0 / 23,400 KiB | 0 / 24,180 KiB |

Actual shared database compute is the union of SQL activity periods
with the five-minute idle tail, multiplied by actual CU. Migrations and
startup resume the database when enabled. Retained data, branch deltas,
history and transfers persist independently. A small storage model can
start with 100 MB of data, 10 MB growth and 50 MB database egress. Redis
can start with 5 MB of keys. Use actual key expiry, command mix and bandwidth
before a provider decision. The 2 CU example exceeds 100 CU-h even for this
demo. Using 10 s instead of 60 s initialization under the same assumptions
changes each isolated DB compute window from 365 to 315 s.

| Meter | Published allowance or cost input and exposure |
|---|---|
| Lambda | 1M requests and 400,000 GB-s per month, shared under applicable account scope. Include billed initialization, request/response overhead and function retries. An async event through the first 256 KB uses one request unit, with additional 64 KB units above it. Standard example rates are $0.20 per million requests and $0.0000166667 per GB-s for the cited x86 US example; recheck architecture, region and eligibility. [Lambda pricing](https://aws.amazon.com/lambda/pricing/), [Init billing](https://aws.amazon.com/blogs/compute/aws-lambda-standardizes-billing-for-init-phase/) |
| Scheduler and HTTP API | Scheduler advertises 14M invocations per month under its shared free terms. Meter initial deliveries and retry attempts. Track create, conflict read, delete, API throttles and reserved schedule count separately. HTTP API bills calls and outbound data after applicable offers. The published 1M monthly introductory HTTP allowance ends after the offer period. [Scheduler pricing](https://aws.amazon.com/eventbridge/pricing/), [HTTP API pricing](https://aws.amazon.com/api-gateway/pricing/) |
| SQS/SNS and failure capture | SNS publishes are zero. SQS polling is zero. Retain only failure destinations in the proposed topology and count sends, retention, manual receives/deletes, payload units, encryption and transfer. SQS advertises 1M monthly requests under its shared allowance. Other account use can consume it. [SQS pricing](https://aws.amazon.com/sqs/pricing/), [SNS pricing](https://aws.amazon.com/sns/pricing/) |
| Logs and deployment | Count log ingestion, retention, queries, metrics and all account usage. CloudWatch advertises 5 GB log allowance with usage terms. S3/ECR uploads, versions, retention, downloads and transfers have independent meters. Include API/egress/cross-region data, even between individually free services. Avoid NAT gateways, provisioned capacity and persistent paid resources. [CloudWatch pricing](https://aws.amazon.com/cloudwatch/pricing/), [S3 pricing](https://aws.amazon.com/s3/pricing/), [ECR pricing](https://aws.amazon.com/ecr/pricing/) |
| Roles and secrets | IAM basics have no additional charge. Secrets Manager charges for stored secrets and requests, and KMS key and API usage have separate rules. Keep credentials private without selecting a paid option by default. Verify access analytics, encryption, TLS and actual account eligibility. [IAM](https://docs.aws.amazon.com/IAM/latest/UserGuide/introduction.html), [Secrets Manager pricing](https://aws.amazon.com/secrets-manager/pricing/), [KMS pricing](https://aws.amazon.com/kms/pricing/) |
| Neon Free | Published 100 CU-h, 1 GB Postgres storage, 5 GB public transfer and ten branches per project, 20 GB across projects and five-minute scale to zero. Compute or transfer exhaustion suspends the affected project. Monitor storage/branch enforcement and current plan eligibility manually. Use the normal Flyway/Hibernate checks and no keepalive. Verify actual region, pooled connection/role behavior and exhaustion terms. [Neon plans](https://neon.com/docs/introduction/plans), [Neon pricing](https://neon.com/pricing), [Scale to zero](https://neon.com/docs/guides/scale-to-zero-guide) |
| Upstash Free | Official billing lists one 250 MB database and 10 GB bandwidth; command limit is 500,000/month and exhaustion rejects requests. A payment method can automatically upgrade resources. Confirm bandwidth and other free limit rejection under actual terms, including any contractual surcharge rights. [Free billing](https://upstash.com/docs/redis/overall/billing), [Command failures](https://upstash.com/docs/redis/troubleshooting/max_requests_limit), [Terms](https://upstash.com/trust/terms.pdf) |
| R2, SMTP and Telegram | R2 Standard 10 GB-month, 1M Class A and 10M Class B operations are monthly shared allowances with billable excess. Count writes, reads, verification, retention, versions and orphaned objects. Example one 1 MiB object per day retained one day leaves about 1 MiB average retained, plus 30/31 writes and any reads. SMTP and Telegram model 150/155 emails and 60/62 Telegram sends before extra OTP/recovery/statement sends and retries. Authenticated provider eligibility, egress, limits and paid failure modes remain unresolved. Use Mailpit and fake channels locally. [R2 pricing](https://developers.cloudflare.com/r2/pricing/) |
| Frontend | Vercel Hobby is a separate service with its own scope and use limits. Verify both frontend calls and application-visible polling independently, including quota exhaustion. [Vercel Hobby](https://vercel.com/docs/plans/hobby) |

At 10,000 accepted HTTP starts/day for 30 days, 2 GiB × 1 s per
start alone adds 600,000 GB-s and 300,000 gateway calls. Even early
rejection inside the app incurs upstream usage. With 60 s cold starts
the cost grows further. A single 180 s failed function uses 360 GB-s
at 2 GiB. Add that separately for each execution, Scheduler delivery
retry and provider/log/queue operation as applicable. Five no-progress
wake attempts, a Scheduler retry, Lambda's own retries and up to five
channel publications are separate units. There is no reliable absolute
attempt count across service duplication, new requests and operator
repair. Quota exhaustion can deny writes, suspend a database or drop
timely work, and is preferable to a charge. No periodic meter, bot or
cost-alert automation is required.

#### Alternatives and owner approval

Supabase Free lists two projects, 500 MB per project and a one-week
inactivity pause. It would need PostgreSQL transaction, pool, resume,
extension and migration verification before replacement. Render can host
Java 25 in Docker under Free web-service constraints, with 750 monthly
instance hours and cold resume from a 15-minute idle state. Its background
workers and cron require paid compute. Its free PostgreSQL expires after
30 days. A free Upstash QStash path offers 1,000 daily messages but at most
seven days' one-shot delay, and calls an HTTP endpoint. This does not fit the
non-web worker and longer deadline contract. Cloudflare Queues Free has
24-hour retention and Worker push or HTTP pull, without establishing
long-lived Spring/Java non-web scheduling. None is approved as a full
replacement. [Supabase pricing](https://supabase.com/pricing),
[Render Free](https://render.com/docs/free), [Render Java](https://render.com/hosting/java),
[QStash pricing](https://upstash.com/pricing/qstash),
[Cloudflare Queues Free](https://developers.cloudflare.com/changelog/post/2026-02-04-queues-free-plan/)

Before any future approval the owner must verify the actual plan, payer,
region, exhaustion response, tax, expiration, retention and zero-charge
boundary for every active dependency, including artifact, outbound mail,
failure capture and frontend. Omit anything that can charge or auto-upgrade
after the free allowance or promotional term. Confirm role isolation,
off-state mappings, budgeted provider failure cases and timing acceptance.
If any condition is unverifiable, keep Phase 4 closed and run the demo
on existing local hardware with Docker, PostgreSQL, Redis, Mailpit and
fake transports. This uses no additional cloud service and inherits
local machine availability.
