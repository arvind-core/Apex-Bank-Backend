# API Architecture and Contract Design

This document defines the V1 HTTP API architecture for the simulated banking system.

The API is the contract between the separate frontend and backend applications. It describes how clients identify resources, authenticate requests, submit business operations, receive results, handle errors and work with paginated data.

The design follows the project requirements and database model. It is intentionally practical: the API should be consistent and safe without introducing unnecessary API gateways, service layers or distributed patterns.

## Production HTTP transport

All direct local/test HTTP examples have a production counterpart behind the
[authenticated proxy](architecture.md#production-http-ingress) with the same feature
and authorization gates. Browsers send relative paths and never supply ingress secrets.
Only GET `/actuator/health/liveness` is publicly accessible without ingress authentication.

Production HTTP requires both `APEXBANK_PRODUCTION_ENABLED=true` and
`PRODUCTION_HTTP_ENABLED=true` under sole `prod`. Both default off. Disabled requests retain the 401 anonymous and 403
authenticated denial contracts. With production HTTP on, invalid ingress returns
403 before bearer validation. Customer, manager and admin paths require an explicit
method and route match. The proxy supplies `X-Apex-Ingress-Token` and
`X-Apex-Client-IP` privately. The backend never derives origin or address from
forwarding headers. Production requires `server.forward-headers-strategy=none`.

---

# 1. Purpose

The API must provide a stable boundary between the frontend and backend.

The frontend should not need to know how the backend stores data internally. The backend should expose business-oriented resources and operations rather than database tables.

The API must therefore define:

- HTTP method
- Path
- Authentication
- Authorization
- Headers
- Request body/query parameters/path parameters
- Validation rules
- Business rules
- Response body
- HTTP status code
- Error format
- Pagination and filtering where applicable
- Idempotency behaviour for critical operations
- Business state transitions where relevant

The backend remains authoritative for every protected operation.

---

# 2. API Boundary

The public API follows this path:

```text
Frontend
   ↓ HTTPS
API Gateway HTTP API
   ↓
AWS Lambda
   ↓
Spring Boot application
   ↓
Application services
   ↓
PostgreSQL / supporting services
```

The frontend never calls PostgreSQL, Redis, R2 or other backend infrastructure directly.

## 2.1 Application liveness

`GET /actuator/health/liveness` is a public Spring Boot Actuator endpoint
at the application root. A healthy application returns `200 OK` with
`{"status":"UP"}`. The response carries no session cookie or internal
component details. The probe checks application liveness and leaves
business state and dependency readiness checks to their own flows.
The unprefixed `/actuator/health` is the root health endpoint. The collection's
unauthenticated `/api/v1/actuator/health` is a negative security probe, with
`401 AUTHENTICATION_REQUIRED` and a trace header.

The future frontend should start this request asynchronously from common
app startup on any route. Set a `sessionStorage` marker before calling
`fetch` with `credentials: "omit"`, `cache: "no-store"`, and no custom
headers. If storage is blocked, set and check an in-memory marker for the
current app instance. Ignore failures and let login and rendering continue
immediately. With session storage available, refresh and navigation
reuse the marker. The in-memory fallback applies for the life of the
current app instance. A fresh tab normally starts a new session, while
restored or copied sessions can inherit the marker. Use a single startup
attempt with no timer or automatic retry.

At deployment, verify that the real gateway routes this root path and
check browser CORS, caching, and measured cold-start latency. Liveness
reports application availability. Dependency readiness, reuse of the
execution environment, and cost depend on the deployment.

---

# 3. API Versioning

V1 endpoints use the prefix:

```text
/api/v1
```

Example:

```text
GET /api/v1/accounts
```

The version is explicit in the path so future breaking API changes can be introduced without silently changing the meaning of existing endpoints.

V1 does not attempt to support multiple versions unless a real breaking-change requirement appears.

---

# 4. Content Type

Requests containing JSON use:

```http
Content-Type: application/json
```

Successful JSON responses use:

```http
Content-Type: application/json
```

Binary/file responses are used only where an endpoint explicitly requires them.

---

# 5. Authentication

Protected endpoints use an authenticated user context via a short-lived JWT access token (5-minute expiry) kept in frontend memory:

```http
Authorization: Bearer <access-token>
```

Session renewal uses a 2-hour stateless JWT refresh token (containing `userId`, a unique `tokenId`, and a positive integer `authRevision`) stored in an `HttpOnly` session cookie (without `Max-Age` or `Expires`). The cookie is named `apexbank_refresh_token`, is host-only, omits the `Domain` attribute, uses `Path=/api/v1/auth`, and is marked `Secure` and `HttpOnly` with `SameSite=Lax` for the same-origin Vercel server-side proxy. Clearing uses the same name, path and security attributes with an empty value and `Max-Age=0`.

Redis blocks rotated and revoked refresh token identifiers until their original expiry. An enforcement outage returns a sanitized `503`. Refresh issues no credentials and logout retains the cookie for retry. Production IP limits use only the authenticated X-Apex-Client-IP assertion.

Authentication establishes the current user. Authorization decides whether that user may perform the requested operation.

Authentication must not be treated as permission by itself.

---

# 6. Authorization

Authorization is checked by the backend for every protected operation.

The main roles are:

```text
CUSTOMER
MANAGER
ADMIN
```

Role checks alone are not sufficient when ownership or branch scope also matters.

Examples:

- Customer can access only their own customer resources and eligible accounts.
- Manager can access customer/work data only within an authorized branch context.
- Admin can access bank-wide administrative resources but cannot use Admin access to act as an ordinary customer or directly edit an individual customer's profile unless a separate capability is explicitly defined.

The frontend may hide unauthorized actions, but that is only a user-interface convenience.

---

# 7. Resource Naming

Resource paths use nouns and plural resource names where practical.

Examples:

```text
/accounts
/accounts/{accountId}
/accounts/{accountId}/transactions
/upis
/money-requests
/loans
/credit-cards
/branches
```

HTTP methods express the operation instead of putting verbs into paths in most cases.

Examples:

```text
GET    /accounts/{accountId}
POST   /accounts
DELETE /beneficiaries/{beneficiaryId}
```

Business actions that represent an explicit state transition or cannot be expressed clearly as normal CRUD can use action-style endpoints.

Examples:

```text
POST /accounts/{accountId}/suspend
POST /accounts/{accountId}/reactivate
POST /manager/branches/{branchId}/account-closure-requests/{requestId}/decision
POST /money-requests/{requestId}/accept
```

The Manager closure decision uses a branch-scoped route and a decision body (see §113). There is no generic account PATCH or customer-side closure approval.

---

# 8. Public IDs

API responses should expose stable resource identifiers without exposing database implementation details.

The public API should not require clients to understand database primary-key strategy.

A resource identifier should remain stable for the life of that resource.

Account numbers are a separate business identifier and remain immutable according to the banking requirements.

---

# 9. HTTP Methods

The normal V1 mapping is:

| Method | Main use |
|---|---|
| GET | Read resources or search/list resources |
| POST | Create a resource or execute a business action |
| PATCH | Partial update of mutable resource data |
| PUT | Full replacement only where the operation genuinely represents replacement |
| DELETE | Remove temporary/user-owned resources where the requirements permit deletion |

Financial history and finalized financial records are not updated or deleted through normal APIs.

When a financial correction is needed, the backend creates a new compensating/reversal event instead of editing the old record.

---

# 10. Common Success Status Codes

The API uses status codes to communicate the outcome clearly.

| Status | Use |
|---|---|
| 200 OK | Successful read or synchronous successful operation |
| 201 Created | A new resource was successfully created |
| 202 Accepted | The request was accepted but final processing is still pending/asynchronous |
| 204 No Content | Successful operation with no response body |

A pending business workflow should not automatically be reported as `200 OK` merely because the HTTP request itself was received successfully.

For example, an operation that creates a durable pending job may return `202 Accepted` when the final result is not yet known.

A normal request resource whose creation itself completed successfully can still return `201 Created` with a business state such as `PENDING`.

---

# 11. Common Error Status Codes

The V1 API uses status codes according to the actual failure.

| Status | Typical meaning |
|---|---|
| 400 | Malformed or invalid request syntax/data |
| 401 | Authentication required or authentication failed |
| 403 | Authenticated user is not allowed to perform the operation |
| 404 | Resource does not exist or is not visible to the caller |
| 409 | Request conflicts with the current resource/business state |
| 422 | Request is structurally valid but violates business validation |
| 429 | Rate limit exceeded |
| 500 | Unexpected server failure |
| 503 | Required service is temporarily unavailable |

The final endpoint contract may narrow these meanings where a more precise response is useful.

The API should not return `200 OK` for a failed operation merely to simplify frontend handling.

---

# 12. Error Response Format

Errors use one consistent JSON structure.

Baseline shape:

```json
{
  "code": "ACCOUNT_SUSPENSION_NOT_ALLOWED",
  "message": "The account cannot be suspended while an incompatible scheduled payment exists.",
  "details": null,
  "fieldErrors": [],
  "traceId": "..."
}
```

Fields:

- `code` — stable machine-readable application error code.
- `message` — safe user-facing explanation.
- `details` — optional additional structured information.
- `fieldErrors` — optional validation errors for individual request fields.
- `traceId` — request/correlation identifier useful for support and CloudWatch investigation.

Internal stack traces, SQL errors, provider credentials and other internal implementation details must never be returned to clients.

### Field validation example

```json
{
  "code": "VALIDATION_FAILED",
  "message": "One or more fields are invalid.",
  "details": null,
  "fieldErrors": [
    {
      "field": "amount",
      "code": "MUST_BE_POSITIVE",
      "message": "Amount must be greater than zero."
    }
  ],
  "traceId": "..."
}
```

---

# 13. Response Design

Responses expose business data through DTOs rather than database entities.

The API should return only fields that the client needs.

Database-only fields such as internal audit metadata, password hashes, provider secrets or internal implementation identifiers must not appear in normal customer responses.

The same resource should use consistent field names across related endpoints.

For example, an account response should not call the same concept `accountNo` in one endpoint and `number` in another.

JSON field naming follows `camelCase`.

Example:

```json
{
  "accountId": "...",
  "accountNumber": "...",
  "accountType": "SAVINGS",
  "status": "ACTIVE",
  "balance": 25000.00
}
```

All monetary values in the system are in `INR` and are serialized in JSON as plain decimal numbers (mapped to `BigDecimal` in the Java backend). The frontend formats and displays the `INR` currency symbol.

---

# 14. Pagination

Use the pagination contract of the endpoint family. Page indexes start at zero where `page` is supported. An empty page past the end still carries the filtered total for count-based endpoints.

| Endpoint family | Query and limit | Ordering and dates | Response and stopping rule |
|---|---|---|---|
| Customer transaction and dedicated card purchase history (§§56, 84.11, 87.9) | `page` (default 0), `pageSize` (default 20, 1–100), documented resource filters | Transaction time and ID descending, inclusive India-local dates | `items/page/pageSize/totalElements/totalPages`. Stop at zero pages or after page `totalPages - 1`. |
| Credit-card billing cycles, payments and reward history (§§89–92) | Same page fields and limits. All take `from/to`. Payments also take `status/method/sourceAccountId`. | Newest first with descending ID tie-breaker. Billing filters cycle end dates. Payments and rewards use inclusive India-local dates. | Same count-based fields. Stop at zero pages or after the last page. |
| Other count-based lists (for example Manager work, Admin activity, statements and notifications) | `page/pageSize` plus documented filters. Defaults and caps are resource-specific. | Use the documented sort and date boundaries for the resource. | Same count-based fields, with any resource-specific fields such as Admin financial activity's `asOf` and `window`. |
| Loan products, applications, Manager reviews, loans, EMIs and payments (§§98–101, 114, 134) | `page` (default 0), `pageSize` (default 20, 1–100), only filters listed on each route. Only applications and reviews in this family accept `sort`. | Products by code, applications and reviews by creation or expiry as specified, loans by origination date, EMIs by installment number, payments by transaction time. Date formats and bounds follow each endpoint. | `content/page/pageSize/hasNext`. Stop when `hasNext` is false. |
| Admin configuration history (§136.5) | `beforeVersion` plus optional exact filters. Up to 100 entries per call. | Global version descending. Instant interval includes `from` and excludes `to`. | Top-level array. Continue with the last row's version and the same filters. Fewer than 100 rows ends enumeration. |
| Bounded unpaged lists (for example configuration categories and their settings) | Resource-specific selection with no page fields. Configuration catalogs are bounded by the supported keys. | See the endpoint. | Top-level arrays with no continuation, or an endpoint-specific object containing a bounded list. |

Count-based example (preserve any endpoint-specific fields):

```json
{
  "items": [],
  "page": 0,
  "pageSize": 20,
  "totalElements": 0,
  "totalPages": 0
}
```

---

# 15. Filtering and Sorting

Filtering uses query parameters rather than separate endpoints for every combination.

Example:

```text
GET /api/v1/accounts/11111111-1111-4111-8111-111111111111/transactions?page=0&pageSize=20&direction=INCOMING&from=2026-10-01&to=2026-10-05
```

Filters must be explicitly supported by the endpoint contract. Unsupported query parameters should not silently change business behaviour.

Sorting should have a documented default order.

Transaction history defaults to newest-first ordering unless an endpoint contract defines another order.

---

# 16. Idempotency

Critical state-changing operations use the `Idempotency-Key` header where applicable.

Example:

```http
Idempotency-Key: 0f4f...
```

Typical operations include:

- Financial transfers
- Loan applications
- Credit-card applications
- Account closure requests
- Branch-transfer requests
- Funding requests
- Money requests
- Other critical state-changing operations

The idempotency record is ultimately protected by PostgreSQL. Redis may provide an early duplicate check, but Redis is not the final guard.

The same authenticated user, operation scope and idempotency key must resolve to the same logical request rather than creating a second business effect.

The exact key scope, retention period and response-replay behaviour will be finalized in the individual endpoint contracts.

---

# 17. Concurrency and State Transitions

Important business operations are represented as explicit state transitions.

Examples:

```text
SCHEDULED → PROCESSING → SUCCESS / FAILED

PENDING → PAID / DECLINED / CANCELLED

REQUESTED → APPROVED / REJECTED / CANCELLED
```

The backend must validate the current state before applying a transition.

Concurrent requests must not be able to apply two incompatible terminal transitions.

Where necessary, the backend uses database constraints, transactions and appropriate row/version protection.

The API should communicate a state conflict as a meaningful error rather than pretending the operation succeeded.

A typical example is returning `409 Conflict` when another request has already completed the state transition.

---

# 18. Business Status vs HTTP Status

HTTP status and business status represent different things.

Example:

```text
HTTP 201 Created
business status = PENDING
```

means the request resource was successfully created and currently waits for later action.

Another example:

```text
HTTP 202 Accepted
business status = PROCESSING
```

means the API accepted work whose final result is not yet known.

The frontend must not infer business state from the HTTP status alone.

---

# 19. Branch Context

Manager APIs are branch-scoped.

When a Manager manages multiple branches, the API must receive enough context to identify the selected branch safely.

The frontend may remember the selected branch, but the backend verifies that the Manager is currently authorized for that branch.

A Manager must never be able to change the selected branch identifier to obtain access to an unrelated branch.

A closed/decommissioned branch is not valid for normal new operational work.

Existing branch work remains owned by the branch and can be handled by its replacement Manager according to the requirements.

---

# 20. Financial API Rules

Financial APIs have stricter guarantees than ordinary CRUD APIs.

For a financial operation, the backend must coordinate as one logical unit where required:

```text
Validate
   ↓
Authorize
   ↓
Check limits / state
   ↓
Acquire required concurrency protection
   ↓
Change balances / financial positions
   ↓
Create financial transaction
   ↓
Create accounting ledger entries
   ↓
Create required branch movement
   ↓
Persist idempotency result
   ↓
Commit
```

Non-financial side effects such as email or Telegram delivery must not be allowed to roll back a successfully committed financial operation.

The exact transaction boundary is defined by the database and financial design.

---

# 21. Notification API Boundary

Financial operations create the required notification records only after the business result is known or within the defined application workflow.

External notification delivery is asynchronous.

The delivery architecture is:

```text
Committed outcome → Notification and delivery row → Channel worker → Provider
```

Notification delivery failure does not reverse a completed financial operation.

The API does not wait for an email or Telegram provider to confirm delivery before declaring a financial operation successful.

---

# 22. Authentication / OTP API Boundary

OTP-related endpoints are security-sensitive.

They must enforce:

- Purpose-bound challenges
- Expiry
- Attempt limits
- Resend cooldowns
- Rate limiting
- Strong authentication rules where required

OTP rate-limit violations return HTTP 429 with the stable error code `RATE_LIMIT_EXCEEDED`.

If mandatory Redis-backed rate-limiting enforcement is unavailable, the affected request returns HTTP 503 without performing the OTP operation. PostgreSQL fallback for OTP verification does not bypass rate-limiting enforcement.

The durable OTP challenge is stored in PostgreSQL, with Redis used as the active fast path.

The API must not expose the generated OTP value in normal production responses.

The frontend never decides independently whether OTP verification is required. When an authenticated operation requires a second factor (either by fixed policy or because a transaction amount exceeds the Admin-configured OTP threshold) and no verified `verificationChallengeId` is supplied, the backend automatically creates and sends a purpose-bound OTP challenge and responds with `202 Accepted` (`status = "SECOND_FACTOR_REQUIRED"`, `challengeId` and `expiresAt`). The client verifies the OTP via the challenge verification endpoint and then submits the operation with `verificationChallengeId`.

---

# 23. File and Statement API Boundary

Profile pictures are binary objects stored through the backend/R2 path.

The frontend should not treat R2 as the business data source.

The local statement API accepts requests, shows request history and status,
and serves private downloads and asynchronous resends. The backend resolves
and validates attachments before sending bytes to the caller.

Generated PDF/CSV files are stored temporarily in Cloudflare R2 under the dedicated `statements/` folder, separate from `profile-photos/`, and expire 24 hours after READY and are deleted by cleanup. When a statement becomes `READY`, Redis stores the R2 file address and the customer's 24-hour request cooldown with a 24-hour TTL starting from `readyAt`; PostgreSQL retains `ready_at`, `expires_at` and the private object reference as the fallback source of truth.

The API contract should distinguish between:

- requesting/generating a statement,
- checking statement request status,
- obtaining a temporary generated file where applicable.

---

# 24. Initial API Resource Groups

The V1 API is organized around the business domains rather than database tables.

```text
Authentication
├── registration initiation/completion
├── login
├── second-factor verification
├── refresh access token
├── logout
├── purpose-bound OTP challenge verification/resend
├── forgot user ID
├── forgot password
└── password change

Customer
├── profile
├── primary email change
├── profile photo
├── customer Pending Requests
├── preferences
├── notifications
└── statements

Accounts
├── account creation
├── account details
├── account list
├── suspension
├── reactivation
├── closure requests
└── branch transfer

Transactions
├── account + IFSC transfer
├── UPI transfer
├── phone-number payment
├── own-account transfer
├── recipient verification
└── transaction history/details

UPI
├── list UPI IDs
├── create custom UPI
├── delete custom UPI
├── default phone UPI mapping
└── UPI PIN operations

Beneficiaries
├── list
├── create
└── delete

Money Requests
├── create
├── list
├── accept
├── decline
└── cancel

Scheduled Payments
├── create
├── list
└── cancel

Debit Cards
├── view
├── issuance/status
└── card-related account operations

Credit Cards
├── application
├── details
├── simulated purchases and purchase history
├── payments
├── automatic payment account
├── billing cycles
├── rewards
└── limit request

Loans
├── available loan products
├── pre-disbursement destination account
├── applications
├── loan details
├── EMI schedule
├── EMI payment
└── early closure / prepayment

Manager
├── branch context
├── assigned-branch listing
├── customer search
├── customer details
├── approval queues
├── account closure review
├── loan review
├── credit-card review
├── card-limit review
├── branch-transfer review
├── funding requests
└── branch financial views

Admin
├── branches
├── loan products
├── managers
├── central ledger
├── branch funding
├── bank-wide financial dashboard
├── configuration
└── audit/export operations
```

This inventory is the starting point for the detailed endpoint contracts.

---

# 25. Endpoint Contract Format

Every detailed endpoint in V1 should be documented using the following structure:

```text
Endpoint
Method
Path
Purpose
Authentication
Authorization
Required headers
Path parameters
Query parameters
Request body
Validation rules
Business rules
Success response
Success HTTP status
Business status
Possible errors
Pagination/filtering
Idempotency
Concurrency/state transition
Side effects
```

Not every endpoint needs every section. Sections that do not apply should be omitted rather than filled with meaningless text.

---

# 26. API Design Principles

The V1 API follows these practical rules:

1. Business rules belong in the backend, not the frontend.
2. API responses expose DTOs, not database entities.
3. HTTP status codes communicate the actual HTTP result.
4. Business status is communicated explicitly when an operation has a workflow state.
5. Critical mutations are protected against duplicate submission.
6. Financial operations are transactionally consistent.
7. Permanent financial history is immutable.
8. Errors use stable machine-readable codes.
9. Clients follow the documented pagination family and accepted filters for each list endpoint (see §14).
10. Branch authorization is enforced on every Manager request.
11. External notification delivery is asynchronous and never becomes the source of financial truth.
12. Supporting services can fail without corrupting PostgreSQL business state.
13. The API remains understandable to a solo developer and avoids unnecessary abstraction.

---

# 27. Detailed Contract Work

The sections below define the concrete endpoint contracts in the following domain order:

```text
Authentication
    ↓
Customer/profile
    ↓
Accounts
    ↓
Transactions and UPI
    ↓
Beneficiaries and money requests
    ↓
Scheduled payments
    ↓
Cards
    ↓
Loans / EMI
    ↓
Manager APIs
    ↓
Admin APIs
    ↓
Statements / notifications / audit
```

The exact paths, request DTOs, response DTOs, status mappings and error codes will be finalized domain-by-domain using the current requirements and database model.

---

# 28. Authentication API Contracts

Authentication is a separate API concern from customer profile and banking operations.

The authentication API identifies the user and completes the required authentication steps. After authentication succeeds, normal protected APIs use the authenticated user context.


## 28.1 Login

Customer login requires explicit HTTP activation through direct local/test access or authenticated production ingress. Login, OTP and JWT must be
enabled. Registration has a separate activation switch. The first-stage `LOGIN_CREDENTIALS_ACCEPTED` system audit event is not a
successful login, does not establish an authenticated actor, and does not issue
access or refresh tokens or update `last_login_at`.

```http
POST /api/v1/auth/login
```

Purpose:

Start authentication using the user's login ID and password.

Authentication:

Public endpoint.

Request:

```json
{
  "loginId": "customer123",
  "password": "..."
}
```

Validation:

- `loginId` is required.
- `password` is required.
- Request fields must satisfy the authentication input format.
- The endpoint is rate-limited.

Behaviour:

1. Validate credentials and enforce mandatory distributed login admission before password verification.
2. Locate the authentication identity without revealing whether an account exists; verify the password and check current role-specific eligibility.
3. Resolve the authoritative email and enforce mandatory OTP issuance limits. Revalidate credential state, eligibility and email under the account lock before creating or reusing a LOGIN challenge.
4. Return `SECOND_FACTOR_REQUIRED`, the challenge ID and OTP timing metadata. The durable challenge binds the owner, role, authentication-state revision and authoritative email.
5. Submit email after commit, with a pre-dispatch recheck. Do not issue tokens, establish authentication or update the last-login timestamp before second-factor completion.

Invalid credentials:

```http
401 Unauthorized
```

The response should use a generic authentication error and should not reveal whether the login ID exists.

Second factor required:

```http
200 OK
```

Example:

```json
{
  "status": "SECOND_FACTOR_REQUIRED",
  "challengeId": "...",
  "expiresAt": "2026-10-06T18:30:00Z",
  "codeLength": 6,
  "serverTime": "2026-10-06T18:25:00Z",
  "resendAvailableAt": "2026-10-06T18:26:00Z"
}
```

The challenge identifier is not an authentication token by itself.

Possible errors include:

- `AUTHENTICATION_FAILED`
- `AUTHENTICATION_TEMPORARILY_BLOCKED` (429)
- `RATE_LIMIT_EXCEEDED` (429)
- `VALIDATION_FAILED` (400)
- `LOGIN_RATE_LIMIT_UNAVAILABLE` (503, mandatory login abuse protection unavailable)
- `AUTHENTICATION_UNAVAILABLE` (503, credential verification, acceptance audit, required employee policy or challenge persistence unavailable)
- `OTP_RATE_LIMIT_UNAVAILABLE` (503)
- `OTP_POLICY_UNAVAILABLE` (503)
- `OTP_CLIENT_IP_UNAVAILABLE` (503)
- `EMAIL_DELIVERY_UNAVAILABLE` (503; a committed challenge is not rolled back)
- `OTP_ISSUANCE_RETRY_REQUIRED` (409)
- `OTP_ATTEMPTS_EXCEEDED` (409)
- `INVALID_CHALLENGE` (400; a challenge is no longer eligible)

Repeated initiation verifies the password again. A valid pending challenge may be
reused within cooldown; rotation preserves expiry and attempts. Stale bindings
are rejected; a fresh credential-verified initiation may replace a stale row.
The customer login route uses dummy password verification for employee
identities and returns the same generic authentication rejection. Employee
OTP and abuse policies use separate deployment settings. Section 28.13 defines
the explicitly enabled employee login and session routes for direct local and
test environments.

## 28.2 Verify Second Factor

Completion revalidates the durable authentication-state revision, role, current
eligibility and authoritative email under the account-before-challenge locking
protocol. Only a freshly verified PENDING LOGIN challenge can authenticate.
Verification, consumption, last-login update, successful actor audit and local
JWT signing are one database transaction. Tokens are returned only after commit.
Wrong-code accounting commits before rejection. A previously VERIFIED or CONSUMED
challenge cannot authorize authentication. Lost successful responses require a
fresh login, not replay of credentials or tokens.

```http
POST /api/v1/auth/verify-second-factor
```

Purpose:

Complete an authentication flow that is waiting for the configured second factor.

Authentication:

Public, but requires a valid pending authentication challenge.

Request:

```json
{
  "challengeId": "...",
  "code": "123456"
}
```

Validation:

- Challenge must exist.
- The canonical lowercase UUID must identify a pending customer LOGIN challenge.
- Challenge must not be expired.
- Maximum attempts must not be exceeded.
- Challenge must belong to the authentication flow being completed.

Success:

```http
200 OK
```

Example:

```json
{
  "status": "AUTHENTICATED",
  "accessToken": "...",
  "tokenType": "Bearer",
  "expiresAt": "2026-10-06T18:35:00Z",
  "user": {
    "userId": "...",
    "role": "CUSTOMER"
  }
}
```

Both login POSTs require exactly the documented JSON string fields. Browser origin and fetch metadata are checked when present. The OTP/code itself is never returned. On successful authentication, the backend issues a 5-minute access token and sets the 2-hour JWT refresh token in the `apexbank_refresh_token` `HttpOnly` session cookie. The refresh token never appears in the JSON body. No persistent Spring Security session is created.

Possible errors include:

- `INVALID_CHALLENGE`
- `CHALLENGE_EXPIRED`
- `INVALID_OTP`
- `OTP_ATTEMPTS_EXCEEDED`
- `RATE_LIMIT_EXCEEDED` (429)
- `OTP_RATE_LIMIT_UNAVAILABLE` (503)
- `OTP_POLICY_UNAVAILABLE` (503)
- `AUTHENTICATION_UNAVAILABLE` (503)
- `OTP_CLIENT_IP_UNAVAILABLE` (503)
- `VALIDATION_FAILED` (400)

## 28.3 Current Authenticated User

```http
GET /api/v1/auth/me
```

Purpose:

Return the authenticated user's basic identity and role information used by the frontend to initialise the application experience.

Authentication:

Required.

Success:

```http
200 OK
```

Example:

```json
{
  "userId": "...",
  "role": "CUSTOMER",
  "status": "ACTIVE"
}
```

The API reads current account status and rejects missing or ineligible accounts and access tokens with a stale role.
Customer login HTTP activation preserves the existing identity route. With only
employee HTTP authentication enabled, the route requires a Manager or Admin
bearer token.

## 28.4 Forgot User ID

Customer recovery HTTP requires `apexbank.auth.otp.enabled=true`,
`apexbank.auth.recovery.http-enabled=true`, direct local/test access or authenticated production ingress, and `server.forward-headers-strategy=none`. Both switches default to
false. Registration, login and session HTTP have separate switches. Keep production recovery off until deployed ingress and the external recovery worker are verified.

```http
POST /api/v1/auth/forgot-user-id
```

Purpose:

Start the strong-verification flow required to recover a customer's User ID.

Authentication:

Public.

Request:

```json
{
  "email": "customer@example.com"
}
```

The backend trims and normalizes the email and sends a purpose-bound OTP to the currently eligible customer’s authoritative email address.

Response:

```http
202 Accepted
```

Unknown emails and ineligible identities receive the same public response as eligible customers. For those identities, the backend persists a synthetic `FORGOT_USER_ID` challenge with no `user_account_id` and an unmatchable random code hash. Verification and resend responses follow the same public contract as a real challenge and must not reveal account existence. A successful real `FORGOT_USER_ID` verification consumes the challenge and initiates asynchronous email delivery of the customer's login ID; a synthetic challenge produces no email.

Example:

```json
{
  "status": "VERIFICATION_REQUIRED",
  "challengeId": "...",
  "expiresAt": "2026-10-06T18:35:00Z",
  "codeLength": 6,
  "serverTime": "2026-10-06T18:30:00Z",
  "resendAvailableAt": "2026-10-06T18:31:00Z"
}
```

Use the shared verify and resend endpoints for the returned challenge. The verification response contains challenge metadata only. The recovered login ID is submitted asynchronously to the authoritative email address.

## 28.5 Forgot Password

```http
POST /api/v1/auth/forgot-password
```

Purpose:

Start the strong-verification password-recovery flow.

Authentication:

Public.

Request:

```json
{
  "loginId": "customer123"
}
```

Response:

```http
202 Accepted
```

The login ID is trimmed and matched with its stored case. Unknown login IDs and ineligible identities receive the same public response as eligible customers. For those identities, the backend persists a synthetic `FORGOT_PASSWORD` challenge with no `user_account_id` and an unmatchable random code hash. Verification and resend responses remain consistent with real challenges, and the synthetic challenge never results in a password-reset operation.

Example:

```json
{
  "status": "VERIFICATION_REQUIRED",
  "challengeId": "...",
  "expiresAt": "2026-10-06T18:35:00Z",
  "codeLength": 6,
  "serverTime": "2026-10-06T18:30:00Z",
  "resendAvailableAt": "2026-10-06T18:31:00Z"
}
```

Both initiation flows apply distributed abuse limits before identity lookup.
A repeated request reuses an unexpired challenge for the same current binding.
Explicit resend rotates a pending OTP after cooldown while preserving the
reference, expiry, and failed-attempt count. SMTP failure after commit preserves
the accepted response. Redis admission failure returns a temporary-unavailability
error before challenge creation or resend.

## 28.6 Reset Password

```http
POST /api/v1/auth/reset-password
```

Purpose:

Set a new password after the password-recovery verification flow has successfully completed.

Authentication:

Public. Requires a verified, revision-bound `FORGOT_PASSWORD` challenge from the customer recovery workflow.

Request:

```json
{
  "challengeId": "...",
  "newPassword": "..."
}
```

Validation:

- Challenge must be valid and intended for password reset.
- Challenge must not be expired or already consumed.
- New password must satisfy the product password policy.

Success:

```http
204 No Content
```

A successful password reset ends the recovery flow and does not automatically log the customer in.

The password update invalidates earlier refresh credentials through the authentication-state revision. Previously issued access credentials remain usable until their configured expiry.

Possible errors include:

- `INVALID_CHALLENGE`
- `CHALLENGE_EXPIRED`
- `PASSWORD_POLICY_VIOLATION`
- `CHALLENGE_ALREADY_CONSUMED`

## 28.7 Change Password

```http
POST /api/v1/auth/change-password
```

Purpose:

Change the password for an already authenticated user.

Authentication requires a valid customer access token. The endpoint requires
`apexbank.auth.otp.enabled=true`, `apexbank.auth.jwt.enabled=true`, and
`apexbank.auth.password-change.http-enabled=true`. Use direct local/test access or authenticated production ingress with `server.forward-headers-strategy=none`.
Browser requests must use the same origin.

Start with `currentPassword` and `newPassword`. The backend validates both and
sends an OTP to the eligible customer's authoritative email. The response is
`202 Accepted` with the challenge reference and expiry.

```json
{
  "status": "SECOND_FACTOR_REQUIRED",
  "challengeId": "...",
  "expiresAt": "..."
}
```

Submit the OTP to `POST /api/v1/auth/challenges/{challengeId}/verify` using the
customer's access token. Complete the operation with the same passwords and
the verified challenge reference.

```json
{
  "currentPassword": "...",
  "newPassword": "...",
  "verificationChallengeId": "..."
}
```

Repeating initiation with the same passwords can resend a pending code after
cooldown. It preserves the challenge reference, expiry and attempt count.
A different proposed password requires a new challenge after the active challenge
expires. The backend rechecks account eligibility, the current password,
the requested replacement and the challenge under authoritative state.

Success:

```http
204 No Content
```

The password update consumes the verified challenge and invalidates earlier
refresh credentials. Access tokens retain their existing expiration.

Possible errors include `CURRENT_PASSWORD_INVALID`, `INVALID_CHALLENGE`,
`CHALLENGE_EXPIRED`, `PASSWORD_POLICY_VIOLATION`, `RATE_LIMIT_EXCEEDED` and
`OTP_ATTEMPTS_EXCEEDED`.

## 28.8 Refresh Access Token

Customer session HTTP is opt-in for direct local/test access or authenticated production ingress. JWT, the session foundation, and session HTTP must be
enabled. Both session POSTs require the single header `X-ApexBank-Session: 1`
and an empty request body. Use the direct backend origin locally and the exact HTTPS `APEX_PUBLIC_ORIGIN` in production. An absent Origin is allowed. Supplied Sec-Fetch-Site must be `same-origin`. Both routes use
`Cache-Control: no-store`.

```http
POST /api/v1/auth/refresh
```

Purpose:

Issue a new 5-minute access token and rotate the 2-hour refresh token using the `HttpOnly` refresh token cookie.

Authentication:

Requires a valid `apexbank_refresh_token` cookie. Omit the bearer header for
cookie-only renewal. If supplied, the access token must be valid and identify
the same account. An expired or malformed bearer credential returns `401`.

Behaviour:

- Apply distributed session admission before verifying the credential.
- Verify the refresh JWT, including its required authentication-state revision. Refresh tokens issued before the revision claim was added require fresh login.
- Atomically claim the presented token identifier in Redis. A used or revoked token yields `401 INVALID_REFRESH_TOKEN`.
- Check the current customer account revision and eligibility. Issue a 5-minute access token with the current role and set a new 2-hour `HttpOnly` refresh cookie.
- If required infrastructure fails, return `503 SESSION_UNAVAILABLE` without credentials. Once a claim succeeds, a later failure or lost response can require fresh login.

Success:

```http
200 OK
```

```json
{
  "accessToken": "...",
  "tokenType": "Bearer",
  "expiresAt": "2026-10-06T18:35:00Z"
}
```

## 28.9 Logout

The activation, same-origin, header, and empty-body rules in Section 28.8 apply.

```http
POST /api/v1/auth/logout
```

Purpose:

Revoke the active refresh token and clear the `HttpOnly` refresh token cookie.

Authentication:

A bearer token is optional. If supplied alongside a cookie, both credentials must identify the same account.

Behaviour:

- Apply distributed session admission and verify the presented credential.
- Block a valid, unexpired refresh token identifier in Redis until its original expiry. Clear the cookie after confirmed enforcement. If Redis enforcement fails, return `503 SESSION_UNAVAILABLE` and keep the cookie for retry.
- A missing cookie or a correctly signed expired refresh token returns `204` with cookie clearing after admission, without recording revocation. Repeating logout for an already blocked token is safe.
- Malformed or duplicate refresh cookies return `400 INVALID_REFRESH_COOKIE`. A bad signature or conflicting identity returns `401`. These responses leave the cookie available for inspection or retry.
- Logout applies to the presented refresh token. A concurrent renewal that already claimed that token can still issue a replacement. Previously issued access tokens remain valid until expiry.

Success:

```http
204 No Content
```

## 28.10 Verify Purpose-Bound OTP Challenge

```http
POST /api/v1/auth/challenges/{challengeId}/verify
```

Purpose:

Verify an OTP code for a purpose-bound challenge triggered by the backend. For most protected operations, the client then submits the verified `challengeId` as `verificationChallengeId` to the protected operation, which consumes it in the same database transaction as the authorized state change. `FORGOT_USER_ID` is consumed by this verification flow and triggers the asynchronous recovery email; `CUSTOMER_EMAIL_CHANGE_CURRENT` starts the second OTP stage by creating a new challenge for the requested email.

Customer password change requires the owning customer's access token and
same-origin browser requests. Registration and recovery use their public
challenge contracts. Login completion uses `POST /api/v1/auth/verify-second-factor`.

Request:

```json
{
  "code": "123456"
}
```

Success:

```http
200 OK
```

```json
{
  "challengeId": "...",
  "purpose": "REGISTER_CUSTOMER",
  "status": "VERIFIED",
  "expiresAt": "2026-10-06T18:35:00Z",
  "consumptionExpiresAt": "2026-10-06T18:35:00Z",
  "serverTime": "2026-10-06T18:33:00Z"
}
```

Public verification accepts `REGISTER_CUSTOMER`, `FORGOT_USER_ID` and `FORGOT_PASSWORD` when the corresponding workflow is enabled. `CHANGE_PASSWORD` verification requires the authenticated customer who owns the enabled challenge. The returned `expiresAt` is the verified consumption deadline. For `FORGOT_USER_ID`, verification already consumes the challenge and queues email delivery.

The `challengeId` path parameter must be a canonical hyphenated UUID. The `code` field must be a JSON string containing between 1 and 12 ASCII digits. Leading zeroes are significant. Structurally invalid codes return `400 VALIDATION_FAILED`. A structurally valid but incorrect code, including an incorrect number of digits for the issued OTP, returns `400 INVALID_OTP` and counts toward the configured verification-attempt limit.

Successful verification does not create a customer identity, issue tokens, establish a session or consume the registration challenge.

The protected operation must still validate the challenge owner, purpose, `VERIFIED` state, short consumption window, request fingerprint where applicable and expiry. It marks the challenge `CONSUMED` in the same PostgreSQL transaction as the protected change. Merely supplying a challenge identifier does not prove that verification succeeded.

### OTP challenge timing

Customer login, registration and recovery, employee login and recovery, and
applicable OTP initiation and resend responses return these top-level fields.
They use the policy for the challenge's purpose and audience. The same fields
apply to existing authenticated challenge responses, including payment
authorization.

| Field | Meaning |
|---|---|
| `expiresAt` | Exclusive verification deadline while pending. On a verified challenge this existing field retains its verified consumption meaning. |
| `codeLength` | Number of ASCII digits in the current issued code. An undeliverable recovery rotation carries the equivalent policy length. A pre-V95 challenge omits this field until it rotates. |
| `serverTime` | UTC server time sampled when the challenge state is evaluated. Use it as the reference for countdowns. |
| `resendAvailableAt` | While pending, last issuance time plus the effective resend cooldown. The existing workflow controls whether resend uses the shared endpoint, a dedicated route or repeat initiation. |
| `resendOutcome` | On explicit resend, `REUSED` means cooldown prevented rotation. `REQUESTED` acknowledges the request outside cooldown. Neither outcome confirms email delivery. |
| `consumptionExpiresAt` | The separate exclusive deadline for consuming a verified proof, when the response carries a verified challenge. |

Use `max(0, resendAvailableAt - serverTime)` to initialize the resend
countdown and stop offering resend at the verification deadline. During a
cooldown reuse, the deadline still comes from the original issuance. Code
length changes affect future issuance or rotation. The frontend must submit
OTP values as strings and preserve leading zeroes. For a legacy challenge
without `codeLength`, allow a structurally valid OTP string and let the server
validate the code. Existing purpose-specific bounds and verification rules
remain in force. Operation responses that complete authentication directly
or return no challenge retain their existing body.

Customer and employee recovery use the same timing and resend fields for
eligible, stale and synthetic challenges. The response acknowledges challenge
handling without confirming email delivery.

## 28.11 Resend OTP Challenge

The route and audience depend on the persisted purpose and enabled workflow. All explicit resends below take an empty body and a canonical challenge UUID.

| Purpose | POST path | Authentication | Success body status (HTTP 200) |
|---|---|---|---|
| `REGISTER_CUSTOMER`, customer `LOGIN`, `FORGOT_USER_ID`, `FORGOT_PASSWORD` | `/api/v1/auth/challenges/{challengeId}/resend` | Public, with that workflow enabled | `RESENT` |
| `CUSTOMER_EMAIL_CHANGE_CURRENT`, `CUSTOMER_EMAIL_CHANGE_NEW`, `TELEGRAM_LINK`, `TELEGRAM_UNLINK` | Same shared path | Owning Customer bearer with the purpose-specific feature enabled | `RESENT` |
| Employee login | `/api/v1/auth/employee/challenges/{challengeId}/resend` | Public employee pre-authentication flow (§28.13) | `SECOND_FACTOR_REQUIRED` |
| Employee login-ID or password recovery | `/api/v1/auth/employee/recovery/challenges/{challengeId}/resend` | Public employee recovery flow (§28.17) | `VERIFICATION_REQUIRED` |
| Admin provisioning or Manager re-enrollment step-up | `/api/v1/admin/employee-provisioning/step-up/{challengeId}/resend` | Eligible Admin bearer and same origin (§28.14) | `SECOND_FACTOR_REQUIRED` |

The shared path applies abuse admission before resolving the persisted purpose and owner. Unsupported purposes, including employee login and employee password change, return `400 INVALID_CHALLENGE` on that path. Customer and employee password change use their own repeat-initiation flows with the same passwords. Initiating a distinct operation, starting the new-email challenge after current-email verification, and reissuing an invitation follow their own contracts.

```http
POST /api/v1/auth/challenges/{challengeId}/resend
```

Purpose:

For a valid pending challenge, the cooldown runs from its last code issuance. During the cooldown the backend returns its existing metadata. After the cooldown an authorized rotation updates the PostgreSQL verifier and refreshes the Redis active value according to the cache policy. A verified challenge stays subject to its existing consumption window.

Authentication:

Required for authenticated operations; the challenge must belong to the authenticated user. Public authentication flows continue to use their specific authentication challenge contract.

Success:

```http
200 OK
```

```json
{
  "challengeId": "...",
  "status": "RESENT",
  "expiresAt": "2026-10-06T18:35:00Z",
  "codeLength": 6,
  "serverTime": "2026-10-06T18:30:20Z",
  "resendAvailableAt": "2026-10-06T18:31:00Z",
  "resendOutcome": "REUSED"
}
```
This endpoint accepts no request body. The challenge identifier must be a canonical hyphenated UUID.

A successful cooldown response retains the route's existing status and returns
`resendOutcome: "REUSED"` without generating a code or submitting another
email. A request outside cooldown returns `resendOutcome: "REQUESTED"`.
The existing status and outcome acknowledge challenge handling. Email delivery
has no public confirmation.

At or after the cooldown boundary, an admitted resend rotates on the same
pending challenge and advances `resendAvailableAt` using the effective policy.
The ID, operation binding, original expiry and failed-attempt count are
preserved. The previous code becomes invalid. For customer and employee
recovery, a stale or synthetic challenge advances the same timing and
code-length metadata without sending email. A pending owned recovery
challenge found stale remains ineligible for verification and delivery on
subsequent requests.

Expired, exhausted and non-pending challenges cannot be resent.
Ineligible challenges outside the public recovery contract are rejected.
Mandatory rate limiting applies even during cooldown. Enforcement failure
returns HTTP 503 without performing the requested operation.

---

## 28.12 Customer Registration

Customer registration consists of registration initiation, purpose-bound OTP verification and idempotent registration completion. The shared OTP resend endpoint supports pending registration challenges.

### HTTP availability

The registration workflow is available only when all activation conditions are satisfied:

- `apexbank.auth.otp.enabled=true`
- `apexbank.auth.otp.http-enabled=true`
- Use direct local/test access or authenticated production ingress.
- `server.forward-headers-strategy=none`

Both OTP activation properties default to false.

These operations require no authenticated session when enabled. When registration is disabled, registration routes deny access and the shared OTP endpoints reject registration challenges. Shared verification and resend still accept eligible customer recovery challenges when recovery HTTP is enabled. Shared resend also accepts customer LOGIN when login HTTP is enabled.

Keep production registration off until the deployed ingress has been verified.

### Start registration

```http
POST /api/v1/auth/register
Content-Type: application/json
```

Request:

```json
{
  "loginId": "example-customer",
  "password": "example-only-password",
  "fullName": "Example Customer",
  "dateOfBirth": "2000-01-15",
  "email": "customer@example.com",
  "phoneNumber": "9876543210",
  "address": {
    "line1": "12 Example Street",
    "line2": null,
    "city": "Bengaluru",
    "state": "Karnataka",
    "postalCode": "560001",
    "country": "IN"
  },
  "nickname": null
}
```

All illustrated fields are required except `address.line2` and `nickname`, which may be omitted or null.

Text fields must be JSON strings. The date of birth must use the `YYYY-MM-DD` format and represent a valid calendar date. The simulated Indian mobile number must contain exactly ten ASCII digits and begin with 6, 7, 8 or 9.

The backend validates and normalizes the registration identity and profile, checks current identifier uniqueness, and hashes the password with Argon2id.

The submitted password must contain between 12 and 128 Unicode code points, inclusive. No mandatory character-composition rules apply. Spaces and valid Unicode characters are permitted. Malformed Unicode is rejected. Passwords are not trimmed, normalized or truncated before hashing.

A password-policy violation returns `400 PASSWORD_POLICY_VIOLATION`.

The pending registration snapshot, including the already-hashed password, is stored in `otp_challenge.context_payload`. Redis stores the active OTP accelerator value, not the registration snapshot.

The backend submits a purpose-bound `REGISTER_CUSTOMER` OTP to the supplied email address after committing the challenge.

No user account, customer profile, preferences, Trust Score or UPI record is created during initiation.

Success:

```http
202 Accepted
Cache-Control: no-store
```

```json
{
  "status": "VERIFICATION_REQUIRED",
  "challengeId": "12345678-1234-4321-8765-123456789abc",
  "expiresAt": "2026-12-08T10:05:00Z",
  "codeLength": 6,
  "serverTime": "2026-12-08T10:00:00Z",
  "resendAvailableAt": "2026-12-08T10:01:00Z"
}
```

### Verify registration OTP

```http
POST /api/v1/auth/challenges/{challengeId}/verify
Content-Type: application/json
```

```json
{
  "code": "004729"
}
```

Success:

```http
200 OK
Cache-Control: no-store
```

```json
{
  "challengeId": "12345678-1234-4321-8765-123456789abc",
  "purpose": "REGISTER_CUSTOMER",
  "status": "VERIFIED",
  "expiresAt": "2026-12-08T10:03:00Z",
  "consumptionExpiresAt": "2026-12-08T10:03:00Z",
  "serverTime": "2026-12-08T10:01:00Z"
}
```

Successful verification transitions the challenge from `PENDING` to `VERIFIED`. The returned expiry is the configured consumption deadline.

It does not create identity records or consume the challenge.

### Resend registration OTP

```http
POST /api/v1/auth/challenges/{challengeId}/resend
```

No request body is permitted.

Success:

```http
200 OK
Cache-Control: no-store
```

```json
{
  "challengeId": "12345678-1234-4321-8765-123456789abc",
  "status": "RESENT",
  "expiresAt": "2026-12-08T10:05:00Z"
}
```

The resend behavior follows Section 28.11. Requests within the cooldown reuse the existing challenge without submitting another email.

### Complete registration

```http
POST /api/v1/auth/verify-registration
Content-Type: application/json
Idempotency-Key: 49e7958d-56e6-4f65-a107-d270b6b3a521
```

Request:

```json
{
  "verificationChallengeId": "12345678-1234-4321-8765-123456789abc"
}
```

Exactly one `Idempotency-Key` header is required. Its value must contain 1–128 characters from the ASCII character set `[A-Za-z0-9._~-]`.

The client must preserve the original key when retrying the same logical registration completion.

The backend validates the verified registration challenge, its purpose, bound registration context and consumption deadline. Login ID, case-insensitive email and mobile-number uniqueness are rechecked, with PostgreSQL constraints providing the final concurrency guarantee.

A successful completion atomically creates:

- An ACTIVE `user_account` with the CUSTOMER role.
- The customer profile.
- Customer preferences.
- Initial Trust Score and Trust Score history.
- A reserved `DEFAULT_PHONE` UPI record without a bank-account mapping.
- The completed registration idempotency record and applicable audit events.

The same PostgreSQL transaction consumes the OTP challenge, binds the completion key digest and removes the registration context.

Success:

```http
201 Created
Cache-Control: no-store
```

```json
{
  "status": "REGISTERED"
}
```

Registration does not issue an access token, refresh token, authenticated session, customer identifier or customer profile response.

### Idempotency and concurrent completion

Registration-completion idempotency is scoped to the registration challenge and the supplied idempotency key.

A successful retry within the retained idempotency context returns the same HTTP 201 response without creating additional identity records. Replay remains possible even when the consumed OTP row has been removed, provided the valid idempotency record remains available.

Concurrent submissions cannot create duplicate customer identities. Attempting to complete an already consumed challenge using another key returns `409 CHALLENGE_ALREADY_CONSUMED` while the consumed challenge record remains available.

The completion endpoint, including successful replay, remains subject to mandatory rate limiting.

The replay retention period is configured through `apexbank.auth.registration.idempotency-retention`.
An expired idempotency record still present in PostgreSQL returns
`409 IDEMPOTENCY_CONFLICT`. After cleanup removes it, the original success
response is unavailable. If the consumed OTP row still exists, the challenge
is already consumed. Once cleanup removes that row too, completion returns
`400 INVALID_CHALLENGE`. Either case requires a new registration attempt
when registration has not already succeeded.

### Error responses

Errors follow the common response format in Section 12 and include a correlation trace ID. Sensitive request values and internal exception details are not returned.

| HTTP status | Error code |
|---|---|
| 400 | `VALIDATION_FAILED` |
| 400 | `MALFORMED_REQUEST_BODY` |
| 400 | `PASSWORD_POLICY_VIOLATION` |
| 400 | `INVALID_CHALLENGE` |
| 400 | `INVALID_OTP` |
| 401 | `AUTHENTICATION_REQUIRED` |
| 403 | `ACCESS_DENIED` |
| 409 | `CHALLENGE_EXPIRED` |
| 409 | `OTP_ATTEMPTS_EXCEEDED` |
| 409 | `CHALLENGE_ALREADY_CONSUMED` |
| 409 | `LOGIN_ID_ALREADY_IN_USE` |
| 409 | `EMAIL_ALREADY_IN_USE` |
| 409 | `MOBILE_NUMBER_ALREADY_IN_USE` |
| 409 | `IDEMPOTENCY_CONFLICT` |
| 415 | `UNSUPPORTED_MEDIA_TYPE` |
| 429 | `RATE_LIMIT_EXCEEDED` |
| 503 | `OTP_RATE_LIMIT_UNAVAILABLE` |
| 503 | `OTP_POLICY_UNAVAILABLE` |
| 503 | `OTP_CLIENT_IP_UNAVAILABLE` |
| 503 | `TRUST_SCORE_POLICY_UNAVAILABLE` |
| 503 | `REGISTRATION_CONFIGURATION_UNAVAILABLE` |
| 503 | `EMAIL_DELIVERY_UNAVAILABLE` |
| 500 | `INTERNAL_SERVER_ERROR` |

Malformed requests, ambiguous security-sensitive headers, duplicate JSON object fields and trailing JSON content are rejected before the requested business operation proceeds.

Registration responses and application-generated errors prohibit caching.

### Infrastructure failures and retry behavior

Mandatory Redis-backed rate limiting fails closed. Unavailability returns HTTP 503 without performing the requested OTP or registration-completion operation.

SMTP submission occurs after challenge persistence. An SMTP failure returns `503 EMAIL_DELIVERY_UNAVAILABLE` but does not roll back an already committed OTP challenge.

A client that already possesses the challenge identifier may use the resend operation, subject to challenge state, expiry, cooldown and rate limits.

If initial registration fails before the client receives a challenge identifier, the client may submit a new registration initiation after service recovery. A new initiation is not an idempotent replay of the previous initiation and may create another pending challenge. It remains subject to rate limiting.

Authentication cleanup removes expired registration challenges and their abandoned
registration snapshots. The completion endpoint enforces OTP expiry before
cleanup runs.

### Current scope restrictions

Production activation requires separate verification of the trusted ingress chain, client-IP extraction, HTTP framing and request-size controls.

## 28.13 Employee login, OTP and sessions

Explicitly enable `apexbank.auth.employee-security.http-enabled` in a direct
`local` or `test` servlet environment with `server.forward-headers-strategy=none`.
Production requires authenticated ingress. JWT, login, OTP, the protected employee
OTP policy, the employee security policy and session enforcement must be
enabled and fully configured. The customer login and session HTTP switches are
independent. Mandatory Redis admission is enforced at request time.

| Method and path | Request | Success |
|---|---|---|
| `POST /api/v1/auth/employee/login` | JSON strings `loginId` and `password` | `200 SECOND_FACTOR_REQUIRED` with `challengeId` and `expiresAt` |
| `POST /api/v1/auth/employee/verify-second-factor` | JSON strings `challengeId` and `code` | `200 AUTHENTICATED` with bearer token, expiry and employee identity, plus the refresh cookie |
| `POST /api/v1/auth/employee/challenges/{challengeId}/resend` | Empty body | `200 SECOND_FACTOR_REQUIRED` with the same reference and expiry |
| `POST /api/v1/auth/employee/refresh` | Empty body, refresh cookie and `X-ApexBank-Session: 1` | `200` with `accessToken`, `tokenType` and `expiresAt`, plus the rotated cookie |
| `POST /api/v1/auth/employee/logout` | Empty body and `X-ApexBank-Session: 1`, with cookie when present | `204` and cookie clearing after enforcement |

The credential route rejects unknown accounts, wrong passwords and accounts
outside the eligible employee audience with the same `401 AUTHENTICATION_FAILED`.
Only an eligible Manager or Admin can initiate an employee challenge. The
backend selects the role and destination. A Manager remains eligible during
an unexpired deactivation grace period. Password verification alone returns
challenge timing as specified in §28.10. The protected employee policy
supplies the length and cooldown. The OTP and challenge reference are JSON strings,
preserving leading zeroes and requiring a canonical UUID reference.

Only the employee completion route authenticates an employee LOGIN
challenge. It rechecks purpose, user account, employee record, role,
authoritative email and authentication revision. Verification, consumption,
login timestamp, audit and signing commit before credentials are returned.
An invalid OTP consumes a durable attempt and returns `400 INVALID_OTP`.
A stale or cross-audience challenge returns `400 INVALID_CHALLENGE` and an
expired challenge returns `409 CHALLENGE_EXPIRED`. The attempt ceiling can
return `409 OTP_ATTEMPTS_EXCEEDED`. When the rate limit is reached first,
the request returns `429 RATE_LIMIT_EXCEEDED`.

Resend uses the existing pending challenge while it is within cooldown.
After cooldown, a permitted resend rotates the code and preserves the original
attempt count and expiry. A successful response within cooldown does not
indicate a fresh email. Stale, exhausted, verified and expired challenges
cannot be rotated. Redis and email delivery errors return service
unavailability. The employee challenge remains subject to expiry and
admission rules after a committed challenge encounters email failure.

Employee refresh and logout follow the browser origin, cookie and
`no-store` contracts in Sections 28.8 and 28.9. A supplied bearer must identify
the same account. Refresh rejects a wrong audience before consuming rotation
capacity for the token, then checks current eligibility, expiry and the
durable revision under lock before issuing replacements. Employee logout
requires the employee audience and checks current eligibility and revision
for an unexpired credential. A missing cookie or a correctly signed, expired
employee cookie may be cleared after admission. Redis failure returns
`503 SESSION_UNAVAILABLE` and leaves the cookie available for retry.

The access token lasts five minutes and the refresh token lasts two hours.
The `Secure`, `HttpOnly`, host-only `apexbank_refresh_token` cookie uses
`Path=/api/v1/auth` and `SameSite=Lax`. Refresh credentials stay out of JSON.
A successful login as another identity may replace the existing refresh cookie
in the same browser. Use `GET /api/v1/auth/me` with the access token to query
the current eligible identity. Use the role-specific bearer on the corresponding
portal routes. An eligible Manager sees only their active assignments in
§109.1. Admins can use Central Ledger and branch creation when their respective
direct local/test switches are enabled (§§130.3 and 132).
Manager re-enrollment starts a new access generation. A bearer from a prior
generation cannot authorize requests after credential establishment.

## 28.14 Admin provisioning step-up

These routes use the same explicit direct local/test activation as the employee
authentication routes in Section 28.13. Each requires a bearer for a currently
eligible Admin and same-origin checks for browser requests. Responses use
`Cache-Control: no-store`.

| Method and path | Request | Success |
|---|---|---|
| `POST /api/v1/admin/employee-provisioning/step-up` | Operation and current Admin password, with `Idempotency-Key` | `202` with `status`, `challengeId` and `expiresAt` |
| `POST /api/v1/admin/employee-provisioning/step-up/{challengeId}/verify` | JSON string `code` | `200 VERIFIED` with the same challenge and its consumption deadline |
| `POST /api/v1/admin/employee-provisioning/step-up/{challengeId}/resend` | Empty body | `200 SECOND_FACTOR_REQUIRED` with the same challenge and expiry |

Start accepts one of these bodies. Values shown are placeholders.

```json
{
  "operation": "CREATE_MANAGER",
  "currentPassword": "<current Admin password>",
  "loginId": "<employee login ID>",
  "employeeNumber": "<employee number>",
  "fullName": "<employee full name>",
  "email": "<employee email>"
}
```

Use the same shape with `CREATE_ADMIN` for an additional Admin. The operation
sets the target role. Login ID, employee number and name are trimmed and
bounded. Email is trimmed, lowercased and validated. For reissue use only
`operation: "REISSUE_INVITATION"`, `currentPassword` and `employeeId` as a
canonical UUID. Reissue requires a still-inactive identity with a durable
pending provisioning instance. Reissue for Manager re-enrollment also requires
the activation settings in §131.6. The server selects the role and pending
generation.

For Manager re-enrollment, use `operation: "REACTIVATE_MANAGER"`,
`currentPassword`, `employeeId` containing the Manager employee UUID, and
`reason`. The reason is trimmed, nonblank, and at most 500 characters.
This operation requires the activation settings in §131.6. The authorization
binds the eligible Admin identity and revision to the Manager's authoritative
identity, current revision, completed deactivation generation, reason, and
idempotency key. Only the activation request in §131.6 can consume this proof.

A start normally returns `SECOND_FACTOR_REQUIRED`. A matching retained
verified challenge returns `VERIFIED` until its consumption deadline. Starting
again requires the current password and the same operation payload and key to
reuse the challenge. A competing active request for the same purpose returns
`409 PROVISIONING_CHALLENGE_IN_PROGRESS`. Resend works only on a pending
challenge and preserves its original expiry and attempts. It can return
metadata during cooldown without emailing again. The OTP goes to the Admin's
authoritative email. Delivery failure returns service unavailability after
the challenge commits. A matching retry can recover its metadata.

Wrong passwords return `400 CURRENT_PASSWORD_INVALID`. Unowned, mismatched
or stale proof returns `400 INVALID_CHALLENGE`. An incorrect code returns
`400 INVALID_OTP` and counts as an attempt. Expiry and exhaustion can return
`409 CHALLENGE_EXPIRED` or `409 OTP_ATTEMPTS_EXCEEDED`. Mandatory admission
can return `429` for a reached limit or `503` for unavailable Redis.
An Admin who loses eligibility cannot use an earlier challenge.

The verified reference authorizes only the corresponding provisioning request
using the same normalized fields and key. Employee and customer login OTPs
cannot authorize provisioning. Use the verified challenge as
`verificationChallengeId` for Manager creation (§131.3) or Admin creation
(§131.7). The creation transaction consumes proof for a new operation. A
matching retained replay rechecks current Admin authorization and returns
the original committed result. For invitation reissue, use the verified
`REISSUE_INVITATION` challenge on the endpoint in §131.8.

## 28.15 Accept Employee Invitation

```http
POST /api/v1/auth/employee/accept-invitation
```

Uses the employee HTTP activation and same-origin browser rules in §28.13.
Send the canonical UUID `invitationReference` and the `invitationSecret` from
the employee's email with `newPassword`. All three fields are JSON strings.
The password must be nonblank, valid Unicode and 16–128 code points. Spaces
and all other supplied characters are preserved.

`204 No Content` confirms that credential establishment committed. Sign in
through the ordinary employee login flow to obtain a session. An activated
Manager receives the configured 15–90-day grace period and can be assigned
during that time. A missing grace policy returns
`503 MANAGER_DEACTIVATION_POLICY_UNAVAILABLE` and leaves the invitation usable
until its expiry. Additional Admins become active without a Manager deadline.

Wrong, expired, revoked, consumed or stale credentials return
`400 INVALID_EMPLOYEE_INVITATION`. A password outside policy returns
`400 PASSWORD_POLICY_VIOLATION`. Mandatory IP and invitation-reference
limits can return `429`, and Redis unavailability returns `503`.

For a Manager re-enrollment invitation, acceptance also requires the activation
settings in §131.6. It records completed reactivation and starts a new
unassigned-Manager grace period. Sign in normally to receive fresh credentials.

## 28.16 Change Employee Password

All requests require a currently eligible Manager or Admin bearer, same-origin
browser requests and the employee HTTP activation in §28.13.

| Method and path | Request | Success |
|---|---|---|
| `POST /api/v1/auth/employee/change-password` | JSON strings `currentPassword` and `newPassword` | `202` with `status`, `challengeId` and `expiresAt` |
| `POST /api/v1/auth/employee/change-password/{challengeId}/verify` | JSON string `code` | `200 VERIFIED` with the same reference and consumption deadline |
| `POST /api/v1/auth/employee/change-password` | Same two passwords plus JSON string `verificationChallengeId` | `204 No Content` |

The OTP goes to the employee's authoritative email. Retry the initiation with
the same passwords to request a resend after cooldown. A still-verified match
returns `202 VERIFIED`. Starting with a different new password replaces the
previous authorization. Completion with a mismatched password fails with
`400 INVALID_CHALLENGE`. Standard OTP attempt, expiry and protected admission
limits apply. An incorrect current password returns `400 CURRENT_PASSWORD_INVALID`.
The new password follows §28.15.

Successful completion revokes prior refresh credentials through the durable
authentication revision and invalidates outstanding authentication challenges.
The response has an empty body and sets no cookie. Existing stateless access
tokens can remain valid until their five-minute expiry, subject to current
identity eligibility. Complete a fresh employee login to obtain new credentials.
All employee credential lifecycle responses use `Cache-Control: no-store`.

## 28.17 Employee ID and password recovery

Enable `apexbank.auth.employee-recovery.http-enabled` explicitly alongside
all employee authentication prerequisites in §28.13, in a direct `local` or
`test` servlet environment with `server.forward-headers-strategy=none`. The
switch defaults to off. Production requires authenticated ingress. These routes use the same browser origin and request
framing rules as employee login. Responses use `Cache-Control: no-store`.

| Method and path | Request | Success |
|---|---|---|
| `POST /api/v1/auth/employee/forgot-user-id` | JSON string `email` | `200 VERIFICATION_REQUIRED` with `challengeId` and `expiresAt` |
| `POST /api/v1/auth/employee/forgot-password` | JSON string `loginId` | `200 VERIFICATION_REQUIRED` with `challengeId` and `expiresAt` |
| `POST /api/v1/auth/employee/recovery/challenges/{challengeId}/resend` | Empty body | `200 VERIFICATION_REQUIRED` with the same reference and expiry for a pending challenge |
| `POST /api/v1/auth/employee/recovery/verify` | JSON strings `challengeId` and `code` | `204 No Content` |
| `POST /api/v1/auth/employee/reset-password` | JSON strings `challengeId` and `newPassword` | `204 No Content` |

The initiation response has the same fields for eligible, unknown, and
ineligible identifiers. The server selects the employee identity, purpose,
and stored email address. The OTP has eight digits and three attempts, lasts
180 seconds, and can be resent after 60 seconds. A resend within cooldown
returns the retained metadata. Rotation preserves the original deadline
and attempt count. Pending stale and synthetic challenges follow the same
resend timing as eligible challenges and send no email. See §28.11.

Enter the code as a string to preserve leading zeroes. A successful User ID
verification consumes its challenge and queues an email containing the login
ID for delivery to the verified stored address. Password verification grants
a single-use proof for 60 seconds. Password reset uses the policy in §28.15
and preserves the supplied string exactly. Both completion responses have
empty bodies and issue no session. Password reset invalidates previous refresh
credentials and authentication proofs. Existing access tokens keep their
five-minute lifetime and are subject to current role and eligibility checks.
Sign in with the new password and ordinary employee OTP to obtain a session.

A syntactically valid request with an incorrect, stale, expired, consumed,
or wrong-purpose proof returns `400 INVALID_CHALLENGE` when admitted.
Malformed inputs and passwords outside policy return sanitized validation
errors. Global and protected rate limits apply to real and decoy requests.
Reached limits return `429 RATE_LIMIT_EXCEEDED`. Unavailable mandatory Redis
enforcement returns `503 OTP_RATE_LIMIT_UNAVAILABLE`.

# 29. Authentication Authorization Rules

Authentication identifies the caller. Authorization applies additional checks.

The minimum authorization layers are:

```text
Authenticated user
        ↓
Role permission
        ↓
Resource ownership / branch scope
        ↓
Current resource state
        ↓
Business rule
```

Examples:

| Operation | Required role | Additional scope |
|---|---|---|
| Customer account read | CUSTOMER | Account belongs to customer |
| Customer transfer | CUSTOMER | Source account belongs to customer and is eligible |
| Customer closure request | CUSTOMER | Account belongs to customer |
| Manager loan review | MANAGER | Loan/account is within selected managed branch scope |
| Manager account closure approval | MANAGER | Account belongs to selected branch |
| Admin branch management | ADMIN | Bank-wide admin permission |
| Admin central-fund injection | ADMIN | Bank-wide admin permission + required verification |

The backend must derive ownership and branch authority from trusted server-side data. A client cannot establish permission by submitting another customer's ID, account ID or branch ID.

---

# 30. Authentication Security Rules

The following are API-level requirements rather than implementation-specific decisions:

- Authentication endpoints are rate-limited.
- OTP endpoints are rate-limited.
- OTPs are never logged.
- Passwords are never logged.
- Tokens and secrets are never written to normal application logs.
- Authentication errors should avoid unnecessary account enumeration.
- Sensitive authentication operations require purpose-bound verification.
- Authentication challenges expire and cannot be reused after consumption.
- Password reset does not automatically authenticate the user.
- Backend authorization remains authoritative even when the frontend hides an action.
- Security-sensitive operations should carry the request/correlation ID through application logs without exposing secret values.

---

# 31. Authentication Idempotency and Retry Behaviour

Authentication initiation is not treated like a financial mutation.

Therefore normal login requests do not require an `Idempotency-Key`.

OTP verification is naturally retry-sensitive because an incorrect retry must not create a new authentication result. The OTP challenge itself tracks attempts and consumption state.

Password reset should consume its reset challenge exactly once.

Retrying the same completed reset challenge must fail safely rather than changing the password a second time.

---

# 32. Authentication State Flow

The baseline authentication flow is:

```text
                 ┌──────────────────┐
                 │ POST /auth/login │
                 └────────┬─────────┘
                          │
                    credentials
                          │
                  ┌───────▼────────┐
                  │ Verify password │
                  └───────┬────────┘
                          │
                second factor needed?
                    ┌─────┴─────┐
                   yes           no*
                    │             │
          ┌─────────▼─────────┐   │
          │ Create challenge  │   │
          └─────────┬─────────┘   │
                    │             │
          POST /verify-second    │
                    │             │
          ┌─────────▼─────────┐   │
          │ Verify challenge  │   │
          └─────────┬─────────┘   │
                    └──────┬──────┘
                           ▼
                    Authenticated
                           │
                    Access credential
```

`no*` is only applicable where the active security policy genuinely does not require the second authentication step for that particular flow. The final policy is defined by the security design.

Recovery flow:

```text
Forgot user ID / forgot password
              ↓
     Verification challenge
              ↓
       Strong verification
              ↓
      Recovery action/result
```

---

# 33. Customer and Account APIs

This section defines the V1 contract for customer self-service and account management.

The main rule is that the customer API exposes customer-owned operations directly only where the requirements allow direct action. Sensitive profile changes use a separate approval workflow and must not be treated as ordinary `PATCH` operations.

Customer resources are always resolved from the authenticated user. The client must not be able to select an arbitrary `customerId` to change or read another customer's data.

---

## 33.1 Current Customer Profile

The profile read is implemented for direct connections in the `local` and
`test` profiles. It requires `JWT_ENABLED=true`,
`CUSTOMER_PROFILE_HTTP_ENABLED=true`, and `server.forward-headers-strategy=none`.
Production requires authenticated ingress.

```http
GET /api/v1/customers/me
```

Purpose:

Return the authenticated customer's current profile and the customer-level information needed by the frontend.

Authentication:

Required.

Authorization:

`CUSTOMER` only.

A missing, invalid or expired access token returns `401 AUTHENTICATION_REQUIRED`.
A bearer token whose account, role or customer association fails current
eligibility checks returns `401 AUTHENTICATION_FAILED`. Valid Manager and Admin
bearers receive `403 ACCESS_DENIED`.

Success:

```http
200 OK
Cache-Control: no-store
```

```json
{
  "customerId": "...",
  "userId": "customer123",
  "fullName": "...",
  "dateOfBirth": "1999-01-01",
  "email": "customer@example.com",
  "mobileNumber": "9876543210",
  "address": {
    "line1": "...",
    "line2": "...",
    "city": "...",
    "state": "...",
    "postalCode": "...",
    "country": "IN"
  },
  "nickname": null,
  "telegram": {
    "linked": false
  },
  "profilePhoto": {
    "available": false
  }
}
```

`userId` is the immutable login ID. An unset `nickname` or `address.line2`
is returned as JSON null. `telegram.linked` reflects the persisted association.

`profilePhoto.available: false` means the client should use its default avatar.
For an available photo the response includes a short-lived relative display URL
and `updatedAt`. Existing bare references without verified metadata return a
sanitized `500 INTERNAL_SERVER_ERROR`. See §33.9 for uploading and viewing.

The simulated mobile number is returned because it is part of the customer's UPI addressing information. It must not be reused by the frontend for login, authentication or security communication.

---

## 33.2 Direct Customer Profile Update

```http
PATCH /api/v1/customers/me
Content-Type: application/json
```

A customer bearer token and the same local/test activation as the profile read
in §33.1 are required. The backend resolves the owner from the token and
revalidates the current account before making the change.

Send exactly one property. A nonblank string sets the nickname after trimming
leading and trailing spaces. The normalized value is limited to 150 UTF-16
code units. An explicit JSON null clears the nickname.

```json
{
  "nickname": "Arvind"
}
```

```http
200 OK
Cache-Control: no-store
```

```json
{
  "customerId": "...",
  "nickname": "Arvind"
}
```

Clearing returns the same response with a null nickname. Repeating an equivalent
update leaves the stored nickname and its timestamp unchanged. Changes require
neither OTP nor an idempotency key and leave the authentication revision intact.

- `400 VALIDATION_FAILED` covers an empty update, blank nickname, invalid value
  type, malformed Unicode or JSON, duplicate keys, trailing JSON, and unknown properties.
- `400 FIELD_NOT_EDITABLE_DIRECTLY` covers recognized protected fields such as
  customer and user IDs, legal name, email, mobile number, address, linkage,
  photos, and account or role fields. The entire request is rejected.
- Authentication and authorization errors follow §33.1.

---

## 33.3 Customer Profile Change Request

These routes use the same direct `local` and `test` activation and customer
bearer authentication as §33.1. Responses carry `Cache-Control: no-store`.

```http
POST /api/v1/customer-profile-change-requests
Idempotency-Key: <key>
Content-Type: application/json
```

Select a managed branch with an active account you own. Send `fullName`,
`address` or both, and a nonblank reason of at most 500 UTF-16 code units.

```json
{
  "branchId": "...",
  "changes": {
    "fullName": "Asha Example",
    "address": {
      "line1": "Flat 1",
      "line2": null,
      "city": "Indore",
      "state": "Madhya Pradesh",
      "postalCode": "452002",
      "country": "IN"
    }
  },
  "reason": "Update my name and address"
}
```

An address is a complete replacement. Only `line2` may be omitted or null.
The name and address use the customer profile normalization and field limits.
Extra or duplicate fields, malformed JSON, invalid types and a normalized
no-op return `400 VALIDATION_FAILED`.

A successful submission returns `201 Created` with `requestId`, `status`,
`branchId`, `createdAt`, `validTill`, `requestedChanges` and `reason`. The live
profile stays unchanged. An eligible customer can hold one `PENDING` request
across all branches. An ineligible branch or existing live request returns
`409 REQUEST_NOT_ALLOWED_IN_CURRENT_STATE`.

Retry the same normalized submission with the same key. Changing the branch,
reason or proposed values with a retained key returns `409 IDEMPOTENCY_CONFLICT`.
After cancellation or expiry the old key returns `404 PROFILE_CHANGE_REQUEST_NOT_FOUND`.
Submit a new request with a fresh key.

### Get and cancel

```http
GET /api/v1/customer-profile-change-requests/{requestId}
DELETE /api/v1/customer-profile-change-requests/{requestId}
```

Only the owner can read or cancel the request. A read returns `200 OK` with
the current request details, including the decision time and any rejection
reason, and omits the original-value comparison. A
successful cancellation returns `204 No Content` and removes the temporary
request. The audit event is retained. An unknown request or one owned by
another customer returns `404 PROFILE_CHANGE_REQUEST_NOT_FOUND`. An expired
request is already ineligible for cancellation and returns
`409 PROFILE_CHANGE_REQUEST_NOT_CANCELLABLE` until cleanup removes it.

The deadline is exclusive and frozen from the version of
`profileChangeValidityPolicy` at submission. The default is 14 days. Admins
can update `validityDays` (1–90) through the existing configuration setting
with `expectedVersion`, an idempotency key and a reason.

---

## 33.4 Mobile Number Change

The customer profile routes and OTP crypto must be enabled for a direct
`local` or `test` connection. All three requests require the customer bearer
token and the same `Idempotency-Key` and return `Cache-Control: no-store`. The
OTP goes to the customer's current verified email. The simulated mobile
number is used for UPI payment addressing.

### Start and verify

```http
POST /api/v1/customers/me/mobile-number/change/challenges
Idempotency-Key: <key>
Content-Type: application/json
```

```json
{
  "mobileNumber": "7300000017",
  "confirmScheduledPaymentDeletion": false
}
```

Send a string of ten ASCII digits starting with 6, 7, 8 or 9. An invalid or
unchanged number returns `400 INVALID_MOBILE_NUMBER`. A number held by another
customer returns `409 MOBILE_NUMBER_ALREADY_IN_USE`. Use a fresh key for a
different number or confirmation.

If outgoing instructions use the current default UPI and confirmation is
absent or false, the server returns
`409 SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED` with
`details.affectedScheduledPaymentCount` before issuing an OTP. After confirming the
deletion, send `true`. A successful start returns `202 Accepted` with
`challengeId`, `expiresAt`, `status`, and the affected count. Repeat the start
with the same key and payload to resend under the existing OTP cooldown and
rate limits.

```http
POST /api/v1/customers/me/mobile-number/change/challenges/{challengeId}/verify
Idempotency-Key: <same key>
Content-Type: application/json
```

Repeat the number and confirmation and add the email OTP as the `code` string.
A successful verification returns `200 OK` and `VERIFIED` with the short
consumption deadline. If the address, authenticated identity, or payment
instructions have changed, use a fresh request and verification. Additional
outgoing deletions require renewed confirmation and a fresh key.

### Complete

```http
POST /api/v1/customers/me/mobile-number/change
Idempotency-Key: <same key>
Content-Type: application/json
```

```json
{
  "mobileNumber": "7300000017",
  "verificationChallengeId": "...",
  "confirmScheduledPaymentDeletion": true
}
```

A successful replacement returns `200 OK` with the new `defaultUpiId`,
`accountId` (null if reserved), and `deletedScheduledPaymentCount`. Only the
customer's unexecuted source instructions tied to the old default UPI are
removed. The original eligible active mapping carries over to a new UPI
identity. When it is ineligible or absent, the new identity is reserved.

The change, schedule removals, proof consumption, audit and receipt commit
together. Retry the same completion with the original key and challenge ID.
Conflicting key reuse returns `409 IDEMPOTENCY_CONFLICT`. A missing, expired
or unusable proof returns `403 STRONG_AUTHENTICATION_REQUIRED`. A changed
payment-address binding returns `409 CONCURRENT_PROFILE_CHANGE`. A mandatory
rate limiter outage returns `503 OTP_RATE_LIMIT_UNAVAILABLE`.

The existing scheduled-payment worker processes deletion intent after commit.
Other senders' instructions retain their saved recipient identity and fail
if the old address is retired, including when another customer reuses the
number. A money request with a retired receiving UPI fails its original-mapping
check. The committed scheduled-payment outcome produces a notice to the sender
through the local notification reconciliation boundary.

---

## 33.5 Primary Email Change

The flow is disabled by default. To enable it for a direct connection in
`local` or `test`, set `CUSTOMER_EMAIL_CHANGE_HTTP_ENABLED=true`,
`JWT_ENABLED=true`, and `OTP_CRYPTO_ENABLED=true` with
`server.forward-headers-strategy=none`. Production requires authenticated ingress. All stages require the customer's access bearer token. Browser
requests must use the same backend origin. The shared challenge routes
continue to handle public registration and recovery by challenge purpose.

### Start primary email change

```http
POST /api/v1/customers/me/email/change
Content-Type: application/json
```

```json
{"newEmail":"new-address@example.com"}
```

The backend normalizes the target and checks case-insensitive uniqueness. A
fresh request sends a `CUSTOMER_EMAIL_CHANGE_CURRENT` OTP to the current
primary email and returns `202 Accepted`:

```json
{"status":"VERIFICATION_REQUIRED","challengeId":"...","expiresAt":"..."}
```

An unexpired request for the same target returns the existing challenge and
expiry. An active new-email challenge returns
`NEW_EMAIL_VERIFICATION_REQUIRED` while pending or `VERIFIED` after
verification. Starting a different target while an applicable challenge is
active returns `409 CONCURRENT_PROFILE_CHANGE`.

### Verify both email addresses

Submit `{"code":"<OTP>"}` to
`POST /api/v1/auth/challenges/{challengeId}/verify` using the current-email
challenge ID. The backend consumes it and creates the new-email challenge in
one transaction. The code for that challenge is sent to the exact authorized
target email. The `200 OK` response identifies the new challenge:

```json
{
  "challengeId":"...",
  "purpose":"CUSTOMER_EMAIL_CHANGE_NEW",
  "status":"NEW_EMAIL_VERIFICATION_REQUIRED",
  "expiresAt":"..."
}
```

Submit the new email's code to the same verification route using the new
challenge ID. Its `200 OK` response uses the same fields with
`status: "VERIFIED"` and an expiry for the short completion window. Both
stages preserve the stored primary email. Each challenge is bound to the
authenticated account, customer association, role, original email, normalized
target, and authentication revision. The new challenge is also bound to the
consumed current-email challenge.

### Resend or recover a pending code

Call `POST /api/v1/auth/challenges/{challengeId}/resend` with the bearer
token and an empty body. The `200 OK` response contains `challengeId`,
`status: "RESENT"`, and `expiresAt`. During cooldown it returns existing
metadata. After cooldown it rotates a pending code without extending expiry
or resetting attempts. The destination stays bound to the stage. Verified
challenges cannot be rotated.

After a delivery error or a lost first-stage response, start again with the
same target to retrieve the active challenge ID. If a code was undelivered,
resend it after the applicable cooldown.

### Complete primary email change

```http
PUT /api/v1/customers/me/email
Content-Type: application/json
```

```json
{"email":"new-address@example.com","verificationChallengeId":"..."}
```

Submit the verified new-email challenge and its exact normalized target before
the returned completion expiry. A successful commit returns
`204 No Content` with `Cache-Control: no-store`. The email replacement,
challenge consumption, and security audit commit together. PostgreSQL enforces
case-insensitive uniqueness even when customers compete for the same address.
A repeated completion after success returns `409 CHALLENGE_ALREADY_CONSUMED`.
After a lost completion response, read the profile with GET under §33.1.

The successful write advances the account's authentication revision once.
Refresh credentials and authentication evidence bound to the earlier revision
become stale. Previously issued stateless access tokens can remain
cryptographically valid until their five-minute expiry. Protected operations
continue to check current eligibility. Completion issues no credentials.
The immutable login ID continues to work, subsequent OTPs use the new email,
and the former address is released after commit.

| HTTP status | Error | Applies when |
|---|---|---|
| 400 | `VALIDATION_FAILED` | The JSON shape, value types, challenge ID, or proposed email are invalid |
| 400 | `INVALID_CHALLENGE` | The purpose, owner, target, or signed binding does not match |
| 400 | `INVALID_OTP` | A submitted OTP is incorrect |
| 401 / 403 | `AUTHENTICATION_REQUIRED` / `ACCESS_DENIED` | The caller lacks eligible customer access or fails the browser-origin check |
| 409 | `EMAIL_ALREADY_IN_USE` | The target is unavailable, including a concurrent database uniqueness conflict |
| 409 | `EMAIL_VERIFICATION_REQUIRED` | The new-email challenge is still pending |
| 409 | `CHALLENGE_EXPIRED` / `CHALLENGE_ALREADY_CONSUMED` | The code or completion window expired, or the challenge was consumed |
| 409 | `CONCURRENT_PROFILE_CHANGE` | A different live target exists or authoritative identity has changed |
| 409 / 429 | `OTP_ATTEMPTS_EXCEEDED` / `RATE_LIMIT_EXCEEDED` | The attempt or request budget is exhausted |
| 503 | `OTP_POLICY_UNAVAILABLE` / `OTP_RATE_LIMIT_UNAVAILABLE` / `EMAIL_DELIVERY_UNAVAILABLE` / `AUTHENTICATION_UNAVAILABLE` | Required policy, abuse protection, SMTP submission, or persistence is unavailable |

When a shared route allows public OTP purposes, anonymous and wrong-role
email-change verification and resend requests receive `INVALID_CHALLENGE`.

---

## 33.6 Telegram Link

```http
POST /api/v1/customers/me/telegram-link
```

Purpose:

Start the optional Telegram account-linking flow with an email OTP step-up.
The three Telegram routes require `TELEGRAM_LINK_HTTP_ENABLED=true`,
`CUSTOMER_PROFILE_HTTP_ENABLED=true`, `JWT_ENABLED=true` and
`OTP_CRYPTO_ENABLED=true` on a direct local/test profile with
`server.forward-headers-strategy=none`. Production requires authenticated ingress. Responses use `Cache-Control: no-store`.

Authentication:

Required.

Authorization:

`CUSTOMER` only. If a Telegram account is already linked, the customer must unlink it before starting a new linkage.

The first request, with an empty body or JSON object, requires an email
OTP with purpose `TELEGRAM_LINK`. Verify or resend at the existing
authenticated `/api/v1/auth/challenges/{challengeId}/verify` or `/resend`
route. The request without a verified challenge returns `202 Accepted` with `status = "SECOND_FACTOR_REQUIRED"`, `challengeId` and `expiresAt`. The backend reuses the same active pending challenge within the resend cooldown. After the customer verifies the email OTP and resubmits the request with the `verificationChallengeId`, the backend creates or reuses the customer's 30-minute Telegram link challenge.

Success:

```http
201 Created
```

Example:

```json
{
  "botLink": "https://t.me/bank_bot?start=BANK_<secure-token>_TG",
  "expiresAt": "...",
  "status": "PENDING"
}
```

The deep-link start parameter contains only a cryptographically secure random token with a fixed bank prefix/suffix and remains within Telegram's 64-character limit. The raw token is short-lived and must not be logged. PostgreSQL stores its hash and expiration; Redis caches the token-to-customer mapping and a per-customer active-token lock for 30 minutes. A repeated request reuses the token while that cache is available. If Redis has lost the raw token, the backend expires the previous unmatched challenge and issues a new one because the raw token cannot be recovered from its hash.

If the token cache is lost after a durable match, the start route returns
`409 TELEGRAM_LINK_ALREADY_MATCHED`. The customer continues directly to
Verify. The challenge retains its original expiry.

The frontend explains that the customer must open the bank bot link and press **Start**, then return to the banking UI and select Verify. The bot's `/start` update does not link the Telegram account by itself.

## 33.6.1 Verify Telegram Link

```http
POST /api/v1/customers/me/telegram-link/verify
```

Purpose:

Process the shared Telegram update queue and finish the current customer's linking flow after the user has pressed **Start** in the bank bot.

Authentication:

Required; the customer identity is taken from the verified JWT and is never accepted as a query parameter.

The endpoint first checks whether the current customer's active challenge has a durably matched chat ID. If not, it attempts to acquire the global database-backed poll lease and processes up to the configured batch/time budget using Telegram `getUpdates?limit=100&offset=<next_offset>` when a checkpoint exists. The first poll omits `offset`. The poller also omits it after at least 5
days and 23 hours without a committed nonempty batch, to accommodate
Telegram's randomized update IDs after seven days without updates. The next
nonempty batch establishes the new checkpoint. Only updates whose private-chat `/start` parameter exactly matches an active, unexpired bank-issued challenge are retained. Only the first valid match can set a pending challenge's matched chat ID; later `/start` messages cannot replace it. Ordinary text and unknown, malformed or expired tokens are ignored.

Each processed batch stores challenge matches and `next_offset = highest_update_id + 1` in the same PostgreSQL transaction. A subsequent Telegram poll with the next offset acknowledges previously persisted updates. The checkpoint and each valid first match are cached in Redis on a best-effort basis after the fenced PostgreSQL commit. Match entries carry an opaque challenge marker. If the cache is missing, stale, or unavailable, polling and link verification use PostgreSQL. A later poll can rebuild the cache from committed state. The backend never uses `offset=-1` for checkpoint recovery.

After a match is found for the authenticated customer's active challenge, the backend rechecks ownership, expiry and the uniqueness of the Telegram chat, consumes the challenge and updates `customer.telegram_chat_id` in one database transaction.

Success:

```http
200 OK
```

```json
{
  "status": "LINKED",
  "telegram": {
    "linked": true
  }
}
```

If no match is available or the invocation reaches its batch/time budget while updates remain, return `202 Accepted` with `status = "PENDING"` and instruct the frontend that the customer may select Verify again. If another invocation holds the global polling lease, return the same pending result rather than competing for the shared Telegram queue.

Errors include `404 TELEGRAM_LINK_NOT_FOUND`, `410 TELEGRAM_LINK_EXPIRED`,
`409 TELEGRAM_ACCOUNT_ALREADY_LINKED`, `409 TELEGRAM_CHAT_ALREADY_LINKED`
and `503 TELEGRAM_POLL_TEMPORARILY_UNAVAILABLE`. Contention returns the
same 202 pending response.

---


## 33.7 Telegram Unlink

```http
POST /api/v1/customers/me/telegram-link/unlink
```

Purpose:

Remove the customer's optional Telegram linkage so another Telegram account can be linked later.

Authentication:

Required.

Authorization:

`CUSTOMER` only.

Request:

```json
{
  "verificationChallengeId": "..."
}
```

The operation requires an email-based OTP challenge with purpose `TELEGRAM_UNLINK`. If no verified challenge is supplied, the backend returns `202 Accepted` with `status = "SECOND_FACTOR_REQUIRED"`. After OTP verification, the endpoint consumes the challenge and removes the current `telegram_chat_id` atomically. The customer can then start a separate Telegram-link request.

Success:

```http
204 No Content
```

Unlinking Telegram must not disable or break critical security communication because email remains the approved critical channel.

---

## 33.8 Customer Preferences

```http
GET /api/v1/customers/me/preferences
PATCH /api/v1/customers/me/preferences
```

Both endpoints require a customer bearer token and the local/test activation
described in §33.1. GET returns the current preferences created during
registration.

PATCH accepts either or both of `marketingEmailEnabled` and
`nonCriticalTelegramEnabled` as JSON booleans. Omitted fields keep their
current values. For example, to update email alone:

```json
{
  "marketingEmailEnabled": false
}
```

Both endpoints return the full persisted preferences:

```http
200 OK
Cache-Control: no-store
```

```json
{
  "marketingEmailEnabled": false,
  "nonCriticalTelegramEnabled": true
}
```

Changes apply atomically. An update that sets the current values leaves the
timestamp intact. Preference updates preserve the authentication revision.
The Telegram flag is independent of the customer's Telegram linkage.

- `400 VALIDATION_FAILED` covers empty updates, null values, non-boolean values,
  unknown properties, duplicate keys, and malformed or trailing JSON.
- `400 PREFERENCE_NOT_EDITABLE` covers attempts to set critical, security, or
  financial notification flags such as `criticalNotificationsEnabled`,
  `securityNotificationsEnabled`, and `financialNotificationsEnabled`.
  Critical notification categories are mandatory.
- Authentication and authorization errors follow §33.1.
- A missing preferences record returns a sanitized `500 INTERNAL_SERVER_ERROR`.

---

## 33.8.1 Customer Pending Requests

```http
GET /api/v1/customers/me/pending-requests
```

Returns active workflow requests visible to the authenticated, currently eligible
CUSTOMER. Enable `JWT_ENABLED`, `CUSTOMER_PROFILE_HTTP_ENABLED` and
`CUSTOMER_ACCOUNT_HTTP_ENABLED` for direct `local` or `test` HTTP with
`server.forward-headers-strategy=none`. Production requires authenticated ingress. Browser requests follow the customer account same-origin rule.
Responses use `Cache-Control: no-store`.

The optional query parameters are `requestType` (one exact value from the table),
`status` (one exact status below), `page` (0–1000, default 0), `pageSize`
(1–100, default 20) and `sort` (`createdAt,desc` by default or
`createdAt,asc`). The filters combine with AND and apply before count and
pagination. A valid type/status combination with no active matches returns an
empty page. Equal timestamps sort by type and then request UUID, both ascending.
Unknown, empty, repeated or malformed parameters return
`400 VALIDATION_FAILED`. Missing, invalid or revoked bearer credentials return
`401`, and a valid bearer for another role returns `403`.

Allowed status values are `PENDING`, `PENDING_CURRENT_BRANCH_APPROVAL`,
`PENDING_DESTINATION_BRANCH_APPROVAL`, `SCHEDULED`, `PROCESSING`,
`PENDING_REVIEW`, `OFFER_PENDING`, `ACCEPTED_AWAITING_FUNDS` and `APPLICATION`.

For example, `GET /api/v1/customers/me/pending-requests?requestType=MONEY_REQUEST&status=PENDING&pageSize=10`
returns `200 OK` with `items`, `page`, `pageSize`, `totalElements` and
`totalPages`. An empty result has an empty array and zero totals. A page
beyond the last page has an empty array and preserves the collection totals.

Each item includes `requestType`, the canonical `requestId` (a UUID),
`status`, UTC `createdAt`, `validTill` when there is a current deadline,
a short `summary`, and `cancellationAllowed`. `direction` applies to money
requests and is relative to the viewer. `maskedHint` can identify an owned
account or card by the final four digits. `navigation.detailPath` is a
relative backend GET path. `navigation.cardId` applies to limit requests.
Inapplicable fields may be absent or null. The existing detail APIs retain
their authorization rules, including their scoped `404`.

Account closure requests appear in this list and the dashboard preview only
while their deadline is strictly later than the PostgreSQL cutoff sampled for
the read. The same clock governs cancellation and Manager decisions.

| `requestType` | Owned pending states and deadline | Detail GET (relative to `/api/v1`) | Cancellation |
| --- | --- | --- | --- |
| `ACCOUNT_CLOSURE` | Account owner, `PENDING` before the exclusive deadline | `/account-closure-requests/{requestId}` | DELETE the detail path while listed |
| `BRANCH_TRANSFER` | Account owner, `PENDING_CURRENT_BRANCH_APPROVAL` or `PENDING_DESTINATION_BRANCH_APPROVAL` before the exclusive deadline, plus `SCHEDULED` and `PROCESSING` after approval | `/branch-transfer-requests/{requestId}` | DELETE the detail path during either approval stage |
| `PROFILE_CHANGE` | Submitting customer, `PENDING` before the exclusive deadline | `/customer-profile-change-requests/{requestId}` | DELETE the detail path while listed |
| `LOAN_APPLICATION` | Applicant, `PENDING_REVIEW` before the application deadline or `OFFER_PENDING` or `ACCEPTED_AWAITING_FUNDS` before the exclusive offer deadline. Offers retain the application UUID. | `/loan-applications/{requestId}` | POST `/loan-applications/{requestId}/cancellation` during pending review. Offer decisions use the existing offer workflow. |
| `CREDIT_CARD_APPLICATION` | Applicant, `APPLICATION` before the exclusive deadline | `/credit-card-applications/{requestId}` | Unavailable |
| `DEBIT_CARD_LIMIT` | Request and linked account owner, `PENDING` before the exclusive deadline | `/debit-cards/{cardId}` (the customer can drill down to the card) | Unavailable |
| `CREDIT_CARD_LIMIT` | Request and card owner, `PENDING` before the exclusive deadline | `/credit-cards/{cardId}/limit-requests/{requestId}` | Unavailable |
| `MONEY_REQUEST` | Requester (`OUTGOING`) or payer (`INCOMING`), `PENDING` before the exclusive deadline | `/money-requests/{requestId}` | Requester only, POST `/money-requests/{requestId}/cancel` |
| `SCHEDULED_PAYMENT` | Source customer, `SCHEDULED` through the inclusive execution deadline, plus any `PROCESSING` row | `/scheduled-payments/{requestId}` | DELETE the detail path in `SCHEDULED` through the execution deadline |

Count, rows and action eligibility use one PostgreSQL read-only snapshot
and one UTC instant. Eligibility describes that snapshot. Clients confirm
cancellation and submit through the listed workflow, which revalidates state.
The two POST cancellation routes require an `Idempotency-Key`.

## 33.8.2 Customer Dashboard

```http
GET /api/v1/customers/me/dashboard
Authorization: Bearer <synthetic-customer-token>
```

Returns a compact `200 OK` snapshot in INR for the authenticated, currently
eligible CUSTOMER. Use the direct HTTP activation and same-origin rules
in §33.8.1. The response uses `Cache-Control: no-store`. Missing, invalid or
revoked credentials return `401`. An authenticated caller with another role,
an unsupported method, or a cross-origin browser request receives `403`.
The route takes no query parameters. A query parameter returns
`400 VALIDATION_FAILED`. If a required read fails, the request returns a
sanitized error.

| Field | Source and absence |
| --- | --- |
| `asOf` | One UTC instant for effective state and deadline evaluation. Dues use its Asia/Kolkata business date. All reads share one PostgreSQL snapshot. |
| `combinedActiveBalance`, `activeAccountCount` | Exact sum and count of effectively ACTIVE owned accounts. An empty active set returns zero and a count of zero. |
| `savings`, `current` | Owned account type, status, masked number, primary flag, balance and account detail path. Suspended and closure-cooling accounts have a null balance. A suspension ending at or before `asOf` is effectively ACTIVE. A closed account or completed cooling period is omitted from the summary. A missing product returns null. The primary flag follows the active default phone UPI mapping even while its account is unavailable. |
| `recentActivity` | Up to five unique events visible through customer transaction history, newest first by transaction instant and then event UUID descending. An own-account transfer is one item. Each item carries a reference, type, status, amount, UTC event instant and transaction detail path. |
| `pendingRequests` | `totalElements` and the first three `items` in the default order from §33.8.1 at the same `asOf`. |
| `upi` | Owning account ID for the mapped default phone UPI, whether that default is available, a count of active custom UPIs on effectively active accounts, and the UPI list path. An unmapped or effectively closed default has a null account ID and false availability. A mapped unavailable account keeps its ID and has false availability. |
| `creditCards` | Non-closed cards with masked number, effective status, recorded outstanding amount and credit balance, separate overdue and non-overdue billed amounts, and the earliest unpaid billed cycle or null. Includes card and cycle detail paths. Remaining billed amount is principal plus charges after allocation. Unbilled activity is reflected in the card balance. |
| `activeLoans` | Active loans with recorded outstanding principal, separate overdue and non-overdue unpaid installment amounts, and the first unpaid installment due today or later, or null. Includes loan and installment detail paths. Installment amounts include a contractual late fee only once its policy day is reached. |
| `nearestDues` | Up to three unpaid billed card cycles or first unpaid installments per active loan, ordered by due date, product type, product UUID and obligation UUID, all ascending. Each due has its product and obligation IDs, date, remaining amount, overdue flag and detail path. Payment routes validate source, order and eligibility. |
| `dueTotals` | Separate `creditCards` and `loans` totals across all their unpaid obligations. `overdueAmount` covers dates before the current business date and `nonOverdueAmount` covers today and later. Card totals describe unpaid billed amounts and can include a bill whose minimum has been met. The totals are breakdowns of obligations. Outstanding card balance and loan principal are separate views of the underlying debt. |

Collection fields are empty arrays when they have no rows. Amount totals are
zero for an empty set. The existing detail paths retain their authorization
and scoped `404` behavior. Account and product history remains available
through the existing APIs.

---

## 33.9 Profile Photo APIs

Profile photos are optional customer profile images. They are stored in Cloudflare R2 through the backend, while PostgreSQL stores the active object reference and relevant metadata.

The frontend never uploads directly to R2 and never receives R2 credentials.

All photo routes require a current CUSTOMER bearer, `JWT_ENABLED=true`,
`CUSTOMER_PROFILE_HTTP_ENABLED=true`, a direct connection with
`server.forward-headers-strategy=none`, and the `local` or `test` profile.
Production requires authenticated ingress. Responses use
`Cache-Control: no-store`.

POST and PUT require exactly one `Idempotency-Key` header. DELETE accepts an
optional key and clients should supply one when retrying a removal. The
24-hour receipt is scoped to the authenticated user and operation. Upload
retries must send the same validated file bytes. Reusing a key for different
bytes returns `409 IDEMPOTENCY_CONFLICT`. The receipt preserves the original
write time and result. A replay receives a fresh link only while the same
photo revision is active. A keyed DELETE replay leaves any newer upload alone.

### 33.9.1 Upload profile photo

```http
POST /api/v1/customers/me/profile-photo
```

Authentication:

- CUSTOMER

Content type:

```http
Content-Type: multipart/form-data
```

The customer uses this endpoint only when no current custom profile photo exists. The frontend rejects files larger than 2 MB (2,097,152 bytes) before upload.

The request contains exactly one nonempty file part named `photo`. The file
limit is 2,097,152 bytes inclusive and the total request limit is 2,359,296
bytes, with up to 512 bytes for part headers. The backend inspects and
decodes static JPEG, PNG and WebP data. A
specific media declaration must agree with the detected format. An absent or
generic binary declaration still requires full validation.

The backend bounds decoding to 8,192 pixels per side and 16 million total
pixels. It applies EXIF orientation, scales down proportionally to at most
1,024 pixels on the longest side without enlarging, composites transparency on
white, and encodes a fresh JPEG at quality 0.90 without the source metadata.
It reduces resolution if necessary to stay within the file limit. After
validation, it stores the normalized object and commits the active reference
and metadata in PostgreSQL.

An existing photo returns `409 PROFILE_PHOTO_CONFLICT`.

Success:

```text
201 Created
```

The response includes `updatedAt` and photo availability, with a relative
display URL when a grant can be issued.

### 33.9.2 Change profile photo

```http
PUT /api/v1/customers/me/profile-photo
```

Authentication:

- CUSTOMER

Content type:

```http
Content-Type: multipart/form-data
```

The frontend and backend enforce the same 2 MB (2,097,152-byte) maximum and JPEG/PNG/WEBP content rules for replacement images. The backend validates the actual content before storing the new image, switches the customer's active PostgreSQL photo reference to the new object, and then removes the old R2 object as a separate cleanup step where possible. An invalid/oversized upload must not replace or delete the existing photo.

If old-object deletion fails, the profile must still reference only the new photo. The old object must not become an additional active profile image.

A missing managed photo returns `404 PROFILE_PHOTO_NOT_FOUND`. A concurrent
change that invalidates the upload snapshot returns `409 PROFILE_PHOTO_CONFLICT`.

Success:

```text
200 OK
```

### 33.9.3 Remove profile photo

```http
DELETE /api/v1/customers/me/profile-photo
```

Authentication:

- CUSTOMER

Send an empty body. The backend removes the active reference from PostgreSQL
and records the managed object for retryable cleanup. Removal remains
available during storage outages. An unsupported legacy reference can be
cleared without deleting an unverified object.

Success:

```text
204 No Content
```

Calling this operation when no custom photo exists is safe.

### 33.9.4 Profile photo in the customer profile

The existing:

```http
GET /api/v1/customers/me
```

response includes a compact photo representation when a photo exists:

```json
{
  "profilePhoto": {
    "available": true,
    "url": "<short-lived-display-url>",
    "updatedAt": "2026-10-06T12:00:00Z"
  }
}
```

When a photo or display grant is unavailable, the profile contains exactly
`{"available":false}`. The API keeps the storage key, bucket and provider URL
private.

### 33.9.5 Profile photo in phone-recipient verification

The existing phone-recipient verification API can include the recipient's optional profile photo after successful phone-number resolution.

The photo is a presentation-only identity aid. It does not authorize the payment.

Example response:

```json
{
  "transferMethod": "PHONE",
  "verified": true,
  "recipient": {
    "phoneNumber": "9876543210",
    "accountHolderName": "Example Customer",
    "profilePhoto": {
      "available": true,
      "url": "<short-lived-view-url>",
      "updatedAt": "2026-10-06T12:00:00Z",
      "expiresAt": "2026-10-06T12:05:00Z"
    }
  }
}
```

When the recipient has no profile photo, `available` is `false` and no URL is returned.

The short-lived URL lets the customer view the photo when they choose to open it. The API does not create a permanent public customer-photo URL.

Recipient verification continues with `available: false` when it cannot issue
a grant. If storage fails after a grant is issued, the view returns the same
unavailable response as an expired grant.

### 33.9.6 View a profile photo

```http
GET /api/v1/customer-profile-photos/view/{token}
Authorization: Bearer <customer-access-token>
Accept: image/jpeg
```

The server issues a viewer-bound grant for five minutes. It rechecks the
viewer, subject and exact revision in PostgreSQL on every request. For a PHONE
grant the same active default UPI identity and eligible account must still be
mapped. Wrong-viewer, invalid, expired, stale and missing grants all return
`404 PROFILE_PHOTO_NOT_FOUND`. Storage or Redis outages can produce the same
unavailable view.

Success returns `200 image/jpeg`, `Cache-Control: no-store` and
`X-Content-Type-Options: nosniff`. Fetch the relative URL with the normal bearer
header and display the result as a local blob. Keep the bearer and grant out
of persisted client state and logs.

Upload errors use the standard JSON envelope with a trace ID. Invalid
multipart or malformed supported image data returns `400 VALIDATION_FAILED`.
Size excess returns `413 PROFILE_PHOTO_TOO_LARGE`. An unsupported format,
request content type or contradictory image declaration returns
`415 UNSUPPORTED_MEDIA_TYPE`. Storage write failures return
`503 PROFILE_PHOTO_UNAVAILABLE`. The usual JSON `401` and `403` responses apply.

# 34. Account Metadata APIs

The account type and branch lists used during account creation are backend-driven.

The frontend must not hard-code available account types or branch choices.

Both routes are off by default. Enable JWT and set
`CUSTOMER_ACCOUNT_HTTP_ENABLED=true` (`apexbank.account.http-enabled`) in a
direct `local` or `test` profile with `server.forward-headers-strategy=none`.
Production requires authenticated ingress. Requests use a current, eligible
customer bearer. Browser requests must be same-origin. Successful responses use
`Cache-Control: no-store`.

## 34.1 Available Account Types

```http
GET /api/v1/account-types
```

Purpose:

Return the supported account types in Savings, Current order with availability
for the authenticated customer. The route accepts no query parameters.

Authentication:

Required.

Authorization:

`CUSTOMER` only.

Success:

```http
200 OK
```

Example:

```json
{
  "items": [
    {
      "code": "SAVINGS",
      "name": "Savings Account",
      "available": true
    },
    {
      "code": "CURRENT",
      "name": "Current Account",
      "available": true
    }
  ]
}
```

A type is available when its positive funding policy is configured and the
customer has no non-closed account of that type. Suspended and cooling accounts
occupy the slot. Closed accounts release it. The response contains the
availability decision and omits funding amounts.

## 34.2 Active Branches for Account Creation

```http
GET /api/v1/branches?status=ACTIVE
```

Purpose:

Return branches eligible for account creation. Supply `status=ACTIVE` exactly
once as the sole query parameter. Both routes return `400 VALIDATION_FAILED`
for unsupported or repeated query parameters.

Authentication:

Required.

Authorization:

`CUSTOMER` only for this customer-facing use case.

Success:

```http
200 OK
```

Example:

```json
{
  "items": [
    {
      "branchId": "...",
      "branchCode": "BR001",
      "name": "Indore Main Branch",
      "address": "Example Street, Indore, Madhya Pradesh",
      "active": true
    }
  ]
}
```

The branch list returns eligible active branches ordered by branch code and UUID.
It uses the address stored on the branch. An empty result is `{"items":[]}`.
Detailed Manager branch operations use separate Manager APIs.

---

# 35. Customer Account List

```http
GET /api/v1/accounts
```

Purpose:

Return the authenticated customer's accounts, including suspended, cooling and
closed accounts. Financial eligibility follows the account lifecycle.

Authentication:

Required.

Authorization:

`CUSTOMER` only. Account reads use the direct local or test account HTTP
activation in §34 and require same-origin browser requests. Successful
responses use `Cache-Control: no-store`.

Query parameters:

```text
status=ACTIVE
accountType=SAVINGS
page=0
pageSize=20
```

All parameters are optional. Supported `status` values are `ACTIVE`,
`SUSPENDED`, `CLOSURE_COOLING` and `CLOSED`. Supported `accountType` values
are `SAVINGS` and `CURRENT`. Page numbering starts at zero. The default
page size is 20 and the maximum is 100. Unknown, repeated or invalid
parameters return `400 VALIDATION_FAILED`.

Accounts are ordered by creation time descending, then account UUID descending.
Totals reflect the filters. Pages beyond the filtered result set return an
empty `items` array with the filtered totals.

Success:

```http
200 OK
```

Example:

```json
{
  "items": [
    {
      "accountId": "...",
      "accountNumber": "123456789012",
      "accountType": "SAVINGS",
      "status": "ACTIVE",
      "branch": {
        "branchId": "...",
        "branchCode": "BR001",
        "name": "Indore Main Branch"
      },
      "balance": 25000.00,
      "isPrimaryForDefaultPhoneUpi": true
    }
  ],
  "page": 0,
  "pageSize": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

The response uses the current stored balance and branch summary. The
`isPrimaryForDefaultPhoneUpi` flag reflects the current active default-phone
mapping and grants no additional business privileges.

---

# 36. Get Account Details

```http
GET /api/v1/accounts/{accountId}
```

Purpose:

Return the current details of one customer-owned account.

Authentication:

Required.

Authorization:

`CUSTOMER` only, and the account must belong to the authenticated customer.
The endpoint uses the same activation and cache policy as the account list.
`accountId` must be a UUID. Query parameters and malformed UUIDs return
`400 VALIDATION_FAILED`.

Success:

```http
200 OK
```

The response includes, as applicable:

- Account ID
- Account number
- Account type
- Account status
- Current branch
- Current operational balance
- Default phone-UPI primary indicator
- Creation and last update timestamps as `createdAt` and `updatedAt`
- `suspendedUntil` when the account is suspended
- `closureCoolingEndsAt` when the account is in closure cooling
- `closedAt` when the account is closed

The response omits lifecycle timestamps that are absent and retains read
access for the owner's suspended, cooling and closed accounts.

Not found or not visible:

```http
404 Not Found
```

`404 ACCOUNT_NOT_FOUND` is identical for an unknown UUID and an account
owned by a different customer.

---

# 37. Create Account

```http
POST /api/v1/accounts
```

Purpose:

Create a new customer account and perform the configured initial funding operation.

Authentication:

Required.

Authorization:

`CUSTOMER` only. The server resolves the currently eligible customer from the
bearer. The route uses the direct local or test account HTTP activation in §34
and requires same-origin browser requests. Successful responses use
`Cache-Control: no-store`.

Idempotency:

Required. A matching retained key returns the original opening result, including the
original balance and branch snapshot. If a valid attempt reaches posting and is
finalized for insufficient funds, a matching retained key returns the same failure.
A fresh attempt uses a new key. Configure an explicit positive duration through
`CUSTOMER_ACCOUNT_OPENING_RETENTION` (`apexbank.account.opening-retention`).
There is no default duration. The fingerprint covers the requested account
type and normalized branch UUID. Replay requires current customer eligibility.

Request:

```json
{
  "accountType": "SAVINGS",
  "branchId": "..."
}
```

Validation:

- Send exactly one `Idempotency-Key` header and a JSON body of up to 4,096 bytes.
  The body accepts only the two fields shown above. Query parameters, repeated
  fields, null fields and customer-supplied balances are rejected.
- `accountType` must be returned by the backend as an available type.
- `branchId` must identify an active eligible branch.
- The customer must not already have an account of the requested type unless the previous account has reached final `CLOSED` state.
- The customer must satisfy any additional account-eligibility rules enforced by the backend.

Business transaction:

Account creation and initial funding must be one logical financial/database operation.

The backend:

1. Validates the account type and branch.
2. Checks the one-account-per-type rule under concurrency protection.
3. Generates the immutable account number.
4. Creates the account.
5. Applies the current account-type-specific initial funding configuration.
6. Records the financial transaction.
7. Creates the required accounting ledger entries.
8. Updates the required branch/central financial positions.
9. Activates the reserved default phone UPI on the customer's first-ever successful opening.
   Later openings preserve the existing destination or reserved state.
10. Commits the opening response, audit and idempotency result atomically.

Insufficient Central Ledger funds records a permanent failed funding event
without an account or any position change. Other rejected requests and
unexpected transactional failures leave no new account or successful financial
effects.

Success:

```http
201 Created
```

Example response:

```json
{
  "accountId": "...",
  "accountNumber": "123456789012",
  "accountType": "SAVINGS",
  "status": "ACTIVE",
  "branch": {
    "branchId": "...",
    "branchCode": "BR001",
    "name": "Indore Main Branch"
  },
  "balance": 10000.00,
  "isPrimaryForDefaultPhoneUpi": true
}
```

Possible errors:

- `ACCOUNT_TYPE_UNAVAILABLE`
- `ACCOUNT_TYPE_ALREADY_EXISTS`
- `BRANCH_NOT_AVAILABLE`
- `ACCOUNT_CREATION_NOT_ALLOWED`
- `INSUFFICIENT_CENTRAL_LEDGER_FUNDS`
- `FINANCIAL_OPERATION_FAILED`
- `IDEMPOTENCY_CONFLICT`
- `CONCURRENT_ACCOUNT_CREATION`

Validation and invalid idempotency headers return `400`. Account eligibility
conflicts, insufficient funds, and conflicting retained fingerprints return
`409`. Missing retention or unavailable storage returns `503`. An identical
successful replay returns `201` with the original opening balance, branch name
and primary-UPI flag, even if policy, branch details or UPI mapping have changed.

---

# 38. Suspend Account

Customer suspension and reactivation and the Manager account-state APIs in §112
are available through local/test HTTP activation, along with closure requests
and Manager review. Branch-transfer request, review and scheduled execution are implemented separately in §41.

```http
POST /api/v1/accounts/{accountId}/suspend
```

Purpose:

Immediately suspend an eligible account for a customer-selected duration.

Authentication:

Required.

Authorization:

`CUSTOMER` only for the customer self-service endpoint. Manager suspension is a separate Manager API.

Strong authentication:

Required. Use the lifecycle verification flow below with the configured customer OTP policy.

Idempotency:

Required. Results are retained for 24 hours per actor and operation. A matching retained replay
returns the account's current lifecycle state and does not consume another challenge.

Request:

```json
{
  "durationHours": 72,
  "verificationChallengeId": "..."
}
```

The API may support a predefined-duration identifier instead of `durationHours`; the backend remains responsible for calculating the exact end time.

Validation:

- Account belongs to the customer.
- Account is currently eligible for suspension.
- Account is not already in a state where suspension is invalid.
- Suspension duration is positive.
- Suspension cannot exceed the fixed 90-day maximum.
- Required strong authentication succeeds.
- No incompatible scheduled-payment or automatic credit-card-payment relationship remains unresolved.

Business result:

- Account becomes `SUSPENDED` immediately.
- Exact suspension end time is stored.
- Account remains readable.
- Financial activity and account-specific UPI sending/receiving are blocked while suspended.
- Local expiry and the production `ACCOUNT_EXPIRY` event use the stored deadline. Schedule installation remains external.

Success:

```http
200 OK
```

Example:

```json
{
  "accountId": "...",
  "status": "SUSPENDED",
  "suspendedUntil": "2026-10-09T18:00:00Z"
}
```

Possible errors:

- `ACCOUNT_NOT_ELIGIBLE_FOR_SUSPENSION`
- `SUSPENSION_DURATION_INVALID`
- `ACCOUNT_SUSPENSION_NOT_ALLOWED` for an unexpired pending schedule that uses the account as source or recipient and is due before suspension ends, or for a linked card automatic-payment source or active loan EMI mandate
- `STRONG_AUTHENTICATION_REQUIRED`

A scheduled reactivation must be harmless if the customer manually reactivates the account earlier.

### Lifecycle verification

Send an authenticated `POST /api/v1/accounts/{accountId}/lifecycle-verification`
with the same `Idempotency-Key` you will use on the protected operation. For
suspension use `{"operation":"SUSPEND","durationHours":72}`. For reactivation
use `{"operation":"REACTIVATE"}`. The service emails the code to the
current eligible customer and returns `status`, `challengeId`, and `expiresAt`.
Repeating the same initiation may reuse the challenge or rotate the code
according to the existing OTP resend policy.

Send the emailed code as a string in the `code` field to the authenticated
`POST /api/v1/accounts/{accountId}/lifecycle-verification/{challengeId}/verify`.
A successful response has `status: VERIFIED`. Then submit the account change
with that `verificationChallengeId` and the original key. Verification expires
under the existing customer OTP policy. The challenge binds the owner,
account, action, suspension duration when present, idempotency key, current
lifecycle state and authentication revision. It is consumed only when the
account change and its audit record commit.

The local profile polls for due lifecycle work in bounded batches. Stored
PostgreSQL deadlines also govern reconciliation for writable operations.
Customer suspension checks pending incoming and outgoing schedules that
would execute before suspension ends. Manager suspension removes affected
outgoing schedules and leaves incoming instructions with their senders.
Suspension and closure also check whether the locked
account is a credit card's configured automatic-payment source or the
EMI source of an active loan. Closure checks run at request and approval.
See §90 and §100. Production delivery is a separate deployment concern.

---

# 39. Reactivate Account

```http
POST /api/v1/accounts/{accountId}/reactivate
```

Purpose:

Reactivate an account that is temporarily suspended or in closure cooling where the requirements permit reactivation.

Authentication:

Required.

Authorization:

`CUSTOMER` only for customer self-service. Manager reactivation is a separate Manager operation.

Strong authentication:

Required. Use the lifecycle verification flow in §38 with operation `REACTIVATE`.

Idempotency:

Required.

Request:

```json
{
  "verificationChallengeId": "..."
}
```

Business rules:

- Suspended account: reactivation is allowed before the suspension end time.
- Closure cooling account: reactivation is allowed before cooling ends using the required strong-authentication flow.
- Closed account: reactivation is never allowed.
- If the account is already `ACTIVE`, the API should treat the request as an idempotent/no-op result where appropriate rather than creating another state transition.
- If an old scheduled task remains, it must become harmless.

Success:

```http
200 OK
```

Example:

```json
{
  "accountId": "...",
  "status": "ACTIVE"
}
```

Possible errors:

- `ACCOUNT_NOT_REACTIVATABLE`
- `ACCOUNT_CLOSED`
- `REACTIVATION_WINDOW_EXPIRED`
- `STRONG_AUTHENTICATION_REQUIRED`

The backend uses the stored lifecycle end time as authoritative state. If a scheduled invocation was delayed, an overdue lifecycle may be reconciled before the operation proceeds.

---

# 40. Account Closure Request APIs

Account closure is a Manager-approved workflow, so creation of the request does not itself close or freeze the account.
These routes use local/test account HTTP activation. The bank configuration must
provide a positive closure request validity in hours before requests can be
created. The default cooling period is 90 days and is applied at approval.
Stored request and cooling deadlines remain fixed when the policy changes.

## 40.1 Create Closure Request

```http
POST /api/v1/account-closure-requests
```

Request:

```json
{
  "accountId": "...",
  "reason": "No longer needed"
}
```

Authentication:

Required.

Authorization:

`CUSTOMER` only, with ownership validation on `accountId`.

Idempotency:

Required.

Validation/business rules:

- Account must belong to the customer.
- Account must be in an eligible state for closure request creation.
- Required pre-checks include zero balance and other applicable loan, credit-card and financial obligations.
- Only one active closure request is allowed for the account.
- A new request requires the previous request to be resolved or deleted.
- The request receives `validTill` according to the active Admin-configured request validity policy.
- Creating the request does not stop normal account operation.
- Incoming money remains allowed while the request is waiting for Manager action.

Success:

```http
201 Created
```

Example:

```json
{
  "requestId": "...",
  "accountId": "...",
  "status": "PENDING",
  "createdAt": "...",
  "validTill": "..."
}
```

Possible errors:

- `ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE`
- `ACTIVE_CLOSURE_REQUEST_EXISTS`
- `REQUEST_STATE_CONFLICT` if the closure request disappears before its retained result is read
- `REQUEST_VALIDATION_FAILED`
- `IDEMPOTENCY_CONFLICT`

## 40.2 List Customer Closure Requests

```http
GET /api/v1/account-closure-requests
```

Query parameters:

```text
accountId={accountId}
status=PENDING
page=0
pageSize=20
```

Success:

```http
200 OK
```

The endpoint returns requests visible to the authenticated customer only.
The response includes `items`, `page`, `pageSize`, `totalElements` and `totalPages`.
The supported states are `PENDING`, `APPROVED` and `REJECTED`. Resolved requests
remain visible until the original `validTill`. Expired requests are hidden
and removed by bounded cleanup. Decision history remains in the audit log.


## 40.3 Get Closure Request

```http
GET /api/v1/account-closure-requests/{requestId}
```

Authentication:

Required.

Authorization:

`CUSTOMER` only for requests owned by the customer.

Success:

```http
200 OK
```

The response should include the current request state, `validTill`, creation time, approval/rejection information where applicable, and the account reference.

## 40.4 Delete / Cancel Closure Request

```http
DELETE /api/v1/account-closure-requests/{requestId}
```

Purpose:

Delete an active customer closure request while cancellation is still allowed.

Authentication:

Required.

Authorization:

`CUSTOMER` only, and only the request owner may cancel it.

Success:

```http
204 No Content
```

The request is removed rather than changing the account itself.

The endpoint must reject deletion if the request has already entered a non-cancellable later stage.

Possible errors:

- `CLOSURE_REQUEST_NOT_FOUND`
- `CLOSURE_REQUEST_NOT_CANCELLABLE`
- `REQUEST_STATE_CONFLICT`

An automatically expired request is removed by the cleanup process and does not need a persisted `EXPIRED` state.

---

# 41. Account Branch-Transfer Request APIs

Branch transfer is also a workflow resource. The customer requests the transfer, the current branch Manager reviews it, then the destination branch Manager reviews it, and only after both approvals does the scheduled migration proceed.

## 41.1 Create Branch-Transfer Request

```http
POST /api/v1/branch-transfer-requests
```

Request:

```json
{
  "accountId": "...",
  "destinationBranchId": "...",
  "reason": "Moving to another branch"
}
```

Authentication:

Required.

Authorization:

`CUSTOMER` only, with ownership validation on `accountId`.

Idempotency:

Required.

Validation:

- Account belongs to the customer.
- Destination branch exists and is active.
- Destination branch is different from the current branch.
- Account is eligible for branch transfer.
- Only one active branch-transfer request exists for the account.
- The request receives `validTill` from the active Admin-configured branch-transfer validity policy.

Success:

```http
201 Created
```

Example:

```json
{
  "requestId": "...",
  "accountId": "...",
  "currentBranch": {
    "branchId": "...",
    "branchCode": "BR001"
  },
  "destinationBranch": {
    "branchId": "...",
    "branchCode": "BR002"
  },
  "status": "PENDING_CURRENT_BRANCH_APPROVAL",
  "validTill": "..."
}
```

Submitting a request leaves the account available for normal use. A pending
closure and an open transfer are mutually exclusive. If both branches have
the same Manager, submission returns `409 BRANCH_TRANSFER_SHARED_MANAGER`.
The same idempotency key and normalized payload replay the original customer
receipt for 24 hours. A different payload conflicts.

The Admin setting `branchTransferValidityPolicy` uses a `validityDays` value
from 1 to 90 and defaults to 14. Read or patch it at
`/api/v1/admin/configuration/settings/branchTransferValidityPolicy`. A patch
requires `Idempotency-Key`, `expectedVersion`, a reason and a
`value` object such as `{"validityDays":14}`. Changes apply to new requests.

The account number does not change.

## 41.2 List Branch-Transfer Requests

```http
GET /api/v1/branch-transfer-requests
```

Query parameters:

```text
accountId={accountId}
status={status}
page=0
pageSize=20
sort=createdAt,desc
```

Success:

```http
200 OK
```

The customer list is owner-scoped. It accepts page numbers 0–10000,
page sizes 1–100, and `createdAt,asc` or `createdAt,desc`. The response
contains `items`, `page`, `pageSize`, `totalElements` and `totalPages`.

## 41.3 Get Branch-Transfer Request

```http
GET /api/v1/branch-transfer-requests/{requestId}
```

Success:

```http
200 OK
```

The response includes the current workflow status, source/destination branches, approval progress, creation time, `validTill`, scheduled execution information when applicable, and the final result when resolved. The response shows a rejection reason
when applicable. The request's `currentBranch` value identifies its original
source. Read the account itself for its current routing. Approval notes and
reviewer identities are kept in the review record.

## 41.4 Delete / Cancel Branch-Transfer Request

```http
DELETE /api/v1/branch-transfer-requests/{requestId}
```

Purpose:

Cancel the customer request while it awaits either approval and has not
expired. The response is safe to retry for an already cancelled request.
The owner can still see its cancelled result.

Success:

```http
204 No Content
```

Cancellation is not allowed after both required Manager approvals are complete and the transfer has entered the scheduled/non-editable stage.

Possible errors:

- `BRANCH_TRANSFER_NOT_FOUND`
- `BRANCH_TRANSFER_NOT_CANCELLABLE`
- `BRANCH_TRANSFER_STATE_CONFLICT`

If the request reaches `validTill` before the required approvals complete, cleanup removes it. The cleanup operation must not migrate the account.

---

# 42. Customer and Account Authorization Matrix

| Endpoint group | Customer | Manager | Admin |
|---|---:|---:|---:|
| `GET /customers/me` | Yes | No | No |
| `PATCH /customers/me` | Yes | No | No |
| Customer profile-change requests | Own customer | Review through Manager API | No direct edit |
| Customer mobile-number change | Own customer | No | No |
| Customer preferences | Own customer | No | No |
| Account list/details | Own accounts | Branch-scoped Manager API instead | No direct customer operation |
| Account creation | Yes | No | No |
| Customer suspension/reactivation | Own account | Separate Manager operation within branch | No direct customer operation |
| Closure request creation/cancellation | Own account | Review through Manager API | No direct approval by default |
| Branch-transfer request creation/cancellation | Own account | Review through Manager API | No direct approval by default |

Admin bank-wide access does not imply direct customer-service authority. That boundary follows the requirements and should remain visible in the API design.

---

# 43. Customer and Account Error Code Baseline

The following stable machine-readable codes are reserved for these contracts where applicable:

| Code | Meaning |
|---|---|
| `ACCOUNT_TYPE_UNAVAILABLE` | Requested account type cannot currently be created |
| `ACCOUNT_TYPE_ALREADY_EXISTS` | Customer already has an account of the requested type |
| `ACCOUNT_NOT_FOUND` | Account does not exist or is not visible to the caller |
| `ACCOUNT_NOT_ELIGIBLE_FOR_SUSPENSION` | Current account state or rules block suspension |
| `SUSPENSION_DURATION_INVALID` | Requested suspension duration is outside allowed bounds |
| `ACCOUNT_SUSPENSION_NOT_ALLOWED` | The account has a conflicting scheduled payment, card automatic-payment link or active loan EMI mandate |
| `ACCOUNT_NOT_REACTIVATABLE` | Current account state does not allow reactivation |
| `ACCOUNT_CLOSED` | Final closed state cannot be reactivated |
| `ACTIVE_CLOSURE_REQUEST_EXISTS` | An active closure request already exists |
| `CLOSURE_REQUEST_NOT_CANCELLABLE` | Closure request has reached a non-cancellable stage |
| `ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE` | Account fails closure pre-checks |
| `ACTIVE_BRANCH_TRANSFER_EXISTS` | An active branch-transfer request already exists |
| `BRANCH_TRANSFER_NOT_CANCELLABLE` | Branch-transfer request has reached a non-cancellable stage |
| `BRANCH_NOT_AVAILABLE` | Branch is missing, inactive or otherwise unavailable |
| `MOBILE_NUMBER_ALREADY_IN_USE` | Simulated customer mobile number is already assigned |
| `INVALID_MOBILE_NUMBER` | Mobile number violates the fixed format |
| `SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED` | Required confirmation is missing before affected schedules are deleted |
| `FIELD_NOT_EDITABLE_DIRECTLY` | Field requires the appropriate approval workflow |
| `STRONG_AUTHENTICATION_REQUIRED` | Additional verification is required |
| `REQUEST_STATE_CONFLICT` | Requested workflow action conflicts with the current state |
| `CONCURRENT_ACCOUNT_UPDATE` | Concurrent update prevented the requested operation from being applied safely |
| `IDEMPOTENCY_CONFLICT` | Reused idempotency key does not match the original request |
| `INSUFFICIENT_CENTRAL_LEDGER_FUNDS` | Required central funding cannot be completed without making the central ledger negative |
| `FINANCIAL_OPERATION_FAILED` | Required financial operation could not be completed safely |

The list is a baseline, not a reason to create a unique error code for every possible sentence. Error codes should represent stable client-relevant conditions.

---

# 44. Customer and Account State Flows

## 44.1 Account lifecycle

```text
                 ┌───────────┐
                 │  ACTIVE   │
                 └─────┬─────┘
                       │
            customer / manager suspension
                       │
                       ▼
                 ┌───────────┐
                 │ SUSPENDED │
                 └─────┬─────┘
                       │
              reactivation / expiry
                       │
                       ▼
                 ┌───────────┐
                 │  ACTIVE   │
                 └───────────┘

ACTIVE
  │
  │ Manager approves closure request
  ▼
CLOSURE_COOLING
  │             │
  │ reactivation│ cooling ends
  ▼             ▼
ACTIVE        CLOSED
```

A closure request waiting for Manager action does not itself change the account lifecycle:

```text
ACTIVE account
      +
PENDING closure request
```

The same principle applies to branch transfer: the account remains in its current branch until the approved migration actually executes.

## 44.2 Closure request lifecycle

```text
PENDING
  ├── CUSTOMER DELETE/CANCEL ──→ removed
  ├── MANAGER REJECT ──────────→ terminal/reconciled
  └── MANAGER APPROVE ─────────→ CLOSURE_COOLING
```

Expired pending requests are removed by cleanup rather than requiring a stored `EXPIRED` state.

## 44.3 Branch-transfer request lifecycle

```text
PENDING_CURRENT_BRANCH_APPROVAL
            │
            ├── reject ──→ rejected
            │
            └── approve
                    ↓
PENDING_DESTINATION_BRANCH_APPROVAL
            │
            ├── reject ──→ rejected
            │
            └── approve
                    ↓
             SCHEDULED
                    │
                    ▼
             MIGRATING/PROCESSING
                    │
             ┌──────┴──────┐
             ▼             ▼
         COMPLETED       FAILED
```

The exact persisted request-state names may be adjusted to match the final implementation enum, but the business transitions above are the required behaviour.

---

# 45. Customer and Account Concurrency Rules

The following operations require database-backed concurrency protection:

### Account creation

Two simultaneous account-creation requests for the same customer and account type must result in at most one account.

The partial unique `(customer_id, account_type)` index for accounts whose status is not `CLOSED` remains the final database protection.

### Suspension/reactivation

A manual reactivation and scheduled automatic reactivation must never create two independent lifecycle transitions.

The stored suspension identity/end time is used so an old scheduled invocation cannot reactivate a newer suspension incorrectly.

### Closure request creation

Two simultaneous closure requests for the same account must result in at most one active request.

The database active-request uniqueness constraint remains the final guard.

### Branch-transfer request creation

Two simultaneous branch-transfer requests for the same account must result in at most one active request.

### Closure approval vs customer cancellation

If Manager approval and customer cancellation race, only one valid terminal transition may succeed. The losing request receives a clear state-conflict response.

### Branch-transfer approval vs cancellation

The same rule applies to the branch-transfer workflow. Once the request reaches the non-cancellable scheduled stage, customer cancellation must fail safely.

### Account operations during lifecycle boundaries

An operation reaching an account after its stored suspension or closure end time must not rely solely on the scheduler having already run. The backend may reconcile the overdue lifecycle before applying the new operation.

---

# 46. Customer and Account Side Effects

The following side effects must remain separate from the core customer API response where they are asynchronous:

- Email notifications
- Telegram notifications
- Notification delivery retries
- Scheduled lifecycle execution
- Scheduled branch migration execution

The API response confirms the business operation or workflow-resource creation, not successful external message delivery.

For account creation specifically, the financial operation itself is synchronous from the database perspective: the API must not report account creation as successful until the account and its required initial funding/financial records have committed successfully.

---

# 47. Transactions and UPI APIs

Existing branch and account representations include `ifsc` on the
branch. This is a simulated identifier in the format `APEX0` followed by
six decimal digits. The account number and the IFSC of its current branch
identify the destination within Apex Bank.

This section defines the V1 API contract for customer money movement, transaction history and UPI management.

The design follows the financial rules already defined in the project:

- Transfers are simulated inside the bank.
- PostgreSQL is the financial source of truth.
- Finalized `FinancialTransaction` records are permanent and immutable.
- Customer-facing account effects use `DEBIT` and `CREDIT` to describe what happened to that account.
- Accounting debit/credit remains inside the ledger model and is not exposed as the same concept.
- Critical financial requests require idempotency protection.
- Backend validation is authoritative.
- A successful financial operation is not rolled back because notification delivery fails.

The API deliberately does not expose the underlying ledger tables or database transactions directly.

---

# 48. Transfer API Model

The V1 transfer API supports four customer-facing transfer types:

```text
ACCOUNT_IFSC
UPI
PHONE
OWN_ACCOUNT
```

They all follow the same broad business sequence:

```text
Enter transfer details
        ↓
Verify recipient / destination
        ↓
Review
        ↓
Authenticate where required
        ↓
Submit with Idempotency-Key
        ↓
Backend validation
        ↓
Concurrency protection
        ↓
Financial transaction
        ↓
Ledger entries
        ↓
Branch movement where required
        ↓
Commit
```

Frontend validation is only a convenience. The backend repeats all important validation before money movement.

A transfer between the same source and destination account is rejected.

Customer-facing transfer APIs never allow the caller to choose the final transaction status. Status is determined by backend processing.

---

# 49. Recipient Verification

Recipient verification is performed before final transfer submission.

It is a read/verification operation, not a financial operation.

The verification response may be used by the frontend to display the recipient details during the review screen.

The final transfer submission must still revalidate the destination. A previous successful verification must not be treated as permanent authorization or as a guarantee that the destination cannot change.

## 49.1 Verify Account + IFSC Recipient

```http
POST /api/v1/transfers/verify-recipient
```

Request:

```json
{
  "transferMethod": "ACCOUNT_IFSC",
  "accountNumber": "000000000001",
  "ifsc": "APEX0000001"
}
```

The backend verifies that the destination account and supplied IFSC identify a valid recipient inside the simulated bank.

The response contains only the recipient details required for confirmation.

```json
{
  "transferMethod": "ACCOUNT_IFSC",
  "verified": true,
  "recipient": {
    "accountNumber": "000000000001",
    "ifsc": "APEX0000001",
    "accountHolderName": "Example Customer"
  }
}
```

No money is moved by this endpoint.

Typical failures include:

- `400` malformed account/IFSC input
- `404` destination does not exist or is not available

## 49.2 Verify UPI Recipient

```http
POST /api/v1/transfers/verify-recipient
```

Request:

```json
{
  "transferMethod": "UPI",
  "upiAddress": "alex@bank-domain"
}
```

The backend normalizes ASCII address letters to lowercase and verifies that
the address currently maps to an eligible account. The response identifies
the normalized address and account holder. An unavailable mapping or account
returns `404 DESTINATION_UPI_NOT_FOUND`.

A reused or changed UPI string must resolve to the current owner only. Historical payment records are not redirected by a later reuse of a deleted UPI address.

Example response:

```json
{
  "transferMethod": "UPI",
  "verified": true,
  "recipient": {
    "upiAddress": "alex@bank-domain",
    "accountHolderName": "Example Customer"
  }
}
```

The API does not expose the recipient's balance.

## 49.3 Verify Phone Recipient

Phone-number payment uses the customer's default phone UPI mechanism. It is not a separate financial rail.

```http
POST /api/v1/transfers/verify-recipient
```

Request:

```json
{
  "transferMethod": "PHONE",
  "phoneNumber": "9876543210"
}
```

Send the canonical 10-digit mobile number. The backend generates the
default phone UPI address with the configured suffix and resolves its eligible
account. A reserved, suspended, cooling, or absent destination returns
`404 DESTINATION_PHONE_NOT_FOUND`.

The generated UPI address is an implementation detail of the flow and does not need to be shown as the user's payment input.

The PHONE result includes `recipient.profilePhoto` from §33.9.5. Verification
does not download photo bytes. A missing photo or grant leaves the
verification response successful with `{"available":false}` in that field.

Example response:

```json
{
  "transferMethod": "PHONE",
  "verified": true,
  "recipient": {
    "phoneNumber": "9876543210",
    "accountHolderName": "Example Customer",
    "profilePhoto": {
      "available": false
    }
  }
}
```

Phone-number verification must not be used for login, OTP delivery or security authentication.

---

# 50. Account + IFSC Transfer

The new customer frontend uses the [quotation flow](#165-customer-payment-quotations).

```http
POST /api/v1/transfers/account-ifsc
```

Authentication:

- Authenticated CUSTOMER

Required header:

```http
Idempotency-Key: <unique-key>
```

Request:

```json
{
  "sourceAccountId": "acc-123",
  "destinationAccountNumber": "000000000001",
  "destinationIfsc": "APEX0000001",
  "amount": 5000.00,
  "remark": "Monthly payment",
  "verificationChallengeId": "..."
}
```

`verificationChallengeId` is optional and is supplied only after the backend has required and verified the purpose-bound challenge.

For a saved recipient, supply `beneficiaryId` in place of both destination
account fields. It must be owned by the sender and past its cooling deadline.
The destination is revalidated under the same locks as a direct transfer.
The client does not provide:

- transaction status,
- resulting balances,
- ledger entries,
- fees calculated by the backend,
- branch movements.

The backend determines all of these.

Validation includes, as applicable:

- Source account belongs to the authenticated customer.
- Source account is eligible for transfer.
- Destination account exists and matches the supplied IFSC.
- Source and destination are not the same account.
- Amount is positive and within configured limits.
- Daily and per-transaction limits are available to the customer.
- Required authentication has been completed.
- Required balance is available.
- Required financial/operational state is valid.

Immediate intra-bank transfers are processed synchronously inside the PostgreSQL transaction. If processing completes successfully, the API returns the created financial result.

Example successful result:

```json
{
  "transactionReference": "TXN-...",
  "status": "SUCCESS",
  "transferMethod": "ACCOUNT_IFSC",
  "amount": 5000.00,
  "sourceAccountId": "acc-123",
  "destinationAccountNumber": "000000000001",
  "destinationIfsc": "APEX0000001",
  "fees": 0.00,
  "remark": "Monthly payment",
  "transactionAt": "2026-10-06T18:30:00Z"
}
```

A new finalized transaction resource may return:

```text
201 Created
```

An amount above the configured threshold returns `202 Accepted` with
`status: SECOND_FACTOR_REQUIRED`, `challengeId` and `expiresAt`. With the
same customer bearer, submit the emailed OTP as `code` to
`POST /api/v1/transfers/challenges/{challengeId}/verify`. Resubmit the same
transfer and idempotency key with that verified challenge. The proof binds
the source, resolved destination, amount, current fee, method, normalized
remark and key. Changes require a fresh proof and a fresh key.

Finalized insufficient-funds attempts return `409` with `status: FAILED`,
a reference and `failureReason: INSUFFICIENT_FUNDS`. The same retained
key and the same transfer inputs replay the finalized result for 24 hours.
Validation or authentication errors before finalization return an API error
without a financial reference. The endpoints require local/test account
HTTP activation. Transfer OTP verification also requires enabled OTP.

---

# 51. UPI Transfer

```http
POST /api/v1/transfers/upi
```

Authentication:

- Authenticated CUSTOMER

Required header:

```http
Idempotency-Key: <unique-key>
```

Request:

```json
{
  "sourceAccountId": "acc-123",
  "destinationUpiAddress": "alex@bank-domain",
  "amount": 2500.00,
  "remark": "Dinner",
  "upiPin": "••••••",
  "verificationChallengeId": "..."
}
```

Payment authentication follows the UPI rules.

The transfer requires the customer's current six-digit `upiPin` string on
each submission. UPI and phone writes use the local/test Account and OTP
activation from §64.

An amount above the current OTP threshold returns `202 Accepted` with
`status = "SECOND_FACTOR_REQUIRED"`, `challengeId` and `expiresAt` after
successful PIN verification. Verify the email code with
`POST /api/v1/transfers/challenges/{challengeId}/verify`. Resubmit the same
payment and idempotency key with the current PIN and verified
`verificationChallengeId`.

The proof binds the recipient identity and mapped account, the credential
revision, the destination input, the source, amount, applicable fee, remark,
and idempotency key. A stale proof cannot settle a payment. Use a fresh
idempotency key and confirm the recipient again after an address reuse,
remap or PIN change.

The frontend must not decide independently whether OTP is needed.

The backend verifies:

- Source-account ownership
- Account state
- Destination UPI ownership and current mapping
- Amount and limits
- Available balance
- UPI PIN validity
- OTP requirement and verification where applicable
- Duplicate/idempotent submission
- Concurrent balance changes

The finalized response uses the common transfer result and the recipient’s
account holder name. A replay with the same key and payment fields requires
the current PIN and returns the original result. It does not resolve the
recipient address or apply payment effects again.

The response must not expose the customer's UPI PIN or any secret used to verify it.

---

# 52. Phone-Number Payment

```http
POST /api/v1/transfers/phone
```

Authentication:

- Authenticated CUSTOMER

Required header:

```http
Idempotency-Key: <unique-key>
```

Request:

```json
{
  "sourceAccountId": "acc-123",
  "destinationPhoneNumber": "9876543210",
  "amount": 1500.00,
  "remark": "Dinner split",
  "upiPin": "••••••",
  "verificationChallengeId": "..."
}
```

Phone payments use the PIN, email OTP and completion steps in §51. Both
payment routes return `transferMethod: "UPI"` for finalized results.

The backend performs the following resolution:

```text
Phone number
      ↓
customer default phone UPI
      ↓
current eligible account mapping
      ↓
normal UPI transfer rules
```

The phone payment does not create a separate transaction type solely because the sender entered a phone number.

After resolution, the same financial movement and transaction model used by the normal UPI flow is used.

The backend validates the phone-number format even if the frontend already did so.

No phone number is used for authentication or OTP delivery.

---

# 53. Own-Account Transfer

```http
POST /api/v1/transfers/own-account
```

Authentication:

- Authenticated CUSTOMER

Required header:

```http
Idempotency-Key: <unique-key>
```

Request:

```json
{
  "sourceAccountId": "acc-123",
  "destinationAccountId": "acc-456",
  "amount": 10000.00,
  "remark": "Move savings",
  "verificationChallengeId": "..."
}
```

`verificationChallengeId` is optional and is supplied only when required by backend policy after the challenge has been verified.

Both accounts must belong to the authenticated customer and be eligible for the operation.

The source and destination account must be different.

The financial operation follows the same OTP and idempotency flow in §50
and the same balance, limit and ledger rules.

The backend does not expose this as two independent customer deposits/withdrawals. It is one financial transaction with the required account effects and accounting entries.

---

# 54. Transfer Response and Financial Result

Transfer APIs do not return raw database entities.

The response is a business-oriented financial result.

Common fields are:

| Field | Meaning |
|---|---|
| `transactionReference` | Stable transaction/reference identifier |
| `status` | `SUCCESS` or `FAILED` for the finalized financial result |
| `transferMethod` | Customer-facing transfer method |
| `amount` | Requested financial amount |
| `fees` | Applied fee amount, if any |
| `transactionAt` | Final transaction timestamp where available |
| `remark` | Customer remark where applicable |
| destination summary | Required recipient information |

The exact response DTO can differ by transfer type where a field is not meaningful.

The API never exposes another customer's balance.

A successful financial operation is final from the customer's normal UI perspective and cannot be cancelled through the ordinary customer API.

---

# 55. Transaction Details

```http
GET /api/v1/transactions/{transactionReference}
```

Authentication:

- CUSTOMER for the customer's own transaction
- Additional role-specific rules will be defined in Manager/Admin transaction APIs

The backend verifies that the caller is allowed to view the referenced transaction.

For customer access, the response reads the finalized `FinancialTransaction` record.

A response includes, where applicable:

```json
{
  "transactionReference": "TXN-...",
  "status": "SUCCESS",
  "amount": 5000.00,
  "transferMethod": "UPI",
  "transactionAt": "2026-10-06T18:30:00Z",
  "sourceAccount": {
    "accountId": "acc-123"
  },
  "destination": {
    "accountHolderName": "Example Customer"
  },
  "fees": 0.00,
  "remark": "Dinner"
}
```

The response includes only the caller’s balance effects. UPI history uses
permanent participant snapshots and displays the counterparty’s account
holder name without that account’s number, IFSC, or current address.
Internal ledger-account IDs and credential material are private.

`accountEffects` contains only `accountId`, `direction` and `amount` for
each owned leg. The previous and resulting balances are omitted in this
detail response and in both history lists. A failed transfer visible to its
sender has an empty effects array. `transferMethod` can be absent on events
without a persisted payment method. This route accepts no query parameters.

---

# 56. Customer Transaction History

## 56.1 Unified customer history

```http
GET /api/v1/transactions
```

The endpoint returns a combined customer-facing history from finalized `FinancialTransaction` records.

The unified view is not a second financial source of truth. Because callers can combine multiple optional filters across accounts, instruments, dates and transaction metadata, the backend executes these history searches through read-only Spring JDBC queries that map directly to response DTOs without hydrating JPA entity graphs.

The nine accepted query keys are:

| Key | Accepted values |
|---|---|
| `accountId` | An owned readable account UUID. Only the unified route accepts this query key. |
| `direction` | `INCOMING` or `OUTGOING` |
| `transferMethod` | `ACCOUNT_IFSC`, `OWN_ACCOUNT`, `UPI`, `DEBIT_CARD`, `CREDIT_CARD_MANUAL_PAYMENT`, `CREDIT_CARD_AUTOMATIC_PAYMENT`, `LOAN_EMI_DUE`, `LOAN_EMI_ADVANCE`, `LOAN_EMI_AUTOMATIC`, `LOAN_EARLY_CLOSURE` |
| `transactionType` | `ACCOUNT_INITIAL_FUNDING`, `ACCOUNT_TRANSFER`, `DEBIT_CARD_PURCHASE`, `CREDIT_CARD_PAYMENT`, `CREDIT_CARD_CREDIT_SETTLEMENT`, `LOAN_DISBURSEMENT`, `LOAN_PAYMENT` |
| `status` | `SUCCESS` or `FAILED` |
| `from`, `to` | Inclusive `YYYY-MM-DD` calendar dates in `Asia/Kolkata`, with `from <= to` |
| `page`, `pageSize` | Zero-based page (default 0) and size 1–100 (default 20) |

Examples:

```text
GET /api/v1/transactions?accountId=11111111-1111-4111-8111-111111111111&page=0&pageSize=20

GET /api/v1/transactions?direction=OUTGOING&page=0&pageSize=20

GET /api/v1/transactions?from=2026-09-01&to=2026-10-01&page=0&pageSize=50
```

The transaction type classifies the event and the transfer method filters
its stored rail. A method filter excludes rows with no stored method.
Posted debit-card purchases appear as `DEBIT_CARD_PURCHASE` with
`DEBIT_CARD`. Card repayments and loan payments can appear on the paying
deposit account. Use §84.11 or §87.9 to select a particular card and view its
purchases. The unified route has no `cardId` filter. History rails do not
extend the transfer initiation operations in §§50–53.

## 56.2 Account-scoped history

```http
GET /api/v1/accounts/{accountId}/transactions
```

The endpoint is a convenience for account-specific history.

The authenticated customer must own the account or otherwise have permission to view it.

The path account supplies the scope. The other eight filters have the
same meaning as in §56.1. Providing an additional `accountId` is invalid,
even when it matches the path. The unified route's `accountId` filter
has the same scoping behavior.

Current history uses the stored participant snapshots and returns account
effects only for the caller’s accounts. A unified own-account transfer appears
once with both owned effects. An account-scoped view shows the effect on
that account. An unsuccessful transfer is visible to the sender and has
no account effects. Date filters use inclusive calendar dates in
Asia/Kolkata. The ordering is transaction time descending, then ID descending.

## 56.3 Pagination response

The normal response follows the common pagination contract already defined in this document:

```json
{
  "items": [],
  "page": 0,
  "pageSize": 20,
  "totalElements": 125,
  "totalPages": 7
}
```

The backend determines the safe maximum `pageSize`.

Both lists use the same predicates for the filtered total and items.
Successful responses on all three routes use `Cache-Control: no-store`. Invalid, repeated or
unknown filters return `400 VALIDATION_FAILED`. Unauthenticated requests
return `401` and other authenticated roles receive `403`. An unavailable
account scope returns `404 ACCOUNT_NOT_FOUND`, and an absent or foreign
reference returns `404 TRANSACTION_NOT_FOUND`.

---

# 57. Transaction History Semantics

The transaction history endpoint must preserve the distinction between customer-facing and accounting concepts.

`INCOMING` and `OUTGOING` are history filters relative to the selected
account or the customer's visible accounts. A unified own-account transfer
can match either direction and appears once in each applicable result.
Account effects use `CREDIT` and `DEBIT` for the specific legs.

For customer account effects:

```text
DEBIT  = money left the account
CREDIT = money entered the account
```

For example, in a transfer:

```text
Sender account     DEBIT
Receiver account   CREDIT
```

The accounting ledger may contain its own DEBIT/CREDIT entries, but these are not the same field and should not be mixed into the customer-facing DTO.

Customer history does not need to expose whether a transaction originally came from:

- a money request,
- a scheduled payment,
- or a statement-generation request.

Those are workflow origins, not required customer-facing transaction classifications.

Failed finalized financial transactions remain visible according to the customer's access rules because financial history is permanent.

---

# 58. UPI Management APIs

UPI identifiers are customer-managed resources, except for the automatically maintained default phone UPI.

The API distinguishes:

```text
DEFAULT_PHONE
CUSTOM
```

The default phone UPI is controlled by the customer's phone-number lifecycle and account mapping rules.

Custom UPI IDs are created and deleted by the customer. Sections 59–62 use
the local/test customer Account HTTP activation and eligible customer bearer
sessions. Responses use `Cache-Control: no-store`.

---

# 59. List Customer UPI IDs

```http
GET /api/v1/upis
```

Authentication:

- CUSTOMER

Returns the customer's UPI identities and their current status/mapping information.

The response should distinguish the default phone UPI from custom UPI IDs.

Example:

```json
{
  "items": [
    {
      "upiId": "b42c5d63-1194-46fa-954f-4b0b3e0b9827",
      "upiAddress": "9876543210@bank-domain",
      "type": "DEFAULT_PHONE",
      "accountId": "4cfa245c-4cbf-4657-9ae0-55fc9ea7bd2a",
      "status": "ACTIVE",
      "isPrimary": false
    },
    {
      "upiId": "0b88cbf1-0f37-4846-9f8c-1a40833e2713",
      "upiAddress": "arvind@bank-domain",
      "type": "CUSTOM",
      "accountId": "4cfa245c-4cbf-4657-9ae0-55fc9ea7bd2a",
      "status": "ACTIVE",
      "isPrimary": true
    }
  ]
}
```

The default phone UPI may remain reserved with `accountId: null`. The
`ACTIVE` status describes a stored mapping. Payment eligibility also
requires an active destination account. Use the stable `upiId` UUID for
management routes and the textual `upiAddress` for addressing.

---

# 60. Create Custom UPI ID

```http
POST /api/v1/accounts/{accountId}/upis
```

Authentication:

- CUSTOMER who owns the account

Required header:

```http
Idempotency-Key: <unique-key>
```

Request:

```json
{
  "prefix": "arvind"
}
```

The backend adds the fixed bank domain/suffix.

The customer does not provide the suffix.

Validation includes:

- Account belongs to the caller.
- Account is eligible for UPI creation.
- Prefix has 3–30 ASCII characters, starts with a letter or digit, and can contain letters, digits, periods, underscores or hyphens. The backend stores it in lowercase.
- Prefix is not an entirely numeric 8–12 digit value reserved for phone-addressing semantics.
- Resulting UPI address is unique.
- The configured custom UPI limit for the account is not exceeded.

Creation returns `400 INVALID_UPI_PREFIX` for an invalid prefix,
`409 CUSTOM_UPI_LIMIT_REACHED` when the limit is reached, or
`409 UPI_ADDRESS_UNAVAILABLE` if the address is unavailable.

The API returns the newly created UPI resource.

```text
201 Created
```

The default phone UPI is excluded from the custom UPI count.
A retained creation replay uses the original resource UUID. If that identity
has been deleted, it returns `410 UPI_REMOVED`. The address can be reused
through a new request with a fresh key.

---

# 61. Delete Custom UPI ID

```http
DELETE /api/v1/upis/{upiId}
```

Authentication:

- CUSTOMER who owns the UPI/account

Custom UPI records are physically deleted in V1.

The eligible owner can remove a saved custom UPI even when its account is
suspended or cooling. Requests to delete the owner’s default phone identity
return `409 DEFAULT_UPI_MANAGED_BY_BANK`. Foreign and absent UUIDs both return
`404 UPI_NOT_FOUND`.

When the UPI has retained outgoing schedules, the initial deletion returns
`409 SCHEDULED_PAYMENT_DELETION_CONFIRMATION_REQUIRED`. The response
contains `details.affectedScheduledPaymentCount` for the owner's schedules.
After explicit customer confirmation, retry with
`DELETE /api/v1/upis/{upiId}?confirmScheduledPaymentDeletion=true` and an
empty body. The server rechecks and removes the affected outgoing schedules
within the UPI deletion transaction. Incoming schedules from other senders
remain available to their owners and may fail later at execution. The separate
mobile-change confirmation uses `SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED` (§33).

The deletion does not modify any permanent financial transaction that already used the UPI.

If deletion succeeds:

```text
204 No Content
```

The deleted UPI string may later be reused because V1 physically removes deleted custom UPI records.

Old scheduled payments must not be redirected to a later owner of the same textual UPI address.

---

# 62. Set Custom Primary UPI

```http
POST /api/v1/upis/{upiId}/set-primary
```

Authentication:

- CUSTOMER who owns the UPI

The selected UPI must be a custom UPI owned by the customer's eligible account.

Only one custom UPI may be primary for an account.

This setting is separate from the customer's default phone UPI account mapping. The word `primary` in these two concepts must not be treated as the same database relationship.

Successful response:

```text
200 OK
```

The resulting resource representation identifies the selected UPI as primary.

---

# 63. Change Default Phone UPI Account Mapping

This route uses local/test account HTTP activation and requires an eligible
authenticated customer.

```http
PATCH /api/v1/customers/me/default-upi
```

Request:

```json
{
  "accountId": "4cfa245c-4cbf-4657-9ae0-55fc9ea7bd2a"
}
```

The destination must be an active account owned by the customer. A foreign
or missing account returns `404 ACCOUNT_NOT_FOUND`. An ineligible account
returns `409 ACCOUNT_NOT_ACTIVE`.

The `200 OK` response contains the selected `accountId` and the
`upiAddress` of the existing default phone UPI. A repeat selection of
the same eligible account returns the same mapping. The account list and
details use the mapping to determine `isPrimaryForDefaultPhoneUpi`.

During suspension or closure cooling the mapping can remain attached, but
its destination cannot receive payments. Reactivation restores eligibility
if the customer has kept that destination. The customer may choose another
eligible destination at any time. Final closure reserves the existing UPI
with no destination if it still points to the closing account. A customer
can assign a reserved UPI to an eligible account using this route.

---

# 64. UPI PIN APIs

Use an eligible customer bearer session with Account and OTP
activation. Submit PINs as six-character strings of ASCII digits, including
any leading zero. These routes return `Cache-Control: no-store`.

## UPI PIN configuration status

`GET /api/v1/upis/pin/status` requires an eligible CUSTOMER bearer under the account,
JWT and OTP gates. No bank account, UPI address, PIN, OTP, request body or idempotency
key is needed. HTTP 200 returns `Content-Type: application/json` and
`Cache-Control: no-store, private`. The entire body is either `{"configured":false}`
(show Setup only) or `{"configured":true}` (show Change and Reset only).
Only persisted credentials count. Pending or failed setup leaves false. Change, reset
and temporary lockout keep true. Errors never imply false. Existing 401/403 and
dependency errors apply. With session enforcement enabled, status requires the
current session-bound access token. Renew any older unbound token. Rotation,
revocation or a changed authentication revision invalidates the old status read. GET `/api/v1/upis` remains unchanged.

## 64.1 Setup UPI PIN

```http
POST /api/v1/upis/pin/setup
```

Send `newPin`. An existing credential returns `409 UPI_PIN_ALREADY_SET`.

## 64.2 Change UPI PIN

```http
POST /api/v1/upis/pin/change
```

Send `currentPin` and `newPin`. The current PIN is required on both requests.

## 64.3 Reset UPI PIN

```http
POST /api/v1/upis/pin/reset
```

Send `newPin`. Change and reset return `409 UPI_PIN_NOT_SET` until setup is
complete.

## 64.4 Email OTP and completion

1. Submit the action to get `202 Accepted` with `status`, `challengeId`,
   and `expiresAt`. Use the code delivered to the current registered email.
2. Send `{"code":"<email code>"}` to
   `POST /api/v1/upis/pin/challenges/{challengeId}/verify`.
   Successful verification returns `200 OK` with status `VERIFIED`.
3. Resubmit the same action and PIN inputs with the verified UUID in
   `verificationChallengeId`. The credential update consumes the proof and
   returns `204 No Content`. A missing, mismatched, expired, or consumed
   proof cannot complete a change.

The proof binds the customer, action, current authentication and credential
revisions, and intended new PIN. A wrong current PIN returns
`403 INVALID_UPI_PIN`. The failed-attempt threshold triggers
`429 UPI_PIN_TEMPORARILY_BLOCKED`. The temporary window is shared with
payments and continues to expire normally after an email OTP reset.

---

# 65. Transfer Limits and Backend Validation

Before final financial processing, the backend evaluates applicable limits.

These can include:

- minimum amount,
- maximum amount per transaction,
- rail-specific limit,
- daily monetary limit,
- daily transaction count where configured,
- applicable fees,
- OTP threshold.

The frontend may fetch/display configuration-backed limits for early validation, but the backend recalculates or rechecks them at submission time.

A customer must not be able to bypass limits by modifying a frontend request or by replaying an older request.

Changing a limit later does not invalidate previously completed transactions.

---

# 66. Financial Transaction Atomicity

A completed transfer is treated as one database transaction where the required records change together.

Typical boundary:

```text
Validate
   ↓
Authorize
   ↓
Check current state
   ↓
Protect against concurrency
   ↓
Update account balances
   ↓
Create FinancialTransaction
   ↓
Create TransactionAccountEffect rows
   ↓
Create required TransactionParty rows
   ↓
Create BranchFinancialMovement rows when applicable
   ↓
Create balanced LedgerEntry rows
   ↓
Persist idempotency result
   ↓
Commit
```

If any required financial part fails before commit, the whole financial operation is rolled back.

Notification delivery is outside this atomic financial boundary.

The exact service/repository implementation remains a backend implementation concern; the API contract depends on the resulting all-or-nothing business behaviour.

---

# 67. Same-Branch and Cross-Branch Transfer Behaviour

The API does not require the customer to provide branch financial information.

The backend determines branch effects from the source and destination accounts.

### Same branch

```text
Customer account A
      ↓
Customer account B
```

The customer transaction contains the required account effects.

A fee-free same-branch transfer has no branch customer-deposit movement.
A nonzero fee decreases the source branch’s deposit position by the fee.

### Cross branch

```text
Source branch
     ↓
Destination branch
```

The backend creates the required branch-level movement:

- source branch customer deposit position decreases,
- destination branch customer deposit position increases.

The customer still sees one financial transaction, not two customer transactions.

---

# 68. Transfer Error Code Baseline

The following codes are reserved for the transfer/UPI APIs where applicable:

| Code | Meaning |
|---|---|
| `SOURCE_ACCOUNT_NOT_FOUND` | Source account does not exist or is not visible to the caller |
| `SOURCE_ACCOUNT_NOT_ELIGIBLE` | Source account cannot be used for the requested transfer |
| `DESTINATION_ACCOUNT_NOT_FOUND` | Account + IFSC destination is unavailable |
| `DESTINATION_UPI_NOT_FOUND` | UPI address does not resolve to a valid destination |
| `DESTINATION_PHONE_NOT_FOUND` | Phone-number payment cannot resolve to an active default UPI destination |
| `SAME_ACCOUNT_TRANSFER` | Source and destination are the same account |
| `INVALID_TRANSFER_AMOUNT` | Amount is zero, negative or otherwise invalid |
| `TRANSFER_LIMIT_EXCEEDED` | Configured transaction/daily limit has been exceeded |
| `INSUFFICIENT_FUNDS` | Required source balance is not available |
| `TRANSFER_AUTHENTICATION_REQUIRED` | Required authentication has not been completed |
| `INVALID_UPI_PIN` | Supplied UPI PIN is invalid |
| `UPI_PIN_TEMPORARILY_BLOCKED` | The shared failed-attempt policy has temporarily blocked PIN verification |
| `UPI_PIN_NOT_SET` | The customer has no payment credential |
| `UPI_PIN_UNAVAILABLE` | PIN verification cannot establish required security state |
| `UPI_OPERATION_BLOCKED` | Reserved for other UPI security blocks |
| `CUSTOM_UPI_LIMIT_REACHED` | Custom UPI limit for the account has been reached (409) |
| `INVALID_UPI_PREFIX` | Custom UPI prefix violates product rules (400) |
| `UPI_ADDRESS_UNAVAILABLE` | Requested UPI address is unavailable (409) |
| `UPI_NOT_FOUND` | UPI resource is not available to the caller |
| `SCHEDULED_PAYMENT_DELETION_CONFIRMATION_REQUIRED` | Required scheduled-payment deletion confirmation is missing (409) |
| `TRANSACTION_NOT_FOUND` | Transaction reference is not available to the caller |
| `FINANCIAL_OPERATION_FAILED` | Financial processing could not complete safely |
| `INSUFFICIENT_BRANCH_FUNDS` | Branch-side funds required by the operation are not available |
| `CONCURRENT_TRANSFER_CONFLICT` | Concurrent financial activity prevented the requested operation from being safely applied |

Stable error codes should represent client-relevant business conditions rather than every possible message.

---

# 69. Transfer Concurrency Rules

Financial operations must be protected against concurrent requests.

Examples include:

```text
Transfer A against account balance
        VS
Transfer B against same account balance

Transfer
        VS
Account suspension

Transfer
        VS
Account closure/cooling boundary

Scheduled payment execution
        VS
Customer transfer

Duplicate HTTP request
        VS
Original request
```

Only one valid financial result may be committed when two operations compete for the same constrained state.

The final mechanism may use database locking, optimistic version checks, conditional updates, unique constraints or another appropriate implementation technique. The API contract does not force one locking technology.

The important observable rule is that the customer must never receive two successful effects from one idempotent operation and the account must never become financially inconsistent because of a race.

After waiting for the account locks, immediate transfers resolve current
eligibility and routing. A source in closure cooling or already closed
returns `SOURCE_ACCOUNT_NOT_ELIGIBLE`. An unavailable destination or stale destination
IFSC returns `DESTINATION_ACCOUNT_NOT_FOUND` for an account-and-IFSC transfer.
A rejected request that rolls back leaves its idempotency key available for a
corrected submission. Scheduled transfers recheck the stored receiving
mapping and cutoff before posting and retain the existing terminal outcome
when the account or mapping becomes unavailable.

---

# 70. Transfer Idempotency Rules

`Idempotency-Key` is required on critical customer transfer creation endpoints.

The idempotency scope must include enough request context to prevent accidental reuse across unrelated operations.

For a repeated request:

```text
Same key + same operation/request
        ↓
Return the original result
```

For:

```text
Same key + different request payload
        ↓
409 Conflict
IDEMPOTENCY_CONFLICT
```

The database remains the final guard even if Redis is used for an early duplicate check.

An idempotent retry must not:

- debit the account twice,
- create duplicate branch movement,
- create duplicate ledger effects,
- create a second financial transaction,
- or create a second business operation.

---

# 71. UPI Ownership and Identifier Reuse

The backend must validate the current mapping of a UPI identifier before a new payment moves money.

A textual UPI address is not enough to identify the historical recipient forever.

For permanent financial history, transaction party/effect information and other required snapshots remain tied to the transaction that actually happened.

For temporary future-payment workflows, the scheduled-payment and money-request contracts store stable UPI/account identities to prevent a later reuse of the same text from redirecting an old payment. Stored UPI foreign keys use `ON DELETE SET NULL`, so deleting a custom UPI is not blocked by PostgreSQL. The source-UPI deletion flow also deletes future scheduled payments that use the deleted UPI as the source. Scheduled payments that reference the deleted UPI as the receiver remain but fail deterministic execution validation, and money requests whose requester-UPI reference is cleared fail acceptance validation. In all cases, later reuse of the same text must not redirect an old workflow.

This distinction is important:

```text
Current UPI lookup
        ≠
Historical transaction identity
```

---

# 72. Transaction and UPI Side Effects

A successful transfer can cause:

```text
Account balance updates
        ↓
FinancialTransaction
        ↓
TransactionAccountEffect
        ↓
LedgerEntry
        ↓
BranchFinancialMovement where applicable
```

After the financial commit, asynchronous notification work may create/deliver:

```text
Notification → NotificationDelivery → Channel worker → Provider
```

Notification failure must not reverse the financial transaction.

---

# 73. Beneficiary APIs

Beneficiaries are saved recipient **accounts** used primarily for Account + IFSC transfers. A beneficiary is owned by the authenticated customer and does not create a new financial identity for the recipient.

The backend remains responsible for verifying that the recipient account is valid and eligible before a beneficiary is created.

The local/test account routes use the customer bearer. Recipient verification
starts an email OTP bound to that account and its current IFSC. The response
returns `verificationId`, `challengeId` and `expiresAt` from the same
short-lived challenge. Verify the code through
`POST /api/v1/beneficiaries/challenges/{challengeId}/verify` using
`{"code":"..."}`. Then submit both references to create the beneficiary.
The verified challenge is consumed atomically with creation.


## 73.1 Verify recipient account

```http
POST /api/v1/beneficiaries/verify-recipient
```

Purpose: verify an Account + IFSC recipient before the customer saves it.

Request:

```json
{
  "accountNumber": "123456789012",
  "ifsc": "APEX0001234"
}
```

The response should contain only the recipient information required for confirmation, such as:

```json
{
  "verificationId": "...",
  "accountNumber": "123456789012",
  "accountHolderName": "Rahul Sharma",
  "ifsc": "APEX0001234",
  "status": "VERIFIED"
}
```

The verification result is intended for the immediate beneficiary-creation flow. It must not be treated as permanent proof that the account can always receive money later.

Typical responses:

- `200 OK` — recipient verified
- `400 Bad Request` — malformed account/IFSC input
- `404 Not Found` — recipient account cannot be found
- `422 Unprocessable Entity` — recipient is not eligible

## 73.2 Create beneficiary

```http
POST /api/v1/beneficiaries
```

Authentication: CUSTOMER

The request must complete the required recipient verification and OTP step.

Request:

```json
{
  "verificationId": "...",
  "verificationChallengeId": "..."
}
```

The beneficiary enters the fixed 30-minute cooling period after successful creation.

Response:

```json
{
  "beneficiaryId": "...",
  "status": "COOLING",
  "usableAt": "2026-10-07T00:30:00Z",
  "recipient": {
    "accountNumber": "123456789012",
    "accountHolderName": "Rahul Sharma",
    "ifsc": "APEX0001234"
  }
}
```

HTTP status: `201 Created`.

The exact maximum beneficiary count comes from Admin configuration at creation time. Lowering that configuration does not invalidate existing beneficiaries. New creations remain blocked until the customer is again within the configured limit.

A duplicate beneficiary for the same customer and recipient account is rejected.

## 73.3 List beneficiaries

```http
GET /api/v1/beneficiaries
```

Authentication: CUSTOMER

The API returns only beneficiaries owned by the authenticated customer.

Baseline response:

```json
{
  "items": [
    {
      "beneficiaryId": "...",
      "status": "USABLE",
      "nickname": "Home Account",
      "recipient": {
        "accountNumber": "123456789012",
        "accountHolderName": "Rahul Sharma",
        "ifsc": "APEX0001234"
      },
      "usableAt": "2026-10-07T00:30:00Z"
    }
  ],
  "page": 0,
  "pageSize": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

Cooling beneficiaries remain visible but have `status = COOLING` and cannot be used for transfers.

## 73.4 Get beneficiary

```http
GET /api/v1/beneficiaries/{beneficiaryId}
```

Authentication: CUSTOMER

Returns the beneficiary when it belongs to the authenticated customer. A beneficiary owned by another customer is not exposed.

## 73.5 Update beneficiary nickname

Beneficiary identity details are not directly editable. The customer must delete and recreate the beneficiary to change the recipient account.

The nickname is the limited mutable field explicitly allowed by the requirements, and it can be added after the cooling period.

```http
PATCH /api/v1/beneficiaries/{beneficiaryId}
```

Request:

```json
{
  "nickname": "Home Account"
}
```

The backend rejects nickname changes while the beneficiary is still cooling.

HTTP status: `200 OK`.

## 73.6 Delete beneficiary

```http
DELETE /api/v1/beneficiaries/{beneficiaryId}
```

Authentication: CUSTOMER

Deletion is immediate. It removes only the saved beneficiary relationship. The recipient account and existing financial history are unaffected.

HTTP status: `204 No Content`.

Before deletion, the frontend may need to warn the customer when the beneficiary is referenced by future scheduled payments, according to the scheduled-payment rules. The backend performs the final validation and deletion.

## 73.7 Beneficiary error codes

| Code | Meaning |
|---|---|
| `BENEFICIARY_NOT_FOUND` | Beneficiary does not exist or is not visible to the caller |
| `RECIPIENT_ACCOUNT_NOT_FOUND` | Recipient account cannot be found |
| `RECIPIENT_ACCOUNT_NOT_ELIGIBLE` | Recipient account cannot currently be used |
| `BENEFICIARY_ALREADY_EXISTS` | Customer already saved that recipient account |
| `BENEFICIARY_LIMIT_EXCEEDED` | Current configured beneficiary maximum would be exceeded |
| `BENEFICIARY_COOLING` | Beneficiary is still in its 30-minute cooling period |
| `BENEFICIARY_NICKNAME_NOT_ALLOWED` | Nickname cannot currently be changed |
| `BENEFICIARY_VERIFICATION_EXPIRED` | Recipient verification is no longer valid for creation |
| `BENEFICIARY_OTP_REQUIRED` | Required OTP verification has not been completed |

---

# 74. Money Request APIs

A money request is a temporary request for another customer to make a simulated UPI payment to the requester.

The request permanently identifies the intended receiving side through the requester's UPI/account relationship captured at creation time. The payer side identifies the requested customer, not a fixed payment account.

This allows the requested payer to choose any eligible active account when accepting the request while still preventing an old request from being redirected to a different recipient account after UPI mappings change.

## 74.1 Create money request

```http
POST /api/v1/money-requests
```

Authentication: CUSTOMER

The requester can preview the intended payer using `POST /api/v1/transfers/verify-recipient` with `transferMethod=UPI` or `transferMethod=PHONE`. Creation independently resolves and verifies the payer. Supply `requesterUpiId` as the UUID from `GET /api/v1/upis` for the receiving account.

Example request

```json
{
  "requesterUpiId": "f9017434-9dd5-43b9-ac42-09b95f7eba3e",
  "payerUpiId": "rahul@bank-domain",
  "amount": 500.00,
  "remark": "Dinner share"
}
```

Specify exactly one of `payerUpiId` (the payer's textual UPI address) or `payerPhoneNumber` (the payer's bank-registered 10-digit number as a string). The amount must be a positive cent-exact JSON number. The optional remark is trimmed, with blank input treated as absent, and can contain up to 500 characters without control characters.

The backend stores:

- requester customer identity,
- requester UPI identity/address,
- requester account identity/number snapshot,
- requested payer customer/user identity,
- amount,
- remark where supplied,
- `validTill`,
- request status.

The payer's account is deliberately not fixed at creation time.

Response: `201 Created`.

```json
{
  "moneyRequestId": "...",
  "status": "PENDING",
  "direction": "OUTGOING",
  "amount": 500.00,
  "validTill": "2026-10-08T00:00:00Z",
  "active": true,
  "createdAt": "2026-10-07T00:00:00Z",
  "payer": {
    "customerId": "...",
    "displayName": "Rahul Sharma",
    "upiAddress": "rahul@bank-domain"
  },
  "receiver": {
    "displayName": "Asha Rao",
    "upiAddress": "asha@bank-domain",
    "accountNumber": "123456789012"
  },
  "remark": "Dinner share"
}
```

The positive, explicitly configured `bank_configuration.money_request_validity_hours` determines the stored deadline at creation. New requests return `503 MONEY_REQUEST_POLICY_UNAVAILABLE` if the policy is unset.

`Idempotency-Key` is required. Matching normalized input returns the original 201 response snapshot for 24 hours, including after the request row has been deleted. Reusing a retained key with materially different input returns `409 IDEMPOTENCY_CONFLICT`.

These routes use the direct local/test customer account HTTP configuration. Creation produces an audit event and has no financial effects.

## 74.2 List money requests

```http
GET /api/v1/money-requests
```

Authentication: CUSTOMER

Set `direction=INCOMING` or `direction=OUTGOING`. Omit direction to see both. The optional `status` accepts `PENDING`. Lists include only the caller's pending requests with `validTill` strictly in the future.

The response uses `items`, `page`, `pageSize`, `totalElements` and `totalPages`. Pagination starts at page 0 with 20 items by default and accepts a page size of 1–100. The order is newest first, with descending UUID as the tie-breaker.

Each item uses the creation response fields. `direction` is relative to the caller. The incoming view omits the receiving account number.

## 74.3 Get money request

```http
GET /api/v1/money-requests/{moneyRequestId}
```

Authentication: CUSTOMER

Accessible only when the authenticated customer is the requester or requested payer.

The response uses the same fields and visibility rules as the list. An expired request that is still retained has `status=PENDING` and `active=false`. The deadline is exclusive. An unrelated or missing request returns `404 MONEY_REQUEST_NOT_FOUND`.

## 74.4 Accept money request

The new customer frontend uses the [quotation flow](#165-customer-payment-quotations).

```http
POST /api/v1/money-requests/{moneyRequestId}/accept
```

Authentication: CUSTOMER

Only the requested payer may call this endpoint.

Request:

```json
{
  "sourceAccountId": "...",
  "upiPin": "••••",
  "verificationChallengeId": "..."
}
```

Use an eligible payer-owned source account and the payer's six-digit UPI PIN string. The request supplies the amount, original destination and remark.

An amount strictly above the transfer OTP threshold requires an OTP. An outstanding challenge also remains required for the same key. When a challenge is needed, acceptance returns `202 Accepted` with `status=SECOND_FACTOR_REQUIRED`, `challengeId` and `expiresAt`. Verify the email code using the following endpoint with a JSON body containing `code`.

```http
POST /api/v1/money-requests/challenges/{challengeId}/verify
```

Repeat acceptance with the same key and source account, the current PIN and `verificationChallengeId`. Repeating acceptance without a proof uses the existing challenge and resend rules. The proof binds the authenticated payer, request ID, source and destination accounts, original receiving UPI, amount, fee, key, authentication revision and PIN revision. Immediate transfers and money-request acceptance use separate authorization intents.

Acceptance and challenge verification require the direct local/test Account and OTP HTTP activation. A challenge has no financial effects.

Before payment, the backend checks atomically:

1. request is still pending,
2. current time has not passed `validTill`,
3. requester's stored UPI identity still maps to the same account captured at creation,
4. requested payer matches the authenticated customer,
5. supplied source account belongs to that customer and is eligible for payment,
6. source balance and transfer limits permit the payment,
7. any required UPI/transfer authentication is valid,
8. no concurrent action has already completed the request.

The payer may choose any eligible active account, including one opened after request creation.

A successful payment credits the full principal and charges the payer the applicable UPI fee in addition. The financial effects, OTP consumption when required, request deletion, audits and replay result commit in one PostgreSQL transaction.

If the original UPI was deleted or remapped, the server commits request deletion and returns `409 REQUESTER_UPI_CHANGED`. If the original mapping is intact and the receiving account is temporarily unavailable, `409 REQUESTER_ACCOUNT_UNAVAILABLE` leaves the request pending.

On successful payment, the response returns the resulting financial transaction information because the temporary money-request record is removed.

HTTP status: `200 OK`.

Example:

```json
{
  "status": "PAID",
  "transactionId": "...",
  "amount": 500.00,
  "processedAt": "2026-10-07T19:15:10Z"
}
```

The `transactionId` is the public financial transaction reference. History shows a standard `ACCOUNT_TRANSFER` with payment method `UPI`.

Insufficient funds finalizes one failed transfer with no financial effects and leaves the request pending. The `409` receipt uses the same fields with `status=FAILED` and `failureReason=INSUFFICIENT_FUNDS`. A new attempt uses a new key.

`Idempotency-Key` is required. The same authenticated payer, key, request ID and source account return the original success or failure receipt for 24 hours. The payer must provide the current PIN. A retained receipt replays after the request is deleted, including when the original challenge has been consumed. A different key after successful payment returns `404 MONEY_REQUEST_NOT_FOUND`. Reusing a retained key for a different request or source returns `409 IDEMPOTENCY_CONFLICT`.

## 74.5 Decline money request

```http
POST /api/v1/money-requests/{moneyRequestId}/decline
```

The requested payer can decline an unexpired pending request. Send an empty body and the required `Idempotency-Key`. The server deletes the request and audits the action without moving money. A matching replay returns the original `204 No Content` for 24 hours.

## 74.6 Cancel money request

```http
POST /api/v1/money-requests/{moneyRequestId}/cancel
```

The requester can cancel an unexpired pending request. Send an empty body and the required `Idempotency-Key`. The server deletes the request and audits the action without moving money. A matching replay returns the original `204 No Content` for 24 hours.

## 74.7 Money request expiry

A request is expired at `now >= validTill` using PostgreSQL time. An authorized action on a retained expired row returns `409 MONEY_REQUEST_EXPIRED`. The detail view returns `active=false` until cleanup, and lists exclude the row as soon as it expires. Removed or unrelated resources use `404 MONEY_REQUEST_NOT_FOUND`.

Scheduled request cleanup deletes up to 25 expired money requests per tick.
With that mode off, the direct local account lifecycle worker deletes up to
100 per pass. Both leave locked rows for a later run. Financial records and
creation, acceptance, decline or cancellation replays follow their own
retention policies.

## 74.8 Money request error codes

| Code | Meaning |
|---|---|
| `MONEY_REQUEST_NOT_FOUND` | 404. Missing request or caller lacks access to the requested read or action |
| `MONEY_REQUEST_SELF_REQUEST` | 400. The requester and payer are the same customer |
| `MONEY_REQUEST_INVALID_AMOUNT` | 400. The amount is invalid, outside the supported range or requires rounding |
| `MONEY_REQUEST_PAYER_NOT_FOUND` | 404. The requested payer or their addressing relationship is unavailable |
| `MONEY_REQUEST_EXPIRED` | 409 for the authorized actor at or after `validTill` |
| `REQUESTER_UPI_CHANGED` | 409 on acceptance after deletion of a request whose original UPI was deleted or remapped |
| `REQUESTER_ACCOUNT_UNAVAILABLE` | 409 when the receiving account is unavailable |
| `SOURCE_ACCOUNT_NOT_FOUND` | 404 when the source account is missing or outside the payer's ownership |
| `SOURCE_ACCOUNT_NOT_ELIGIBLE` | 409 when the payer's source account is unavailable |
| `INSUFFICIENT_FUNDS` | 409 with a failed transfer receipt and this `failureReason` |
| `TRANSFER_LIMIT_EXCEEDED` | 409 when payment would exceed configured limits |
| `INVALID_TRANSFER_AUTHENTICATION` | 403 for an invalid, unverified, expired, consumed or mismatched acceptance challenge |
| `INVALID_UPI_PIN`, `UPI_PIN_NOT_SET`, `UPI_PIN_TEMPORARILY_BLOCKED` | Existing PIN errors with HTTP 403, 409 and 429 respectively |
| `MONEY_REQUEST_CONCURRENT_CONFLICT` | 409 on a classified concurrent write conflict |
| `UPI_NOT_FOUND` | 404 on creation when the selected receiving UPI is unavailable to the requester |
| `MONEY_REQUEST_POLICY_UNAVAILABLE` | 503 when creation validity is unconfigured |
| `IDEMPOTENCY_CONFLICT` | 409 when the retained key belongs to a different normalized request or its replay has expired |

---

# 75. Beneficiary and Money Request Financial Boundaries

Beneficiary operations do not themselves move money.

Money-request creation, cancellation and decline also do not create financial movements.

Only acceptance creates a financial payment. Its financial boundary is the same type of atomic boundary used by normal UPI/account transfers:

```text
Validate request
      ↓
Validate payer source account
      ↓
Validate requester UPI/account mapping
      ↓
Check limits/authentication
      ↓
Update balances
      ↓
Create FinancialTransaction
      ↓
Create account effects
      ↓
Create ledger entries
      ↓
Create branch movement when applicable
      ↓
Delete Money Request
      ↓
Commit
```

Notification is outside the financial transaction boundary.

If notification delivery fails, the successful payment remains successful.

---

# 76. Beneficiary and Money Request Concurrency

Important race conditions include:

```text
Create beneficiary
    VS
Create duplicate beneficiary

Delete beneficiary
    VS
Transfer using beneficiary

Money request accept
    VS
Money request cancel

Money request accept
    VS
Money request decline

Money request accept
    VS
Request cleanup

Money request accept
    VS
Another accept retry
```

The database and service layer must ensure that only one valid state transition wins.

In particular, the money-request acceptance path must not allow two successful payments for one request.

---

# 77. Scheduled Payment APIs

Scheduled payments are temporary instructions for future UPI payments.

Only UPI payments can be scheduled in V1. Account + IFSC transfers are immediate-only and do not have a scheduled-payment API.

The scheduled-payment API is responsible for creating, viewing and cancelling the future instruction. Actual payment execution is handled by the scheduled-job path and follows the normal financial transaction architecture.

```text
Customer API
     ↓
Scheduled Payment record
     ↓
EventBridge Scheduler
     ↓
Lambda job handler
     ↓
PostgreSQL authoritative checks
     ↓
Normal UPI payment service
     ↓
FinancialTransaction + LedgerEntry
```

PostgreSQL is the source of truth. The customer APIs, internal execution,
durable Scheduler synchronization and recovery are implemented locally.
AWS integration is disabled by default and has not been deployed.
The HTTP endpoints follow the existing account route activation. Creation
and OTP verification also require customer account verification activation.

---

## 77.1 Create Scheduled Payment

The new customer frontend uses the [quotation flow](#165-customer-payment-quotations).

```http
POST /api/v1/scheduled-payments
```

Authentication:

- Customer authentication required.
- The customer can create a schedule only for an eligible source account/UPI identity they own.
- Required transaction authentication/UPI authentication is performed according to the active payment policy.

Headers:

```http
Authorization: Bearer <access-token>
Idempotency-Key: <unique-key>
Content-Type: application/json
```

Example request:

```json
{
  "sourceAccountId": "acc-123",
  "sourceUpiId": "alex@bank-domain",
  "recipient": {
    "type": "UPI_ID",
    "value": "rahul@bank-domain"
  },
  "amount": 2500.00,
  "scheduledAt": "2026-10-15T10:30:00+05:30",
  "remark": "Monthly payment",
  "upiPin": "••••",
  "verificationChallengeId": "..."
}
```

The `sourceUpiId` field is the textual UPI address. Supply the six-digit
PIN as a string and an offset timestamp with up to microsecond precision.

If the active policy requires OTP, the backend returns `202 Accepted` with
`status = "SECOND_FACTOR_REQUIRED"`, `challengeId` and `expiresAt` until
valid scheduled-payment proof is submitted. Verify with authenticated
`POST /api/v1/scheduled-payments/challenges/{challengeId}/verify` and
`{"code":"<email OTP>"}`. A verified response has `status = "VERIFIED"`,
`challengeId` and `expiresAt`. Resubmit the same normalized instruction, PIN
and idempotency key with `verificationChallengeId`. A retained in-flight
challenge still requires proof after the threshold changes. Immediate
transfer, Money Request acceptance and scheduled-payment challenges are
isolated.

A phone-number recipient may also be accepted by the public API through the existing phone-payment addressing flow:

```json
{
  "recipient": {
    "type": "PHONE_NUMBER",
    "value": "9876543210"
  }
}
```

When a phone number is used, the backend resolves it to the customer's default phone UPI during schedule creation and stores the required stable UPI/account identities. The scheduled job does not later re-resolve the phone number.

The source UPI and receiver UPI identities must represent the relationships that are valid at creation time.

Request validation includes:

- Amount must be greater than zero.
- Source account must be owned by the authenticated customer.
- Source account must be eligible for UPI scheduling.
- Source UPI must belong to the source account and be usable for scheduling.
- Recipient must resolve to a valid intended recipient at creation time.
- Source and destination cannot be the same account.
- Scheduled time must be in the allowed future scheduling range.
- Scheduled amount/count limits must be satisfied.
- Applicable transfer/UPI policy must be satisfied.
- The current account/UPI state must allow scheduling.
- A conflicting schedule must not bypass existing source-UPI deletion rules or account restrictions.

Successful creation returns `201 Created`.

Example response:

```json
{
  "id": "sp-123",
  "status": "SCHEDULED",
  "sourceAccountId": "acc-123",
  "sourceUpiId": "alex@bank-domain",
  "receiverUpiId": "rahul@bank-domain",
  "receiverAccountId": "acc-987",
  "amount": 2500.00,
  "scheduledAt": "2026-10-15T10:30:00+05:30",
  "executionDeadline": "2026-10-15T10:40:00+05:30",
  "createdAt": "2026-10-06T23:10:00+05:30"
}
```

The execution deadline is derived by the backend from the fixed 10-minute late-execution grace period. The client does not choose this value.

A matching authenticated creation replay with current PIN verification
returns the original `201` response within the 24-hour retention period,
including after the instruction has been removed. A conflicting key returns
`409 IDEMPOTENCY_CONFLICT`. The response represents local persistence and
contains only customer-visible instruction fields.

Creation requires explicit values for `scheduled_payment_min_lead_seconds`,
`scheduled_payment_max_lead_seconds`, `scheduled_payment_max_amount` and
`scheduled_payment_max_count`. The limits govern the earliest and latest
offset from database time, principal, and the customer's total unexpired
outstanding instructions across accounts. Unavailable creation policy
returns `503 SCHEDULED_PAYMENT_POLICY_UNAVAILABLE`.

---

## 77.2 List Scheduled Payments

```http
GET /api/v1/scheduled-payments
```

Authentication:

- Customer only.
- Results are limited to the authenticated customer's own scheduled payments.

The supported filters are `status`, `sourceAccountId`, `fromDate` and
`toDate`. Dates use inclusive `YYYY-MM-DD` bounds on scheduled time in
Asia/Kolkata. Results are ordered by scheduled time and UUID, ascending.
The response includes `items`, `page`, `pageSize`, `totalElements` and
`totalPages`. Pages start at zero, default to 20 items and accept a page
size from 1 through 100.

Because scheduled-payment records are temporary, this endpoint represents currently retained operational schedules rather than permanent historical payment history.

A successfully executed or terminally failed schedule is no longer expected to appear here after the terminal-processing cleanup.

---

## 77.3 Get Scheduled Payment Details

```http
GET /api/v1/scheduled-payments/{scheduledPaymentId}
```

Authentication:

- Customer only.
- The scheduled payment must belong to the authenticated customer.

Response includes the information needed by the customer to understand the pending future payment, including:

- scheduled payment ID,
- current status,
- source account,
- source UPI identity,
- receiver details available under the normal UPI visibility rules,
- amount,
- remark,
- scheduled time,
- execution deadline,
- created time.

A terminal scheduled-payment record may no longer exist because terminal records are deleted. In that case the API returns `404 Not Found`. The resulting financial transaction remains available through transaction-history APIs when a financial transaction was created.

---

## 77.4 Cancel Scheduled Payment

```http
DELETE /api/v1/scheduled-payments/{scheduledPaymentId}
```

Cancellation is allowed when the owner-visible row is still `SCHEDULED`
and its deadline has not passed. The DELETE request has an empty body and
requires no idempotency key. Unknown, removed and foreign UUIDs return
`404 SCHEDULE_NOT_FOUND`. A retained non-cancellable instruction returns
`409 SCHEDULE_NOT_CANCELLABLE`.

A successful cancellation returns:

```http
204 No Content
```

After cancellation:

- No financial movement is created.
- The temporary scheduled-payment record is deleted.
- The same transaction records the external deletion intent. When AWS is enabled, the HTTP path attempts synchronization after the commit.
- If Scheduler deletion fails, the committed response stays `204` and recovery retries the deletion. A later invocation finds no executable instruction.

Cancellation racing with execution must allow only one valid outcome.

```text
SCHEDULED
   ├── cancel wins → deleted, no payment
   └── execution wins → PROCESSING → SUCCESS / FAILED
```

The API must never report cancellation success after financial processing has already won the race.

---

## 77.5 Editing a Scheduled Payment

There is no direct update endpoint for scheduled-payment contents.

A customer changes a schedule by:

```text
DELETE /scheduled-payments/{id}
        ↓
POST /scheduled-payments
```

This keeps the scheduled instruction immutable after creation except for its controlled lifecycle transitions.

A new Idempotency-Key is used for the new schedule creation request.

---

# 78. Scheduled Payment Execution Contract

Actual execution is not a normal public customer endpoint.

The implemented EventBridge adapter targets a dedicated non-web Lambda handler.
The payment event is `{"type":"SCHEDULED_PAYMENT","scheduledPaymentId":"<UUID>"}`.
The recovery event is `{"type":"SCHEDULED_PAYMENT_RECOVERY"}`. Recovery
exposes infrastructure failures to the Lambda invocation boundary after
attempting independent work within its time budget. Lambda retries can
resume after previously committed steps. Recovery cadence, asynchronous
retry settings and live AWS delivery are pending deployment review.

The backend must reload the authoritative record from PostgreSQL before doing any financial work.

Conceptually:

```text
EventBridge
    ↓
Job invocation
    ↓
Load scheduled payment
    ↓
Validate current state
    ↓
Acquire SCHEDULED → PROCESSING
    ↓
Validate execution window
    ↓
Validate source account / source UPI
    ↓
Validate receiver UPI / receiver account relationship
    ↓
Validate limits / account state / payment rules
    ↓
Execute normal UPI financial operation
    ↓
Create FinancialTransaction + accounting entries
    ↓
Delete scheduled payment
    ↓
Commit
```

---

## 78.1 Execution Window

The scheduled payment is executable only when:

```text
status = SCHEDULED
AND current time >= scheduledAt
AND current time <= executionDeadline
```

The customer scheduled-payment grace period is fixed at 10 minutes and is not Admin-configurable.

If execution occurs after `executionDeadline`:

- The scheduled payment must not move money.
- It is treated as missed/failed according to the final status handling.
- The temporary scheduled-payment record is deleted after terminal processing.
- No financial transaction is created for money that was never moved.

The backend must not execute a payment indefinitely simply because the scheduler was delayed.

---

## 78.2 Receiver Identity Protection

The scheduled record stores stable internal identities for the receiver rather than relying only on a reusable textual identifier.

At execution time, the backend verifies that:

```text
stored receiver UPI identity
          ↓
currently exists / is valid
          ↓
still maps to the stored receiver account
```

If the relationship no longer matches, including when `receiver_upi_id` was set to `NULL` after physical UPI deletion:

- The payment fails.
- The payment is not redirected to another account/customer.
- The temporary schedule is removed after terminal processing.
- The sender receives an appropriate notification explaining that the recipient address is no longer valid for this scheduled payment.

The same protection applies when the original address was reached through a phone-number payment request.

A reused phone number or reused textual UPI ID must never redirect an old scheduled payment.

---

## 78.3 Source UPI Protection

When a customer deletes a UPI ID used by future scheduled payments, the customer-facing deletion flow warns that those schedules will also be deleted.

After confirmed deletion:

```text
UPI deletion
     ↓
Delete affected future schedules
     ↓
Remove related external schedules where practical
```

If the customer replaces the phone number that generated the default UPI, the old default UPI follows the same source-schedule deletion rule.

This is handled before normal scheduled execution rather than waiting for the scheduler to discover the deletion.

---

## 78.4 Processing State Transition

Scheduled execution uses:

```text
SCHEDULED
    ↓
PROCESSING
    ↓
SUCCESS / FAILED
```

Only one concurrent invocation may acquire the `SCHEDULED → PROCESSING` transition.

The exact database locking/versioning mechanism is an implementation decision, but the observable API and financial behaviour must satisfy this invariant.

A second invocation that sees the record already in `PROCESSING` or already terminal must not create another financial effect.

---

## 78.5 Financial Transaction Boundary

Scheduled payment execution uses the same financial service used by the corresponding immediate UPI payment flow.

It must not create a second, separate financial engine just for schedules.

Financial execution follows the established boundary:

```text
ScheduledPayment
      ↓
normal UPI payment business rules
      ↓
FinancialTransaction
      ↓
TransactionAccountEffect
      ↓
LedgerEntry / branch movement where applicable
```

The financial transaction and terminal scheduled-payment handling are committed in the same PostgreSQL transaction.

The resulting financial transaction is permanent.

The scheduled-payment record is temporary.

Transaction history does not need to expose that the transaction originated from a scheduled payment.

---

## 78.6 Retry and Duplicate Invocation Behaviour

EventBridge/Lambda delivery may result in more than one invocation attempt.

The application therefore treats scheduled execution as retry-safe.

Examples:

```text
Invocation A
    ↓
SCHEDULED → PROCESSING

Invocation B
    ↓
sees PROCESSING
    ↓
no second payment
```

or:

```text
Invocation A
    ↓
SUCCESS + financial transaction + scheduled row deletion

Invocation B
    ↓
scheduled record no longer exists
    ↓
no-op
```

A duplicate invocation must never create a second transfer, second ledger movement, or second debit from the source account.

---

# 79. Scheduled Payment Error Contracts

| HTTP | Codes |
|---|---|
| 400 | `VALIDATION_FAILED`, `INVALID_TRANSFER_AMOUNT`, `SCHEDULE_TIME_INVALID`, `SELF_TRANSFER_NOT_ALLOWED` |
| 403 | `INVALID_UPI_PIN` and the standard access-denied and OTP verification errors |
| 404 | `SCHEDULE_NOT_FOUND`, `RECIPIENT_NOT_FOUND` |
| 409 | `SCHEDULE_NOT_CANCELLABLE`, `SCHEDULE_LIMIT_EXCEEDED`, `SOURCE_ACCOUNT_NOT_ELIGIBLE`, `SOURCE_UPI_INVALID`, `TRANSFER_LIMIT_EXCEEDED`, `UPI_PIN_NOT_SET`, `IDEMPOTENCY_CONFLICT` |
| 429 | `UPI_PIN_TEMPORARILY_BLOCKED`, `RATE_LIMIT_EXCEEDED` |
| 503 | `SCHEDULED_PAYMENT_POLICY_UNAVAILABLE`, `TRANSFER_POLICY_UNAVAILABLE`, `SCHEDULED_PAYMENT_AUTHORIZATION_UNAVAILABLE` and the established PIN, UPI or OTP availability errors |

Execution has no HTTP contract. Its audit reason distinguishes missed windows,
source authorization or identity invalidation, recipient address changes,
policy rejection, financial position limits and insufficient funds. A
success or permanent insufficient-funds failure has an ordinary transfer
reference.

---

# 80. Scheduled Payment Notification Boundary

Customer notifications are outside the financial transaction itself.

Relevant notifications may include:

- Scheduled payment created
- Scheduled payment failed
- Scheduled payment missed
- Recipient UPI became invalid
- Future schedules removed because source UPI was deleted
- Other customer-visible lifecycle events where useful

Notification delivery failure does not roll back a successful financial transaction.

The normal notification architecture remains:

```text
Committed outcome → NotificationDelivery → Email or Telegram worker
```

---

# 81. Scheduled Payment API Security

Scheduled payments are financial instructions and require the same backend authorization discipline as immediate UPI payments.

The backend must verify:

- authenticated customer,
- source account ownership,
- source UPI ownership,
- destination validity,
- scheduling permissions,
- payment limits,
- account lifecycle state,
- configured authentication requirements,
- idempotency where applicable.

Frontend controls are not sufficient for any of these checks.

The API must not allow a customer to retrieve, cancel or manipulate another customer's scheduled payment by changing an ID in the URL.

Sensitive values such as authentication secrets, UPI PINs and tokens must never appear in application logs.

---

# 82. Scheduled Payment Concurrency Review

Important races include:

```text
Customer cancels schedule
        VS
Scheduled execution

Customer deletes source UPI
        VS
Scheduled execution

Receiver deletes UPI
        VS
Scheduled execution

Two scheduler invocations
        VS
One scheduled payment

Customer creates duplicate schedule request
        VS
API retry

Scheduler fires after cancellation but before AWS schedule deletion
        VS
Database state
```

The database state is authoritative in every case.

The desired result is always one valid final state with no duplicate financial effect.

External scheduler deletion is therefore an operational optimization, not the correctness mechanism.

---

# 83. Scheduled Payment API Summary

| Operation | Method | Endpoint | Auth | Result |
|---|---|---|---|---|
| Create schedule | `POST` | `/api/v1/scheduled-payments` | CUSTOMER | `201 Created` or `202 Accepted` |
| Verify schedule challenge | `POST` | `/api/v1/scheduled-payments/challenges/{challengeId}/verify` | CUSTOMER | `200 OK` |
| List schedules | `GET` | `/api/v1/scheduled-payments` | CUSTOMER | `200 OK` |
| Get schedule | `GET` | `/api/v1/scheduled-payments/{id}` | CUSTOMER | `200 OK` |
| Cancel schedule | `DELETE` | `/api/v1/scheduled-payments/{id}` | CUSTOMER | `204 No Content` |

There is intentionally no public customer-facing `POST /scheduled-payments/{id}/execute` endpoint. Execution belongs to the scheduled job path and must use the established internal financial service.

---

# 84. Debit Card API

Debit cards are account-linked customer resources.

A debit card belongs to exactly one eligible bank account. The account-to-card relationship is permanent for the life of that card and is not changed by branch transfer.

Initial debit-card issuance does not require Manager approval. The backend performs the final eligibility checks before issuing a card.

## 84.1 Request a debit card

```http
POST /api/v1/debit-cards
```

Authentication:

- CUSTOMER

The request identifies the eligible source account.

Example:

```json
{
  "accountId": "acc_123"
}
```

The backend verifies at least:

- Account belongs to the authenticated customer
- Account is eligible for a debit card
- Account is in an allowed lifecycle state
- No active/usable debit card already exists for the account; replaced, expired, closed or permanently unusable cards remain historical records and do not block a replacement card
- Any configured product/eligibility rules are satisfied

Success:

```text
201 Created
```

The response returns the newly issued card representation without exposing protected card secrets.

Send `Idempotency-Key` with the issuance request. A matching retry returns
the original `201 Created` representation for 24 hours. Reusing a retained
key for another account returns `409 IDEMPOTENCY_CONFLICT`. A current card
on the account returns `409 CARD_ALREADY_ISSUED` for a fresh request.
Issuance checks the linked account's active status and configured
product eligibility. An elapsed card is retained and recorded as expired
if a new initial-issuance request succeeds for the same account.

## 84.2 Get debit card

```http
GET /api/v1/debit-cards/{cardId}
```

Authentication:

- CUSTOMER

Authorization:

- Card must belong to the authenticated customer.

Response can include:

- Card ID
- Masked card number
- Last four digits
- Card status
- Expiry information
- Linked account reference
- Online/e-commerce setting
- International setting
- Current transaction/monthly limits
- Current `monthlyUsage` with the business month (`YYYY-MM`), domestic and
  international `used` amounts and `remainingLimit` for a current card
- Activation state

Debit card details include `numberRevealAvailable` and
`cvvRevealAvailable`. See §94.1 for OTP-protected disclosure.

## 84.3 List debit cards

```http
GET /api/v1/debit-cards
```

Authentication:

- CUSTOMER

The response is an array ordered newest first, including historical cards.
The view fields are `cardId`, `accountId`, `maskedCardNumber`, `lastFour`,
`status`, `expiresAt`, `activated`, `onlineEnabled`, `internationalEnabled`,
`domesticTransactionLimit`, `domesticMonthlyLimit`,
`internationalTransactionLimit` and `internationalMonthlyLimit`.
`activated` records whether activation occurred. Use `status` to determine
whether the card is currently active. A card past its stored expiry appears
as `EXPIRED` even before its stored status is updated.

## 84.4 Activate debit card

```http
POST /api/v1/debit-cards/{cardId}/activate
```

Authentication:

- CUSTOMER

The card must be issued and not permanently unusable.

The activation operation requires the configured authentication/verification level.

Successful activation:

```text
200 OK
```

Send an empty body or `{}` to activate using the session. When policy
requires email OTP, this request returns `202 Accepted` with
`status = "SECOND_FACTOR_REQUIRED"`, `challengeId` and `expiresAt`.

Verify that code by sending `{"code":"…"}` to
`POST /api/v1/debit-cards/{cardId}/activation-challenges/{challengeId}/verify`.
After verification, submit `{"verificationChallengeId":"…"}` to the
activation endpoint. The proof is consumed atomically with activation and
is bound to that card. A repeated activation for an already active card
returns the current masked card with `200 OK`. The expiry and terminal
state checks still apply.

## 84.5 Set or change debit-card PIN

```http
PUT /api/v1/debit-cards/{cardId}/pin
```

Authentication:

- CUSTOMER

Activate the card before managing its PIN. Send `{"newPin":"…"}` for
initial setup or `{"currentPin":"…","newPin":"…"}` for a change. PINs
are strings of ASCII digits and may include leading zeroes. The new PIN
must match the configured length.

The initial request returns `202 Accepted` with
`status = "SECOND_FACTOR_REQUIRED"`, `challengeId` and `expiresAt`.
Verify the email code with
`POST /api/v1/debit-cards/{cardId}/pin-challenges/{challengeId}/verify`
and body `{"code":"…"}`. Resubmit the same PIN fields with the verified
`verificationChallengeId`. Proof is single-use and bound to the owner,
card, operation, credential revision and intended new PIN. A completed
update returns `200 OK` with an empty body.

An incorrect current PIN returns `403 INVALID_DEBIT_CARD_PIN` before the
threshold. The attempt that reaches the threshold and subsequent PIN
operations during the block return `429 PIN_OPERATION_BLOCKED`. An
unavailable attempt counter returns `503 DEBIT_CARD_PIN_UNAVAILABLE`.

## 84.6 Block a debit card

```http
POST /api/v1/debit-cards/{cardId}/block
```

Authentication:

- CUSTOMER

Send `{"reason":"CUSTOMER_REQUEST"}` or `{"reason":"SUSPECTED_FRAUD"}`.
The card must be active and unexpired. Blocking is available even when the
linked account is ineligible for usage, so the customer can secure the
card. Both reasons use verified email OTP. A successful request moves the
card to `BLOCKED`. A repeat against an already blocked card returns the
current view and preserves the original audit event.

`LOST` and `STOLEN` also require verified email OTP. An active or
reversibly blocked card moves to `PERMANENTLY_UNUSABLE` and pending limit
requests end. Repeating the recorded reason returns the existing card view.

## 84.7 Unblock a debit card

```http
POST /api/v1/debit-cards/{cardId}/unblock
```

Authentication:

- CUSTOMER

Send an empty body or `{}` to start email OTP verification. Only an
unexpired `BLOCKED` card with an eligible linked account can return to
`ACTIVE`. When no reversible block is in place, the endpoint returns
`409 CARD_NOT_BLOCKED`. PIN credentials, usage controls, limits, and any
temporary PIN block or failed-attempt count are preserved.

## 84.8 Update debit-card usage controls

```http
PATCH /api/v1/debit-cards/{cardId}/controls
```

Authentication:

- CUSTOMER

Example:

```json
{
  "onlineEnabled": true,
  "internationalEnabled": false
}
```

Send at least one boolean control. Omitted controls retain their current
values. Nulls, duplicate fields, unknown fields, and empty patches fail
validation. Updates require an unexpired `ACTIVE` card linked to an
eligible account. Turning either control on requires verified email OTP.
Turning controls off uses the authenticated session. A patch that leaves
both values unchanged returns the current view without an audit event.
New cards start with both controls OFF.

### 84.8.1 Verify and submit a servicing action

An action that requires email OTP initially returns `202 Accepted` with
`status`, `challengeId` and `expiresAt`. Verify the email code by sending
`{"code":"…"}` to:

```http
POST /api/v1/debit-cards/{cardId}/servicing-challenges/{operation}/{challengeId}/verify
```

Use `block`, `unblock`, `controls`, `limit-change`, `replacement` or `purchase` for
`operation`. After verification,
resubmit the original request with `verificationChallengeId`. Proof
authorizes that card, action, submitted fields and card revision. A
successful completion returns the result defined by the operation. If the
state changes before proof can be used, start a fresh challenge for the
current state.

## 84.9 Request debit-card limit change

```http
POST /api/v1/debit-cards/{cardId}/limit-requests
```

Requires CUSTOMER ownership and `Idempotency-Key`. Submit `limitType` and
`requestedLimit` as an exact INR amount. The limit types are
`DOMESTIC_PER_TRANSACTION`, `DOMESTIC_MONTHLY`,
`INTERNATIONAL_PER_TRANSACTION` and `INTERNATIONAL_MONTHLY`.

The first submission returns `202 Accepted` with a verification challenge.
Verify it through §84.8.1's servicing challenge route with operation
`limit-change`. Resubmit the same fields and key with
`verificationChallengeId`. Verification is bound to the card, selected
limit type, amount and card revision. The application response contains
`status`, `card` (the effective card view) and `request` (when pending).
`200 OK` reports `APPLIED` or `UNCHANGED`. `201 Created` reports
`PENDING_MANAGER_REVIEW` and the persisted request. A conflicting pending
increase for the same limit type returns `409 ACTIVE_LIMIT_REQUEST_EXISTS`.

## 84.10 Replace debit card

```http
POST /api/v1/debit-cards/{cardId}/replacement
```

Authentication:

- CUSTOMER

Supply `Idempotency-Key`. The initial submission takes an empty body or
object and returns `202 Accepted`. Verify via §84.8.1 with operation
`replacement`, then submit `verificationChallengeId` with the same key.
`201 Created` returns the masked successor and its `Location`. The latest
card may be replaced when active, blocked, expired or permanently unusable
and its account is eligible. Other attempts return
`409 CARD_REPLACEMENT_NOT_ELIGIBLE`. The successor uses current issuance
defaults for its limits, starts with both controls off and requires
activation and PIN setup. Old card records and financial history are retained.

## 84.10.1 Simulated Debit-Card Purchase

```http
POST /api/v1/debit-cards/{cardId}/purchases
```

Authentication:

- CUSTOMER

Request example:

```json
{
  "amount": 2500.00,
  "merchantName": "Example Merchant",
  "merchantCategory": "GENERAL",
  "isInternational": true,
  "onlinePurchase": true,
  "pin": "••••",
  "verificationChallengeId": "..."
}
```

The backend validates card/account ownership, activation/status, account eligibility, PIN, online/international controls, transaction and monthly limits, merchant category, available account balance and required OTP policy. The active card's per-transaction controls apply. Monthly domestic/international usage is aggregated across the purchase history of all current and replaced debit cards linked to the same account, so replacement cannot reset the account's monthly usage.

The base purchase and any international fee are posted as one permanent financial transaction. The active Admin-configured international purchase fee rate is a percentage of the base purchase amount, initially 0%, rounded to two decimal places. The applied fee is recorded separately in `fee_amount` and credited to bank-level Fee Income.

Both flags are required booleans. `merchantName` accepts 1–160 characters.
`merchantCategory` is a code of up to 40 uppercase ASCII letters, digits or
underscores, starting with a letter. The amount must be positive and exact
to two INR decimal places. Amount-based limits count the base amount.

When purchase verification is enabled, submit the original purchase to
receive `202 Accepted`. Verify through §84.8.1 with operation `purchase`,
then resubmit the original details and PIN with the same `Idempotency-Key`
and `verificationChallengeId`. The proof binds the merchant details,
classifications, amount, card revision, purchase key and applied fee rate.
Every new purchase requires a valid debit-card PIN. A successful replay
returns its original receipt.

For a purchase of amount `A` with fee `F`, the customer account and its branch's Customer Deposit Position decrease by `A + F`. The balanced ledger debits Customer Deposits by `A + F`, credits Merchant Settlement Clearing by `A`, and credits Fee Income by `F`. The transaction records the card used, merchant category and international flag. All financial effects commit atomically.

Success:

```http
200 OK
```

An `Idempotency-Key` is required.

The receipt fields are `transactionReference`, `status`, `cardId`,
`accountId`, `amount`, `feeAmount`, `appliedFeeRate`, `totalDebit`,
`balanceAfter`, `merchantName`, `merchantCategory`, `isInternational`,
`onlinePurchase` and `transactionAt`. Business conflicts include
`CARD_ONLINE_DISABLED`, `CARD_INTERNATIONAL_DISABLED`,
`CARD_TRANSACTION_LIMIT_EXCEEDED`, `CARD_MONTHLY_LIMIT_EXCEEDED` and
`INSUFFICIENT_FUNDS`.

---

## 84.11 Debit-card transaction history

```http
GET /api/v1/debit-cards/{cardId}/transactions
```

Authentication:

- CUSTOMER

Accepted query parameters:

```text
page
pageSize
from
to
direction
status
```

The response uses the count-based page in §14. The card ID is a path parameter.
Unknown and repeated query keys are rejected.

Debit-card transaction history is customer-facing history. It filters permanent financial transaction records by the specific `debit_card_id` used and does not replace the permanent financial transaction and accounting records. Monthly-limit checks aggregate current and replaced cards linked to the same account.

The owner can list history after expiry, replacement or account closure.
`from` and `to` are inclusive `YYYY-MM-DD` dates in `Asia/Kolkata`. Results
are newest first with a transaction ID tie-breaker. `page` starts at zero
and `pageSize` defaults to 20 and accepts 1–100. Only posted purchases appear,
so the `INCOMING` direction and `FAILED` status return an empty page.
Items include `transactionReference`, `status`, `direction`, `transactionAt`,
`amount`, `feeAmount`, `appliedFeeRate`, `totalDebit`, `merchantName`,
`merchantCategory`, `isInternational` and `onlinePurchase`. Account history
also includes posted purchases as outgoing `DEBIT_CARD_PURCHASE` events.

---

# 85. Debit Card Lifecycle

The API exposes only transitions that are valid for the current card state.

A simplified lifecycle is:

```text
ISSUED
   ↓
ACTIVATED
   ↓
ACTIVE ↔ BLOCKED
   ↓
REPLACED / EXPIRED / CLOSED
```

For a lost/stolen card:

```text
ACTIVE / BLOCKED
      ↓
LOST_OR_STOLEN
      ↓
PERMANENTLY_UNUSABLE
```

The exact enum names may be finalized with implementation, but the public API must expose a stable business status rather than internal database implementation details.

---

# 86. Credit Card API

Credit cards are customer-owned resources and are not permanently owned by any single payment account.

A credit card can use an eligible active account as a bill-payment source. The source account can be changed through the defined authenticated workflow.

Credit-card applications require Manager review.

## 86.1 Apply for a credit card

```http
POST /api/v1/credit-card-applications
```

Authentication:

- CUSTOMER

The application is an expirable customer request. The request includes `branchId`, which identifies the Manager review queue.

The backend validates that the customer has at least one `ACTIVE` account in `branchId`, validates configured eligibility, and prevents duplicate active applications where the product rule disallows them.

The request uses an `Idempotency-Key` header.

Success:

```text
201 Created
```

Example response:

```json
{
  "applicationId": "cca_123",
  "status": "APPLICATION",
  "validTill": "2026-10-10T12:00:00Z",
  "createdAt": "2026-10-06T12:00:00Z"
}
```

## 86.2 List credit-card applications

```http
GET /api/v1/credit-card-applications
```

Authentication:

- CUSTOMER

Supports filtering by application status where useful.

## 86.3 Get credit-card application

```http
GET /api/v1/credit-card-applications/{applicationId}
```

Authentication:

- CUSTOMER

Customer can see only their own application.

The response can include:

- Application state
- Requested information
- Review outcome
- Rejection reason where applicable
- Approved terms where applicable
- `validTill`
- Timestamps

## 86.4 Available credit cards

The final product may expose a product/catalog endpoint when more than one credit-card product exists.

V1 should only introduce a separate product resource if the existing Admin credit-card configuration requires customer-facing selection. Otherwise, the application uses the configured credit-card policy directly without introducing an unnecessary catalog API.

---

# 87. Credit Card Resource

After approval and issuance, the actual card becomes a separate resource.

## 87.1 List credit cards

```http
GET /api/v1/credit-cards
```

Authentication:

- CUSTOMER

## 87.2 Get credit card

```http
GET /api/v1/credit-cards/{cardId}
```

Authentication:

- CUSTOMER

The response can include:

- Card ID
- Masked card number
- Last four digits
- Status
- Expiry
- Credit limit
- Available credit (remaining credit limit plus current `credit_balance` under the V1 credit-balance rule)
- Current outstanding
- Current `credit_balance`
- Online/e-commerce enabled state
- International enabled state
- Minimum due
- Payment due date
- Automatic payment source account
- Reward balance

Credit card details include `numberRevealAvailable` and
`cvvRevealAvailable`. See §94.1 for OTP-protected disclosure.

## 87.3 Activate credit card

```http
POST /api/v1/credit-cards/{cardId}/activate
```

The customer must complete the configured activation/authentication flow before the card becomes usable.

When the credit-card activation policy requires email OTP, the endpoint
returns `202 Accepted` with `challengeId`. Credit-card PIN management,
blocking, unblocking, control changes and limit changes use the same
challenge response. Purchase verification is controlled by the active
credit-card purchase policy. Submit the code to
`POST /api/v1/credit-cards/{cardId}/challenges/{action}/{challengeId}/verify`
using `{"code":"..."}`. Actions are `ACTIVATE`, `SET_PIN`, `CHANGE_PIN`,
`BLOCK`, `UNBLOCK`, `CONTROLS`, `LIMIT` and `PURCHASE`. Repeat the exact
operation with `verificationChallengeId` after verification. Retain the
original `Idempotency-Key` on operations that require it.

## 87.4 Set or change credit-card PIN

```http
PUT /api/v1/credit-cards/{cardId}/pin
```

The PIN is never returned by the API and is never persisted in plain text.
Supply `newPin` for setup and `currentPin` plus `newPin` for a change.

## 87.5 Block credit card

```http
POST /api/v1/credit-cards/{cardId}/block
```

## 87.6 Unblock credit card

```http
POST /api/v1/credit-cards/{cardId}/unblock
```

Unblock is allowed only from a reversible blocked state and after the configured authentication checks.

## 87.7 Update credit-card controls

```http
PATCH /api/v1/credit-cards/{cardId}/controls
```

Request:

```json
{
  "onlineEnabled": false,
  "internationalEnabled": false
}
```

The customer may update only these two controls on their own credit card. Both controls default to `false`. The backend rejects unknown fields, validates the current card state and records the change through the normal audit path. Disabling a control does not alter completed purchase history.

---

## 87.8 Simulated Credit-Card Purchase

```http
POST /api/v1/credit-cards/{cardId}/purchases
```

Authentication:

- CUSTOMER

Request example:

```json
{
  "amount": 2500.00,
  "merchantName": "Example Merchant",
  "merchantCategory": "GENERAL",
  "isInternational": true,
  "onlinePurchase": true,
  "pin": "••••",
  "verificationChallengeId": "..."
}
```

The backend validates ownership, card activation/status, PIN, online/international controls, merchant-category rules, credit availability and required OTP policy. `verificationChallengeId` is consumed only when the applicable second factor has been verified.

The purchase and any international fee are one permanent financial transaction. The active Admin-configured international purchase fee rate is a percentage of the base purchase amount, initially 0%, rounded to two decimal places. The applied `feeAmount` and effective rate are snapshotted for the completed transaction.

The backend applies available `credit_balance` against the purchase and fee first, records the amount consumed in `credit_balance_applied_amount`, reduces `credit_balance` by that amount, and increases `outstanding_amount` only by the remaining amount. Billing-cycle spending records the gross purchase and fee; closing outstanding reflects the actual amount owed after applied credit balance and payments. It creates no customer-account effect or branch customer-deposit movement at purchase time. The ledger debits Credit-Card Receivables for the portion added to the outstanding amount and debits Customer Credit-Card Balance Liability for any consumed credit balance; it credits Merchant Settlement Clearing for the base purchase and Fee Income for the fee. Ledger debits and credits must balance.

Success:

```http
200 OK
```

The result includes the transaction reference, base amount, applied fee and rate, any `creditBalanceAppliedAmount`, payment method, timestamp and current card/billing result. An `Idempotency-Key` is required.

---

## 87.9 Credit-Card Purchase History

```http
GET /api/v1/credit-cards/{cardId}/transactions
```

Returns only purchases for the authenticated customer's card, using the
count-based page in §14. Accepted keys are `from`, `to`,
`merchantCategory`, `status`, `page` and `pageSize`. Use a stored category
code such as `GENERAL` and `SUCCESS` or `FAILED` for status. Dates are
inclusive in `Asia/Kolkata`. Results sort by transaction time descending,
then ID descending. Unknown or repeated query keys are invalid. Items read
permanent purchase records and include amount, fee, merchant, category,
international flag, transaction time and billing cycle where available.
Standalone credit-card purchases do not appear as deposit-account effects.

---

# 88. Credit Card Limit APIs

Credit-card limit changes use a separate request workflow when Manager review is required.

## 88.1 Request a limit increase

```http
POST /api/v1/credit-cards/{cardId}/limit-requests
```

Authentication:

- CUSTOMER

Request body:

```json
{
  "requestedLimit": 100000,
  "reason": "Increased monthly spending requirement"
}
```

The backend verifies:

- Card belongs to customer
- Card is eligible for a limit request
- Requested amount is valid under product policy
- No conflicting active limit request exists for the card

The active request stores `validTill` using the current Admin-configured request expiry policy.

Use `Idempotency-Key`. The same resource accepts in-policy decreases that
cover outstanding debt. It applies eligible changes immediately and returns
`200 OK` when the active policy does not require Manager approval. Increases
requiring review go to the issuing branch and return `201 Created`.

Success:

```text
201 Created
```

## 88.2 Get limit requests

```http
GET /api/v1/credit-cards/{cardId}/limit-requests
```

The customer sees only their own request history that remains available through the operational model.

## 88.3 Get a limit request

```http
GET /api/v1/credit-cards/{cardId}/limit-requests/{requestId}
```

The response includes the request status and resolution information.

There must be at most one active limit request for a credit card.

---

# 89. Credit Card Payment APIs

A customer can pay a credit-card bill from any eligible active customer account.

The payment is a financial operation, not merely a credit-card field update.

## 89.1 Make a credit-card payment

```http
POST /api/v1/credit-cards/{cardId}/payments
```

Authentication:

- CUSTOMER

Request body:

```json
{
  "sourceAccountId": "acc_123",
  "amount": 5000.00,
  "remark": "Monthly card payment"
}
```

The backend verifies:

- Card belongs to customer
- Source account belongs to customer
- Source account is eligible and active
- Payment amount is greater than zero and does not exceed the total remaining unpaid billed amount
- Payment is allocated to the oldest unpaid billed cycle first
- Payment is allowed under card rules
- Sufficient funds exist where required
- Current card/billing state is valid

Partial payment is allowed subject to the applicable minimum-due rules. The requested amount must not exceed the total remaining unpaid billed amount across the customer's cycles. V1 rejects an overpayment with `422 Unprocessable Entity` and `PAYMENT_EXCEEDS_OUTSTANDING`; an overpayment does not create `credit_balance`. The backend allocates the payment to the oldest unpaid billed cycle first and continues to the next cycle only when the earlier cycle's remaining amount is covered. The per-cycle allocations are stored against the permanent financial payment record.

Both manual payment and the due-date automatic-payment job lock the credit card and affected billing cycle, re-read the remaining unpaid amount and create only one debit/payment effect under concurrency. The auto-payment job attempts the full remaining statement balance on the cycle's due date. Automatic payment is all-or-nothing: insufficient funds or another failure creates no partial debit and no financial movement. Failed attempts do not create financial movement. At the end of the due date in `Asia/Kolkata`, if `paid_amount < minimum_due`, the cycle is marked `OVERDUE`; late fees, interest and Trust Score effects are posted only once.

The financial effects include:

```text
Source account financial movement
        ↓
Credit-card payment / outstanding reduction
        ↓
Required ledger entries
        ↓
Any required branch financial movement
```

All required effects are committed atomically.

The resulting financial transaction is permanent and immutable after finalization.

The API uses an `Idempotency-Key` because duplicate submission must not create a second payment.

If `creditCardPolicy.security.requirePaymentOtp` is enabled, the API first
returns `202 Accepted` with the `REPAYMENT` challenge. Verify it at
`POST /api/v1/credit-cards/{cardId}/challenges/REPAYMENT/{challengeId}/verify` and repeat the payment with
the original key and payload plus `verificationChallengeId`. The card's
purchase PIN is unnecessary for a repayment.
The policy defaults to disabled. Enabling it in a deployed environment
protects against an unattended or stolen session making an early debit to
the customer's own existing billed debt.

## 89.2 Get credit-card payment history

```http
GET /api/v1/credit-cards/{cardId}/payments
```

Supports `page`, `pageSize`, `from`, and `to`, using inclusive India-local
dates. Optional filters are `status` (`SUCCESS` or `FAILED`), `method`
(`CREDIT_CARD_MANUAL_PAYMENT` or `CREDIT_CARD_AUTOMATIC_PAYMENT`), and
`sourceAccountId`. All filters apply within the authenticated owner's card history.

Payment history reads permanent financial records in transaction-time and ID descending order. The response has `items/page/pageSize/totalElements/totalPages` from the filtered count.

---

# 90. Automatic Credit Card Payment Account

## 90.1 Get current automatic-payment account

The credit card resource includes the current source account reference.
`GET /api/v1/credit-cards/{cardId}/automatic-payment-account` returns
`accountId`, which is null when no automatic source is linked.

## 90.2 Set or replace automatic-payment account

```http
PUT /api/v1/credit-cards/{cardId}/automatic-payment-account
```

Request:

```json
{
  "accountId": "acc_456"
}
```

Authentication:

- CUSTOMER

The backend verifies that the selected account is an eligible active account belonging to the customer.

The relationship is to the payment source account, not to ownership of the credit card.

Changing this relationship is an authenticated state change and must be atomic.

An explicit `null` value for `accountId` removes the instruction. Setting,
changing, or removing it requires an `AUTOPAY` email OTP challenge bound
to the exact source account selection.

If the currently selected account becomes invalid later, the automatic-payment relationship must be resolved according to the credit-card/account lifecycle rules rather than silently switching to another account.

---

# 91. Credit Card Billing Cycle APIs

Billing cycles are permanent historical financial records.

The cutoff is midnight in `Asia/Kolkata` after the due date. Payment
and qualifying reward allocations timestamped strictly before the cutoff
contribute to the Trust Score outcome. A fully covered positive statement
uses the full-payment weight. An unpaid balance uses the minimum-met or
missed-minimum weight according to the assessment. A failed automatic
attempt can still be followed by a timely manual payment. Empty and open
cycles have no score outcome. Policy updates after the cutoff leave its
weight unchanged. Individual decisions are retained internally.

## 91.1 List billing cycles

```http
GET /api/v1/credit-cards/{cardId}/billing-cycles
```

Authentication:

- CUSTOMER

Uses the count-based page in §14. `from` and `to` are inclusive cycle-end dates. Results sort by cycle-end date and ID descending.

## 91.2 Get billing cycle

```http
GET /api/v1/credit-cards/{cardId}/billing-cycles/{cycleId}
```

The response can include:

- Cycle start/end dates and statement date
- Opening outstanding
- Spending
- Closing outstanding
- Minimum due
- Paid amount
- Interest
- Fees
- Reward points
- Automatic-payment attempt status/time
- Overdue information
- Payment due date

Historical billing-cycle values are not rewritten because Admin later changes the general product policy. The cycle statement date and payment due date are separate values. Admin-configured monthly statement day and due-date offset are applied to new cycles; if the statement day does not exist in a month, the final calendar day is used.

---

# 92. Credit Card Rewards APIs

Rewards have their own earning and redemption history.

## 92.1 Get reward balance

```http
GET /api/v1/credit-cards/{cardId}/rewards
```

Authentication:

- CUSTOMER

## 92.2 Get reward history

```http
GET /api/v1/credit-cards/{cardId}/rewards/history
```

Uses the count-based page in §14. `from` and `to` are inclusive India-local dates. Results sort by reward creation time and ID descending.

## 92.3 Redeem rewards

```http
POST /api/v1/credit-cards/{cardId}/rewards/redemptions
```

Authentication:

- CUSTOMER

The request specifies a positive whole number of points. The backend
computes the INR value from the original rates on the eligible lots,
consuming the earliest-expiring lots first.

A redemption is a state-changing financial/reward operation and uses idempotency protection.

Reward earning and redemption create permanent reward events and balanced ledger entries. Reward earning debits Rewards Expense and credits Rewards Liability. Redemption debits Rewards Liability and credits Credit-Card Receivables for the portion applied to existing debt; an excess reward value credits Customer Credit-Card Balance Liability and increases `credit_balance`. The reward event, card balance change and ledger entries commit atomically.

Reward corrections use compensating/reversal records rather than editing old reward history.

---

# 93. Credit Card Closure

A credit card cannot be closed while outstanding obligations remain.

The customer-facing closure endpoint is:

```http
POST /api/v1/credit-cards/{cardId}/closure
```

Authentication:

- CUSTOMER

The backend checks outstanding obligations before allowing closure.

If the card is eligible for closure, the card transitions to its terminal closed state according to the card lifecycle rules.

The API must not delete billing cycles, payment history, reward history or other permanent financial records.

A positive billed statement settled in full before an eligible closure
still receives its Trust Score decision at the original cutoff. The card
remains closed while local card maintenance processes the due check.

## 93.1 Settle a positive card credit balance

```http
POST /api/v1/credit-cards/{cardId}/credit-balance-settlements
Idempotency-Key: <unique-key>
```

The customer supplies `destinationAccountId` and `amount`. The amount must
equal the full positive card credit balance. The destination must be an
eligible, active account owned by the customer. Blocked and expired cards
remain eligible once their remaining debt and overdue obligations are settled.

The endpoint issues `202 Accepted` with a `CREDIT_SETTLEMENT` challenge.
Verify at `POST /api/v1/credit-cards/{cardId}/challenges/CREDIT_SETTLEMENT/{challengeId}/verify`,
then resubmit the same amount, destination and key with `verificationChallengeId`.
On success it returns `200 OK` with `transactionReference`,
`destinationAccountId`, `amount`, and `settledAt`. A matching replay returns
the original receipt. Insufficient central backing returns `409 Conflict`
with `CREDIT_CARD_SETTLEMENT_BACKING_UNAVAILABLE` and preserves the card
credit. Valid reward points remain redeemable before closure. The closure
workflow processes eligible expired lots under the normal expiry rules.

---

# 94. Card Security and API Rules

The card APIs follow these rules across debit and credit cards:

### Sensitive data

Ordinary debit and credit card APIs return masked card identifiers. Full
simulated card numbers are encrypted at rest. Dedicated reveal operations
return the requested credential after fresh email OTP. The backend does
not store CVV.

PIN values are never stored or logged in plain text.

### Authorization

Every card API verifies ownership server-side.

A customer cannot access another customer's card by changing an ID in the URL.

### Authentication for sensitive actions

The stronger configured authentication level is required for actions such as:

- PIN changes
- Card block/unblock where policy requires it
- Automatic-payment account changes
- Limit changes
- Reward redemption where required
- Other high-risk card operations

### Logging

Logs must never contain:

- Full card numbers
- PINs
- CVVs
- Authentication secrets
- Raw OTP values

Audit records are separate from application logs.

### Financial atomicity

A card-related financial operation is not considered successful merely because the card's business status changed.

Where money moves, the required account/card/branch/ledger records are committed in one database transaction.

---

## 94.1 Reveal a simulated card number or CVV

All eight routes use `POST` and `Content-Type: application/json`.

| Initiation and final submission | Verify |
|---|---|
| `/api/v1/debit-cards/{cardId}/number-reveal` | `/api/v1/debit-cards/{cardId}/number-reveal/challenges/{challengeId}/verify` |
| `/api/v1/debit-cards/{cardId}/cvv-reveal` | `/api/v1/debit-cards/{cardId}/cvv-reveal/challenges/{challengeId}/verify` |
| `/api/v1/credit-cards/{cardId}/number-reveal` | `/api/v1/credit-cards/{cardId}/number-reveal/challenges/{challengeId}/verify` |
| `/api/v1/credit-cards/{cardId}/cvv-reveal` | `/api/v1/credit-cards/{cardId}/cvv-reveal/challenges/{challengeId}/verify` |

### Access and activation

Each field has a separate default-off switch, `CARD_NUMBER_REVEAL_ENABLED`
or `CARD_CVV_REVEAL_ENABLED`. Direct HTTP requires the `local` or `test`
profile without `prod`, forwarding strategy `none`, Customer Account HTTP,
JWT, OTP and session enforcement. Send a customer bearer issued by login or
session renewal after activation. The server checks session revocation,
authentication revision, ownership and effective eligibility at each stage.
Managers and administrators are denied. Unknown and foreign cards both
return `CARD_NOT_FOUND`.

Browser requests must be same-origin. When present, `Origin` must match the
direct localhost or 127.0.0.1 backend scheme and port, and `Sec-Fetch-Site`
must be `same-origin`. Non-browser clients may omit both headers. The direct
socket address provides the client IP.

Only activated, active, unexpired cards qualify. Debit cards also require an
eligible linked account, with effective account status evaluated under the
existing lifecycle rules. Credit eligibility is independent of the
automatic-payment account. For card detail reads the boolean fields
`numberRevealAvailable` and `cvvRevealAvailable` reflect feature, session,
lifecycle and configured credential availability. List responses omit these
capabilities. Ordinary API responses exclude both credential fields.

### Bodies and timing

- **Initiate or repeat** with `{"requestId":"<attempt-uuid>"}`. A pending
  attempt returns HTTP 202 with `status: SECOND_FACTOR_REQUIRED`,
  `challengeId`, `expiresAt`, `codeLength`, `resendAvailableAt` and
  `serverTime`. Use a fresh UUID for each new authorization and the same UUID
  for repeat initiation against the same card and field. The server returns
  the actual issued code length. All timestamps are ISO 8601 instants.
- **Resend** by repeating initiation. Before `resendAvailableAt`, the
  pending challenge is reused. At or after that instant, an eligible repeat
  rotates the code and invalidates the previous one. The reference,
  original pending expiry and failed-attempt count are retained. Acceptance
  does not confirm email delivery. An already verified attempt returns HTTP
  200 with the verified response below. A consumed or expired attempt
  requires a new UUID.
- **Verify** with `{"code":"<email-otp>"}` on the exact matching
  verification route. Send the code as an ASCII digit string of the
  reported length, preserving leading zeros. HTTP 200 returns
  `status: VERIFIED`, `challengeId`, `expiresAt`,
  `consumptionExpiresAt` and `serverTime`. In the verified response,
  `expiresAt` and `consumptionExpiresAt` both give the proof deadline.
- **Disclose** on the initiation route with
  `{"requestId":"<same-attempt-uuid>","verificationChallengeId":"<verified-challenge-uuid>"}`.
  The proof is single-use and bound to the customer, session, card, field
  and attempt. Renewing or revoking the bound session requires a fresh
  attempt. The success response contains exactly one credential and
  the visibility instruction. Number returns
  `{"cardNumber":"<full-simulated-card-number>","displayDurationSeconds":30}`.
  CVV returns `{"cvv":"<three-ASCII-digit-string>","displayDurationSeconds":30}`.
  There is no idempotent replay of a disclosure. If the final response is
  lost, start a fresh attempt and verify a new OTP.

Each body is a JSON object with the fields shown. UUIDs must be canonical
hyphenated strings, and UUID text may be upper or lower case. Unknown or
duplicate fields, nulls, wrong types, trailing values and query parameters
are rejected. Send the verification code in the body exclusively. All
responses, including errors, carry `Cache-Control: no-store`.

### Failures and limits

| HTTP | Code and condition |
|---|---|
| 400 | `VALIDATION_FAILED` for malformed input, `INVALID_OTP` for a wrong code, or `INVALID_CHALLENGE` for an invalid verification state. |
| 401 | `AUTHENTICATION_REQUIRED` for a missing or invalid bearer, `AUTHENTICATION_FAILED` for an ineligible identity, or `CARD_REVEAL_AUTHENTICATION_REQUIRED` for a bearer without a current reveal session. |
| 403 | `ACCESS_DENIED` for role, origin or disabled routes. `STRONG_AUTHENTICATION_REQUIRED` applies when the verification challenge cannot be matched. `CARD_REVEAL_AUTHENTICATION_REQUIRED` applies when the supplied proof cannot authorize final disclosure. |
| 404 | `CARD_NOT_FOUND` for unknown or foreign cards. |
| 409 | `CARD_REVEAL_NOT_ALLOWED` for ineligible card state or a retired attempt, `CHALLENGE_EXPIRED` for an expired pending OTP, or `OTP_ATTEMPTS_EXCEEDED` when the attempt budget is exhausted. |
| 415 | `UNSUPPORTED_MEDIA_TYPE` for a request with an unsupported content type. |
| 429 | `RATE_LIMIT_EXCEEDED`. Five new attempts per authenticated customer in a rolling 15-minute window are shared across cards and fields. Admission is charged before issuance, so a later delivery failure can still count toward the limit. Reusing the same pending attempt does not charge this quota. Existing OTP admission, resend and verification limits still apply. |
| 503 | `CARD_REVEAL_UNAVAILABLE` for credential, quota or disclosure infrastructure failure. Existing OTP and session infrastructure errors include `OTP_RATE_LIMIT_UNAVAILABLE`, `OTP_DELIVERY_UNAVAILABLE`, `OTP_CLIENT_IP_UNAVAILABLE` and `SESSION_UNAVAILABLE`. |

A disabled field has a false capability and its routes are denied. An
enabled field with unavailable keys cannot disclose. Ordinary card access
continues independently of disclosure.

### Frontend contract

Display the ordinary masked number and render each eye button only when its
capability is true. Start a flow only after that eye is clicked. Do not
prefetch or combine credentials. Use the server timing and handle both
credentials and OTPs as strings. Never show a delivery confirmation based
on a resend response.

Keep the credential only in transient component memory. Exclude it from URLs,
analytics, persistent application state, localStorage, sessionStorage,
IndexedDB and query caches. Disable automatic retries of final disclosure.
Clear and hide it after at most 30 seconds, on a second eye click, on
navigation away, on switching cards, when the tab becomes hidden, and on
logout or session expiry. A new display requires fresh OTP authorization.
`displayDurationSeconds` controls the frontend display. A disclosed static
simulated CVV is still valid for that card and the server cannot prevent a
client from retaining it.

---

# 95. Card Error Rules

Common card-specific error codes include:

| Error code | Meaning |
|---|---|
| `CARD_NOT_FOUND` | Card does not exist or is not visible to the caller |
| `CARD_NOT_ELIGIBLE` | Card/product eligibility rules are not satisfied |
| `CARD_ALREADY_ISSUED` | The account already has its allowed debit card |
| `CARD_NOT_ACTIVE` | Operation requires an active card |
| `CARD_ALREADY_ACTIVE` | Activation was already completed |
| `CARD_BLOCKED` | Card is currently blocked |
| `CARD_NOT_BLOCKED` | The card has no reversible block to remove |
| `CARD_REPLACEMENT_NOT_ELIGIBLE` | The card is outside the replacement lifecycle or already superseded |
| `CARD_PERMANENTLY_UNUSABLE` | Card cannot be reactivated or reused |
| `CARD_EXPIRED` | Card has passed its expiry |
| `PIN_OPERATION_BLOCKED` | PIN operation is temporarily blocked |
| `INVALID_CARD_LIMIT` | Requested card limit is outside policy |
| `ACTIVE_LIMIT_REQUEST_EXISTS` | Another card-limit request is already pending |
| `CREDIT_CARD_APPLICATION_EXPIRED` | The application is no longer valid |
| `CREDIT_CARD_OBLIGATION_OUTSTANDING` | Card cannot be closed while obligations remain |
| `CREDIT_CARD_PIN_UNAVAILABLE` | PIN checks cannot establish the required Redis-backed attempt state |
| `CREDIT_CARD_SETTLEMENT_BACKING_UNAVAILABLE` | Settlement backing is insufficient and the customer's stored credit remains available |
| `INVALID_PAYMENT_ACCOUNT` | Selected source account cannot be used for the card payment |
| `INSUFFICIENT_FUNDS` | Source account cannot fund the requested payment |
| `REWARD_REDEMPTION_NOT_ALLOWED` | Reward redemption is not valid under current rules |

Malformed card requests use `400 VALIDATION_FAILED`. Authentication, authorization and rate-limit errors follow the relevant endpoint and common error envelope.

---

# 96. Card Concurrency and Idempotency

Important races include:

```text
Customer requests debit card
        VS
Previous issuance already exists

Customer activates card
        VS
Second activation request

Customer blocks card
        VS
Card payment attempt

Customer replaces card
        VS
Card operation in progress

Customer pays credit-card bill
        VS
Automatic payment attempt

Customer changes automatic-payment account
        VS
Automatic deduction job

Customer submits limit request
        VS
API retry / duplicate submission

Manager resolves limit/application request
        VS
Customer cancellation or expiry
```

The final state must remain valid and only one conflicting transition may win.

For financial operations, database transaction boundaries and the existing idempotency model provide the final protection.

The frontend must never rely on button disabling or local state alone to prevent duplicate card operations.

---

# 97. Card API Summary

| Operation | Method | Endpoint | Auth | Result |
|---|---|---|---|---|
| Request debit card | `POST` | `/api/v1/debit-cards` | CUSTOMER | `201 Created` |
| List debit cards | `GET` | `/api/v1/debit-cards` | CUSTOMER | `200 OK` |
| Get debit card | `GET` | `/api/v1/debit-cards/{id}` | CUSTOMER | `200 OK` |
| Activate debit card | `POST` | `/api/v1/debit-cards/{id}/activate` | CUSTOMER | `200 OK` / `202 Accepted` |
| Verify debit activation OTP | `POST` | `/api/v1/debit-cards/{id}/activation-challenges/{challengeId}/verify` | CUSTOMER | `200 OK` |
| Set or change debit PIN | `PUT` | `/api/v1/debit-cards/{id}/pin` | CUSTOMER | `200 OK` / `202 Accepted` |
| Verify debit PIN OTP | `POST` | `/api/v1/debit-cards/{id}/pin-challenges/{challengeId}/verify` | CUSTOMER | `200 OK` |
| Block debit card | `POST` | `/api/v1/debit-cards/{id}/block` | CUSTOMER | `200 OK` / `202 Accepted` |
| Unblock debit card | `POST` | `/api/v1/debit-cards/{id}/unblock` | CUSTOMER | `200 OK` / `202 Accepted` |
| Update debit controls | `PATCH` | `/api/v1/debit-cards/{id}/controls` | CUSTOMER | `200 OK` / `202 Accepted` |
| Verify debit servicing OTP | `POST` | `/api/v1/debit-cards/{id}/servicing-challenges/{operation}/{challengeId}/verify` | CUSTOMER | `200 OK` |
| Request debit limit change | `POST` | `/api/v1/debit-cards/{id}/limit-requests` | CUSTOMER | `200 OK` / `201 Created` / `202 Accepted` |
| Replace debit card | `POST` | `/api/v1/debit-cards/{id}/replacement` | CUSTOMER | `201 Created` / `202 Accepted` |
| Simulate debit purchase | `POST` | `/api/v1/debit-cards/{id}/purchases` | CUSTOMER | `200 OK` / `202 Accepted` |
| Debit transactions | `GET` | `/api/v1/debit-cards/{id}/transactions` | CUSTOMER | `200 OK` |
| Apply for credit card | `POST` | `/api/v1/credit-card-applications` | CUSTOMER | `201 Created` |
| List credit-card applications | `GET` | `/api/v1/credit-card-applications` | CUSTOMER | `200 OK` |
| Get credit-card application | `GET` | `/api/v1/credit-card-applications/{id}` | CUSTOMER | `200 OK` |
| List credit cards | `GET` | `/api/v1/credit-cards` | CUSTOMER | `200 OK` |
| Get credit card | `GET` | `/api/v1/credit-cards/{id}` | CUSTOMER | `200 OK` |
| Activate credit card | `POST` | `/api/v1/credit-cards/{id}/activate` | CUSTOMER | `202 Accepted` if OTP required, `200 OK` on completion |
| Change credit PIN | `PUT` | `/api/v1/credit-cards/{id}/pin` | CUSTOMER | `202 Accepted`, then `200 OK` |
| Block credit card | `POST` | `/api/v1/credit-cards/{id}/block` | CUSTOMER | `202 Accepted`, then `200 OK` |
| Unblock credit card | `POST` | `/api/v1/credit-cards/{id}/unblock` | CUSTOMER | `202 Accepted`, then `200 OK` |
| Change credit-card controls | `PATCH` | `/api/v1/credit-cards/{id}/controls` | CUSTOMER | `202 Accepted`, then `200 OK` |
| Make credit-card purchase | `POST` | `/api/v1/credit-cards/{id}/purchases` | CUSTOMER | `202 Accepted` if OTP required, `200 OK` on completion |
| Credit-card purchase history | `GET` | `/api/v1/credit-cards/{id}/transactions` | CUSTOMER | `200 OK` |
| Verify credit-card challenge | `POST` | `/api/v1/credit-cards/{id}/challenges/{action}/{challengeId}/verify` | CUSTOMER | `200 OK` |
| Request credit limit change | `POST` | `/api/v1/credit-cards/{id}/limit-requests` | CUSTOMER | `202 Accepted` for challenge, `200 OK` for an immediate change or `201 Created` for a review request |
| List credit limit requests | `GET` | `/api/v1/credit-cards/{id}/limit-requests` | CUSTOMER | `200 OK` |
| Get limit request | `GET` | `/api/v1/credit-cards/{id}/limit-requests/{requestId}` | CUSTOMER | `200 OK` |
| Pay credit-card bill | `POST` | `/api/v1/credit-cards/{id}/payments` | CUSTOMER | `202 Accepted` if OTP required, `200 OK` on completion |
| Credit-card payment history | `GET` | `/api/v1/credit-cards/{id}/payments` | CUSTOMER | `200 OK` |
| Set or remove automatic-payment account | `PUT` | `/api/v1/credit-cards/{id}/automatic-payment-account` | CUSTOMER | `202 Accepted`, then `200 OK` |
| List billing cycles | `GET` | `/api/v1/credit-cards/{id}/billing-cycles` | CUSTOMER | `200 OK` |
| Get billing cycle | `GET` | `/api/v1/credit-cards/{id}/billing-cycles/{cycleId}` | CUSTOMER | `200 OK` |
| Get reward balance | `GET` | `/api/v1/credit-cards/{id}/rewards` | CUSTOMER | `200 OK` |
| Get reward history | `GET` | `/api/v1/credit-cards/{id}/rewards/history` | CUSTOMER | `200 OK` |
| Redeem rewards | `POST` | `/api/v1/credit-cards/{id}/rewards/redemptions` | CUSTOMER | `200 OK` |
| Settle card credit balance | `POST` | `/api/v1/credit-cards/{id}/credit-balance-settlements` | CUSTOMER | `202 Accepted`, then `200 OK` |
| Close credit card | `POST` | `/api/v1/credit-cards/{id}/closure` | CUSTOMER | `200 OK` |

---

# 98. Loan and EMI APIs

This section defines the customer-facing API contract for loan products, loan applications, active loans and EMI operations.

The API follows the existing financial rules:

- Loan products are configured by Admin.
- Existing loans keep their own contractual terms.
- Loan applications require Manager review.
- A customer may be offered a different approved amount.
- A modified offer must be accepted or declined by the customer before final processing.
- Loan disbursement is performed only after the required Manager processing.
- EMI schedules are generated from the loan's contractual terms.
- EMI payment is a financial operation and must use the normal transaction/idempotency rules.
- Partial EMI payment is not supported.
- Multiple future EMIs may be paid in advance according to the allocation rules.
- Partial prepayment of the loan principal is not supported.
- Early full closure is supported and applies the configured early-closure/prepayment charge.
- Automatic EMI deduction uses one configured account per loan and never silently switches to another account.

This section defines the customer-facing loan resources and the financial/EMI operation boundaries that those Manager APIs act upon.

---

## 98.1 List Loan Products

`GET /api/v1/loan-products` requires a CUSTOMER bearer token. Only active products are returned, ordered by code. Use `page` (zero-based, default 0, maximum 10000) and `pageSize` (default 20, maximum 100). The response includes `content`, `page`, `pageSize` and `hasNext`.

## 98.2 Get Loan Product

`GET /api/v1/loan-products/{productId}` requires a CUSTOMER bearer token. Each response contains `productId`, `code`, `name`, `description`, `active`, `version`, `terms`, `createdAt` and `updatedAt`. The `terms` object uses the same lending-field names as the Admin request in §134. An inactive or missing product returns `404 LOAN_PRODUCT_NOT_FOUND`.

## 98.3 Preview EMI

`POST /api/v1/loan-products/{productId}/emi-preview` requires a CUSTOMER bearer token and a JSON body such as `{"amount":1200.00,"tenureMonths":12}`. The read-only request needs no idempotency key. The response includes `productId`, `productVersion`, `assumedDisbursementDate`, `firstDueDate`, `tenureMonths`, `annualInterestRate`, `grossAmount`, `processingFee`, `netProceeds`, `regularEmi`, `finalEmi`, `totalInterest` and `totalInstallmentsPayable`.

The assumed disbursement date is the current date in Asia/Kolkata. The first installment falls one calendar month later. Each month uses the original day, clamped to that month’s end. The monthly reducing-balance rate is the annual nominal percentage divided by 1200. Regular EMI and each period's interest round half up to paise. The last installment clears the exact remaining principal and rounded interest. The processing fee is computed on the gross amount, rounded to paise and withheld once from the proceeds. The installment total consists of gross principal and scheduled interest.

An inactive or missing product returns `404 LOAN_PRODUCT_NOT_FOUND`. A bound violation returns `422 LOAN_AMOUNT_OUT_OF_RANGE` or `422 LOAN_TENURE_OUT_OF_RANGE`. Terms that cannot amortize at paise precision return `422 LOAN_INSTALLMENTS_INFEASIBLE`. Repeating a preview with the same product version, recorded date and inputs yields the same terms. The preview makes no financial or application record.

---

# 99. Loan Application APIs

## 99.1 Create Loan Application

`POST /api/v1/loan-applications` requires a CUSTOMER bearer token, JSON and `Idempotency-Key`. A submission without a destination can use the following body.

```json
{
  "loanProductId": "e8709c3e-29f3-4aff-bd57-b8d0b0a42c34",
  "branchId": "24bf1472-e536-4d6a-89d2-819f86d7e316",
  "requestedAmount": 1200.00,
  "requestedTenureMonths": 12,
  "previewedProductVersion": 1
}
```

`previewedProductVersion` is optional. A stale version returns `409 CONFIGURATION_VERSION_CONFLICT`. The server checks the active product, supported amount and tenure, current India-local age and Trust Score, and at least one active customer account in the selected active managed branch. A customer can have one active application per product. An expired application stops blocking resubmission at `validTill`.

An application with a destination also supplies `disbursementAccountId`, `automaticEmiConsent: true` and `verificationChallengeId`. This proposes the account as the initial automatic EMI debit account. Omit all three fields to apply without a destination. The backend validates that the chosen account is active, belongs to the customer and is in the selected review branch.

1. Send the proposed application fields, including `disbursementAccountId` and `automaticEmiConsent`, to `POST /api/v1/loan-applications/disbursement-account-challenges` with the submission's `Idempotency-Key`. A `202 Accepted` response contains `challengeId` and `expiresAt`. The OTP goes to the customer's current email.
2. Send the same fields plus `code` to `POST /api/v1/loan-applications/disbursement-account-challenges/{challengeId}/verify` using the same key. A verified challenge returns `200 OK`.
3. Submit the same application fields plus `verificationChallengeId`, using the same key. The server checks the verified customer, authentication revision, terms, mandate, destination and original request, and consumes the proof in the submission transaction. Changes to the approved inputs require a new proof.

Success returns `201 Created` with `Location`, the application ID, `PENDING_REVIEW`, the frozen product version and terms, the review branch, requested amount and tenure, destination and proposed EMI account where provided, timestamps and the exclusive `validTill`. The server calculates the deadline using the current application validity policy. The operation makes no financial record.

Retry a timeout with the original key and application fields. An exact replay returns the retained submission for 91 days, including after expiry or removal. Use a fresh key to reapply. A different payload under that key returns `409 IDEMPOTENCY_CONFLICT`. Missing or mismatched proof returns `403 STRONG_AUTHENTICATION_REQUIRED`. Other application errors include `LOAN_PRODUCT_NOT_AVAILABLE`, `LOAN_AMOUNT_OUT_OF_RANGE`, `LOAN_TENURE_OUT_OF_RANGE`, `LOAN_NOT_ELIGIBLE`, `INVALID_PAYMENT_ACCOUNT` and `ACTIVE_LOAN_APPLICATION_EXISTS`.

## 99.2 List My Loan Applications

`GET /api/v1/loan-applications` requires a CUSTOMER bearer token. It returns the caller's applications with `content`, `page`, `pageSize` and `hasNext`. It supports `status`, `loanProductId`, inclusive `createdFrom` and exclusive `createdTo` as ISO 8601 instants, and the loan catalog's page limits. `sort` accepts `createdAt,desc` (default), `createdAt,asc`, `validTill,asc` and `validTill,desc`. Each sort uses application ID to break ties.

## 99.3 Get Loan Application

`GET /api/v1/loan-applications/{applicationId}` requires a CUSTOMER bearer token. Missing and other customers' applications return `404 LOAN_APPLICATION_NOT_FOUND`. A stored application is shown as `EXPIRED` at or after its deadline and cannot be acted on. `cancellationAllowed` describes whether cancellation is currently possible.

## 99.4 Cancel Loan Application

`POST /api/v1/loan-applications/{applicationId}/cancellation` requires a CUSTOMER bearer token and `Idempotency-Key` with an empty body. An unexpired `PENDING_REVIEW` application becomes `CANCELLED` and returns `200 OK`. An owned application that has passed its deadline or left pending review returns `409 LOAN_APPLICATION_NOT_CANCELLABLE`. Cancellation retains the committed response for one day and rejects a different payload under the same key. It moves no funds.

---

## 99.5 Respond to a revised loan offer

```http
POST /api/v1/loan-applications/{applicationId}/offer-acceptance
Authorization: Bearer <customer-token>
Idempotency-Key: <unique-key>
```

To accept, send `offerId`, the verified `accountId`, and `automaticEmiConsent: true` to
`POST /api/v1/loan-applications/{applicationId}/offer-acceptance/challenges`. A successfully initiated
challenge returns `202 Accepted`. Verify it at
`POST /api/v1/loan-applications/{applicationId}/offer-acceptance/challenges/{challengeId}/verify`
using the same fields and the email `code`. Verification returns `200 OK`.
Use the original key for both calls and the final acceptance.

```json
{
  "decision": "ACCEPT",
  "offerId": "f9b0c3d4-22fa-4244-8f35-934942a01f07",
  "accountId": "c25a5a92-8a72-49df-8c99-fa197e63d83d",
  "automaticEmiConsent": true,
  "verificationChallengeId": "20c643ad-aa72-44c8-916e-1331a296825b"
}
```

Send only `decision: "DECLINE"` and `offerId` to decline. Declining requires no verification code.
Only the application owner may respond before the exclusive offer deadline. A successful response
returns the updated application with `DISBURSED`, `DECLINED`, or `ACCEPTED_AWAITING_FUNDS`.
A disbursed application includes `loanId`. If funds became unavailable, acceptance consumes the proof
and retains the accepted offer with its original deadline. A separate recovery job may process it
before expiry if eligibility, the account and available funding allow. Check the application for its
latest status after a retained replay. A replacement destination requires a new verified mandate.

A same-key retry returns the original response. A changed business payload returns
`409 IDEMPOTENCY_CONFLICT`. Missing or invalid proof returns `403 STRONG_AUTHENTICATION_REQUIRED`.
A resolved offer or passed deadline rejects a new response with `409`. Local customer-account
activation applies. Acceptance also requires local email verification.

---

## 99.6 Set or Change Disbursement Account

`PUT /api/v1/loan-applications/{applicationId}/disbursement-account` requires a CUSTOMER bearer token and `Idempotency-Key`. The selected account is also the proposed initial automatic EMI debit account. The customer must consent and verify a code sent to their current email.

1. `POST /api/v1/loan-applications/{applicationId}/disbursement-account/challenges` with the intended `Idempotency-Key` and `{"accountId":"<owned-account-uuid>","automaticEmiConsent":true}`. A `202 Accepted` response contains `challengeId` and `expiresAt`.
2. `POST /api/v1/loan-applications/{applicationId}/disbursement-account/challenges/{challengeId}/verify` with the same fields and key, plus `code`. Verification returns `200 OK`.
3. `PUT /api/v1/loan-applications/{applicationId}/disbursement-account` with the same fields and key, plus `verificationChallengeId`. A successful response returns `200 OK` and the updated application.

The proof binds the authenticated owner and authentication revision to this application, its frozen product version and terms, review branch, proposed account and mandate, current destination revision, and request and key digests. It expires under the existing email OTP policy and is consumed with the update. Changes require fresh proof. A change rechecks the application's open status and exclusive deadline, current branch and eligibility, and account ownership, activation and pending closure. Destination changes are allowed during pending review, an open offer, and an accepted offer still awaiting funds before its deadline.

An exact authorized replay returns the committed result for 91 days, including after application expiry cleanup. A conflicting request under the same key returns `409 IDEMPOTENCY_CONFLICT`. Missing or invalid proof returns `403 STRONG_AUTHENTICATION_REQUIRED`. Missing or other customers' applications return `404 LOAN_APPLICATION_NOT_FOUND`. An expired or resolved application rejects new destination changes with `409 LOAN_APPLICATION_ALREADY_RESOLVED`. Local account and OTP HTTP activation apply. Unavailable OTP rate limiting prevents new proofs from being issued or verified.

# 100. Loan APIs

## 100.1 List My Loans

```http
GET /api/v1/loans
```

Authentication:

- CUSTOMER

Supports pagination and useful filters such as:

- `status`
- `loanProductId`
- `fromDate`
- `toDate`

Only loans belonging to the authenticated customer are returned.

Success:

```http
200 OK
```

---

## 100.2 Get Loan Details

```http
GET /api/v1/loans/{loanId}
```

Authentication:

- CUSTOMER

The response can include:

- Loan ID
- Loan product
- Principal
- Interest rate
- Tenure
- EMI amount
- Outstanding principal
- Outstanding amount
- Applicable charges
- Loan status
- Disbursement date
- Next due EMI
- Automatic EMI deduction account summary

The response must use the loan's stored contractual terms rather than recalculating historical contract values from the current LoanProduct configuration.

Success:

```http
200 OK
```

Possible errors:

- `LOAN_NOT_FOUND`
- `FORBIDDEN`

---

## 100.3 Get Loan Summary

```http
GET /api/v1/loans/{loanId}/summary
```

Authentication:

- CUSTOMER

Returns the same owner-scoped contract and summary projection as loan detail. The summary
includes paid and remaining installments, overdue state, and an early-closure estimate. The estimate
includes all due unpaid interest and the next open installment’s interest prorated by actual elapsed
days over the actual calendar days in its period, rounded half up to paise. It includes applicable
overdue charges and the frozen early-closure fee. The summary total paid includes successful loan payment
events and collected charges. Loan list filters accept `ACTIVE` and `CLOSED`.

Summary can include:

- Original principal
- Outstanding principal
- Total amount already paid
- Next EMI
- Number of EMIs paid
- Number of EMIs remaining
- Current overdue state where applicable
- Early-closure amount/availability summary where applicable

Success:

```http
200 OK
```

---

## 100.4 Change Loan EMI Deduction Account

Each loan has exactly one automatic EMI deduction account.

```http
PUT /api/v1/loans/{loanId}/emi-payment-account
```

Request:

```json
{
  "accountId": "account-456",
  "verificationChallengeId": "challenge-123"
}
```

Authentication:

- CUSTOMER
- Current-email OTP through the local/test customer account verification boundary

Use `POST /api/v1/loans/{loanId}/emi-payment-account/challenges` with `{"accountId":"<uuid>"}`.
Verify with `POST /api/v1/loans/{loanId}/emi-payment-account/challenges/{challengeId}/verify`
using the same account and a string `code` from the current email. Send the same `Idempotency-Key`
on all three requests. Challenge issuance returns `202 Accepted`. Successful verification returns
`200 OK` with `status: VERIFIED`. Submit the verified challenge ID on the final `PUT`.

Validation:

- Loan belongs to the authenticated customer.
- Selected account belongs to the customer.
- Selected account is eligible and active.
- Account is not otherwise incompatible with the loan's payment rules.
- Required strong-authentication challenge is valid and intended for this operation.

The replacement is atomic. There must never be a persisted intermediate state where the loan has no payment account because the old relationship was cleared before the new one was successfully stored.

An active owned account at another branch is eligible. Replacement preserves the servicing branch
and historical disbursement destination. An unexpired pending closure request blocks selection.
If loan state changes while the challenge is outstanding, obtain a new proof. A matching final request
replays its committed result for 24 hours. A conflicting or previously finalized expired key returns
`IDEMPOTENCY_CONFLICT`.

The system must not automatically choose a different account when the configured account later has insufficient funds.

Success:

```http
200 OK
```

Possible errors:

- `LOAN_NOT_FOUND`
- `INVALID_PAYMENT_ACCOUNT`
- `ACCOUNT_NOT_ELIGIBLE`
- `ACCOUNT_NOT_ACTIVE`
- `SECOND_FACTOR_REQUIRED`
- `INVALID_CHALLENGE`
- `CONFLICT`

---

# 101. EMI APIs

## 101.1 List Loan EMIs

```http
GET /api/v1/loans/{loanId}/emis
```

Authentication:

- CUSTOMER

Supports pagination and filters such as:

- `status`
- `dueFrom`
- `dueTo`

The response contains `content`, `page`, `pageSize`, and `hasNext`. Loan and EMI pages use zero-based
`page` and accept `pageSize` from 1 to 100. Loan dates and EMI dates are inclusive. EMI status is
`PENDING`, `OVERDUE`, `PAID`, `EARLY_SETTLED` or `WAIVED`. The stored schedule values include:

- EMI ID
- Installment number
- Due date
- EMI amount
- Principal component
- Interest component
- Remaining principal after installment
- Status
- Paid date
- Penalty where applicable
- Retry information where applicable

The API reads the stored EMI schedule. It does not regenerate historical EMI values from the current interest configuration.

Success:

```http
200 OK
```

---

## 101.2 Get EMI Details

```http
GET /api/v1/loans/{loanId}/emis/{emiId}
```

Authentication:

- CUSTOMER

The EMI must belong to the specified loan and the loan must belong to the authenticated customer.

Success:

```http
200 OK
```

Possible errors:

- `LOAN_NOT_FOUND`
- `EMI_NOT_FOUND`
- `FORBIDDEN`

---

## 101.3 Pay EMI / Advance Future EMIs

A single payment endpoint is used for normal EMI repayment so that the financial movement rules remain centralized.

```http
POST /api/v1/loans/{loanId}/emi-payments
```

Request for the current due EMI:

```json
{
  "sourceAccountId": "account-456",
  "paymentMode": "DUE",
  "verificationChallengeId": "challenge-123"
}
```

Request for advance payment:

```json
{
  "sourceAccountId": "account-456",
  "paymentMode": "ADVANCE",
  "numberOfEmis": 3,
  "verificationChallengeId": "challenge-123"
}
```

Authentication:

- CUSTOMER
- Current-email OTP through the local/test customer account verification boundary

Start with `POST /api/v1/loans/{loanId}/emi-payments/challenges` and the payment inputs without
`verificationChallengeId`. Verify at `POST /api/v1/loans/{loanId}/emi-payments/challenges/{challengeId}/verify`
with the same payment inputs and a string `code`. Use one `Idempotency-Key` for challenge, verification
and debit. The verified proof binds the business date, source, loan revision and ordered installment
amounts. A changed selection or date requires fresh verification.

Rules:

- Source account must belong to the customer and be eligible for the payment.
- Source account must be active at the time of payment.
- Partial EMI payment is not supported.
- A DUE payment covers the oldest due or overdue EMI plus its assessed charge. Omit `numberOfEmis`.
- ADVANCE requires a positive integer `numberOfEmis` and covers exactly that many consecutive future
  installments at their contractual amounts. Clear due and overdue installments first.
- The backend determines the final principal/interest allocation.
- The frontend must not calculate or submit authoritative principal/interest splits.
- If an EMI was already paid through an earlier manual payment or automatic deduction, a retry must not deduct it again.
- The payment updates the loan, EMI schedule and financial records atomically.

Successful financial payment produces the normal permanent financial transaction.

Idempotency:

Required.

Replay uses the original key and inputs. The response is retained for 24 hours, and a finalized
key cannot pay a later installment after retention. Insufficient funds records a failed financial
attempt and returns `409 INSUFFICIENT_FUNDS`. Use a fresh key and proof for a new attempt.

Success:

```http
200 OK
```

Example response:

```json
{
  "paymentReference": "TXN-123",
  "loanId": "loan-123",
  "paidEmis": [
    "emi-1001",
    "emi-1002",
    "emi-1003"
  ],
  "totalPaid": 45000.00,
  "loanOutstandingPrincipal": 180000.00,
  "status": "SUCCESS"
}
```

The server calculates the entire installment allocation. DUE reports
`409 LOAN_NOT_PAYABLE` when no installment is currently payable. Invalid
advance allocation reports `409 INVALID_ADVANCE_PAYMENT`.

Possible errors include:

- `LOAN_NOT_FOUND`
- `LOAN_NOT_PAYABLE`
- `INVALID_PAYMENT_ACCOUNT`
- `ACCOUNT_NOT_ACTIVE`
- `INSUFFICIENT_FUNDS`
- `INVALID_ADVANCE_PAYMENT`
- `SECOND_FACTOR_REQUIRED`
- `INVALID_CHALLENGE`
- `IDEMPOTENCY_CONFLICT`
- `CONCURRENT_LOAN_OPERATION`

EMI payment processing is completed synchronously inside the PostgreSQL financial transaction. Asynchronous scheduling applies to automatic EMI execution, not to an immediate customer payment request.

---

## 101.4 Get EMI Payment History

```http
GET /api/v1/loans/{loanId}/payments
```

Authentication:

- CUSTOMER

Supports zero-based `page`, `pageSize` from 1 to 100 and inclusive `fromDate` and `toDate` in
`YYYY-MM-DD`. Dates use Asia/Kolkata. Records are newest first with a stable tie-breaker.

The endpoint returns permanent financial payment records associated with the loan. Each history item
includes `paymentReference`, `status`, `postedAt`, `method`, `sourceAccountId`, the attempted total and
its principal, interest and charge components, `failureReason` when applicable, and the ordered
`installments` settled by the event. A failed payment has no allocations. The response contains
`content`, `page`, `pageSize` and `hasNext`.

Success:

```http
200 OK
```

---

# 102. Early Full Loan Closure APIs

Partial prepayment is not supported.

The supported early-closure path is full repayment of the remaining amount followed by closure.

## 102.1 Get Early-Closure Quote

```http
GET /api/v1/loans/{loanId}/early-closure-quote
```

Authentication:

- CUSTOMER

Purpose:

Calculate the current amount required for early full closure, including applicable charges and excluding future interest that would no longer be earned.

The quote is informational and is not itself a financial mutation.

The quote returns `asOf` in Asia/Kolkata, `servicingVersion`, `principal`, `earnedUnpaidInterest`,
`overdueCharges`, `closureFee` and `amount`. Quote reads leave the schedule and financial state intact.
The amount includes:

- Outstanding principal
- Applicable early-closure/prepayment charge
- Other currently applicable charges
- Total amount required for closure
- Unpaid interest from elapsed periods and the prorated interest through the quote date for the next unpaid period

Because the loan balance can change before the actual payment, the quote is not a guarantee that the final payment amount will remain identical.

Partial-period interest uses elapsed calendar days divided by the days in the stored contractual
period. The fraction is limited to zero through one and the resulting interest is rounded half up
to paise. Interest already paid through an advance allocation stays settled. No additional interest
accrues beyond final maturity.

Success:

```http
200 OK
```

---

## 102.2 Close Loan Early

```http
POST /api/v1/loans/{loanId}/early-closure
```

Request:

```json
{
  "sourceAccountId": "account-456",
  "asOf": "2028-02-15",
  "servicingVersion": 0,
  "verificationChallengeId": "challenge-123"
}
```

Authentication:

- CUSTOMER
- Current-email OTP through the local/test customer account verification boundary

Start at `POST /api/v1/loans/{loanId}/early-closure/challenges` using `sourceAccountId`, `asOf`
and `servicingVersion` from the quote and selection. Verify at
`POST /api/v1/loans/{loanId}/early-closure/challenges/{challengeId}/verify` with those same values
and the string email `code`. Use the same `Idempotency-Key` throughout. A date or version mismatch
returns `409 STALE_LOAN_QUOTE`. The verified proof binds the computed settlement amount and components.

The backend recalculates the final closure amount inside the financial operation. It must not trust an amount previously displayed by the frontend.

Rules:

- Loan must be eligible for early closure.
- Source account must belong to the customer and be active/eligible.
- Required outstanding principal and applicable charges must be available.
- Future interest that would not have been earned is not charged.
- Applicable early-closure/prepayment charge is charged.
- All loan, account and accounting effects are committed atomically.
- The loan becomes closed only when the required financial settlement succeeds.

Full closure retains each original schedule row. Due and overdue installments settled by the closure
are `EARLY_SETTLED`. Future installments are `WAIVED`, with principal and any earned interest linked
to the settlement event. Ordinary paid installments retain `PAID`. All pending automatic slots are retired.

Idempotency:

Required.

The response contains `paymentReference`, `loanId`, `status`, `totalPaid`, `closedAt` and the
settlement components. An exact retry within 24 hours replays the committed response. A new request
against a closed loan returns `409 LOAN_ALREADY_CLOSED`. A stale date or
servicing version returns `409 STALE_LOAN_QUOTE` and requires a fresh quote.

Success:

```http
200 OK
```

Possible errors include:

- `LOAN_NOT_FOUND`
- `INVALID_PAYMENT_ACCOUNT`
- `ACCOUNT_NOT_ACTIVE`
- `INSUFFICIENT_FUNDS`
- `LOAN_ALREADY_CLOSED`
- `SECOND_FACTOR_REQUIRED`
- `INVALID_CHALLENGE`
- `CONCURRENT_LOAN_OPERATION`
- `IDEMPOTENCY_CONFLICT`

---

# 103. Automatic EMI Execution Boundary

Automatic EMI deduction is not initiated by the customer API.

The execution path is:

```text
EventBridge Scheduler / scheduled job trigger
                 ↓
          Lambda job handler
                 ↓
        Reload loan + EMI state
                 ↓
     Verify configured payment account
                 ↓
        Acquire valid state/lock
                 ↓
          Attempt deduction
              /      \
          success    failure
             ↓          ↓
          Paid      retry / policy
             \          /
              ↓        ↓
             Financial result
```

The scheduler is only a trigger. PostgreSQL remains authoritative.

The scheduled job accepts `{"type":"LOAN_COLLECTION"}`. It uses the frozen debit time and retry
dates. Each slot closes at India-local midnight and records one outcome. Unused elapsed slots are
recorded as missed windows. A later installment cannot collect while an earlier installment is unpaid.
On a missed deadline, the worker records the overdue fact, the frozen flat charge and any notification
requirement. Notification delivery is a separate integration.

The job must be idempotent and safe to retry.

A manual EMI payment that completes before an automatic retry must prevent the automatic retry from deducting the same EMI again.

The system must never fall back to another customer account just because the configured automatic-deduction account has insufficient funds.

Automatic EMI payment, account balance change, loan/EMI state change and required ledger entries are committed within the appropriate database transaction boundary.

Notification failures do not roll back a successful EMI payment.

---

# 104. Loan Financial Atomicity

Loan financial operations follow the existing transaction architecture.

For an operation that moves money, the required changes are committed together:

```text
Customer account balance
        +
Loan principal / outstanding state
        +
EMI state where applicable
        +
Branch financial position where applicable
        +
FinancialTransaction
        +
LedgerEntry records
```

Either the financial operation succeeds as one valid result or the database transaction is rolled back.

Permanent financial records are not edited to repair a failed later operation. Corrections use the existing compensating/reversal model.

---

# 105. Loan and EMI Error Codes

| Error code | Meaning |
|---|---|
| `LOAN_PRODUCT_NOT_FOUND` | Requested product does not exist |
| `LOAN_PRODUCT_NOT_AVAILABLE` | Product is not available for a new application |
| `LOAN_AMOUNT_OUT_OF_RANGE` | Requested amount is outside product policy |
| `LOAN_TENURE_OUT_OF_RANGE` | Requested tenure is outside product policy |
| `LOAN_NOT_ELIGIBLE` | Customer does not currently satisfy eligibility rules |
| `ACTIVE_LOAN_APPLICATION_EXISTS` | Another active application already exists where duplicates are blocked |
| `LOAN_APPLICATION_NOT_FOUND` | Application does not exist or is not visible to the caller |
| `LOAN_APPLICATION_NOT_CANCELLABLE` | Current application state does not permit cancellation |
| `LOAN_OFFER_NOT_AVAILABLE` | No active Manager-approved offer is awaiting customer action |
| `LOAN_OFFER_EXPIRED` | Customer offer passed its validity period |
| `LOAN_OFFER_ALREADY_DECIDED` | Offer has already been accepted or declined |
| `LOAN_NOT_FOUND` | Loan does not exist or is not visible to the caller |
| `LOAN_NOT_PAYABLE` | Loan cannot currently accept an EMI payment |
| `EMI_NOT_FOUND` | EMI does not belong to the specified loan or is not visible |
| `INVALID_ADVANCE_PAYMENT` | Requested advance-payment allocation is not valid |
| `LOAN_ALREADY_CLOSED` | Loan is already in its terminal closed state |
| `STALE_LOAN_QUOTE` | Business date or servicing version changed after quoting |
| `INVALID_PAYMENT_ACCOUNT` | Selected account cannot be used for this loan operation |
| `ACCOUNT_NOT_ACTIVE` | Selected source account is not currently active |
| `INSUFFICIENT_FUNDS` | Source account does not have sufficient funds |
| `CONCURRENT_LOAN_OPERATION` | Another conflicting loan operation won the state transition |
| `SECOND_FACTOR_REQUIRED` | Required strong authentication has not been completed |
| `INVALID_CHALLENGE` | Supplied authentication challenge is invalid or for another purpose |
| `IDEMPOTENCY_CONFLICT` | Same idempotency key was used with different request data |

Common validation, authorization and rate-limit errors remain available where a more specific loan error is not useful.

---

# 106. Loan and EMI Concurrency / Idempotency Rules

Important races include:

```text
Customer submits loan application
        VS
retry / duplicate submission

Manager approves loan
        VS
application expiry

Customer accepts Manager offer
        VS
offer expiry

Customer changes disbursement/payment account
        VS
final processing / automatic deduction

Manual EMI payment
        VS
automatic EMI retry

Two manual payments for the same EMI

Advance EMI payment
        VS
scheduled EMI deduction

Early closure
        VS
EMI deduction
```

The backend must permit only one valid conflicting state transition.

Financial operations use database transaction boundaries and the persistent idempotency record as the final integrity protection.

Redis may provide an early duplicate check but cannot be the final correctness mechanism.

Scheduled EMI processing must reload authoritative state from PostgreSQL before acting.

---

# 107. Loan API Summary

| Operation | Method | Endpoint | Auth | Result |
|---|---|---|---|---|
| List loan products | `GET` | `/api/v1/loan-products` | CUSTOMER | `200 OK` |
| Get loan product | `GET` | `/api/v1/loan-products/{productId}` | CUSTOMER | `200 OK` |
| Create loan application | `POST` | `/api/v1/loan-applications` | CUSTOMER | `201 Created` |
| List loan applications | `GET` | `/api/v1/loan-applications` | CUSTOMER | `200 OK` |
| Get loan application | `GET` | `/api/v1/loan-applications/{applicationId}` | CUSTOMER | `200 OK` |
| Cancel loan application | `POST` | `/api/v1/loan-applications/{applicationId}/cancellation` | CUSTOMER | `200 OK` |
| Accept/decline approved offer | `POST` | `/api/v1/loan-applications/{applicationId}/offer-acceptance` | CUSTOMER | `200 OK` |
| List loans | `GET` | `/api/v1/loans` | CUSTOMER | `200 OK` |
| Get loan | `GET` | `/api/v1/loans/{loanId}` | CUSTOMER | `200 OK` |
| Get loan summary | `GET` | `/api/v1/loans/{loanId}/summary` | CUSTOMER | `200 OK` |
| Change EMI payment account | `PUT` | `/api/v1/loans/{loanId}/emi-payment-account` | CUSTOMER | `200 OK` |
| List EMIs | `GET` | `/api/v1/loans/{loanId}/emis` | CUSTOMER | `200 OK` |
| Get EMI | `GET` | `/api/v1/loans/{loanId}/emis/{emiId}` | CUSTOMER | `200 OK` |
| Pay due/advance EMIs | `POST` | `/api/v1/loans/{loanId}/emi-payments` | CUSTOMER | `200 OK` |
| EMI payment history | `GET` | `/api/v1/loans/{loanId}/payments` | CUSTOMER | `200 OK` |
| Get early-closure quote | `GET` | `/api/v1/loans/{loanId}/early-closure-quote` | CUSTOMER | `200 OK` |
| Close loan early | `POST` | `/api/v1/loans/{loanId}/early-closure` | CUSTOMER | `200 OK` |

---

# 108. Manager API Scope and Branch Context

Manager APIs are branch-scoped.

A Manager may have more than one active branch assignment, but each request is evaluated against one selected branch context.

For the public API, the branch is represented explicitly in the path:

```text
/api/v1/manager/branches/{branchId}/...
```

This avoids relying on hidden application state for authorization and makes the branch scope visible in the API contract.

The backend must verify that:

- The authenticated user has the `MANAGER` role and an eligible current account and employee association.
- The branch's current Manager and active assignment both identify the authenticated employee.
- The branch is active for normal branch operations.
- The requested customer/account/request belongs to the selected branch context where the operation requires branch ownership.

A Manager's historical access to a branch does not remain valid after the assignment ends.
Manager branch reads use one authorization and data snapshot. State-changing
branch operations acquire the Manager, branch, and assignment locks before
doing protected work.

If a Manager changes the selected branch in the frontend, no new authentication is required, but subsequent requests use the new branch ID and are authorized again by the backend.

There is no combined cross-branch Manager work queue.

---

# 109. Manager API Principles

Manager APIs operate on branch work and review workflows rather than exposing unrestricted customer CRUD. The Manager can review or perform only the operations explicitly allowed by the business rules.

In particular, Manager APIs must not allow a Manager to:
- perform customer financial transfers as an administrator,
- directly edit a customer's Trust Score,
- bypass another required approval stage,
- access customers or accounts outside the Manager's current branch scope,
- continue using a closed branch,
- approve their own customer-side financial operation through Manager authority.

Where a request belongs to the branch rather than to a specific Manager, reassignment of the Manager does not change ownership of the pending work. The new Manager receives the existing pending work after taking over the branch.

## 109.1 List assigned branches

```http
GET /api/v1/manager/branches
```

Requires a currently eligible Manager bearer and direct organization HTTP
activation. The endpoint accepts no query parameters. It returns `200 OK` and
`Cache-Control: no-store` with active, currently assigned branches sorted by
branch code and branch ID. An eligible Manager with no assignments receives
`{"branches":[]}`. Each subsequent branch operation checks current account,
employee, branch and assignment state.

Anonymous or ineligible identities return `401 AUTHENTICATION_REQUIRED` or
`401 AUTHENTICATION_FAILED`, respectively. Wrong-role, disabled, and
cross-origin requests return `403 ACCESS_DENIED`.

Example:
```json
{
  "branches": [
    {
      "branchId": "branch-123",
      "branchCode": "BR001",
      "name": "Main Branch",
      "status": "ACTIVE"
    }
  ]
}
```


---

# 110. Manager Customer Search and Details APIs

Managers need branch-scoped customer lookup for branch operations and request review.

## 110.1 Search customers

```http
GET /api/v1/manager/branches/{branchId}/customers
```

All three customer reads require direct organization HTTP activation and an
eligible Manager bearer with a current assignment to this active branch. They
use one read-only snapshot and return `Cache-Control: no-store`. An unavailable
branch returns `403 ACCESS_DENIED`. A customer without a current account in the
selected branch returns `404 CUSTOMER_NOT_FOUND` on either drill-down.

Search accepts optional `q` with up to 100 Unicode characters, with surrounding
whitespace trimmed. Use a case-insensitive literal display-name prefix or the
exact case-sensitive customer login ID. Blank values and control characters
return `400 VALIDATION_FAILED`. `%`, `_`, and `!` are literal characters in a
name prefix. The default order is `displayName,asc` by case-insensitive display
name and customer ID. `displayName,desc` reverses both keys.

Use `page` (0–1000, default 0) and `pageSize` (1–100, default 20). Unknown,
repeated, or malformed parameters return `400 VALIDATION_FAILED`. Each customer
appears once and counts include only current accounts in this branch. An expired
suspension counts as active, and closed accounts and elapsed closure-cooling
accounts are excluded from discovery. `status` is the customer login account status.

Example response:

```json
{
  "items": [
    {
      "customerId": "cst_123",
      "displayName": "Arvind Dhakar",
      "userId": "customer123",
      "accountCount": 2,
      "activeAccountCount": 2,
      "status": "ACTIVE"
    }
  ],
  "page": 0,
  "pageSize": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

## 110.2 Get customer details

```http
GET /api/v1/manager/branches/{branchId}/customers/{customerId}
```

Returns `customer` with the search result fields, `accounts` with the same
summaries as §110.3, and `pendingRequests` with the selected branch's current,
unexpired review references. A reference contains `type`, `requestId`, `status`
and `detailPath`. A branch transfer appears only on the branch owning its
current approval stage, provided this customer also qualifies for discovery
there. Review routes enforce their own rules, including access when discovery
does not apply. Use §120 for posted activity.

## 110.3 Get customer accounts in branch

```http
GET /api/v1/manager/branches/{branchId}/customers/{customerId}/accounts
```

Returns an `accounts` array ordered by account ID. Each item contains
`accountId`, `accountType`, effective `status` and `maskedAccountNumber` such
as `****1234`. Both drill-downs reject query parameters.

---

# 111. Manager Profile-Change Review APIs

These routes require a Manager bearer token, the current assignment in an
active branch, and organization HTTP activation in direct `local` or `test`.
Responses include `Cache-Control: no-store`.

## 111.1 List profile-change requests

```http
GET /api/v1/manager/branches/{branchId}/profile-change-requests
```

The paged response includes request and customer references, type, status and
timestamps. Filters include `status` (`PENDING`, `APPROVED`, `REJECTED`),
`customerId`, `requestType` (`FULL_NAME`, `ADDRESS`, `FULL_NAME_AND_ADDRESS`),
`from` inclusive and `until` exclusive against `createdAt`. Use timestamps
with an offset. The default page is 0, the default size is 20, and the maximum
size is 100. Sort by `createdAt,desc` (default) or `createdAt,asc`. Pending
requests stop appearing at their deadline.

## 111.2 Get profile-change request

```http
GET /api/v1/manager/branches/{branchId}/profile-change-requests/{requestId}
```

The detail includes the proposed changes, submission reason and any decision
recorded for this request. The comparison snapshot stays internal. A request
outside the selected branch or an expired pending request returns
`404 PROFILE_CHANGE_REQUEST_NOT_FOUND`.

## 111.3 Approve profile change

```http
POST /api/v1/manager/branches/{branchId}/profile-change-requests/{requestId}/approval
Idempotency-Key: <key>
Content-Type: application/json
```

```json
{
  "decision": "APPROVE",
  "reason": "Verified the request"
}
```

Approval commits the requested fields, decision, audit and receipt together.
The backend rechecks the Manager assignment, live branch eligibility, pending
status, deadline and original values under lock. Changes to a reviewed field
return `409 CONCURRENT_PROFILE_CHANGE`. A request no longer eligible for a
decision returns `409 REQUEST_STATE_CONFLICT` or `404` if removed or rerouted.

## 111.4 Reject profile change

Use the same action endpoint with `REJECT` and a nonblank reason of at most
500 UTF-16 code units. The customer can read the rejection reason. Rejection
leaves the profile unchanged.

A decision returns `200 OK`. Retrying with the same key and payload replays
the decision within the receipt window for a currently authorized Manager
while the customer remains eligible in that branch. Reusing the key for
another decision or payload returns `409 IDEMPOTENCY_CONFLICT`.

When an account moves, a pending request remains in its original branch
while another eligible account remains there. If the last eligible account
moves, the request follows it. Consolidation transfers live requests to the
destination branch before the source closes. The request ID and deadline
remain the same in both paths.

---

# 112. Manager Account State APIs

Managers can perform the account state actions permitted by the requirements within their branch authority.

## 112.1 Suspend account

```http
POST /api/v1/manager/branches/{branchId}/accounts/{accountId}/suspension
```

Request:

```json
{
  "duration": {
    "value": 30,
    "unit": "DAYS"
  },
  "reason": "Repeated operational issue"
}
```

Both Manager routes require an `Idempotency-Key`. Suspension accepts whole
`HOURS` or `DAYS`. Successful responses return the account ID, lifecycle
status and applicable suspension deadline. Each state transition is audited.

Rules:

- The account must belong to the selected branch at the time of the operation.
- The fixed maximum suspension duration of 90 days is enforced by the backend.
- A reason is required.
- Required security checks are performed by the backend.
- The operation creates the required audit record.
- Local notification reconciliation creates the notice from the committed Manager suspension outcome.
- Manager suspension deletes unexpired outgoing schedules whose scheduled
  time is earlier than the suspension end. Incoming instructions remain
  with their senders.
- A linked credit-card automatic-payment source or an active loan EMI
  mandate blocks Manager suspension with `409 ACCOUNT_SUSPENSION_NOT_ALLOWED`.

If the account is already suspended, the API does not create a second active suspension. A conflict or idempotent repeat response is returned according to the common API policy.

## 112.2 Reactivate account

```http
POST /api/v1/manager/branches/{branchId}/accounts/{accountId}/reactivation
```

The backend verifies that the account is in a manager-reactivable state and belongs to the selected branch.

The operation is idempotent and safe against concurrent customer/scheduler state changes.

The stored lifecycle timestamps remain authoritative for scheduled operations.

---

# 113. Manager Account Closure Review APIs

Customer closure requests are reviewed by the Manager assigned to the account's current branch.
Manager actions also require local/test organization HTTP activation. Review
requires an `Idempotency-Key`. It returns the resulting request, including
the review timestamp and Manager ID. The optional reason is limited to
500 characters, as is the customer request reason. Retained replay keys
prevent duplicate actions. A resolved or expired request cannot be reviewed
again with a new key. Use `sort=createdAt,desc` or `sort=validTill,asc` for
the queue. Final closure reserves any default phone UPI still mapped to
the account and preserves the address for the customer.


## 113.1 List closure requests

```http
GET /api/v1/manager/branches/{branchId}/account-closure-requests
```

Supported filters:

```text
status
accountId
customerId
page
pageSize
sort
```

## 113.2 Get closure request

```http
GET /api/v1/manager/branches/{branchId}/account-closure-requests/{requestId}
```

## 113.3 Approve/reject closure request

```http
POST /api/v1/manager/branches/{branchId}/account-closure-requests/{requestId}/decision
```

Request:

```json
{
  "decision": "APPROVE",
  "reason": "Account satisfies closure conditions"
}
```

or:

```json
{
  "decision": "REJECT",
  "reason": "Outstanding obligation prevents closure"
}
```

Before approval, the backend rechecks the account's current financial and lifecycle conditions.

It must not rely only on the values observed when the customer originally submitted the request.

Approval moves the account into the closure cooling lifecycle and stores the exact cooling end time.

The cooling period initially uses the V1 90-day setting; the active policy at the time of approval applies to that newly created cooling period.

The API must not return a successful approval if the closure request has already expired, been cancelled, or been resolved by another valid action.

---

# 114. Manager Loan Application APIs

Loan applications belonging to a Manager's branch are reviewed through branch-scoped APIs.

## 114.1 List loan applications

```http
GET /api/v1/manager/branches/{branchId}/loan-applications
```

Requires a MANAGER bearer token with a current assignment to the selected active branch. Supports
`status`, `customerId`, `loanProductId`, inclusive `from` and exclusive `until` creation timestamps,
zero-based `page`, and `pageSize` from 1 to 100. The defaults are page 0 and 20 rows.
Use `createdAt,asc`, `createdAt,desc`, `validTill,asc`, or `validTill,desc` for `sort`.
The response contains `content`, `page`, `pageSize`, and `hasNext`.

## 114.2 Get loan application

```http
GET /api/v1/manager/branches/{branchId}/loan-applications/{applicationId}
```

The response includes the original application and frozen product terms, requested and revised EMI
previews, applicant name and ID, submitted age and Trust Score, current Trust Score, destination status
and last four digits when the destination belongs to the selected branch, and Manager review history.
An unavailable branch assignment returns `403 ACCESS_DENIED`. A request outside the authorized branch
returns `404 LOAN_APPLICATION_NOT_FOUND`. Manager reads use local organization and customer-account HTTP activation.

## 114.3 Review loan application

```http
POST /api/v1/manager/branches/{branchId}/loan-applications/{applicationId}/decision
```

Possible decisions include:

```text
APPROVE
APPROVE_WITH_DIFFERENT_AMOUNT
REJECT
```

Example:

```json
{
  "decision": "APPROVE_WITH_DIFFERENT_AMOUNT",
  "approvedAmount": 750000.00,
  "reason": "Approved within lending policy"
}
```

The backend validates the approved amount against the active bank policy and the application's current state.

If the Manager's approved amount differs from the requested amount, the application enters the customer offer-acceptance stage described by the loan API contract. When the customer accepts the offer before `validTill`, the backend automatically processes and disburses the loan without returning it to the Manager queue.

The Manager is not allowed to bypass the customer acceptance stage.

Ordinary approval disburses immediately in the decision transaction. The amount must equal the request.
A revised offer may be issued only if the branch can fund its gross principal at issuance. Issuing it
does not reserve or transfer funds. Rejection requires a nonblank, customer-safe reason and is
available before a destination is selected. For an ordinary approval or a revised offer that is
unaffordable at review, the API returns `409 INSUFFICIENT_BRANCH_FUNDS` and keeps `PENDING_REVIEW`.
The failed review receipt is replayed for the same key. After funds become available, submit a new
Manager decision with a new key. If branch funds are insufficient for disbursement, the Manager may
use the branch funding workflow. Funding receipt does not by itself approve or disburse a loan. An already accepted and unexpired final offer remains eligible for automatic processing when the required funds are available and all other business checks pass; it does not return to the Manager review queue.

Decision operations use `Idempotency-Key` and must be safe against application expiry, customer cancellation where permitted, and duplicate Manager submission.

---

# 115. Manager Credit-Card Application APIs

## 115.1 List credit-card applications

```http
GET /api/v1/manager/branches/{branchId}/credit-card-applications
```

Optional filters:

```text
status
customerId
from
until
page
pageSize
sort
```

## 115.2 Get application

```http
GET /api/v1/manager/branches/{branchId}/credit-card-applications/{applicationId}
```

## 115.3 Approve/reject application

```http
POST /api/v1/manager/branches/{branchId}/credit-card-applications/{applicationId}/decision
```

Request:

```json
{
  "decision": "APPROVE",
  "reason": "Application satisfies configured eligibility policy"
}
```

or:

```json
{
  "decision": "REJECT",
  "reason": "Application does not satisfy current eligibility policy"
}
```

The backend rechecks the application's current validity and eligibility before applying the decision.

A late or already-resolved application cannot be approved by retrying an old request.

---

# 116. Manager Card-Limit Request APIs


## 116.1 List debit-card limit requests

```http
GET /api/v1/manager/branches/{branchId}/debit-card-limit-requests
```

Returns debit-card limit requests requiring Manager review for cards whose linked accounts belong to the selected branch.

Supported filters can include:

```text
status
customerId
cardId
from
until
page
pageSize
sort
```

`from` is inclusive and `until` exclusive. Both are ISO-8601 timestamps.
`sort` accepts `createdAt,asc`, `createdAt,desc`, `validTill,asc` or
`validTill,desc`. The default is newest first. `pageSize` accepts 1–100.
Request statuses are `PENDING`, `APPROVED`, `REJECTED`, `EXPIRED` and
`INVALIDATED`. `branchId` reflects the current branch. `submittedBranchId`
and `reviewedBranchId` record the historical branches.

## 116.2 Get debit-card limit request

```http
GET /api/v1/manager/branches/{branchId}/debit-card-limit-requests/{requestId}
```

The Manager can access the request only within the selected branch scope.

The response contains `requestId`, `cardId`, `accountId`, `customerId`,
`branchId`, `submittedBranchId`, `limitType`, `previousLimit`,
`requestedLimit`, `approvedLimit`, `status`, `createdAt`, `validTill`,
`reviewedBy`, `reviewedBranchId`, `reviewedAt` and `reviewReason`.
Decision fields are populated after review as applicable.

## 116.3 Approve or reject debit-card limit request

```http
POST /api/v1/manager/branches/{branchId}/debit-card-limit-requests/{requestId}/decision
```

Example:

```json
{
  "decision": "APPROVE",
  "approvedLimit": 100000.00,
  "reason": "Limit increase approved within policy"
}
```

Approval requires a pending request before `validTill`, an active card and
an eligible account. Both the requested limit and the approved limit must
satisfy current policy. The approved amount must exceed the effective
amount and be no greater than the requested amount. Rejections omit
`approvedLimit`. Resolved requests return `409 REQUEST_ALREADY_RESOLVED`
and expired requests return `409 REQUEST_ALREADY_EXPIRED`.

The operation uses `Idempotency-Key`.


## 116.4 List credit-card limit requests

```http
GET /api/v1/manager/branches/{branchId}/card-limit-requests
```

Credit-card limit increase requests are reviewed by the Manager.

## 116.5 Get credit-card limit request

```http
GET /api/v1/manager/branches/{branchId}/card-limit-requests/{requestId}
```

## 116.6 Approve/reject credit-card limit request

```http
POST /api/v1/manager/branches/{branchId}/card-limit-requests/{requestId}/decision
```

Example approval:

```json
{
  "decision": "APPROVE",
  "approvedLimit": 250000.00,
  "reason": "Limit increase approved within policy"
}
```

The backend validates the approved limit against the active policy and the existing credit-card state.

Only one active card-limit request per credit card is allowed.

A request that has expired, been resolved, or been superseded cannot be approved through a duplicate submission.

---

# 117. Manager Branch-Transfer Approval APIs

Branch transfer is an account-level workflow with two different branch approvals.

```text
Source branch Manager
        ↓
Destination branch Manager
        ↓
Both approved
        ↓
Scheduled execution
```

The API uses the selected branch context so the same request can be visible to the appropriate source or destination branch Manager without giving either Manager unrelated bank-wide access.

## 117.1 List branch-transfer requests

```http
GET /api/v1/manager/branches/{branchId}/branch-transfer-requests
```

The result contains unexpired requests for which the selected branch is
currently responsible. It accepts the same paging and filters as the
customer list.

## 117.2 Get branch-transfer request

```http
GET /api/v1/manager/branches/{branchId}/branch-transfer-requests/{requestId}
```

## 117.3 Approve/reject current branch stage

```http
POST /api/v1/manager/branches/{branchId}/branch-transfer-requests/{requestId}/decision
```

Request:

```json
{
  "decision": "APPROVE",
  "reason": "Transfer approved"
}
```

Send an `Idempotency-Key` with each decision. The transaction verifies the
current assignment for the selected branch. A retry can retrieve the saved
decision receipt only in the authorized assignment. The request reason is
optional. `REJECT` requires a plain-text reason of at most 500 characters.

A Manager can approve only the stage belonging to the selected branch.

The source branch Manager cannot approve the destination branch stage, and vice versa.

If the Manager who approved the source later takes over the destination,
the destination approval returns `409 BRANCH_TRANSFER_SHARED_MANAGER` until
another Manager takes responsibility or the request expires. Replacement
preserves the first approval. If either stage rejects the request, the
transfer ends without migration.

Once both approvals are complete and the execution is scheduled, normal customer cancellation/editing is no longer allowed.

The second approval saves `SCHEDULED` and a `scheduledAt` timestamp at the
next 02:00 Asia/Kolkata opening. The worker can execute during 02:00–04:00,
with 04:00 excluded. A missed window is auditable and updates `scheduledAt`
to the next opening. `COMPLETED` means the new routing and any deposit
posting committed together. `FAILED` means an eligibility conflict ended
the workflow and the customer can submit a fresh request.

After a move, use the new branch IFSC with the existing account number.
Saved beneficiaries resolve the new IFSC from their original account ID.
An unused proof bound to the former routing must be verified again.

The local notification worker reconciles committed branch-transfer decisions
and terminal results. See [Notification Architecture](architecture.md#13-notification-architecture).

---

# 118. Manager Funding Request APIs

The direct local and test API uses a Manager bearer token, the Organization HTTP
switch, and the Manager's current active assignment to the selected branch.
The request and its history stay with the branch when the Manager is replaced.

## 118.1 Create funding request

```http
POST /api/v1/manager/branches/{branchId}/funding-requests
Idempotency-Key: <unique-key>
```

Request:

```json
{
  "requestedAmount": 500000.00,
  "reason": "Additional lending capacity required"
}
```

Rules:

- The request belongs to the selected branch. Send a positive exact INR amount and an optional reason.
  A provided reason is trimmed and must contain 1–500 characters without control characters.
- The current `branchFundingPolicy` limits apply. The simulation defaults are ₹0.01 and ₹1,00,00,000,
  inclusive. The original requested amount and policy version are retained.
- Central capacity is checked at approval. A request can be created with no available central funds.
- Only one active funding request is allowed for a branch.
- The Manager does not decide the final funding amount.
- Admin approval is required before Branch Funds increase.
- Funding is not automatically tied to a particular loan.
- Receiving funding does not automatically approve or disburse a pending loan.

Returns `201 Created` with the request UUID, branch UUID, requested amount,
currency, normalized reason, `PENDING` status, policy version and creation time.
The same Manager, key and normalized submission replay the creation response for
24 hours, while the Manager remains assigned. A changed payload, expired key
or existing pending request returns `409 Conflict`. A valid amount outside the
current policy returns `422 Unprocessable Content`. Use a new key for a new
request after resolution.

## 118.2 List funding requests

```http
GET /api/v1/manager/branches/{branchId}/funding-requests
```

Supports `status` (`PENDING`, `APPROVED` or `REJECTED`), inclusive business dates
`from` and `to` in Asia/Kolkata, `page` (0–1000), `pageSize` (1–100, default 20)
and `sort=createdAt,asc` or `sort=createdAt,desc` (default). Sorting breaks ties
by request UUID in the same direction. The response contains `items`, `page`,
`pageSize`, `totalElements` and `totalPages`.

## 118.3 Get funding request

```http
GET /api/v1/manager/branches/{branchId}/funding-requests/{requestId}
```

The Manager can see the request's status and approved amount when available.
A branch outside the Manager's active scope returns `403 Forbidden`. A request
outside the selected authorized branch returns `404 Not Found`. Responses use
`Cache-Control: no-store`.

Admin approval/rejection is defined in the Admin API section, not in the Manager contract.

---

# 119. Manager Branch Financial APIs

Managers may view the financial information allowed for their selected branch.

## 119.1 Branch financial position

```http
GET /api/v1/manager/branches/{branchId}/financial-position
```

Requires the selected branch's current Manager bearer and direct organization
HTTP activation. Returns `branchId`, `currency` (`INR`), `branchFunds`,
`customerDepositPosition`, and UTC `financialPositionAt`. Branch Funds come
from the branch's funding ledger asset. Customer deposits come from the
branch's deposit position. `financialPositionAt` is the latest update time of
those two positions. The endpoint accepts no query parameters and returns
`Cache-Control: no-store`.

## 119.2 Branch financial movement history

```http
GET /api/v1/manager/branches/{branchId}/financial-movements
```

Use the selected branch's current Manager bearer with direct local or test
Organization HTTP activation. The API returns committed movement snapshots for
Branch Funds and Customer Deposit Position, including opening allocations and
approved funding. The funding grant uses movement type `BRANCH_FUNDING_APPROVAL`
and direction `INCREASE`.

Filters are inclusive business dates `from` and `until` in Asia/Kolkata and
optional `movementType` matching a branch financial event. Use `page` (0–1000),
`pageSize` (1–100, default 20), and `sort=transactionAt,desc` (default) or
`sort=transactionAt,asc`. Movement UUID breaks timestamp ties in the same
direction. Each item includes the transaction reference, movement type,
position type, direction, amount, previous and resulting positions, and UTC
transaction time. This history contains branch-level financial movements.

---

# 120. Manager Branch Customer Activity APIs

```http
GET /api/v1/manager/branches/{branchId}/customer-activity
```

Requires the same direct organization HTTP activation and current branch scope
as §110. Returns the same page envelope and cache policy. Optional filters are
`customerId`, `accountId`, `activityType`, `from`, `until`, `page`, `pageSize`,
and `sort`. Use the paging bounds from §110.1. `from` and `until` are inclusive
Asia/Kolkata dates (`YYYY-MM-DD`). The default `transactionAt,desc` orders by
transaction instant and effect ID, with `transactionAt,asc` reversing both
keys. Unknown, repeated, or malformed parameters return `400 VALIDATION_FAILED`.
Valid customer and account filters with no matching in-branch activity return
an empty page.

Supported types are `ACCOUNT_INITIAL_FUNDING`, `ACCOUNT_TRANSFER`,
`DEBIT_CARD_PURCHASE`, `CREDIT_CARD_PAYMENT`, `CREDIT_CARD_CREDIT_SETTLEMENT`,
`LOAN_DISBURSEMENT`, and `LOAN_PAYMENT`. Each row is one posted deposit account
effect with `activityId`, `transactionReference`, `activityType`, `customerId`,
`accountId`, `maskedAccountNumber`, `direction` (`DEBIT` or `CREDIT`), exact
`amount` in INR, and UTC `transactionAt`. Two local sides of a transfer appear
as distinct rows. The view omits counterparties, remarks, raw account numbers,
failed attempts, card-only events, and branch operations such as relocation.

An effect retains its posting branch after account relocation or closure. A
currently assigned Manager can see the selected active branch's own historical
effects even if the account no longer appears in customer discovery. A branch
closure or Manager reassignment ends that branch access. Branch-level movement
history remains available through §119.2 with its own scope and response.

---

# 121. Manager Work Queue API

## 121.1 Work queue

```http
GET /api/v1/manager/branches/{branchId}/work-queue
```

Requires direct organization HTTP activation and a current assignment to the
selected active branch. The queue uses the live review records, routing and
deadlines. It includes decisions still owned by the branch, even when specific
approval checks can prevent approval. Profile-change and debit-limit decisions
also require their current review eligibility. The response uses
`Cache-Control: no-store`.

Use optional `type`, `page` (0–1000, default 0), and `pageSize` (1–100, default
20). The allowed types are `ACCOUNT_CLOSURE`, `BRANCH_TRANSFER`,
`CREDIT_CARD_APPLICATION`, `CREDIT_CARD_LIMIT`, `DEBIT_CARD_LIMIT`,
`LOAN_APPLICATION`, and `PROFILE_CHANGE`. The fixed order is oldest `createdAt`
first, then type and request ID. Unknown, repeated, or malformed parameters
return `400 VALIDATION_FAILED`.

The page returns `items`, `page`, `pageSize`, `totalElements`, `totalPages`,
`totalPending`, and `countsByType`. `totalElements` and `totalPages` reflect the
filter. `totalPending` and `countsByType` always describe the selected branch's
full queue and include zero counts. An item contains `type`, `requestId`,
`branchId`, `customerId`, `status`, `createdAt`, `validTill`, and `detailPath`.
The status distinguishes source and destination transfer approvals. The item
and its link move to the branch owning the next decision after source approval.
Use the existing review endpoints to open or resolve requests. Review links
for account, loan and card workflows also require the existing account HTTP
activation. Admin funding decisions, customer offer responses, scheduled
execution and expired or settled work are excluded.

The Manager queue, dashboard preview, and customer detail use a PostgreSQL
cutoff for closure requests. Each response uses the same cutoff for its rows
and totals. A closure request is excluded at its deadline.

## 121.2 Branch dashboard

```http
GET /api/v1/manager/branches/{branchId}/dashboard
```

Uses the same activation, scope and cache policy and accepts no query
parameters. `branch` identifies the selected branch. `asOf` is the UTC instant
from the application clock. `totalPending`, `countsByType`, and `workQueue` match the
queue's branch totals and first three available rows. `financialPosition`
matches §119.1. `recentMovements` contains up to five rows from §119.2, newest
first. `workQueuePath` and `financialMovementsPath` link to the full lists.
Empty previews use arrays and zero counts. All data in the response comes from
one read-only database snapshot.

---

# 122. Manager Notification Boundary

Managers use the shared notification endpoints defined in Sections 144–149. The backend returns only notifications belonging to the authenticated Manager and applies the same ownership and read-state rules used for other roles. Manager-specific duplicate notification endpoints are not added.

Notification operations do not control financial success and do not roll back completed Manager business actions.

---

# 123. Manager API Error Cases

In addition to the common API error model, Manager endpoints use business-specific conflict/authorization responses where appropriate.

Common cases include:

```text
403 MANAGER_ROLE_REQUIRED
403 BRANCH_ACCESS_DENIED
404 BRANCH_NOT_FOUND
404 RESOURCE_NOT_FOUND_IN_BRANCH_SCOPE
409 REQUEST_ALREADY_RESOLVED
409 REQUEST_ALREADY_EXPIRED
409 REQUEST_STAGE_NOT_OWNED_BY_MANAGER
409 BRANCH_NOT_ACTIVE
409 ACCOUNT_NOT_IN_BRANCH
409 FUNDING_REQUEST_ALREADY_EXISTS
409 CREDIT_CARD_LIMIT_REQUEST_ALREADY_EXISTS
422 INVALID_DECISION
422 INVALID_APPROVED_AMOUNT
422 INVALID_SUSPENSION_DURATION
```

The API should avoid revealing whether a resource exists in another branch when doing so would disclose information outside the Manager's authorized scope. The implementation may therefore return a scoped `404` rather than a branch-access-specific response for some lookups.

---

# 124. Manager Concurrency and Idempotency

Manager workflows are concurrency-sensitive because multiple events can target the same request.

Typical races include:

```text
Manager approve closure
        VS
Customer cancels closure

Manager approve loan
        VS
Application expires

Source Manager approve transfer
        VS
Request becomes invalid

Destination Manager approve transfer
        VS
Source Manager rejects/cancels

Manager suspend account
        VS
Customer changes account state

Two Manager submissions for the same request
```

The backend must permit only one valid conflicting transition.

Critical Manager state-changing actions should use:

```http
Idempotency-Key: <unique-key>
```

The persistent database idempotency record is the final duplicate guard.

Redis may provide an early duplicate check but cannot be the only protection.

A repeated request with the same idempotency key must not create a second approval, second suspension, second funding request, second financial effect or any other duplicate business action.

---

# 125. Manager Financial Safety Boundary

Manager APIs that review financial applications are not financial execution APIs unless the requirements explicitly make the Manager action itself a financial operation.

For example:

```text
Manager approves loan
        ↓
Customer/loan workflow continues
        ↓
Final disbursement service
        ↓
FinancialTransaction + ledger movement
```

Approval should not directly mutate customer balances unless the specific business rule defines that operation as the disbursement step itself.

For branch funding:

```text
Manager submits funding request
        ↓
Admin approval
        ↓
Financial funding operation
```

The API boundary therefore keeps workflow approval separate from the later financial movement whenever the requirements define separate stages.

All actual financial movements continue to use the established transaction and double-entry accounting rules.

---

# 126. Manager Audit Requirements

The following Manager operations create audit records as required:

- Sensitive customer profile-change decisions
- Account suspension/reactivation performed by Manager
- Account closure approval/rejection
- Loan application decisions
- Credit-card application decisions
- Credit-card limit decisions
- Branch-transfer approval/rejection
- Funding request creation and other controlled actions
- Other security-sensitive or business-critical Manager operations

The audit record identifies the acting employee, role, branch context, action, affected entity, timestamp and reason/details where appropriate.

Application logs and audit records remain separate.

A Manager cannot modify or delete the audit record through normal business APIs.

---

# 127. Manager API Summary

| Operation | Method | Endpoint | Scope | Result |
|---|---|---|---|---|
| Assigned branches | `GET` | `/api/v1/manager/branches` | Manager | `200 OK` |
| Search customers | `GET` | `/api/v1/manager/branches/{branchId}/customers` | Selected branch | `200 OK` |
| Customer details | `GET` | `/api/v1/manager/branches/{branchId}/customers/{customerId}` | Selected branch | `200 OK` |
| Customer accounts | `GET` | `/api/v1/manager/branches/{branchId}/customers/{customerId}/accounts` | Selected branch | `200 OK` |
| Profile-change requests | `GET` | `/api/v1/manager/branches/{branchId}/profile-change-requests` | Selected branch | `200 OK` |
| Profile-change details | `GET` | `/api/v1/manager/branches/{branchId}/profile-change-requests/{requestId}` | Selected branch | `200 OK` |
| Profile-change decision | `POST` | `/api/v1/manager/branches/{branchId}/profile-change-requests/{requestId}/approval` | Selected branch | `200 OK` |
| Suspend account | `POST` | `/api/v1/manager/branches/{branchId}/accounts/{accountId}/suspension` | Account branch | `200 OK` |
| Reactivate account | `POST` | `/api/v1/manager/branches/{branchId}/accounts/{accountId}/reactivation` | Account branch | `200 OK` |
| Closure requests | `GET` | `/api/v1/manager/branches/{branchId}/account-closure-requests` | Selected branch | `200 OK` |
| Closure details | `GET` | `/api/v1/manager/branches/{branchId}/account-closure-requests/{requestId}` | Selected branch | `200 OK` |
| Closure decision | `POST` | `/api/v1/manager/branches/{branchId}/account-closure-requests/{requestId}/decision` | Selected branch | `200 OK` |
| Loan applications | `GET` | `/api/v1/manager/branches/{branchId}/loan-applications` | Selected branch | `200 OK` |
| Loan application details | `GET` | `/api/v1/manager/branches/{branchId}/loan-applications/{applicationId}` | Selected branch | `200 OK` |
| Loan decision | `POST` | `/api/v1/manager/branches/{branchId}/loan-applications/{applicationId}/decision` | Selected branch | `200 OK` |
| Credit-card applications | `GET` | `/api/v1/manager/branches/{branchId}/credit-card-applications` | Selected branch | `200 OK` |
| Credit-card application details | `GET` | `/api/v1/manager/branches/{branchId}/credit-card-applications/{applicationId}` | Selected branch | `200 OK` |
| Credit-card application decision | `POST` | `/api/v1/manager/branches/{branchId}/credit-card-applications/{applicationId}/decision` | Selected branch | `200 OK` |
| Debit-card limit requests | `GET` | `/api/v1/manager/branches/{branchId}/debit-card-limit-requests` | Selected branch | `200 OK` |
| Debit-card limit request details | `GET` | `/api/v1/manager/branches/{branchId}/debit-card-limit-requests/{requestId}` | Selected branch | `200 OK` |
| Debit-card limit decision | `POST` | `/api/v1/manager/branches/{branchId}/debit-card-limit-requests/{requestId}/decision` | Selected branch | `200 OK` |
| Card-limit requests | `GET` | `/api/v1/manager/branches/{branchId}/card-limit-requests` | Selected branch | `200 OK` |
| Card-limit details | `GET` | `/api/v1/manager/branches/{branchId}/card-limit-requests/{requestId}` | Selected branch | `200 OK` |
| Card-limit decision | `POST` | `/api/v1/manager/branches/{branchId}/card-limit-requests/{requestId}/decision` | Selected branch | `200 OK` |
| Branch-transfer requests | `GET` | `/api/v1/manager/branches/{branchId}/branch-transfer-requests` | Approval stage | `200 OK` |
| Branch-transfer details | `GET` | `/api/v1/manager/branches/{branchId}/branch-transfer-requests/{requestId}` | Approval stage | `200 OK` |
| Branch-transfer decision | `POST` | `/api/v1/manager/branches/{branchId}/branch-transfer-requests/{requestId}/decision` | Approval stage | `200 OK` |
| Create funding request | `POST` | `/api/v1/manager/branches/{branchId}/funding-requests` | Selected branch | `201 Created` |
| List funding requests | `GET` | `/api/v1/manager/branches/{branchId}/funding-requests` | Selected branch | `200 OK` |
| Funding request details | `GET` | `/api/v1/manager/branches/{branchId}/funding-requests/{requestId}` | Selected branch | `200 OK` |
| Branch financial position | `GET` | `/api/v1/manager/branches/{branchId}/financial-position` | Selected branch | `200 OK` |
| Branch financial movements | `GET` | `/api/v1/manager/branches/{branchId}/financial-movements` | Selected branch | `200 OK` |
| Branch customer activity | `GET` | `/api/v1/manager/branches/{branchId}/customer-activity` | Selected branch | `200 OK` |
| Manager work queue | `GET` | `/api/v1/manager/branches/{branchId}/work-queue` | Selected branch | `200 OK` |
| Manager dashboard | `GET` | `/api/v1/manager/branches/{branchId}/dashboard` | Selected branch | `200 OK` |

---

# 128. Admin APIs

Admin APIs provide bank-wide operational control.

The Admin role is broader than the Manager role, but it is not a shortcut into ordinary customer operations.

Admin APIs are used for:

- Branch management
- Manager/employee management
- Central Ledger operations
- Branch funding decisions
- Bank-wide financial dashboards
- Bank policy/configuration management
- Administrative audit access and export

Admin does **not** directly perform normal customer banking actions such as:

- Editing an individual customer's profile
- Performing a customer's transfer
- Manually changing a customer's Trust Score
- Acting as a customer
- Approving a Manager-owned customer workflow unless an explicit Admin override is later introduced as a separate product rule

The backend remains authoritative for all Admin permissions.

---

# 129. Admin Authorization Boundary

All Admin endpoints require an authenticated Admin identity.

The frontend may display Admin screens only to Admin users, but that is not an authorization mechanism.

Every Admin request must be authorized by the backend.

```text
Authenticated user
        ↓
Role = ADMIN
        ↓
Permission check
        ↓
Admin API
```

Admin access is bank-wide within the capabilities explicitly defined by the requirements.

Admin APIs must not inherit customer or Manager permissions accidentally. A shared authentication mechanism may identify the user, but authorization is evaluated according to the Admin capability being requested.

Sensitive Admin state-changing operations must create an audit record.

---

# 130. Admin Branch APIs

Admin owns the bank-wide branch lifecycle.

The implemented organization reads and branch PATCH use the same eligible Admin
bearer, same-origin and direct local/test activation as branch creation. They
return `200 OK` with `Cache-Control: no-store`. Paginated reads use `items`,
`page`, `pageSize`, `totalElements`, and `totalPages`. Pagination is zero-based,
with a default page size of 20 and a maximum of 100. Responses include the total
for the applied filters. An out-of-range page returns an empty `items` array.

Invalid identifiers and unknown, repeated, or malformed parameters produce
`400 VALIDATION_FAILED`. A missing resource returns `404 BRANCH_NOT_FOUND` or
`404 MANAGER_NOT_FOUND` as applicable. Anonymous and ineligible Admin
credentials return `401`. Wrong-role, disabled, and cross-origin requests
return `403 ACCESS_DENIED`.

## 130.1 List branches

```http
GET /api/v1/admin/branches
```

In addition to pagination, accepts `status` (`ACTIVE`, `INACTIVE`, `CLOSED`),
`q` (a case-insensitive literal substring of the branch code or name, up to
100 characters after trimming), and `sort=field,asc|desc`. Allowed sort
fields are `branchCode`, `name`, `status`, `createdAt`, and `updatedAt`.
The default is `branchCode,asc`. Branch ID breaks ties in the chosen direction.
Entries use the detail response shape below.

---

## 130.2 Branch details

```http
GET /api/v1/admin/branches/{branchId}
```

Returns the branch object below. The endpoint accepts no query parameters.
`currentManager` can be null. Monetary values are exact INR amounts.
`financialPositionAt` is the more recent of the funding asset and deposit
position update timestamps.

```json
{
  "branchId": "6f289b24-b450-48f0-bd1c-bc71b55381f4",
  "branchCode": "BR001",
  "name": "Central Branch",
  "location": { "address": "100 Main Road" },
  "status": "ACTIVE",
  "currentManager": {
    "managerId": "d55861c2-6cd9-4cdf-8b6d-81858ccf2ab2",
    "employeeNumber": "E100",
    "fullName": "Branch Manager",
    "employeeStatus": "ACTIVE"
  },
  "branchFunds": 2500.00,
  "customerDepositPosition": 0.00,
  "createdAt": "2026-12-10T12:00:00Z",
  "updatedAt": "2026-12-10T12:00:00Z",
  "financialPositionAt": "2026-12-10T12:00:00Z"
}
```

---

## 130.3 Create branch

Implemented for direct `local` and `test` profiles with JWT,
`apexbank.organization.http-enabled=true`, and
`server.forward-headers-strategy=none`. An eligible Admin bearer and exactly
one valid `Idempotency-Key` are required. Browser requests must be same-origin.

```http
POST /api/v1/admin/branches
Content-Type: application/json
Idempotency-Key: <unique-key>
```

Example request:

```json
{
  "branchCode": "BR001",
  "name": "Central Branch",
  "location": {
    "address": "..."
  },
  "managerId": "..."
}
```

The body accepts exactly the four fields shown, with `address` as the only
field in `location`. The server strips outer whitespace from the branch code,
name, and address, and uppercases the branch code. Codes contain 1–32 ASCII
letters, digits, hyphens, or underscores and begin with a letter or digit.
The name and address must be nonblank and at most 150 and 255 characters,
respectively. The Manager ID is an employee UUID. Query parameters, duplicate
or unknown fields, and JSON bodies over 8,192 bytes are rejected.

Business rules:

- Branch code must be unique and immutable after creation.
- An active branch must have exactly one Manager.
- The selected Manager must be eligible for branch assignment.
- Initial Branch Funds come from the Central Ledger.
- Initial funding uses the Admin configuration applicable to new branches.
- Branch creation, Manager assignment and initial funding must not leave a partially created branch.
- The financial movement is recorded permanently.
- The operation is audited.

Because branch creation includes financial movement, the entire business operation must be atomic from the application's point of view.

Returns `201 Created` and `Cache-Control: no-store` after commit.

```json
{
  "branchId": "6f289b24-b450-48f0-bd1c-bc71b55381f4",
  "branchCode": "BR001",
  "name": "Central Branch",
  "location": { "address": "100 Main Road" },
  "managerId": "d55861c2-6cd9-4cdf-8b6d-81858ccf2ab2",
  "status": "ACTIVE",
  "initialBranchFunds": 2500.00,
  "customerDepositPosition": 0.00,
  "fundingTransactionReference": "FT-9b5d9bdd-7bdd-4d7c-9b4e-3272270716db",
  "createdAt": "2026-12-10T12:00:00Z"
}
```

Retention is configured explicitly through
`apexbank.organization.branch-creation-retention`. The key is scoped to the
Admin and branch creation. A matching retained request returns the original
`201` response, including its initial Manager, profile and funding amount,
even after changes to the funding policy, branch or ledger.

| Status | Code |
| --- | --- |
| 400 | `VALIDATION_FAILED` for invalid input or idempotency header |
| 401 | `AUTHENTICATION_REQUIRED` or `AUTHENTICATION_FAILED` |
| 403 | `ACCESS_DENIED` for an unauthorized role, disabled route, or cross-origin request |
| 409 | `BRANCH_CODE_CONFLICT`, `IDEMPOTENCY_CONFLICT`, or `INSUFFICIENT_CENTRAL_LEDGER_FUNDS` |
| 422 | `MANAGER_NOT_ELIGIBLE` |
| 503 | `BRANCH_FUNDING_POLICY_UNAVAILABLE` or `BRANCH_CREATION_UNAVAILABLE` |

---

## 130.4 Update branch operational details

```http
PATCH /api/v1/admin/branches/{branchId}
```

Send `Content-Type: application/json` and one or both of `name` and
`location`. The only accepted member of `location` is `address`.
Omitted fields retain their values. Supplied values must be nonblank strings,
with no control characters, up to 150 characters for the name and 255 for the
address after trimming. Empty objects, explicit nulls, protected or duplicate
fields, query parameters, and bodies over 8,192 bytes return `400 VALIDATION_FAILED`.

```json
{
  "name": "Central Branch",
  "location": { "address": "102 Main Road" }
}
```

Returns the branch detail object. A material change records one
`BRANCH_DETAILS_UPDATED` audit event containing the previous and updated
operational details. An equivalent normalized patch returns the current object
without a new event or timestamp change.

---

## 130.5 Current Manager

```http
GET /api/v1/admin/branches/{branchId}/manager
```

Returns `{"currentManager": ...}` with the Manager summary from the branch
detail contract. The value can be null for a closed or inactive branch.
The endpoint accepts no query parameters.

---

## 130.6 Assign or replace Manager

```http
POST /api/v1/admin/branches/{branchId}/manager
```

Example request:

```json
{
  "managerId": "...",
  "reason": "Manager replacement"
}
```

Business rules:

- The selected Manager must be eligible for the assignment.
- The branch must not become managerless while active.
- Current Manager reference and historical assignment record must be updated atomically.
- Existing pending branch work remains with the branch.
- The previous Manager loses access to the branch immediately after replacement.
- Historical assignment remains available.
- The operation is audited.

The endpoint uses the same Admin bearer, same-origin and direct local/test
activation as branch creation. The body accepts exactly `managerId` and
`reason`. The reason is trimmed and must be nonblank, at most 500 characters,
and free of control characters. The target is the Manager's employee UUID.

Returns `200 OK` with `Cache-Control: no-store` and the fields `branchId`,
`managerId`, `assignmentId`, `assignedAt`, and `changed`. Repeating the
assignment for the currently eligible Manager returns the current assignment
with `changed: false`. No new history, audit event or deadline is created for
that repeat. Successful replacement schedules the outgoing Manager only if
they lose their final active branch. It cancels an unexpired deadline for the
incoming Manager as part of the same transaction.

| Status | Code |
| --- | --- |
| 400 | `VALIDATION_FAILED` |
| 401 | `AUTHENTICATION_REQUIRED` or `AUTHENTICATION_FAILED` |
| 403 | `ACCESS_DENIED` |
| 404 | `BRANCH_NOT_FOUND` |
| 409 | `BRANCH_NOT_ACTIVE` or `BRANCH_ASSIGNMENT_CHANGED` |
| 422 | `MANAGER_NOT_ELIGIBLE` |
| 503 | `MANAGER_DEACTIVATION_POLICY_UNAVAILABLE` or `MANAGER_REPLACEMENT_UNAVAILABLE` |

---

## 130.7 Manager assignment history

```http
GET /api/v1/admin/branches/{branchId}/manager-assignments
```

Returns a page of assignments with `assignmentId`, `manager` (the Manager
summary from branch detail), `status`, `assignedAt`, and nullable `endedAt`.
The optional `status` filter accepts `ACTIVE` or `ENDED`. The `sort`
parameter accepts `assignedAt,asc|desc` or `endedAt,asc|desc`.
The default is `assignedAt,desc`. Null dates sort last, and assignment ID
breaks ties in the chosen direction.

---

## 130.8 Branch decommissioning

```http
POST /api/v1/admin/branches/{branchId}/decommission
Authorization: Bearer <admin-access-token>
Idempotency-Key: <unique-key>
Content-Type: application/json
```

```json
{
  "destinationBranchId": "a5920d5c-3778-4246-9ffb-5ff6d304ec29",
  "reason": "Branch consolidation"
}
```

Requires an eligible Admin and the direct local/test organization HTTP
activation. The reason is trimmed, must be nonblank and permits at most 500
characters without control characters. The source and destination must be
distinct and active. The destination must have an eligible current Manager.
An Admin must resolve pending source funding through the funding API and
open individual transfers involving the source must be resolved through
their normal lifecycle.

Returns `202 Accepted`, `Cache-Control: no-store` and a `Location` of
`/api/v1/admin/branches/{branchId}/decommission/{operationId}`. The body
contains `operationId`, `sourceBranchId`, `destinationBranchId`,
`scheduledAt` and `status: "SCHEDULED"`. The initial scheduled time is
the next 02:00 Asia/Kolkata window opening. Within the 24-hour receipt
retention period, the same eligible Admin and normalized request return
the original acceptance. Reusing the key for different input returns
`409 IDEMPOTENCY_CONFLICT`. Use the status resource for the current
operation state.

```http
GET /api/v1/admin/branches/{branchId}/decommission/{operationId}
Authorization: Bearer <admin-access-token>
```

An eligible Admin can read this resource after closure. It returns the
current scheduled time, status, timestamps, attempt count, safe outcome
code when applicable and settlement event IDs when present. States are
`SCHEDULED`, `PROCESSING`, `BLOCKED`, `FAILED` and `COMPLETED`.
`COMPLETED` means settlement, account and servicing migration, and branch
closure committed together. Worker attempts use 02:00–04:00 Asia/Kolkata
and defer a missed slot. A terminal failure releases the source and destination
for a corrected request with a new key. The worker checks the original
Admin's current eligibility before moving a branch.
The operation ID is scoped to its source branch and the response is
non-cacheable. A missing or mismatched operation returns 404.

A branch can participate in only one outstanding consolidation. New
account openings, funding requests and individual transfers involving the
source are unavailable while the reservation is held. An opening at a
reserved or closed source returns `409 BRANCH_NOT_AVAILABLE`. Otherwise
eligible destination operations can proceed until settlement locks the
shared branch rows. A competing writer then rechecks eligibility after
waiting, or the worker retries or defers under its operation window.
Invalid input gives 400, an ineligible destination Manager gives 422,
and branch state, pending work, reservation and position conflicts give 409.

---

# 131. Admin Manager / Employee APIs

Manager accounts are employee accounts and are distinct from customers.

Admin manages the employee lifecycle relevant to Manager administration.

## 131.1 List Managers

```http
GET /api/v1/admin/managers
```

Accepts the organization pagination parameters and optional `status`
(`ACTIVE`, `DEACTIVATION_SCHEDULED`, `INACTIVE`), `assignment`
(`ASSIGNED`, `UNASSIGNED`, based on active branch assignments), and `q`
(a case-insensitive literal substring of the employee number, full name, or
public login ID, up to 100 characters after trimming). The `sort` parameter
uses `field,asc|desc`. Allowed fields are `employeeNumber`, `fullName`,
`userId`, and `createdAt`. The default is `employeeNumber,asc`. Employee ID
breaks ties in the chosen direction.

Each row uses the Manager detail fields below with the email omitted.

---

## 131.2 Manager details

```http
GET /api/v1/admin/managers/{managerId}
```

Returns `managerId` (employee UUID), `userId` (public login ID),
`employeeNumber`, `fullName`, `email`, `employeeStatus`, `accountStatus`,
`createdAt`, `updatedAt`, nullable `deactivationDeadline`, `currentBranches`,
and `assignmentCount`. The count and summaries cover current active
assignments. Branch summaries contain `branchId`, `branchCode`, `name` and
`status`, sorted by code then ID. Status fields describe employee lifecycle
and account security separately. The endpoint accepts no query parameters.

---

## 131.3 Create Manager

```http
POST /api/v1/admin/managers
Idempotency-Key: <key used for step-up>
```

Requires a currently eligible Admin bearer, same-origin browser requests and
explicit local/test employee HTTP activation. Complete the `CREATE_MANAGER`
step-up described in §28.14 using the same normalized target and key.

```json
{
  "loginId": "<employee login ID>",
  "employeeNumber": "<employee number>",
  "fullName": "<employee full name>",
  "email": "<employee email>",
  "verificationChallengeId": "<verified challenge UUID>"
}
```

The endpoint sets the role. Only these fields are accepted. The login ID and
employee number must each be globally unique, and employee email uniqueness is
case-insensitive. The endpoint creates an inactive employee and account with a
pending credential record. The Manager becomes eligible for branch assignment
after activation through the employee credential-establishment flow.

`201 Created` returns `employeeId`, `userId`, `role` (`MANAGER`) and `status`
(`PENDING_CREDENTIALS`). This is the committed creation snapshot. Apex submits
the invitation to the employee email after commit. Delivery is independent of
the response, and the reference and setup credential are available only in the
invitation email. The response uses `Cache-Control: no-store`.

An equal request with the same key, scoped to the Admin and endpoint, replays
the original `201` for 24 hours from completion. The challenge may be omitted
on a retained replay. A new operation requires unused, verified proof. A replay
skips invitation issuance, email delivery and creation audit writes. Changed
target fields with the same retained key return `409 IDEMPOTENCY_CONFLICT`.
Duplicate identities return `409 EMPLOYEE_IDENTITY_CONFLICT`. Protected
submission limits also apply on replay. Redis unavailability blocks submission.

---

## 131.4 Manager branch assignments

```http
GET /api/v1/admin/managers/{managerId}/branches
```

Returns a page of current and historical assignments for this Manager. Rows
contain `assignmentId`, `branch` (the selectable branch summary),
`status`, `assignedAt`, and nullable `endedAt`. The status filter and
date sorting follow §130.7. A Manager with no assignment history has an empty
page. Each row's branch summary reflects the branch's current profile and status.

---

## 131.5 Manager deactivation

A Manager with no active branch assignment follows the employee deactivation process.

The deactivation grace period is Admin-defined between 15 and 90 days.

```http
POST /api/v1/admin/managers/{managerId}/deactivation
```

Example request:

```json
{
  "action": "SCHEDULE",
  "reason": "No active branch assignment"
}
```

The endpoint uses the same Admin bearer, same-origin and direct local/test
activation as branch creation. It accepts exactly `action: "SCHEDULE"` and
a nonblank `reason` of at most 500 characters. The server calculates the deadline
using the current grace-period setting.

Returns `200 OK` with `Cache-Control: no-store` and the fields `managerId`,
`status: "DEACTIVATION_SCHEDULED"`, and `deactivationDeadline` as a UTC timestamp.
Repeated scheduling returns the stored deadline. PostgreSQL retains the deadline
and its schedule UUID until cancellation or completion. Reassignment before
expiry cancels the schedule.

| Status | Code |
| --- | --- |
| 400 | `VALIDATION_FAILED` |
| 401 | `AUTHENTICATION_REQUIRED` or `AUTHENTICATION_FAILED` |
| 403 | `ACCESS_DENIED` |
| 404 | `MANAGER_NOT_FOUND` |
| 409 | `MANAGER_HAS_ACTIVE_BRANCHES` or `MANAGER_ALREADY_INACTIVE` |
| 503 | `MANAGER_DEACTIVATION_POLICY_UNAVAILABLE` |

The internal due-processing use case checks the stored schedule and assignments
before making the employee inactive. It sets an active authentication account
to inactive and preserves an existing security lock. An explicitly active local servlet
can opt in with `MANAGER_DEACTIVATION_LOCAL_ENABLED=true` and Organization
HTTP activation. The first scan starts after 60 seconds and repeats with
a 60-second fixed delay. There are no automatic ticks in test or prod,
including mixed profiles, or in non-web processes. See the architecture
Manager deactivation section for the bounded scan and independent commits.
The internal `MANAGER_DEACTIVATION` event supports production invocation. Schedule installation remains external.

---

## 131.6 Manager activation/reactivation

Use direct `local` or `test` with employee HTTP authentication (§28.13),
Organization HTTP, and the default-off
`apexbank.auth.manager-reactivation.http-enabled` switch. Production requires authenticated ingress. An eligible Admin uses the current password and
completes `REACTIVATE_MANAGER` step-up (§28.14) with the same Manager employee
UUID, reason, and `Idempotency-Key`.

```http
POST /api/v1/admin/managers/{managerId}/activation
Idempotency-Key: <key used for step-up>
```

Send JSON strings `reason` and `verificationChallengeId`. The server requires
an inactive Manager identity and account with current provenance from a
completed, unassigned deactivation. An active assignment, pending setup,
security lock, or inconsistent identity prevents re-enrollment.

Returns `200 OK` with `Cache-Control: no-store`, the original `employeeId`
and `userId`, `role: "MANAGER"`, and `status: "PENDING_CREDENTIALS"`. This
records the activation request. The Manager remains ineligible for login
and assignment while awaiting credential establishment. The server submits a
fresh invitation to the stored employee email after commit. Acceptance (§28.15)
records completed reactivation, starts the current grace period, and requires
ordinary employee login with the new password and OTP.

A matching authorized retry during the 24-hour retention window returns the
same result and may omit `verificationChallengeId`. Changed payloads conflict.
The server keeps the original outcome even after acceptance.

| Status | Meaning |
| --- | --- |
| 400 | Malformed request or `INVALID_CHALLENGE` |
| 401 | Missing or invalid Admin authentication |
| 403 | Wrong role or browser origin |
| 404 | `MANAGER_NOT_FOUND` |
| 409 | `MANAGER_REACTIVATION_INELIGIBLE`, expired proof, or idempotency conflict |
| 429 | `RATE_LIMIT_EXCEEDED` |
| 503 | Mandatory enforcement or provisioning unavailable |

---

## 131.7 Create Admin

```http
POST /api/v1/admin/admins
Idempotency-Key: <key used for step-up>
```

Creates a separate employee identity with the `ADMIN` role and initial
`PENDING_CREDENTIALS` status. Complete the `CREATE_ADMIN` step-up in §28.14.
Use the same request and response fields, authorization, idempotency,
invitation delivery and error semantics as §131.3. In the `201 Created`
response, `role` is `ADMIN`. Manager and Admin creation have separate
idempotency scopes. Employee creation has no customer or financial effects.

---

## 131.8 Reissue Employee Invitation

```http
POST /api/v1/admin/employees/{employeeId}/invitation/reissue
Idempotency-Key: <key used for step-up>
```

Requires an eligible Admin bearer and `REISSUE_INVITATION` authorization from
§28.14 for this exact employee UUID and key. Send a JSON object with
`verificationChallengeId`. The existing employee must still be pending credential
establishment, either through initial provisioning or Manager re-enrollment.
The backend uses the authoritative current email.

`204 No Content` confirms that the previous invitation was revoked and a
replacement committed. The replacement is submitted by email after commit.
A matching retry within 24 hours returns the original `204` and may omit the
challenge field. It performs no delivery. A new operation requires a new key
and usable reissue proof for the current pending generation. After activation,
an earlier retained replay still returns its original result. A new reissue
requires a pending employee and fails with `400 INVALID_CHALLENGE` otherwise.

---

# 132. Central Ledger APIs

Central Ledger is the only place where simulated money can be introduced from nowhere.

Only Admin can perform that operation.

## 132.1 Central Ledger position

```http
GET /api/v1/admin/ledger/central/position
```

Requires a currently eligible Admin bearer and the same direct local or test
activation as fund injection. No query parameters are accepted.

```json
{
  "balance": 1000000.00,
  "currency": "INR",
  "positionAt": "2026-12-10T12:00:00Z"
}
```

Returns `200 OK` with `Cache-Control: no-store`. `balance` is the maintained
Central Ledger funding position. `positionAt` reflects the last committed
position update or the initialization time for the initial zero position.
An unavailable system position returns `503 FINANCIAL_OPERATION_FAILED`.

---

## 132.2 Central Ledger movement history

```http
GET /api/v1/admin/ledger/central/movements?page=0&pageSize=20&sort=transactionAt,desc
```

Requires a currently eligible Admin bearer and the same direct local or test
activation as fund injection. Returns `200 OK` with `Cache-Control: no-store`.

| Query field | Supported values |
| --- | --- |
| `page` | Zero-based integer, default `0` |
| `pageSize` | Integer `1`–`100`, default `20` |
| `type` | Optional `CENTRAL_FUND_INJECTION`, `BRANCH_INITIAL_FUNDING`, `BRANCH_FUNDING_APPROVAL`, `ACCOUNT_INITIAL_FUNDING`, or `CREDIT_CARD_CREDIT_SETTLEMENT` |
| `from`, `to` | Optional inclusive dates (`YYYY-MM-DD`) in the configured business time zone, `Asia/Kolkata` by default |
| `sort` | `transactionAt,desc` (default) or `transactionAt,asc` |

The immutable transaction UUID breaks timestamp ties in the same sort direction.
Unknown, repeated or invalid parameters return `400 VALIDATION_FAILED`.
An out-of-range page returns an empty `items` array and unchanged totals.

```json
{
  "items": [
    {
      "transactionReference": "FT-4a2cbac2-6e4a-494e-904c-e85573fa1657",
      "movementType": "CENTRAL_FUND_INJECTION",
      "direction": "INCREASE",
      "amount": 1000000.00,
      "previousBalance": 0.00,
      "resultingBalance": 1000000.00,
      "reason": "Initial bank capital",
      "transactionAt": "2026-12-10T12:00:00Z"
    }
  ],
  "page": 0,
  "pageSize": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

Movement history contains committed injections, opening allocations, approved
branch funding, successful account opening funding and credit-card settlements
with their original balance snapshots.
Branch and account funding have direction `DECREASE`. The account-funding
view contains the Central Ledger movement only. Failed operations and
replays create no additional Central Ledger movements. Both reads use the
standard `401` authentication and `403` authorization responses.

---

## 132.3 Inject simulated central funds

Implemented for direct local and test use with JWT and explicit Central Ledger
HTTP activation. The bearer must identify a currently eligible Admin.

```http
POST /api/v1/admin/ledger/central/injections
Content-Type: application/json
Idempotency-Key: <unique-key>
```

```json
{
  "amount": 1000000.00,
  "reason": "Initial bank capital"
}
```

The JSON body accepts exactly `amount` and `reason`. `amount` must be a positive
JSON number in INR with no fractional rounding and a maximum of
`99999999999999999.99`. Equivalent forms such as `1`, `1.00` and `1.000` become
the same amount. The reason is trimmed, required, limited to 500 UTF-16 code
units and must contain valid Unicode without control characters after trimming.
The key accepts 1–128 characters from `A–Z`, `a–z`, `0–9`, `.`, `_`, `~` and `-`.
Send exactly one key header. Query parameters are rejected. Browser requests must be same-origin.

```http
201 Created
Cache-Control: no-store
```

```json
{
  "transactionReference": "FT-4a2cbac2-6e4a-494e-904c-e85573fa1657",
  "amount": 1000000.00,
  "resultingBalance": 1000000.00,
  "transactionAt": "2026-12-10T12:00:00Z"
}
```

A successful injection inserts one immutable financial event, credits system
capital, debits the Central Ledger funding asset, updates the positions and
records the authenticated Admin, reason and balance change in the audit log.
Accounting, audit and idempotency commit together. The same Admin and retained
key replay the original `201` business result, including its original resulting
balance. Reusing that key for different effective fields returns `409`. An
expired key still on record returns `409`. Reuse after cleanup removes that
record can create a new injection.

| HTTP status | Code | Condition |
| --- | --- | --- |
| 400 | `VALIDATION_FAILED` | Invalid fields, body or key |
| 401 | `AUTHENTICATION_REQUIRED` or `AUTHENTICATION_FAILED` | Missing bearer, rejected bearer or ineligible Admin |
| 403 | `ACCESS_DENIED` | Wrong role, cross-origin browser request or disabled access |
| 409 | `IDEMPOTENCY_CONFLICT` | Conflicting retained key |
| 409 | `FINANCIAL_OPERATION_FAILED` | Unavailable system position or unsupported resulting balance |
| 503 | `FINANCIAL_OPERATION_FAILED` | Injection policy or persistence is temporarily unavailable |
| 500 | `INTERNAL_SERVER_ERROR` | Unexpected failure |

---

# 133. Admin Funding Request APIs

Funding requests are created by Managers and resolved by Admin.

Funding requests do not expire. Admin reads require an eligible Admin bearer
token and use the same direct local and test Organization HTTP activation.

## 133.1 List funding requests

```http
GET /api/v1/admin/funding-requests
```

Supports the bounded pagination, status, date and sort filters in §118.2,
plus an optional `branchId`. Pending funding requests remain available until
Admin resolves them.

---

## 133.2 Funding request details

```http
GET /api/v1/admin/funding-requests/{requestId}
```

Returns request information such as:

- Request ID
- Branch
- Requesting Manager
- Requested amount
- Reason
- Current status
- Created time
- Decision information where resolved

The requesting Manager is identified by employee UUID. `decidedBy` identifies
the deciding Admin's user account. These actor identifiers are confined to the
Admin read. A missing request returns `404 Not Found`.

---

## 133.3 Approve or reject funding request

```http
POST /api/v1/admin/funding-requests/{requestId}/decision
Idempotency-Key: <unique-key>
```

Approve example:

```json
{
  "decision": "APPROVE",
  "approvedAmount": 75000.00,
  "reason": "Approved within available branch funding"
}
```

Reject example:

```json
{
  "decision": "REJECT",
  "reason": "Insufficient central funds"
}
```

An eligible Admin can resolve a pending request for an active branch. Approval
requires an explicit positive exact INR `approvedAmount` within the current
`branchFundingPolicy` limits. The approved amount can be smaller than, equal to,
or larger than the original request. Approval accepts an optional reason.
Rejection requires a nonblank reason and forbids the `approvedAmount` field,
including an explicit null. Reasons are trimmed, with a 500-character limit.

Both decisions return `200 OK` with the resolved request. Approval includes an
immutable `transactionReference` and the approval policy version. It credits the
Central Ledger asset and debits the branch's Branch Funds asset by equal amounts.
Rejection records the decision and audit without creating a financial event.
Loan review and accepted-offer recovery continue through their own workflows.

| Outcome | Result |
| --- | --- |
| Exact cent amount outside the current policy | `422 BRANCH_FUNDING_AMOUNT_OUT_OF_RANGE` |
| Unknown request | `404 BRANCH_FUNDING_REQUEST_NOT_FOUND` |
| Inactive or closed branch | `409 BRANCH_FUNDING_BRANCH_UNAVAILABLE` |
| Already resolved with a different key | `409 BRANCH_FUNDING_REQUEST_RESOLVED` |
| Insufficient central capacity | `409 INSUFFICIENT_CENTRAL_LEDGER_FUNDS` |
| Changed payload or expired retained key | `409 IDEMPOTENCY_CONFLICT` |

The same Admin, key and normalized inputs replay the committed result for
24 hours, subject to current Admin eligibility. A shortfall records a failed
financial attempt and leaves the request pending with no balance movement.
Use a new key after central capacity is available to make a new attempt.
Matching keys cannot allocate funds twice, including after receipt cleanup.

The existing configuration APIs expose the `branch-funding` category and the
`branchFundingPolicy` setting. For a change, send a PATCH to
`/api/v1/admin/configuration/settings/branchFundingPolicy` with an
`Idempotency-Key`, the setting's current `expectedVersion`, a reason, and
`value` with numeric `minimum` and `maximum` INR amounts. A policy change
affects future submissions and approvals and retains prior request terms.

---

# 134. Admin Loan Product APIs

Loan products are persisted domain resources and need explicit Admin management APIs. They are not represented only as arbitrary configuration keys.

All product management requires an ADMIN bearer token. Product codes are trimmed and uppercased and use 1–48 ASCII letters, digits, underscores or hyphens, beginning with a letter or digit. A product code is permanent. Deactivation preserves its full version history.

## 134.1 List loan products

`GET /api/v1/admin/loan-products` returns all products in code order. Use `active=true` or `active=false` to filter and `page` and `pageSize` as in §98.1.

## 134.2 Get loan product

`GET /api/v1/admin/loan-products/{productId}` returns the product in the shape described in §98.2, including inactive products.

## 134.3 Create loan product

`POST /api/v1/admin/loan-products` requires `Idempotency-Key` and JSON. An example for a local simulated offer follows.

```json
{
  "code": "LOCAL-SIMULATION",
  "name": "Simulated personal loan",
  "description": "Example for local testing",
  "active": true,
  "minimumAmount": 100.00,
  "maximumAmount": 10000.00,
  "annualInterestRate": 12.5000,
  "minimumTenureMonths": 1,
  "maximumTenureMonths": 36,
  "minimumAge": 18,
  "maximumAge": 70,
  "minimumTrustScore": 45
}
```

The amount, interest rate, tenure and eligibility fields are required. The optional `processingFeeRate`, `earlyClosureFeeRate` and `overdueFee` default to zero. `active` defaults to false and `description` to an empty string. Limits are inclusive and ordered. Simulated principal ranges from INR 1 to INR 10,000,000, tenure from 1 to 360 months, age from 18 to 100, and the minimum Trust Score from 1 to 100. The annual nominal rate ranges from 0% to 60%, percentage fees from 0% to 10%, and the flat overdue fee from INR 0 to INR 10,000. Money accepts two decimal places and percentages accept four. Supply JSON numbers.

Success returns `201 Created` with the resource, version 1 and a `Location` header. A duplicate normalized code returns `409 LOAN_PRODUCT_CODE_EXISTS`.

## 134.4 Update loan product

`PATCH /api/v1/admin/loan-products/{productId}` requires `Idempotency-Key`, `expectedVersion` and at least one editable field from §134.3. For example, send `{"expectedVersion":1,"active":false}`. Success returns `200 OK` with the new version. A stale expected version returns `409 CONFIGURATION_VERSION_CONFLICT`. Changes affect future quotes and applications. Invalid values, unknown fields and duplicate JSON fields return `400 VALIDATION_FAILED`.

For both mutations, reuse the same key and request after a timeout. The committed response is retained for one day. Reusing the key with different request data returns `409 IDEMPOTENCY_CONFLICT`.

# 135. Admin Financial Dashboard APIs

The financial dashboard reads require a current eligible
Admin bearer, both organization and Central Ledger HTTP opt-ins, and
`server.forward-headers-strategy=none` under a direct `local` or `test` profile.
Production requires authenticated ingress. Same-origin browser rules apply
and successful responses use `Cache-Control: no-store`.

All three reads return one UTC `asOf` and one consistent database snapshot.
`currency` is `INR`. Current positions reflect the snapshot independently of
the selected flow window. The optional `from` and `until` parameters must be
supplied together as inclusive `YYYY-MM-DD` dates in Asia/Kolkata. With neither
parameter, the window includes today and the preceding 29 India calendar days.
The maximum span is 366 inclusive days. Invalid, reversed, repeated, one-sided
or unknown parameters return `400 VALIDATION_FAILED`. The response echoes the
applied dates in `window`.

## 135.1 Bank-wide financial summary

```http
GET /api/v1/admin/dashboard/financial-summary
```

The result includes `centralLedgerBalance`, `branchCounts` (`total`, `active`,
`inactive`, `closed`), and `branchTotals` (`branchFunds` and
`customerDepositPosition`). The totals include the actual persisted positions
of every branch status. `bankOnly.centralFundInjections` reports posted central
injections and has no branch allocation. The shared `activity` and `movements`
fields are described below. Historical flows include closed branches.

---

## 135.2 Branch financial dashboard

```http
GET /api/v1/admin/dashboard/branches/{branchId}/financial
```

The result includes `branchId`, `branchCode`, `ifsc`, current `status` and
`positions` (`branchFunds` and `customerDepositPosition`). A well-formed
unknown branch UUID returns `404 BRANCH_NOT_FOUND`. Missing required financial
state returns `503 FINANCIAL_OPERATION_FAILED` for either route. An empty
aggregate returns zero.

Each `activity` bucket has a `count` of successful financial events and an
`amount` from their posted transaction amounts. Pending requests, failed
events, and zero-value settlement phases without a financial event contribute
no activity.

| Activity field | Posted amount and branch attribution |
|---|---|
| `loanDisbursements` | Contract principal at the recorded lending branch. `processingFees` is the withheld fee and `creditedNetProceeds` is principal less that fee. |
| `loanRepayments` | Total account debit at the recorded servicing branch. `principal`, `interest`, and `charges` show its components. `earlyClosures` is the included early-settlement subset with its own count and amount. A single payment can settle multiple installments. |
| `creditCardPayments` | Total account debit at the branch that posted the deposit decrease. A single payment can cover multiple billing cycles. |
| `creditCardCreditSettlements` | Total credit-card credit balance paid to a deposit account at the branch that posted the deposit increase. |
| `initialBranchAllocations` | Initial Branch Funds credit on branch creation. |
| `approvedAdditionalFunding` | Posted approved amount credited to Branch Funds. |
| `returnedFunds` | Branch Funds returned to Central Ledger at decommissioning, attributed to the source branch. |

`movements` groups posted branch effects by `transactionType`, `positionType`
and `direction`. Its count is the number of movements and its amount is the
sum of their positive magnitudes. Subtract decreases from increases to find
the net change for a position type in the window. Transfers, account
relocations, and deposit consolidations show both branches in the bank report
when both have effects. A cross-branch loan repayment can show a deposit
decrease at the payer branch and a Branch Funds increase at the servicing
branch. The activity bucket counts the payment once. All branch relationships
come from event-time records.

Use §132.2 for Central Ledger movements and §133 for funding request details.
Those endpoints retain their own authorization and query rules.

---

## 135.3 Bank-wide financial activity

```http
GET /api/v1/admin/dashboard/financial-activity
GET /api/v1/admin/dashboard/financial-activity?from=2026-12-01&until=2026-12-20&transactionType=LOAN_PAYMENT&status=SUCCESS&sort=transactionAt,asc&page=0&pageSize=20
```

The response includes `asOf`, `window`, `items`, `page`, `pageSize`,
`totalElements` and `totalPages`. Date validation and defaults match the
financial summary. The optional `transactionType` and `status` are case-sensitive
exact values. Status defaults to `SUCCESS`. Use `FAILED` for stored declines.
A failed row's amount is the attempted amount recorded on the transaction.
No posting or movement is implied by that amount. Each page contains unique
transactions. `page` is 0–1000 (default 0) and `pageSize` is 1–100 (default 20).
`sort` accepts `transactionAt,desc` (default) or `transactionAt,asc`. Equal
timestamps use the immutable transaction UUID in the same direction. An empty
scope returns zero totals and an empty page. A page beyond the last retains
the scope's totals.

Each item contains `transactionReference`, `transactionType`, UTC `transactionAt`,
`currency`, `amount`, `status`, `kind`, `branchAttribution` and `branchIds`.
`kind` distinguishes `CUSTOMER_ACTIVITY` from `ADMINISTRATIVE_ACCOUNTING`.
The latter includes capital injection, initial branch allocation, funding
approval, funds return, deposit consolidation and account branch relocation.
The projection omits customer, account, card, party and authentication data
and excludes transaction remarks and failure messages.

Filter by an optional `branchId` UUID to include transactions with recorded
participation by that branch, including closed branches. An unknown UUID
returns `404 BRANCH_NOT_FOUND`. `BRANCH` attribution includes every verified
participant exactly once in `branchIds`, including both sides of interbranch
transfers, relocations and deposit consolidations. Successful same-branch
transfers use the deposit liability journal. Failed transfers can use their
recorded IFSC snapshots. Loan payments use their recorded source and
servicing branches and include `servicingBranchId`. Funding and account
opening attempts use their permanent request or opening record. Central
injections and card-only purchases, assessments and rewards are `BANK_ONLY`.
Transactions with insufficient event-time branch evidence, such as some
failed card payments and pre-snapshot failed transfers, are `UNAVAILABLE`.
Both return an empty `branchIds` and are excluded by a branch filter.

All amounts are INR and come from the stored transaction amount.

| `transactionType` | Meaning of `amount` |
|---|---|
| `CENTRAL_FUND_INJECTION` | Injected Central Ledger capital. |
| `BRANCH_INITIAL_FUNDING`, `BRANCH_FUNDING_APPROVAL` | Initial allocation or additional approved funding. |
| `BRANCH_FUNDS_RETURN` | Source Branch Funds returned to Central Ledger. |
| `ACCOUNT_INITIAL_FUNDING` | Initial customer deposit funded from Central Ledger. |
| `ACCOUNT_TRANSFER` | Transfer principal, exclusive of any transfer fee. |
| `DEBIT_CARD_PURCHASE`, `CREDIT_CARD_PURCHASE` | Merchant purchase amount before fees or applied card credit. |
| `CREDIT_CARD_PAYMENT` | Full amount debited from the paying deposit account, across all cycle allocations. |
| `CREDIT_CARD_ASSESSMENT` | Posted cycle interest and late fee. |
| `CREDIT_CARD_REWARD_EARN`, `CREDIT_CARD_REWARD_REDEEM`, `CREDIT_CARD_REWARD_EXPIRY` | INR liability value earned, redeemed or expired. |
| `CREDIT_CARD_CREDIT_SETTLEMENT` | Credit balance paid out to a deposit account. |
| `LOAN_DISBURSEMENT` | Contract principal before the processing fee. |
| `LOAN_PAYMENT` | Full posted repayment including principal, interest and charges, across all installments or early closure. |
| `ACCOUNT_BRANCH_RELOCATION` | Deposit balance carried by the relocated account. |
| `BRANCH_DEPOSIT_CONSOLIDATION` | Aggregate deposit position moved during decommissioning. |

For the same window, default `SUCCESS` counts and amounts by type reconcile
with the bank summary's corresponding buckets, including
`bankOnly.centralFundInjections`. Branch summary loan repayments are credited
to the recorded servicing branch. A payer-branch activity filter also shows
those payments, so use `servicingBranchId` when reconciling the branch bucket.
Current balances, loan components, and gross position movements come from the
summary reports. Transfers, relocations, account initial funding, purchases,
assessments and rewards have no named transaction bucket in the summary.

Use `transactionReference` to match Central Ledger history in §132.2.
Funding attempts include `fundingRequestId` for §133.2. Decommission events
include `decommissionSourceBranchId` and `decommissionOperationId` for §130.8.

---

# 136. Admin Configuration Center APIs

Admin configuration is centralized.

The API treats configuration as controlled business policy rather than generic key/value storage exposed directly to clients.

The current requirement is one active bank-wide configuration with history.

The debit-card category key is `debit-cards`. It exposes the versioned
`debitCardPolicy` object setting. A PATCH supplies the complete policy
under `value`, the current `expectedVersion`, and a reason. The policy
contains `savingsEligible`, `currentEligible`, `expiryDays`,
`domesticTransaction`, `domesticMonthly`, `internationalTransaction`,
`internationalMonthly`, `activationVerification`, `pinLength`,
`maxPinAttempts`, `pinBlockSeconds`, `requireManagerApprovalForLimitIncrease`
`limitRequestValidityHours`, `requirePurchaseOtp` and
`internationalPurchaseFeeRate`. Each limit object contains
`minimum`, `defaultAmount` and `maximum` in INR. Activation verification
is either `SESSION` or `EMAIL_OTP`. PIN length accepts 4–12 ASCII digits,
the threshold accepts 1–10 attempts, and expiry days and block seconds
accept positive integers. Existing expiry and limit values are preserved.
Limit request validity is a positive number of hours. The international
purchase fee is a percentage from 0 to 100 with up to four decimal
places. Its initial value is zero. Manager approval for limit increases
and purchase OTP default to enabled when reading earlier policies.
The history endpoint returns up to 100 changes per request in descending
version order. Pass the last seen version as `beforeVersion` to continue.

Credit-card billing policy exposes a minimum-due percentage (initially 5%),
a monthly interest percentage (initially 3%), and a fixed late fee (initially
₹500). The reward policy exposes the INR value per newly earned point
(initially ₹0.25). Previously earned points keep their original value.

Use the `credit-cards` category and the `creditCardPolicy` setting key.
A versioned update supplies `minimumAge`, `maximumAge`,
`minimumTrustScore`, `maximumCards`, `applicationValidityHours`,
`expiryDays`, `limitRequestValidityHours`,
`requireManagerApprovalForLimitIncrease`, along with the following nested objects.

| Object | Fields |
|---|---|
| `creditLimit` | `minimum`, `initial`, `maximum` |
| `security` | `activationVerification` (`SESSION` or `EMAIL_OTP`), `pinLength`, `maxPinAttempts`, `pinBlockSeconds`, `requirePurchaseOtp`, optional `requirePaymentOtp` |
| `billing` | `statementDay`, `dueDateOffsetDays`, `minimumDuePercentage`, `monthlyInterestRate`, `lateFee` |
| `rewards` | `expiryDays`, `inrPerPoint`, `pointsPerRupee` keyed by merchant category |

`internationalPurchaseFeeRate` is a top-level percentage and initially
defaults to zero. Required policy values must be supplied through authorized
setup before applications are accepted.

The `trust-score` category exposes `trustScorePolicy`. Read it with
`GET /api/v1/admin/configuration/settings/trustScorePolicy`. An eligible
Admin bearer can update it using the same PATCH path, a required
`Idempotency-Key`, and a complete weights object. Use the version returned
by GET as `expectedVersion`.

```json
{
  "value": {
    "statementPaidInFull": 1,
    "statementMinimumMet": 0,
    "statementMinimumMissed": -5,
    "installmentPaidOnTime": 1,
    "installmentMissed": -5,
    "loanPaidOffCleanly": 2
  },
  "expectedVersion": 12,
  "reason": "Set simulation scoring weights"
}
```

Payment, minimum-met and payoff weights accept integers from 0 through
100. Missed-payment weights accept integers from −100 through 0. Zero
disables the adjustment for that outcome. Installment and clean payoff
events use the weights effective at their decision cutoffs. The initial
registration score is independent. The existing local/test organization HTTP activation
applies to these paths.

Resend the same key and body within one day to recover the committed
response. A conflicting body or stale version returns `409`. Incomplete
or invalid weights return `422`. History is available with
`GET /api/v1/admin/configuration/history?category=trust-score`. The
first history entry identifies migration activation and has no Admin
actor. These routes expose bank-wide weights and their revisions.

The `loans` category exposes `loanValidityPolicy`. Update it through `PATCH /api/v1/admin/configuration/settings/loanValidityPolicy` with `Idempotency-Key`, `expectedVersion`, `reason` and a `value` object containing integer `applicationValidityDays` and `revisedOfferValidityDays`, each from 1 to 90. The simulation defaults are 14 and 7 days. The API uses the existing global configuration version and records changes in configuration history. Stored deadlines remain fixed.

## 136.1 List configuration categories

```http
GET /api/v1/admin/configuration/categories
```

Returns an array of `category` and `displayName` pairs. The catalog contains
the following live policies.

| Category | Setting keys |
|---|---|
| `debit-cards` | `debitCardPolicy` |
| `credit-cards` | `creditCardPolicy` |
| `trust-score` | `trustScorePolicy`, `initialTrustScore` |
| `loans` | `loanValidityPolicy` |
| `branch-transfers` | `branchTransferValidityPolicy` |
| `branch-funding` | `branchFundingPolicy`, `initialBranchFunding` |
| `profile-changes` | `profileChangeValidityPolicy` |
| `authentication` | `customerOtpPolicy`, `authenticationCleanupHourIst`, `authenticationCleanupIntervalDays` |
| `request-cleanup` | `requestCleanupHourIst`, `requestCleanupIntervalDays` |
| `accounts` | `openingFundingPolicy`, `accountClosurePolicy` |
| `branch-operations` | `managerDeactivationGraceDays` |
| `money-requests` | `moneyRequestValidityHours` |
| `scheduled-payments` | `scheduledPaymentPolicy` |
| `beneficiaries` | `maxBeneficiaries` |
| `upi` | `maxCustomUpisPerAccount` |
| `transactions` | `transferPolicy` |
| `notifications` | `notificationRetentionDays`, `notificationCleanupIntervalHours` |
| `statements` | `statementGenerationHourIst`, `statementRequestRetentionDays` |

All routes in §136 require an eligible Admin bearer and
`apexbank.organization.http-enabled=true` and `apexbank.auth.jwt.enabled=true`
under direct `local` or `test` with `server.forward-headers-strategy=none`.
Production requires authenticated ingress. Browser requests must meet
the same-origin rule. Responses use `Cache-Control: no-store`. Unknown
categories and setting keys return a scoped `404`.

---

## 136.2 List settings in a category

```http
GET /api/v1/admin/configuration/categories/{category}/settings
```

Returns an array with one or more settings and a shared `version`. Each
item includes `settingKey`, `category`, `displayName`, `description`, `value`,
`inputType`, `configurable`, `affectsFutureOperationsOnly`, `state`,
`effect`, `fields` and `rules`. Field paths use dots for nested objects,
`*` for dynamic reward category keys, and `$` for a scalar setting's value.
Ranges are inclusive. Field constraints identify the unit, exact decimal
precision, optionality and enum options where applicable. Represent INR
with exact cent precision, and parse high-value constraints as decimals.
The `rules` array describes relationships between fields and fallback
behavior. Optional fields in older card values retain their established
decoding defaults.

| State | Meaning |
|---|---|
| `CONFIGURED` | The policy contains all required values and passes catalog validation. |
| `UNCONFIGURED` | The setting has no stored value. |
| `PARTIAL` | Some values are configured. Missing values remain null. |
| `INVALID` | The persisted policy violates a catalog invariant. The returned value is null. |

Missing amounts and security inputs retain their stored null values. Savings and
Current opening amounts are independent at runtime. A null per-rail maximum
uses the global transfer maximum. A null daily transfer count means no
count cap. An eligible Admin can supply missing values with a complete
PATCH after the bank configuration singleton has been initialized.

---

## 136.3 Get one setting

```http
GET /api/v1/admin/configuration/settings/{settingKey}
```

Returns the current active setting and its metadata.

---

## 136.4 Update a configurable setting

```http
PATCH /api/v1/admin/configuration/settings/{settingKey}
```

The existing seven policy keys retain their individual value shapes
and idempotency requirements. The typed updates below require an `Idempotency-Key`, a complete typed `value`, the
integral `expectedVersion` from GET, and a nonblank `reason` of at most 500 characters.
Reasons must be single-line text without control or formatting characters.
Use the units returned by discovery and JSON number literals for numeric
values. Cent amounts accept at most two fractional digits.

| Setting | Complete value and effect |
|---|---|
| `customerOtpPolicy` | Object with integer `length`, `validitySeconds`, `maxAttempts`, `consumptionSeconds` and `resendCooldownSeconds`. Resend cooldown must be shorter than validity. New customer OTP issuance and checks that already consult the current policy use the new settings. Existing challenges retain stored timestamps. Employee OTP uses its deployment policy. |
| `authenticationCleanupHourIst` | Whole hour 0–23 in Asia/Kolkata, default 4. Sets the hour for future physical cleanup passes. Stored expiry deadlines are preserved. |
| `authenticationCleanupIntervalDays` | Whole calendar days 1–30, default 1. Sets the interval for future physical cleanup passes. Stored expiry deadlines are preserved. |
| `requestCleanupHourIst` | Whole hour 0–23 in Asia/Kolkata, default 5. Sets the hour for future customer request cleanup passes. |
| `requestCleanupIntervalDays` | Whole calendar days 1–30, default 1. Sets the interval for future customer request cleanup passes. |
| `initialTrustScore` | Integer 1–100 for registration. Previously assigned scores and their histories are preserved. |
| `openingFundingPolicy` | Object with positive INR `savings` and `current`. Supply both together. Each amount applies when a new account of its type is opened. Existing deposits and openings are preserved. |
| `initialBranchFunding` | Positive INR amount for the next branch creation, subject to available Central Ledger funds. Existing allocations are preserved. |
| `managerDeactivationGraceDays` | Integer 15–90. Newly scheduled Manager deactivations use it, including applicable Manager reenrollment and branch lifecycle workflows. An already scheduled deadline is preserved. |
| `accountClosurePolicy` | Object with positive integer `requestValidityHours` and `coolingDays`. New requests get the current validity. An approval uses the current cooling period and preserves the request's original validity. Previously established cooling deadlines are preserved. |
| `moneyRequestValidityHours` | Positive integer hours for new requests. Existing requests keep their stored deadline. |
| `scheduledPaymentPolicy` | Object with positive integer `minimumLeadSeconds`, `maximumLeadSeconds` and `maximumCount`, plus positive INR `maximumAmount`. Minimum lead must be at most maximum lead. Creation checks these values and the number of outstanding schedules. Existing schedules retain their stored timing and authorization. |
| `maxBeneficiaries` | Positive integer per customer. Adding a new beneficiary checks the current cap. Existing beneficiaries and the fixed cooling period are preserved. |
| `maxCustomUpisPerAccount` | Positive integer per account for custom identities. Creation checks the current cap. Existing identities and default UPI addresses are preserved. |
| `transferPolicy` | Object with positive INR `minimum`, `maximum` and `dailyMaximum`, nonnegative INR `otpThreshold`, and `dailyCount` as a positive integer or explicit null. Include `accountIfsc`, `ownAccount` and `upi`, each with a nonnegative INR `fee` and positive INR `maximum` or explicit null. |
| `statementGenerationHourIst` | Whole local hour 0–5 in Asia/Kolkata. Defaults to 0. Used to determine the generation slot for new customer account statements. |
| `statementRequestRetentionDays` | Whole days 2–30 from terminal state. Defaults to 7. Snapshotted at request creation and applies to temporary metadata. |

The authentication cleanup settings share the configuration version, history
and idempotency rules with other Admin PATCH operations. An active cleanup pass
keeps its recorded slot and cutoff when either setting changes. The standard
Admin catalog is the HTTP surface for these settings.

The request cleanup settings use the same Admin role and shared version,
reason, idempotency, history and audit rules. Use the returned version for a
consecutive update. An active pass retains its slot and both cutoffs.
Stored request deadlines and command-time checks still govern validity.
The catalog configures timing, and there is no HTTP cleanup operation.

The transfer minimum must fit the global maximum, daily maximum and each
explicit rail maximum. A null rail maximum uses the global maximum. A null
daily count lifts the count cap while the daily amount cap still applies.
The effective per-transfer cap is the lower of the global and rail maxima.
Daily caps use successful outgoing activity on the Asia/Kolkata business
date. Transfer decisions, including money-request payments, use the active
policy. Scheduled execution rechecks current limits and honors the stored
fee and OTP authorization. A higher fee than authorized or a newly required
OTP the schedule lacks causes rejection under the existing execution rules.

For example, after reading the current version for `initialTrustScore`:

```http
PATCH /api/v1/admin/configuration/settings/initialTrustScore
Content-Type: application/json
Idempotency-Key: m39-local-score-1
```

```json
{
  "value": 57,
  "expectedVersion": 12,
  "reason": "Set the starting score for new simulation customers"
}
```

A successful PATCH returns `200` with the updated setting and incremented
version. A retry by the same eligible Admin with the same key and equivalent
typed request within one day returns the retained response, even after
the active version has advanced. Different retained requests or a stale
version return `409`. After a stale-version response, GET the setting again,
review the current value and version, then submit the intended complete
value with the new version and a fresh key.

Unknown setting keys return `404`. Duplicate JSON members, trailing JSON
and a missing or invalid idempotency header return `400`. Unknown fields,
incomplete values, wrong scalar types, invalid ranges or relationships,
and unchanged values return `422`. Each accepted change atomically advances
the shared version, appends typed history and records an audit event.

---

## 136.5 Configuration history

```http
GET /api/v1/admin/configuration/history
```

Returns an array of up to 100 revisions in descending global `version`
order. Each revision has `settingKey`, typed `previousValue` and `value`,
`actorId`, `reason`, UTC `changedAt` and `version`. Initial values and
migration actors can be null.

Combine exact `settingKey`, `category`, `actorId` (UUID) and `version`
filters with `from` (inclusive) and `to` (exclusive) instants with offsets.
When both instants are present, `from` must precede `to`.
A recognized key outside the selected category yields an empty array.
Pass the last returned version as the exclusive `beforeVersion` cursor
with the same filters. A short page ends enumeration. If the final page
has exactly 100 entries, the next request can return an empty array.
`version` and `beforeVersion` accept positive integers. Repeated, unknown
or malformed parameters, including `page` and `pageSize`, return
`400 VALIDATION_FAILED`. The top-level array has no pagination envelope.

```http
GET /api/v1/admin/configuration/history?category=trust-score&beforeVersion=120
```

History is retained separately from application logs.

---

## 136.6 Restore/revert configuration

A direct "restore old version" endpoint is intentionally **not** defined in V1.

A rollback should be represented as a new valid configuration change so that the history clearly shows what happened.

This keeps the configuration audit trail understandable and avoids rewriting historical configuration records.

---

# 137. Admin Audit APIs

Use a current eligible Admin bearer with JWT and organization HTTP enabled.
These routes require a direct `local` or `test` connection with
`server.forward-headers-strategy=none`. Production requires authenticated ingress. If supplied, browser origin and
fetch-site headers must identify the same direct origin. Responses use
`Cache-Control: no-store`.

## 137.1 Search audit records

```http
GET /api/v1/admin/audit-logs?role=SYSTEM&action=BRANCH_TRANSFER_COMPLETED&sort=DESC&page=0&pageSize=20
```

| Query parameter | Meaning |
|---|---|
| `actorId`, `branchId` | Exact historical UUIDs |
| `role` | `ADMIN`, `MANAGER`, `CUSTOMER`, or `SYSTEM` for records with a null actor |
| `entityType`, `action` | Exact case-sensitive stored values, each up to 100 characters |
| `entityId` | Exact opaque case-sensitive stored reference, up to 128 characters |
| `from`, `to` | Inclusive start and exclusive end. Supply ISO-8601 timestamps with seconds and an explicit offset or `Z`. URL-encode a positive offset's `+` as `%2B`. Either bound may be omitted in a search. |
| `sort` | `ASC` or `DESC` (default). Both `createdAt` and the event UUID use that direction. |
| `page`, `pageSize` | Zero-based page 0–1000 (default 0), size 1–100 (default 20) |

Filters combine with AND across the bank-wide audit scope. Unknown,
repeated or malformed parameters return `400`. `role=SYSTEM` cannot be
combined with an actor UUID. The response has `items`, `page`, `pageSize`,
`totalElements` and `totalPages`. Items and totals reflect the same committed
view for each request. Each item has `auditLogId`, `actorId`, `role`,
`branchId`, `entityType`, `entityId`, `action` and `createdAt` in UTC. System
events have null `actorId` and `role`. An absent historical branch is null.

## 137.2 Audit record details

```http
GET /api/v1/admin/audit-logs/{auditLogId}
```

The response contains the same metadata under `event`. Optional `oldState`
and `newState` contain only recognized status values. The optional `reason`
currently includes the fixed `MANUAL_REVIEW_REQUIRED` code for a failed
branch decommission. Arbitrary historical fields and free-text reasons are
omitted. A missing record returns `404 AUDIT_LOG_NOT_FOUND`.

## 137.3 Request a temporary CSV export

```http
POST /api/v1/admin/audit-logs/export
Content-Type: application/json
Idempotency-Key: synthetic-audit-export-001

{
  "from": "2026-10-01T00:00:00Z",
  "to": "2026-10-07T00:00:00Z",
  "entityType": "BRANCH",
  "format": "CSV"
}
```

Use the same filters and sort as search in a JSON object. The format is
`CSV`. Both dates are required and the window may span at most 31 days.
An over-wide range or a selection above 5,000 events returns `422`. Narrow
the range or add filters and submit again. An empty selection is valid.

`202 Accepted` returns `exportId`, `status` and a relative `statusPath`.
The same path is in `Location`. The ordered event IDs are sealed at
acceptance, before the request's audit event is appended. Selection, audit
and the idempotency receipt commit together. An equivalent retry in the
existing 24-hour idempotency window returns the same export ID and its
current status. A conflicting key returns `409 IDEMPOTENCY_CONFLICT`.
Expiration and cleanup of an export cannot restore its access through a retry.

## 137.4 Check status and download

```http
GET /api/v1/admin/audit-logs/exports/{exportId}
GET /api/v1/admin/audit-logs/exports/{exportId}/download
```

Use the same currently eligible requesting Admin bearer. Another Admin's
export and an unknown export both return `404 AUDIT_EXPORT_NOT_FOUND`.
Status returns `exportId`, `status`, and `expiresAt` while the job exists.
A failed job includes a safe `failureCode`.

| Status | Meaning |
|---|---|
| `PENDING` | Queued or being checked by the local worker. |
| `READY` | The sealed selection passed preflight and can be downloaded before expiration. |
| `FAILED` | The CSV exceeded its field or 5 MiB encoded-size limit, or processing exhausted its three attempts. For `CSV_LIMIT_EXCEEDED`, narrow the selection and use a new key. |
| `EXPIRED` | Access ended 15 minutes after acceptance. The audit receipt allows the requester to see this state after job cleanup. |

Download returns `409 AUDIT_EXPORT_NOT_READY` while pending or failed, or
`410 AUDIT_EXPORT_EXPIRED`. A defensive size check before issuance can also
return `422 AUDIT_EXPORT_CSV_LIMIT`. A successful response streams the fixed
metadata columns from §137.1 in this order:
`auditLogId,actorId,role,branchId,entityType,entityId,action,createdAt`.
The UTF-8 attachment is named `audit-logs.csv`. Null fields are empty,
spreadsheet formula prefixes are neutralized, and an empty export contains
only the header. The service records each download authorization before
streaming begins. This audit event represents authorization to issue bytes.

---

# 138. Admin Configuration: Fixed vs Configurable Values

The API must distinguish between values that Admin can change and product rules that are fixed.

Examples of fixed rules include:

- Bank name
- Bank theme
- Customer password format
- Customer suspension maximum of 90 days
- Beneficiary cooling period of 30 minutes
- Scheduled-payment late grace period of 10 minutes
- Heavy-job execution grace period of 24 hours
- Phone-number format rules
- No-SMS design

These values should not appear as ordinary writable configuration settings.

Examples of policies in the product requirements include:

- Transfer limits and fees
- OTP policy values
- Initial account funding
- Loan product settings
- Credit-card product settings
- Credit-card billing policy, including monthly statement day and due-date offset
- International debit/credit card-purchase fee rate (percentage, initially 0%, applied to future transactions only)
- Reward rates and expiry
- Debit-card defaults
- Custom UPI maximum
- Beneficiary maximum count
- Money-request expiry/limits
- Scheduled-payment future range and limits
- Branch-transfer request policies
- Statement generation/retention policy
- Notification retention
- Trust Score initial value and scoring factors
- Branch lending/funding policies
- Cleanup schedule/frequency

The API must not expose a generic endpoint such as:

```http
PATCH /api/v1/admin/configuration
```

with an unrestricted JSON object that allows arbitrary keys.

The live catalog in §136.1 is the source of HTTP availability. Loan
products use their dedicated endpoints. The `notifications` category contains
`notificationRetentionDays` and `notificationCleanupIntervalHours`. Both
use whole numbers and the shared expected version, reason, idempotency and
history rules. The `statements` category uses those same rules. It governs
the generation hour and temporary request retention. File expiry, cooldown
and the heavy-job execution window are each fixed at 24 hours. The
`authentication` and `request-cleanup` settings use the shared Admin update
rules for their independent hours and day intervals for physical deletion. Other cleanup
schedules, support contacts, capital ratios and branch lending limits remain
outside this catalog.

Settings must be individually recognized by the backend so that type checking, allowed ranges and cross-setting validation are enforceable.

---

# 139. Admin Error Cases

Common Admin API errors include:

| HTTP Status | Example condition |
|---|---|
| `400` | Malformed request or invalid syntax |
| `401` | Missing/invalid authentication |
| `403` | Authenticated user is not allowed to perform the Admin operation |
| `404` | Branch, Manager, funding request, audit record, requester-scoped audit export or configuration setting not found |
| `409` | Conflicting assignment or idempotency key, stale version, concurrent state change, or audit export pending or failed |
| `410` | The requesting Admin’s audit export expired before download |
| `422` | Valid request shape but violates a business/configuration rule |
| `429` | Admin operation rate limit exceeded where applicable |
| `500` | Unexpected server error |
| `503` | Required external dependency unavailable for an operation that cannot safely complete without it |

The normal error envelope from the API-wide contract remains in use.

Admin errors must not expose internal SQL errors, stack traces, credentials, infrastructure identifiers or other sensitive implementation details.

---

# 140. Admin Idempotency and Concurrency

Idempotency applies to Admin operations where repeating the same request could duplicate a business or financial effect.

At minimum this includes:

- Central Ledger fund injection
- Funding request approval when approval creates money movement
- Branch creation when it includes initial funding
- Audit export requests
- Other financial state-changing Admin operations

Use:

```http
Idempotency-Key: <unique-key>
```

The database remains the final integrity guard.

Redis may provide an early duplicate check, but correctness must not depend on Redis.

Concurrent Admin decisions must follow the same rule as other workflows:

```text
Read authoritative state
        ↓
Validate current state
        ↓
Acquire valid transition
        ↓
Perform business operation
        ↓
Commit atomically
```

Examples include:

```text
Two Admins approve the same funding request

Admin replaces Manager
        VS
Manager performs branch operation

Admin changes configuration
        VS
Another Admin changes any setting

Branch decommissioning
        VS
Other branch operations
```

Only one valid final state may be committed.

---

# 141. Admin Financial Safety Boundary

Admin dashboard and operational APIs must never bypass the established financial model.

A financial Admin operation such as Central Ledger injection or branch funding must create the required financial and accounting records rather than simply changing a balance field.

The established rules continue to apply:

```text
Financial operation
      ↓
FinancialTransaction
      ↓
Account / branch effects where applicable
      ↓
LedgerEntry records
      ↓
Double-entry balance
```

Central Ledger and Branch Funds must never become negative.

Financial history remains permanent and immutable after finalization.

Corrections are compensating financial events rather than edits to finalized history.

---

# 142. Admin Audit Boundary

The following operations require audit records where applicable:

- Branch creation
- Branch update where materially relevant
- Manager assignment/replacement
- Manager creation
- Manager activation/deactivation
- Branch decommissioning
- Central Ledger injection
- Funding request decisions
- Configuration changes
- Audit export acceptance and download authorization
- Other security-sensitive Admin operations

Audit records identify, where applicable:

`Actor | Role | Branch context | Entity | Old state | New state | Timestamp | Reason`

Admin cannot use normal business APIs to edit or delete an audit record.

Application logging and audit logging remain separate concerns.

---

# 143. Admin API Summary

| Operation | Method | Endpoint | Result |
|---|---|---|---|
| List branches | `GET` | `/api/v1/admin/branches` | `200 OK` |
| Branch details | `GET` | `/api/v1/admin/branches/{branchId}` | `200 OK` |
| Create branch | `POST` | `/api/v1/admin/branches` | `201 Created` |
| Update branch | `PATCH` | `/api/v1/admin/branches/{branchId}` | `200 OK` |
| Current Manager | `GET` | `/api/v1/admin/branches/{branchId}/manager` | `200 OK` |
| Assign/replace Manager | `POST` | `/api/v1/admin/branches/{branchId}/manager` | `200 OK` |
| Manager assignments | `GET` | `/api/v1/admin/branches/{branchId}/manager-assignments` | `200 OK` |
| Decommission branch | `POST` | `/api/v1/admin/branches/{branchId}/decommission` | `202 Accepted` |
| Read decommission status | `GET` | `/api/v1/admin/branches/{branchId}/decommission/{operationId}` | `200 OK` |
| List Managers | `GET` | `/api/v1/admin/managers` | `200 OK` |
| Manager details | `GET` | `/api/v1/admin/managers/{managerId}` | `200 OK` |
| Create Manager | `POST` | `/api/v1/admin/managers` | `201 Created` |
| Manager branches | `GET` | `/api/v1/admin/managers/{managerId}/branches` | `200 OK` |
| Schedule Manager deactivation | `POST` | `/api/v1/admin/managers/{managerId}/deactivation` | `200 OK` |
| Activate Manager | `POST` | `/api/v1/admin/managers/{managerId}/activation` | `200 OK` |
| Create Admin | `POST` | `/api/v1/admin/admins` | `201 Created` |
| Reissue employee invitation | `POST` | `/api/v1/admin/employees/{employeeId}/invitation/reissue` | `204 No Content` |
| Central Ledger position | `GET` | `/api/v1/admin/ledger/central/position` | `200 OK` |
| Central Ledger movements | `GET` | `/api/v1/admin/ledger/central/movements` | `200 OK` |
| Inject Central Ledger funds | `POST` | `/api/v1/admin/ledger/central/injections` | `201 Created` |
| Funding requests | `GET` | `/api/v1/admin/funding-requests` | `200 OK` |
| Funding request details | `GET` | `/api/v1/admin/funding-requests/{requestId}` | `200 OK` |
| Funding decision | `POST` | `/api/v1/admin/funding-requests/{requestId}/decision` | `200 OK` |
| Bank financial summary | `GET` | `/api/v1/admin/dashboard/financial-summary` | `200 OK` |
| Branch financial dashboard | `GET` | `/api/v1/admin/dashboard/branches/{branchId}/financial` | `200 OK` |
| Bank financial activity | `GET` | `/api/v1/admin/dashboard/financial-activity` | `200 OK` |
| Configuration categories | `GET` | `/api/v1/admin/configuration/categories` | `200 OK` |
| Category settings | `GET` | `/api/v1/admin/configuration/categories/{category}/settings` | `200 OK` |
| Get setting | `GET` | `/api/v1/admin/configuration/settings/{settingKey}` | `200 OK` |
| Update setting | `PATCH` | `/api/v1/admin/configuration/settings/{settingKey}` | `200 OK` |
| Configuration history | `GET` | `/api/v1/admin/configuration/history` | `200 OK` |
| Audit search | `GET` | `/api/v1/admin/audit-logs` | `200 OK` |
| Audit details | `GET` | `/api/v1/admin/audit-logs/{auditLogId}` | `200 OK` |
| Audit export request | `POST` | `/api/v1/admin/audit-logs/export` | `202 Accepted` |
| Audit export status | `GET` | `/api/v1/admin/audit-logs/exports/{exportId}` | `200 OK` |
| Audit export download | `GET` | `/api/v1/admin/audit-logs/exports/{exportId}/download` | `200 OK` |

---

# 144. Notification API Overview

Notifications are customer communication records, not financial records.

The customer-facing Notification API provides access to the logical notification record. It does not expose internal SNS topics, SQS queue names, DLQ state, provider message IDs, delivery-attempt counters or other infrastructure details.

A notification may represent an event that is delivered through one or more supported channels:

```text
Notification
     ├── In-app
     ├── Email
     └── Telegram (when linked)
```

A failed optional external delivery must not remove or invalidate the in-app notification.

Notification records use their stored `validUntil` value for retention. Cleanup may happen later than the expiry time.

An Admin's pending funding notice remains visible while its durable request
is pending, including after the stored expiry or a Manager replacement. On
decision, the stored expiry applies again. A Manager's branch-scoped notice
also requires a current assignment to the branch.

The routes require `apexbank.notification.http-enabled=true`, JWT enabled
and a direct `local` or `test` profile with `server.forward-headers-strategy=none`.
Production requires authenticated ingress. Responses use `Cache-Control:
no-store`. Each request validates the current identity and role. A deep link
is an allowlisted relative application path and its target authorizes its
own request.

---

# 145. List Notifications

```http
GET /api/v1/notifications
```

### Authentication

Authenticated customer/manager/admin user according to the notification visibility rules.

The service returns only notifications belonging to the authenticated user and within that user's allowed scope.

### Query parameters

```text
page
pageSize
read
priority
notificationType
from
until
```

`page` defaults to 0 and accepts 0–1000. `pageSize` defaults to 20 and accepts
1–100. `read` accepts `true` or `false`. `priority` accepts `LOW`, `NORMAL`
or `HIGH`. `notificationType` accepts a case-sensitive event type from the
[notification event matrix](architecture.md#13-notification-architecture).
`from` is inclusive and `until` is exclusive. Use UTC timestamps with a `Z`
suffix and put `from` before `until` when both are present. Unknown,
duplicate, empty, and malformed query values return `INVALID_NOTIFICATION_FILTER`.

Rows are ordered by `createdAt` descending, then by UUID descending.
The page and total are read from the same database snapshot.

### Response

```json
{
  "items": [
    {
      "id": "notification-id",
      "priority": "HIGH",
      "read": false,
      "type": "TRANSACTION_SUCCESS",
      "title": "Transfer successful",
      "message": "Your transfer was completed successfully.",
      "createdAt": "2026-10-06T10:15:00Z",
      "validUntil": "2026-10-16T10:15:00Z",
      "deepLink": "/transactions/transaction-id"
    }
  ],
  "page": 0,
  "pageSize": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

The response does not expose technical internal reference fields such as database table names or infrastructure identifiers.

---

# 146. Get Notification Details

```http
GET /api/v1/notifications/{notificationId}
```

Returns the notification when it belongs to the authenticated user and is still retained.

The operation is read-only and is not idempotency-sensitive.

Possible responses:

| Condition | Status |
|---|---:|
| Notification found and accessible | `200 OK` |
| Notification does not exist or is outside the user's scope | `404 Not Found` |

Missing, foreign and expired items use the same `NOTIFICATION_NOT_FOUND`
response. The detail, read and count routes accept no filters.

---

# 147. Mark One Notification as Read

```http
POST /api/v1/notifications/{notificationId}/read
```

The operation marks the logical notification as read.

It does not change delivery status for email or Telegram and does not trigger another external delivery.

### Responses

```text
200 OK
```

when the notification is successfully marked as read.

If it is already read, the operation remains safe and returns the current notification representation rather than creating another event.

`404 Not Found` is returned when the notification is not accessible to the authenticated user.

---

# 148. Mark All Notifications as Read

```http
POST /api/v1/notifications/read-all
```

Marks all currently readable/unread notifications in the authenticated user's allowed scope as read.

The operation is not a financial operation.

### Response

```json
{
  "updatedCount": 8
}
```

```text
200 OK
```

Calling the operation again is safe. It simply returns `updatedCount = 0` when there are no unread notifications left.

---

# 149. Unread Notification Count

```http
GET /api/v1/notifications/unread-count
```

### Response

```json
{
  "count": 5
}
```

```text
200 OK
```

The count is based on retained notification records available to the authenticated user.

---

# 150. Notification Delivery Boundary

Notification creation and delivery are handled separately from the customer-facing API response.

Local reconciliation reads committed business outcomes and creates the
inbox row and eligible delivery rows together. The local worker can submit
email to Mailpit. Provider acceptance marks an external attempt as `SENT`.
The review-only EMAIL and TELEGRAM Lambda push handlers share these delivery
rules. An ambiguous provider result or lost fenced completion ends automatic
submission for this delivery. The inbox remains available under its existing
retention policy. The same rule covers login ID recovery email submission.
Public recovery responses continue to hide identity and delivery status.

The notification API does not wait for optional email/Telegram delivery to complete before returning a successful notification creation result from the originating business operation.

Financial operations never depend on notification delivery succeeding.

The customer may see the logical notification even when one external channel later fails.

Provider-specific retry and DLQ handling remain an infrastructure concern.

---

# 151. Notification Preferences Boundary

Customer notification preferences are managed separately from the notification resource.

Critical security and financial notification classes cannot be disabled.

Optional notification categories may be configurable through the existing customer-preferences API.

A preference change does not rewrite notifications that were already created.

---

# 152. Notification Error Handling

Common errors include:

| Code | HTTP Status | Meaning |
|---|---:|---|
| `NOTIFICATION_NOT_FOUND` | `404` | Notification does not exist or is outside the caller's scope |
| `NOTIFICATION_ACCESS_DENIED` | `403` | The notification route denied the request |
| `INVALID_NOTIFICATION_FILTER` | `400` | Invalid query, identifier or input |
| `NOTIFICATION_OPERATION_FAILED` | `500` | The notification storage operation failed |

The API never exposes provider credentials, raw queue errors, internal exception traces or infrastructure identifiers.

---

# 153. Statement API Overview

Statements are generated from permanent financial transaction history using
a read-only Spring JDBC projection of account effects. The local request API
requires `STATEMENT_HTTP_ENABLED=true`, customer-account HTTP and JWT
activation, and direct `local` or `test` with forwarding disabled. Production requires authenticated ingress. The five routes use the authenticated
customer as their sole ownership scope.

They are not a second financial data store.

Supported formats:

- PDF
- CSV

Supported selection:

- One account
- Multiple selected accounts

Supported filtering includes the defined date range and incoming/outgoing filters.

Statement generation is asynchronous:

```text
REQUESTED
    ↓
PROCESSING
    ↓
READY / FAILED
```

The generated PDF or CSV is stored privately in Cloudflare R2 under
`statements/`. File access ends 24 hours after READY and the cleanup
worker deletes the object. Redis can cache the R2 address and the customer
cooldown until `readyAt + 24 hours`. PostgreSQL is authoritative for
authorization, expiry and artifact integrity.


## 153.1 List Statement Requests

```http
GET /api/v1/statements
```

Authentication:

- CUSTOMER

Returns the authenticated customer's statement-request records within the operational retention period.

Supported filters can include:

```text
status
format
from
until
page
pageSize
sort
```

`from` is inclusive and `until` is exclusive. Both are UTC timestamps ending
in `Z` and filter `requestedAt`. `status` accepts `REQUESTED`, `PROCESSING`,
`READY` and `FAILED`. `format` accepts `PDF` and `CSV`. Use page 0–1000 and
pageSize 1–100, with defaults of 0 and 20. Sort is `requestedAt,desc` by
default or `requestedAt,asc`, with UUID as the tie-breaker in the same
direction. Response fields are `items`, `page`, `pageSize`, `totalElements`
and `totalPages`. Items have the same metadata as the detail endpoint.
Terminal request metadata is visible until its snapshotted retention deadline.

This is a request-history view only. It does not create a second copy of the financial history or permanently retain generated statement files.

Success:

```text
200 OK
```
---

# 154. Create Statement Request

```http
POST /api/v1/statements
```

### Request

```json
{
  "accountIds": [
    "account-id-1",
    "account-id-2"
  ],
  "format": "PDF",
  "from": "2026-09-01",
  "until": "2026-10-01",
  "direction": "ALL"
}
```

`accountIds` must contain one or more accounts owned/controlled by the authenticated customer according to the statement access rules.

### Validation

The backend validates:

- At least one account is selected.
- Every selected account belongs to the authenticated customer.
- The date range is valid.
- The requested format is supported.
- The requested filters are valid.
- The customer has not exceeded the 24-hour statement-request rule.

Body dates are ISO local dates in Asia/Kolkata. The range includes `from`
and excludes `until`, which can be at most tomorrow. Each account UUID may
appear once. The selection can include owned suspended and closed accounts
with readable history. Direction defaults to `ALL` and also accepts
`INCOMING` or `OUTGOING`. Unknown or duplicate JSON fields are invalid.
Downloadable reports include successful effects whose posted event
`transaction_at` falls within the range and is at or before the stored request
cutoff. Both selected sides of an owned transfer produce separate rows.

The frontend may perform the same checks for usability, but the backend is authoritative.

### Cooldown and pending-request validation

- If the customer already has a statement request in `REQUESTED` or `PROCESSING` state (for example, requested at 4:00 PM and waiting for the night generation schedule at 12:00 AM), a new request is rejected with `409 Conflict` (`STATEMENT_ALREADY_PENDING`).
- Once the statement is generated at night (`READY`), a 24-hour cooldown key (`statement:cooldown:{customerId}`) and the R2 file address key (`statement:file:{statementRequestId}`) are written to Redis with the same 24-hour TTL (`readyAt + 24 hours`).
- If the customer attempts to create a new statement request during that 24-hour `READY` window, the backend returns `429 Too Many Requests` (`STATEMENT_REQUEST_LIMIT_REACHED`) along with `retryAfterSeconds` (rounded up) and `nextAllowedAt` in the error details. The next request is allowed at equality. A failed request starts no cooldown.

### New request response

```json
{
  "statementRequestId": "statement-request-id",
  "status": "REQUESTED",
  "format": "PDF",
  "requestedAt": "2026-10-06T10:15:00Z"
}
```

```text
202 Accepted
```

The request has been accepted for asynchronous generation. It does not mean the file is already ready.

---


# 155. Statement Request Idempotency

`POST /statements` requires `Idempotency-Key`. After rechecking eligibility
and selection ownership, the API replays a retained identical request before
checking pending work or cooldown. Equivalent account sets and omitted
versus explicit `ALL` are normalized. The original `202` snapshot is retained
for 24 hours through the authenticated idempotency store.

The same authenticated customer using the same key with the same request body must not create multiple statement-request records.

The database remains the final idempotency guard.

Redis may accelerate duplicate detection, but Redis is not the final correctness mechanism.

A successful duplicate submission may return the original statement-request representation.

Reusing the same idempotency key with a materially different request body returns a conflict/error rather than silently changing the original request.

---

# 156. Statement Request Status

```http
GET /api/v1/statements/{statementRequestId}
```

### Response example

```json
{
  "statementRequestId": "statement-request-id",
  "status": "PROCESSING",
  "format": "PDF",
  "requestedAt": "2026-10-06T10:15:00Z",
  "readyAt": null
}
```

For a ready statement:

```json
{
  "statementRequestId": "statement-request-id",
  "status": "READY",
  "format": "PDF",
  "requestedAt": "2026-10-06T10:15:00Z",
  "readyAt": "2026-10-06T10:16:10Z",
  "expiresAt": "2026-10-07T10:16:10Z"
}
```

For a failed generation:

```json
{
  "statementRequestId": "statement-request-id",
  "status": "FAILED",
  "format": "PDF",
  "failureCode": "STATEMENT_GENERATION_FAILED"
}
```

Technical exception details are not returned.

---

# 157. Download Generated Statement

```http
GET /api/v1/statements/{statementRequestId}/file
```

The endpoint is available only when the request is in `READY` state and `now < expires_at`.

### Behaviour

```text
Authorize owner and read READY metadata, expiry and integrity information from PostgreSQL
        ↓
Fetch the privately bound object and verify the exact returned bytes
        ↓
Recheck owner, object and expiry, then return the attachment
```

The response carries `application/pdf` or `text/csv`, an attachment filename,
`Cache-Control: no-store, private`, and `X-Content-Type-Options: nosniff`.
Cache absence, corruption or unavailability leaves the durable access path
in effect.

Possible responses:

| Condition | Status |
|---|---:|
| File ready and available | `200 OK` |
| Request still processing | `409 Conflict` |
| Generation failed | `409 Conflict` |
| File expired or R2 confirms the object is missing | `410 Gone` |
| Storage is unavailable or the returned bytes cannot be verified | `503 Service Unavailable` |
| Request not accessible | `404 Not Found` |

A missing R2 file does not mean the underlying financial history is missing.

---

# 158. Resend Existing Statement

```http
POST /api/v1/statements/{statementRequestId}/resend
```

This operation queues another email with the original statement attachment.
A new resend requires a verified READY file and strictly more than
105 seconds remaining until `expires_at`.

Send an empty body. An optional `Idempotency-Key` retains the original
`202` receipt for 24 hours for the eligible owner. The receipt contains
`statementRequestId` and `resendRequestId`. Subject to authorization,
metadata availability and the same request fingerprint, replay returns
that receipt without fetching the object, including after the resend
window or file expiry. Concurrent requests for an eligible unexpired
artifact coalesce with an existing pending resend. Only new enqueue
operations apply the cutoff and the one-minute resend interval. The
server verifies the artifact and checks the remaining time after the
customer and statement locks are acquired. A resend preserves the original
file and cooldown deadlines.

A resend is not treated as a new statement-generation job.

### Response

```text
202 Accepted
```

The response acknowledges an asynchronous request. The admission cutoff
allows a nominal scheduling opportunity, and delivery depends on worker
and provider availability.

- `422 STATEMENT_RESEND_WINDOW_CLOSED` applies to a new resend with 105
  seconds or less remaining on a still-available file. The message is
  “The statement is too close to expiry to resend by email. You can still
  download it until it expires.” The response is no-store and includes a
  trace ID in the standard error envelope. Download eligibility continues
  until file expiry.
- `429 STATEMENT_RESEND_LIMIT_REACHED` applies to new sends inside the
  one-minute resend interval while the resend window is open.
- `410 STATEMENT_FILE_EXPIRED` applies at actual expiry or when R2 confirms
  the object is missing.
- `503 STATEMENT_SERVICE_UNAVAILABLE` applies when an otherwise available
  object cannot be read or verified, including legacy files without a
  trusted checksum.

---

# 159. Statement Completion Rule

The workflow marks a statement READY after verified storage and SMTP
acceptance of the initial message with the original verified attachment.

The API therefore distinguishes between:

```text
Statement generation completed
        ≠
Email-provider acceptance completed
```

The exact internal delivery acknowledgment remains outside the public API.

A repeated scheduler invocation must not regenerate or resend the same statement unexpectedly once the statement request has reached its protected terminal handling state.

---

# 160. Statement Security

Statement APIs require authentication and ownership/scope checks.

A customer cannot request or download another customer's statement by guessing a statement-request ID.

Statement data is generated from the authenticated customer's permitted financial history.

The API must not expose another customer's account number, balance, transaction or statement data through authorization mistakes.

Statement files and their internal integrity checksums are temporary.
Checksums are absent from response DTOs.

---

# 161. Statement Errors

Common errors include:

| Code | HTTP Status | Meaning |
|---|---:|---|
| `STATEMENT_INVALID_REQUEST` | `400` | Statement criteria are invalid |
| `STATEMENT_ACCOUNT_NOT_ALLOWED` | `403` | One or more selected accounts are outside the caller's scope |
| `STATEMENT_NOT_FOUND` | `404` | Statement request does not exist or is outside the caller's scope |
| `STATEMENT_ALREADY_PENDING` | `409` | A request is scheduled or processing |
| `STATEMENT_NOT_READY` | `409` | File cannot be downloaded because generation is not complete |
| `STATEMENT_FILE_EXPIRED` | `410` | File expiry has arrived or the provider confirms it is missing |
| `STATEMENT_RESEND_WINDOW_CLOSED` | `422` | A new resend is too close to expiry. Download eligibility continues until expiry |
| `STATEMENT_REQUEST_LIMIT_REACHED` | `429` | Customer is inside the 24-hour request window |
| `STATEMENT_RESEND_LIMIT_REACHED` | `429` | A new resend is inside the one-minute resend interval |
| `STATEMENT_GENERATION_FAILED` | `500` | Statement generation failed |
| `STATEMENT_SERVICE_UNAVAILABLE` | `503` | A required statement capability is unavailable or the file fails integrity verification |

A failed request can also carry `STATEMENT_LIMIT_EXCEEDED` in its metadata.
Both formats allow up to 5,000 effects and 4 MiB per complete file. The
customer can request a shorter range after a limit failure.

---

# 162. Statement and Financial History Boundary

Statement generation is read-oriented from a financial perspective.

It must never:

- modify a finalized financial transaction,
- modify accounting ledger entries,
- change account balances,
- delete financial history,
- or create a second financial record merely because a statement was requested.

The statement simply presents permanent financial history in the requested format.

Statements show the retained previous and resulting balances for selected
posted account legs. The normal customer transaction-history JSON shows
only account, direction and amount on each effect. Credit-card bills
summarize the card cycle, outstanding amounts and payments under §§89–92.
Admin ledger and purchase receipt fields follow their own contracts.

---

# 163. Notification and Statement Summary

| Operation | Method | Endpoint | Result |
|---|---|---|---|
| List notifications | `GET` | `/api/v1/notifications` | `200 OK` |
| Notification details | `GET` | `/api/v1/notifications/{notificationId}` | `200 OK` |
| Mark notification read | `POST` | `/api/v1/notifications/{notificationId}/read` | `200 OK` |
| Mark all read | `POST` | `/api/v1/notifications/read-all` | `200 OK` |
| Unread count | `GET` | `/api/v1/notifications/unread-count` | `200 OK` |
| Create statement request | `POST` | `/api/v1/statements` | `202 Accepted` |
| List statement requests | `GET` | `/api/v1/statements` | `200 OK` |
| Statement status | `GET` | `/api/v1/statements/{statementRequestId}` | `200 OK` |
| Download statement | `GET` | `/api/v1/statements/{statementRequestId}/file` | `200 OK` |
| Resend statement | `POST` | `/api/v1/statements/{statementRequestId}/resend` | `202 Accepted` |

---

# 164. Cross-Cutting API Summary

This summary describes the backend's V1 HTTP surface for direct local and
test use. Each route still requires its documented feature activation and
authorization. Production HTTP, scheduled invocations and provider
activation belong to Phase 16. See architecture §12 for the local and
packaged worker inventory.

## 164.1 Endpoint coverage result

“Complete” in this table refers to the corresponding backend workflow and
its local/test contract. The deployed environment and frontend have
separate acceptance gates.

| Area | Result |
|---|---|
| Authentication and password flows | Complete |
| Customer profile and preferences | Complete |
| Customer profile photo and R2-backed storage | Complete |
| Account metadata and account lifecycle | Complete |
| Account closure and branch-transfer workflows | Complete |
| Transfers and recipient verification | Complete |
| Transaction history and details | Complete |
| UPI management and PIN operations | Complete |
| Beneficiaries | Complete |
| Money requests | Complete |
| Scheduled UPI payments | Complete |
| Debit cards | Complete |
| Credit cards | Complete |
| Loan products and loan applications | Complete |
| Pre-disbursement loan destination | Complete |
| Loans and EMI operations | Complete |
| Manager branch context and branch work | Complete |
| Manager approvals/reviews | Complete |
| Manager debit-card limit review | Complete |
| Admin branches/managers | Complete |
| Admin loan products | Complete |
| Central Ledger and funding | Complete |
| Admin financial dashboard | Complete |
| Admin configuration/history | Complete |
| Audit search/details/export | Complete |
| Notifications | Complete |
| Statements | Complete in direct local/test mode |

## 164.2 Profile-photo flow

```text
Customer profile
      ↓
POST   /customers/me/profile-photo     upload
PUT    /customers/me/profile-photo     change
DELETE /customers/me/profile-photo     remove
      ↓
Cloudflare R2
      ↘
       PostgreSQL object reference/metadata
```

The customer's own profile receives a short-lived display URL when a photo exists.

When a customer verifies a phone-number recipient before payment, the response may include the recipient name and optional profile-photo view URL. The customer can open the photo through that temporary URL.

The profile photo remains presentation data. It is not an authentication factor, payment authorization factor or financial source of truth.

## 164.3 Recipient verification review

Phone-number verification continues to use the existing default-phone-UPI resolution:

```text
Phone number
    ↓
Customer default phone UPI
    ↓
Current eligible destination account
    ↓
Recipient details
    ├── Name
    ├── Other permitted confirmation details
    └── Optional profile photo
```

The photo preview does not replace final recipient revalidation at payment time.

## 164.4 Authentication and authorization consistency

All protected endpoints use the common authenticated-user context.

Ownership is checked for customer resources.

Branch assignment is checked for Manager resources.

Admin APIs are limited to the explicit bank-wide administrative capabilities defined by the requirements.

Frontend role checks are only convenience checks; the backend remains authoritative.

## 164.5 Pagination/filtering consistency

Use the endpoint-family contracts in §14 and the exact query keys in each
resource section. Count-based lists, loan slices, configuration-history
cursor arrays and bounded unpaged arrays expose different continuation
signals. Only routes documenting `sort` accept it, and only the documented
sort fields and directions are valid.

## 164.6 Error consistency

The common error envelope and status-code rules apply across all resources.

```text
400  invalid request
401  authentication failure
403  not authorized
404  not found/not visible
409  current-state/concurrency conflict
422  business validation failure
429  rate limit exceeded
500  unexpected internal failure
503  required dependency temporarily unavailable
```

The API never exposes stack traces, SQL errors, raw OTP values, PINs or
unrelated infrastructure identifiers. Simulated card credentials are available
only through the authorized single-field responses in §94.1.

## 164.7 Idempotency consistency

Critical state-changing requests use:

```http
Idempotency-Key: <unique-key>
```

This includes financial transfers, payment acceptance, important request submissions, card/loan financial operations, critical Admin financial changes and other operations where duplicate submission could create a duplicate business effect.

The PostgreSQL guard is final. Redis can accelerate duplicate detection but does not replace the database guard.

## 164.8 Concurrency consistency

The API contracts explicitly account for conflicting operations such as:

```text
transfer vs transfer
money-request accept vs cancel/decline
scheduled-payment cancel vs execution
loan offer/customer action vs final processing
card payment vs automatic payment
account suspension/reactivation vs scheduled expiry
branch-transfer approval vs cancellation
funding approval vs duplicate approval
Manager replacement vs branch work
configuration update vs stale Admin update
```

Only one valid state transition may win where operations conflict.

## 164.9 Financial integrity consistency

The API does not bypass the established financial model.

```text
Request
  ↓
Business validation
  ↓
PostgreSQL transaction
  ↓
Operational/account effects
  ↓
FinancialTransaction
  ↓
LedgerEntry
```

Finalized financial history is immutable and is never removed by normal API operations.

Financial corrections use new compensating/reversal events.

## 164.10 Asynchronous operation consistency

The API distinguishes between accepting a request and completing the underlying asynchronous work.

This applies to areas such as:

- Scheduled payments
- Statement generation
- Statement email resend
- Branch decommissioning
- Manager/Admin workflows that intentionally schedule future actions

Where the final result is not known at request time, the API returns the appropriate pending/accepted response and exposes the relevant resource state through its read endpoint where available.

## 164.11 Supporting-service failure boundaries

Redis remains an accelerator and cache, not the financial source of truth.

R2 stores profile-photo objects and temporary statement files; its failure may degrade the related photo/statement operation but must not break unrelated banking operations.

Notification provider failures do not reverse completed financial operations.

## 164.12 Out of Scope for V1

- Direct Admin customer-edit/impersonation APIs
- Direct Trust Score editing APIs
- Financial transaction edit/delete APIs
- Permanent scheduled-payment history APIs
- SMS APIs
- Physical account/branch deletion APIs
- Generic unrestricted configuration key/value updates
- Customer-facing SNS/SQS/DLQ/provider-management APIs
- Permanent public customer-photo URLs

---

# 165. Customer Payment Quotations

Use authenticated `POST` with JSON and the same customer role, origin rules,
and HTTP activation as the corresponding submission route. Quote requests
use the instruction fields below. They require no idempotency key, UPI PIN,
or verification challenge.

| Payment | Quote route under `/api/v1` | Instruction fields |
|---|---|---|
| Direct Account + IFSC | `/transfers/account-ifsc/quote` | `sourceAccountId`, `destinationAccountNumber`, `destinationIfsc`, `amount`, optional `remark` |
| Saved beneficiary | `/transfers/account-ifsc/quote` | `sourceAccountId`, `beneficiaryId`, `amount`, optional `remark` |
| Own-account transfer | `/transfers/own-account/quote` | `sourceAccountId`, `destinationAccountId`, `amount`, optional `remark` |
| UPI address | `/transfers/upi/quote` | `sourceAccountId`, `destinationUpiAddress`, `amount`, optional `remark` |
| Phone number | `/transfers/phone/quote` | `sourceAccountId`, `destinationPhoneNumber`, `amount`, optional `remark` |
| Money-request acceptance | `/money-requests/{id}/accept/quote` | `sourceAccountId`. The pending request supplies principal, recipient and remark. |
| Scheduled UPI authorization | `/scheduled-payments/quote` | `sourceAccountId`, textual `sourceUpiId`, `recipient` (`type` and `value`), `amount`, `scheduledAt`, optional `remark`. Both recipient types in §77.1 are supported. |

A successful quotation returns `200 OK` with `Cache-Control: no-store`.

```json
{
  "quoteId": "ba10df0f-6e12-4f18-9fbc-959e32b60810",
  "principal": 500.00,
  "fee": 1.25,
  "totalDebit": 501.25,
  "recipientName": "Example Customer",
  "expiresAt": "2026-12-23T09:05:00Z"
}
```

Amounts are exact INR values. A fee-free instruction returns `fee: 0.00`.
The total is principal plus fee. Quote validity uses an exclusive database
timestamp up to five minutes after issuance. A money request's expiry can
shorten that window. Schedule creation rechecks the permitted scheduling
window independently of quote expiry. Quotation
checks source ownership, current recipient eligibility and beneficiary cooling.
It neither reserves money nor guarantees that balances, limits or eligibility
will still permit execution.

The new frontend must obtain a quote, display the returned recipient name,
principal, fee and total debit, and wait for customer confirmation. Submit
the reviewed instruction to its existing payment route with `quoteId`, an
`Idempotency-Key`, and the PIN where required. On `202`, follow the existing
OTP verification flow and resubmit the same instruction, quote ID and key
with the verified challenge. The server determines the OTP requirement
from current policy. Existing unquoted clients retain the original contract
by omitting `quoteId`. An explicit null or malformed quote ID returns
`400 VALIDATION_FAILED`.

A new submission with an expired, used, unknown, foreign or mismatching
quote returns `409 PAYMENT_QUOTE_REVIEW_REQUIRED` without posting funds.
Changes to the normalized instruction, resolved recipient or applied fee
require a new quote. Ownership, eligibility and limit failures can return
the existing payment errors. The frontend must request a new quote and
confirmation when review is required and use a new idempotency key and
proof for the new attempt. It must never retry by omitting `quoteId`.

The quote is single-use for a new finalized attempt, including a finalized
insufficient-funds receipt. A matching retained idempotency replay returns
the original result even after quote expiry, cleanup, or request deletion.
The quote ID is part of the replay and OTP bindings. Replaying an existing
key with a different quote ID conflicts. Current PIN verification and
existing eligibility rules for replays still apply.

For scheduled payments, creation authorizes the reviewed fee as a ceiling
and persists it with the instruction. The quote deadline applies to
creation. The later worker uses the saved authorization, can charge a lower
applicable fee, and rejects a fee above the ceiling with
`AUTHORIZED_FEE_EXCEEDED`.

### Private worker invocation contracts

Public HTTP contracts are unchanged. Live dispatch is blocked. The non-web
`ScheduledJobsHandler` accepts a strict JSON object of up to 1,024 bytes
for an internal job. In prod, only `SCHEDULED_PAYMENT` may use its external
entry point and must use the configured exact alias. The additional field
`scheduledPaymentId` is a canonical UUID string. Wake-dispatched branches
use the planned slot loaded from PostgreSQL.

`DemandWakeHandler` accepts up to 128 bytes, for example
`{"version":1,"revision":"f455599d-5a98-441e-aa7d-9c70f38f6192"}`.
The version is the JSON integer 1. The revision is a canonical lowercase
UUID. It resolves family, deadline and slot from PostgreSQL. Email and
Telegram push handlers accept up to 256 bytes with integer `version` 1,
their exact `channel`, and canonical `deliveryId` and `leaseOwner` UUIDs.
Extra keys, duplicate keys, wrong types and trailing JSON are invalid.
An exact function alias and an authorized runtime are required. The
invoker's identity is enforced by IAM. A stale or completed revision
can settle without running business work. An in-progress registration
fails for bounded redelivery.

Unconfirmed mandatory wake registration maps to HTTP 503
`WORK_SCHEDULING_UNAVAILABLE`. Clients retain their existing idempotency and
outcome lookup rules. An earlier isolated operation can already be committed.
Unconfirmed optional notification registration preserves the business commit
and records work for manual recovery.

The separately authorized non-web repair handler accepts an exact `family`
and optional Boolean `apply` in one JSON object. Preview is the default.
See [manual wake recovery](architecture.md#manual-wake-recovery).
