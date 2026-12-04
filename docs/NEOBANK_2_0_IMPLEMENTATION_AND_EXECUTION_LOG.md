
# NeoBank 2.0 Implementation and Execution Log

**Updated:** 2026-12-04
**Purpose:** Record implementation decisions, verification evidence, tooling issues, and remaining work without claiming that unbuilt or unverified capabilities are complete.

## 1. Blueprint authority and product boundary

The user designated these local documents as the project references:

- **Primary goal:** `NeoBank_2_0_Master_Blueprint_v2.1_Financial_Hardening-primary.md`
- **Secondary goal:** `NeoBank_2_0_Master_Blueprint_v2.1_Financial_Hardening-secondary (2).md`

The primary file is the Financial Systems Hardening Addendum. It governs money correctness, provider verification, ledger integrity, idempotency, concurrency, recovery, security, and operational controls. The secondary file is the product and engineering blueprint. It defines the payer Android application, Mode 1 bank-channel handoff, Mode 2 offline-payer Web-Claim simulation, and supporting operations surfaces. Where the product blueprint is less specific about financial safety, the primary addendum's stricter control applies.

The product is **not** a live offline payment rail. Mode 1 guides the payer to an existing bank-controlled USSD or supported UPI 123PAY flow; NeoBank must not collect the bank PIN or claim bank success solely because a dialler opened. Mode 2 moves synthetic demo value only, with an offline payer and an online merchant browser. Real-money custody and settlement are outside the current project boundary.

No repository `AGENTS.md` was found during the review. The blueprint files are kept as local references and are not included in this implementation log's source changes.

## 2. Repository and implementation baseline

The repository is a brownfield application, not a new Android project:

- **Backend:** Java 25 target, Spring Boot 4 modular application, PostgreSQL, Flyway, Redis, Maven Wrapper.
- **Existing web client:** Next.js frontend.
- **Android:** No Android Gradle project or `AndroidManifest.xml` was found during inspection.
- **Tests:** Spring integration tests use Testcontainers for PostgreSQL and Redis.

The work so far hardens and extends the existing backend. It does **not** yet deliver the blueprint's Android payer app, Mode 1 UI, merchant Web-Claim flow, or complete first product vertical slice.

## 3. Work implemented

### 3.1 Runtime and baseline hardening

- Set the Java build target and container runtime to Java 25; the user installed Temurin JDK 25.0.5.1.
- Added fail-fast validation for required signing secrets and moved runtime secrets to environment/local ignored configuration. `backend/.env.example` contains placeholders, not real credentials.
- Added configurable CORS, health/readiness probes, Redis-backed rate limiting, loopback-only local Compose port bindings, and GitHub Actions checks.
- The user reported rotating the previously exposed Google API key. This log contains no credential values. Provider-side revocation and any Git-history cleanup have not been independently verified.

### 3.2 P0 financial containment

- Retired the legacy client-callable `/topup/confirm` credit endpoint and legacy top-up webhook; both return HTTP 410.
- Retired new payout requests and legacy payout callbacks.
- Changed aged `PROCESSING` payouts to `UNKNOWN`; a timeout no longer causes an automatic wallet credit/refund. Payouts remain disabled because provider submission and authoritative reconciliation are not implemented.
- A source audit found the wallet HTTP controller is read-only, generic wallet credit/debit methods have no production Java call sites, and the chat action surface can execute only a transfer through `TransferService`. The retired top-up and payout endpoints have HTTP 410 integration tests. This closes the known backend client-minting path; it does not certify an environment that has not been deployed.

### 3.3 Journal foundation and reconciliation

- `V15__journal_foundation.sql` adds the chart of accounts, source-unique journal headers, immutable journal lines, deferred balance enforcement, wallet balance projections, and legacy balance reconciliation records.
- Existing non-zero wallet balances are journaled against migration suspense and frozen pending source-evidence review. Legacy one-sided ledger entries are not represented as verified double-entry events.
- `JournalService` posts wallet adjustments and P2P transfers with corresponding wallet/projection changes in the same database transaction.
- The hourly reconciliation job now checks global journal debit/credit totals and compares wallet rows and projections with journal-derived wallet liabilities. It reports mismatches and does not silently alter balances.
- `V18__journal_reconciliation_cases.sql` adds durable, stable-keyed cases for trial-balance mismatches, unbalanced journal transactions, and per-wallet balance mismatches. Repeated observations update the latest snapshots and occurrence timestamps/counters instead of creating duplicate cases.
- `V20__reconciliation_maker_checker.sql` adds typed projection-rebuild requests, recorded before/after balances, separate maker/checker identities, required reasons/evidence references, and append-only action events. An immutable database trigger rejects event updates/deletes.
- Admins can inspect reconciliation cases, requests, and event history. Only a wallet-projection mismatch can be proposed for rebuild, and approval rechecks the exact stored snapshot under a wallet row lock. Rebuild is blocked unless wallet balance equals its journal-derived balance and the global journal is balanced; it updates only `wallet_balance_projections`, never wallet balances or journal lines. Wallet-vs-journal mismatches remain open for manual investigation.
- `V21__separate_admin_roles.sql` introduces database-provisioned `ADMIN` roles. Admin authority is no longer inferred from account tier or token claims; there is no self-service grant endpoint. A previous integration attempt confirmed the old tier-based admin route was unreachable because the users table permits only `FREE`/`PREMIUM`.
- Reconciliation status can now be `OPEN`, `IN_REVIEW`, or `RESOLVED`. Repeated observations preserve `IN_REVIEW`; a later observed mismatch reopens resolved cases. Cases are not automatically resolved just because a later audit does not report them.
- Testcontainers coverage verifies a balanced journal, detects a deliberately corrupted projection, and confirms repeated observations persist one open case without changing wallet or projection balances. The migration test starts from representative V16 data and migrates forward through the current schema while preserving legacy transfer rows and null request hashes.

### 3.4 Razorpay test-mode foundation

- `V16__provider_payment_model.sql` adds payment intents, provider orders, payment attempts, and a durable webhook-inbox schema.
- Authenticated `/topups` endpoints create an order server-side, return the caller's own intent status, and accept Checkout verification evidence.
- The provider client uses a fixed HTTPS Razorpay API host, server-side Basic Auth, request timeouts, and response validation. The feature is disabled by default and rejects non-test key IDs.
- Checkout verification checks the signature against the internally stored order, then queries provider payment state and compares order, payment ID, captured status, integer paise amount, and INR currency.
- Payment-intent idempotency is scoped to the user and includes a request hash. The default order cap is ₹10,000; the minimum is ₹1.
- Matching provider-verified captured payments transition to `CAPTURED_POSTED` after atomic wallet, journal, projection, and outbox updates; mismatches go to `REVIEW_REQUIRED`; ambiguous order creation becomes `ORDER_UNKNOWN`.
- Added the Razorpay webhook endpoint at `/webhooks/razorpay`. It verifies HMAC-SHA256 over bounded, exact raw request bytes using the dedicated `RAZORPAY_WEBHOOK_SECRET`, separate from Checkout credentials.
- Webhook events are durably stored before acknowledgement, deduplicated by provider event ID and payload hash, and identical deliveries return success without repeated processing. Reuse of an event ID with a different payload is rejected and leaves a durable conflict hash/count for investigation.
- Added a lease-based inbox worker with bounded batches, `SKIP LOCKED` claims, expired-lease recovery, exponential retry, dead-lettering, and provider-state lookup for `payment.captured` and `order.paid`. Unknown event types remain stored and are safely acknowledged.
- Captured events use the same idempotent payment-attempt and atomic posting path as Checkout, record that Checkout signature verification was not the evidence source, and transition to `CAPTURED_POSTED` only after all database effects commit. Provider settlement remains separate and unclaimed.
- Added V19 inbox diagnostics and expired-lease indexing. Webhook payloads are currently stored as raw bytes in PostgreSQL; production deployment must restrict database access and apply the platform's data-at-rest protection and retention policy.
- Top-up tests use a fake provider. The database-backed posting and Checkout/webhook race tests pass under Testcontainers; no live or Razorpay sandbox account integration was exercised.

### 3.4.1 Atomic captured top-up posting

- Added forward-only migration `V23__topup_journal_posting.sql`: a `PROCESSOR_CLEARING_RECEIVABLE` asset account and a `CAPTURED_POSTED` payment-intent state. Existing migrations remain unchanged.
- Checkout and webhook capture now converge on `CapturedTopupPostingService` only after their existing signature/provider checks. Provider network calls remain outside the posting transaction.
- A single database transaction locks the payment intent and wallet, persists the captured attempt, updates wallet value and its projection, posts the balanced clearing-receivable debit / wallet-liability credit, writes one `TOPUP_COMPLETED` outbox event, and transitions the intent to `CAPTURED_POSTED`.
- The provider payment ID is the unique journal source ID. Repeated Checkout/webhook delivery returns the existing posted status without a second wallet mutation, journal, or outbox event. A distinct second capture for the same intent is retained as a `REVIEW_REQUIRED` attempt and is not credited again.
- A capture completed after the wallet is frozen is still recorded as a wallet liability; the wallet remains frozen, so ordinary wallet spending continues to be blocked. This preserves the captured customer claim without weakening the freeze control.
- Added Testcontainers coverage for balanced account lines, wallet/projection/outbox effects, duplicate Checkout, Checkout/webhook race, a second distinct capture, and capture after wallet freeze. The full backend test run passed after Docker Desktop finished starting.

### 3.4.2 Provider reconciliation for captured top-ups

- Added forward-only migration `V24__topup_provider_reconciliation.sql` with due-check timestamps, durable leases, attempt counts, and last-check/error evidence for provider orders.
- Extended the Razorpay gateway to fetch every payment for a known order through `GET /v1/orders/{id}/payments`; malformed provider collections or payment fields fail explicitly instead of being treated as an empty result.
- Added a scheduled, batch-limited reconciler that runs only while Razorpay is enabled, claims orders with `SKIP LOCKED`, and checks provider state outside the claim transaction. Retries continue indefinitely with exponential delay capped at one hour; expired leases are reclaimable.
- Captured payments are revalidated against the stored order, INR currency, and expected paise amount and use the existing atomic posting service. Authorized/failed payments are not credited; mismatches and additional captures move to `REVIEW_REQUIRED`.
- Testcontainers coverage verifies recovery when a captured payment has no webhook/callback, no credit before capture, later capture recovery, provider lookup retry, mismatch review, extra-capture review, and a Checkout/reconciler race. A local HTTP contract test verifies the authenticated order-payments request and strict response parsing. No live or Razorpay sandbox account was used.

### 3.4.3 Recovery of ambiguous order creation

- Added forward-only migration `V25__unknown_order_recovery.sql` for durable leases, attempts, next-check timestamps, and last-check/error evidence on `ORDER_UNKNOWN` intents.
- The order-creation receipt is deterministic from the payment-intent UUID and within Razorpay's documented receipt length. A scheduled worker searches the authenticated Razorpay order list by that receipt; an empty result stays unresolved and retries indefinitely with backoff capped at one hour. It never creates a replacement provider order. Defaults are a 30-second poll, batch size 20, and a 120-second lease.
- A single result is persisted only when its receipt, provider ID, amount, currency, and known order status match the internal intent. Multiple, mismatched, or conflicting results transition to `REVIEW_REQUIRED`; recovered `created`/`attempted`/`paid` orders enter the existing payment reconciliation flow.
- Testcontainers coverage verifies provider-created/order-response-lost recovery, same-key retry without another order, empty-result retry, provider lookup outage recovery, and review for multiple or mismatched results. A local HTTP contract test verifies the receipt query and response parsing. No live provider call was made.

### 3.5 P2P transfer idempotency and concurrency

- Added `V17__transfer_idempotency_and_wallet_locks.sql`: new transfer requests persist a SHA-256 request hash, and idempotency keys are unique per sender rather than globally. Existing rows retain a null hash and are safely compared using their persisted sender, receiver, and amount when replayed.
- Transfer reservation now uses PostgreSQL `INSERT ... ON CONFLICT ... DO NOTHING RETURNING` inside the financial transaction. A same-sender/same-key/same-request retry returns the committed transaction; a changed request returns HTTP 409. An unresolved stored status is not re-executed.
- Replaced the transfer-only Redis sender lock with ordered PostgreSQL wallet row locks. Wallet credit and debit operations use the same per-wallet database lock; P2P transfers lock both wallet rows in ID order.
- Transfer, journal/projection updates, legacy ledger entries, and outbox event remain within the same transaction. Journal source IDs now use sender and persisted transaction ID, so sender-scoped idempotency keys cannot collide in the journal. Outbox events include the transfer ID for traceability.
- Added Testcontainers cases for same-request replay, changed-payload conflict, same idempotency key across different senders, concurrent same-key delivery, 20 concurrent spending attempts against a fixed balance, and opposite-direction transfers.
- `TransferFlowTest` includes durable reconciliation-case and maker-checker behavior. The full backend suite and an isolated V16 forward-migration test pass with Docker/Testcontainers running.

### 3.5.1 Bounded retries for financial database transactions

- Added a reusable transaction boundary for idempotent P2P transfer and captured-top-up posting operations. Each attempt starts and completes its own transaction so commit-time failures are included and a retry cannot reuse a rollback-only transaction.
- Retries only PostgreSQL SQLSTATE `40P01` (deadlock) and `40001` (serialization failure), up to three total attempts with exponential full jitter. Business errors, uniqueness violations, connection/timeout failures, and provider/network calls are not retried by this helper.
- The original exception is propagated after the retry limit; no success-shaped fallback is returned. Calls made inside an existing transaction are rejected so a caller cannot accidentally defeat the transaction boundary.
- Focused tests verify both retryable SQLSTATEs, rollback/commit counts, non-retryable errors, attempt limits, and the active-transaction guard. Existing Testcontainers transfer concurrency and top-up posting tests exercise the wired operations.
- Final full backend test run passed with no test errors/failures reported; the runner did not provide a test count. No persistent database migration was needed or performed.

### 3.5.2 Idempotent chat transfer confirmation

- The premium chat confirmation now carries a server-generated idempotency key from the proposal response through the confirm request. Repeating the same confirmation reuses that key instead of generating a new one.
- Chat confirmation errors now propagate through the normal API error handler rather than being returned as HTTP-200 success-shaped chat text. The frontend keeps the confirmation available after a failed request, preserving its original key for a retry.
- `ChatServiceTest` verifies repeated confirmations pass the same key to the transfer service and that idempotency conflicts remain API errors. The full backend test runner passed after this change; frontend TypeScript/build validation is blocked because npm is unavailable in the current agent environment.

### 3.6 Transactional outbox reliability

- `V22__outbox_leases_and_dead_letters.sql` adds stable UUID event identities, explicit `PENDING`/`CLAIMED`/`PUBLISHED`/`RETRY_WAIT`/`DEAD_LETTER` states, attempt counts, retry timestamps, lease owner/expiry, safe error codes, and replay counts. Existing published/retried rows are mapped into the new state model; earlier migrations remain unchanged.
- `OutboxRepository` claims bounded batches with PostgreSQL `FOR UPDATE SKIP LOCKED`, reclaims expired leases, increments attempts at claim time, and checks lease ownership before success/failure transitions. External notification delivery runs outside database transactions.
- Failed deliveries use capped exponential backoff with jitter and move to `DEAD_LETTER` at the attempt limit. Invalid payloads and unsupported/retired event types are dead-lettered rather than acknowledged as successful.
- Database-provisioned admins can inspect a cursor-paginated dead-letter list and request a replay with a reason. Replay resets the current attempt counter while preserving the previous error and attempt snapshot in an append-only audit event. The API does not expose event payloads.
- `OutboxService` now uses Jackson serialization instead of manual JSON string concatenation.
- Testcontainers coverage exercises concurrent exclusive claims, expired-lease reclamation and stale-owner rejection, retry/dead-letter transitions, replay audit evidence, and admin endpoint authorization/routing.
- Delivery remains at-least-once. A process crash after a successful email/SMS send but before marking the event published can duplicate the notification; the current providers do not offer a demonstrated idempotency key. No outbox event may trigger a financial command without a provider-side idempotency/reference strategy.

### 3.7 Financial exception review and webhook operations

- Added forward-only migration `V26__financial_exception_review.sql`. It adds a terminal `DISMISSED` state for dead-lettered provider webhooks, append-only admin event tables, and a backfilled review history for existing `REVIEW_REQUIRED` top-up intents.
- Database-provisioned admins can inspect cursor-paginated webhook dead letters and payload-hash conflicts. The API never returns raw webhook bodies. Conflict review stores the reviewer, reason, evidence reference, and conflict count; any later conflicting payload resets the review marker and reopens the item.
- Webhook dead letters can be replayed or dismissed only with a reason and evidence reference. Replay resets the attempt counter and returns the event to `RETRY`; dismissal moves it to `DISMISSED`. Both actions record immutable audit events and reject repeated actions against a state that is no longer eligible.
- Admins can inspect open `REVIEW_REQUIRED` top-up cases and their event history, then dismiss a review queue item with a reason and evidence reference. Dismissal deliberately leaves the payment intent in `REVIEW_REQUIRED` and does not change wallets, journal entries, or payment attempts. V27 later adds a separate maker-checker repair for the narrow case of an exactly matching provider capture with no recorded attempts; refunds and other cases remain separate.
- Testcontainers coverage verifies admin-role enforcement, event privacy, conflict-review reopening, audited replay/dismissal, repeat-action conflicts, and that top-up dismissal cannot credit or otherwise alter financial state. The full backend test runner passed with no errors/failures reported; the runner provided no test count. V26 was applied only to disposable test databases, not to a persistent environment.

### 3.8 Maker-checker repair for an unposted captured top-up

- Added forward-only migration `V27__topup_capture_repair_maker_checker.sql` with maker/checker requests and append-only decision events. The migration is verified only in disposable Testcontainers databases; no persistent database has been migrated.
- A maker can request repair only for a `REVIEW_REQUIRED` intent with a stored provider order and **no recorded payment attempts**. The request snapshots payment ID, order, amount, and currency. A separate admin must approve or reject it; self-approval is blocked.
- Approval fetches the payment from Razorpay immediately before the financial transaction and requires exact payment/order/amount/currency matches plus terminal `captured` state. The transaction rechecks the request and intent snapshots, prevents reused payment IDs and existing capture journals, records the attempt, and reuses the atomic wallet/journal/projection/outbox posting path. A mismatch or provider-verification failure makes no financial change.
- This repair is intentionally narrow. It does not repair intents with prior attempts, refund duplicate captures, infer settlement, or resolve provider ambiguity. Those cases remain in review and require the separate refund/settlement policies and workflow in the blueprint.
- Admin API sequence: `POST /api/v1/admin/topups/review/{intentId}/capture-repair-requests`; inspect via `GET /api/v1/admin/topups/capture-repairs?status=PENDING`; approve/reject via `POST /api/v1/admin/topups/capture-repairs/{requestId}/approve` or `/reject`; inspect immutable evidence via `GET /api/v1/admin/topups/capture-repairs/{requestId}/events`. These routes require `ADMIN`; the maker must provide a reason, evidence reference, and provider payment ID, and a different admin must supply a decision reason.
- Testcontainers coverage verifies maker/checker separation, provider verification, atomic posting, audit linkage to the resulting journal transaction, mismatched-provider no-credit behavior, existing-attempt rejection, and admin-only access. The backend test runner reported all tests passed with no failures; it provided no count. V27 has not been applied to any persistent environment.

## 4. Sequencing decisions

The work follows the primary addendum's controls while preserving its suggested migration sequence:

1. Contain unsafe direct credit and payout-timeout behavior.
2. Put journal foundation in V15 and provider/payment tables in V16, as specified by the addendum's migration sequence and approved during implementation.
3. Implement the server-side Razorpay test-mode order and verification path, initially holding captured payments pending journal posting.
4. Add journal reconciliation checks and durable review cases before taking on further money-moving behavior.
5. Add P2P sender-scoped idempotency and database wallet locking before expanding to additional financial flows.
6. Implement raw-body webhook intake and lease-based provider-event processing, then post verified top-ups atomically through the journal, wallet projection, and outbox.

The addendum's remediation priority list and its suggested migration numbering are separate concerns: its work priorities discuss Razorpay, webhooks, journal, and concurrency, while its migration sequence reserves V15 for journal and V16 for provider payments. The V15 file also retains the payout `UNKNOWN` safety transition. A previously drafted payout-only V15 was replaced. **Before applying any migration to a persistent environment, inspect `flyway_schema_history`; never replace or edit a migration already applied to that database.**

The addendum's ordered priority summary and its detailed file-by-file remediation table label webhook and journal work differently. The work established the journal foundation, hardened P2P transfer idempotency/concurrency, and now posts captured top-ups only after the shared Checkout/webhook verification path. This does not authorize wallet credit from an unverified webhook or claim provider settlement.

## 5. Engineering principles used

- **Fail closed:** missing or invalid required secrets and unsafe provider states must not become successful financial actions.
- **Evidence before value movement:** client callbacks are signals, not proof of capture or authority to credit.
- **Unknown is not failure:** timeouts do not prove that a payout failed; do not release funds or create a refund based only on elapsed time.
- **Double-entry accounting:** journal entries balance at the database boundary; posted journal lines are immutable and corrected by later entries.
- **Idempotency at multiple boundaries:** client commands, provider events, and accounting source postings each need independent duplicate protection.
- **Database integrity over cache locks:** Redis can coordinate work, but financial correctness must ultimately be enforced by durable database transactions and constraints.
- **No silent reconciliation:** report mismatches; do not invent, erase, or silently repair value.
- **Small, reviewable increments:** isolate migrations, service behavior, tests, and directly related documentation; do not mix unrelated cleanup into financial changes.
- **Explicit verification:** distinguish tested backend behavior from live provider, frontend, deployment, or operational claims.
- **No commit or deployment unless explicitly requested.** The blueprint source files are not to be staged or committed unless the user changes that instruction.

## 6. Tools and technologies used

| Area | Tools / technology | Use |
|---|---|---|
| Code inspection | Repository file search, `rg`, file/range views, glob search | Locate implementations, migration history, relevant blueprint sections, and tests before editing. |
| Code changes | Patch-based edits | Make focused source, test, and documentation changes. |
| Java runtime | Temurin JDK 25.0.5.1 | Match the configured Java 25 release target. |
| Build and tests | Maven Wrapper (`mvnw.cmd`), Maven Compiler Plugin, Surefire | Compile and run the backend test suite. |
| Backend | Java, Spring Boot 4, Spring Security, Spring JDBC/JPA | Implement authenticated APIs, provider adapter, ledger posting, scheduled checks. |
| Persistence | PostgreSQL, Flyway | Enforce journal invariants and evolve schema through forward migrations. |
| Test infrastructure | JUnit, Spring Boot tests, Testcontainers | Exercise the backend against PostgreSQL and Redis containers. |
| Coordination / limits | Redis | Apply rate limits and existing coordination behavior; not treated as the financial source of truth. |
| Existing product UI | Next.js | Existing web UI; Android and Web-Claim product surfaces are not yet implemented. |
| Financial concurrency | PostgreSQL transactions and `SELECT ... FOR UPDATE` | Serialize wallet mutations and reserve a sender-scoped idempotency key durably. |

PowerShell and npm were unavailable in the general agent shell. Java build/test tools remained available; an earlier Docker engine startup failure was resolved and subsequent backend Testcontainers suites passed. Frontend build/lint validation is still blocked until npm is available.

## 7. Build and test evidence

The prior full backend suite was run from `E:\Code\NeoBank\backend` using:

```powershell
.\mvnw.cmd test
```

**Latest completed full backend test run before top-up journal posting:**

```text
Tests run: 46, Failures: 0, Errors: 0, Skipped: 0
```

The Java test runner reported that all tests passed in that earlier increment. Surefire XML reports confirm 46 tests across 13 suites, with 0 failures, 0 errors, and 0 skipped. The focused `OutboxReliabilityTest` passed 4 tests with no failures, errors, or skips. The focused webhook verification unit suite reports 3 passing tests; the earlier focused webhook/migration run passed 15 tests. Those top-up assertions preceded journal posting and are not evidence for the current top-up implementation.

**Current top-up posting increment:** `build_java_project` succeeded using Temurin JDK 25.0.5.1 and Maven 3.9.9. The first Testcontainers attempt occurred while Docker Desktop was still starting and could not access `\\.\pipe\docker_engine`. After Docker Desktop reported the engine running, `appmod-run-tests-for-java` reported: **“All tests passed! There are no test errors/failures in the project.”** The runner did not provide an exact test count. The testcontainers run exercised the migration and new integration assertions; no persistent database migration was run.

**Current provider reconciliation increment:** the Java build succeeded and `run_tests_for_java` reported **“All tests passed! There are no test errors/failures in the project.”** The runner did not provide an exact count. Testcontainers applied V24 to its disposable database and exercised the reconciliation worker; no persistent database migration or live provider call was made.

**Current ambiguous-order recovery increment:** the Java build succeeded and the full backend test run reported **“All tests passed! There are no test errors/failures in the project.”** The runner did not provide an exact count. Testcontainers applied V25 to its disposable database and exercised receipt-based recovery; no persistent database migration or live provider call was made.

**Current financial exception review increment:** the full backend test runner reported **“All tests passed! There are no test errors/failures in the project.”** The runner did not provide an exact count. Testcontainers applied V26 to disposable databases and exercised the new review/replay workflows. No persistent database migration was performed.

**Frontend validation remains blocked:** npm is unavailable in the agent environment, so frontend build/lint/type validation and the home-route probe have not run.

Earlier focused `TransferFlowTest`, `TransferIdempotencyMigrationTest`, and `SecurityConfigTest` runs passed: 15 tests, 0 failures, 0 errors, and 0 skipped. Coverage includes distinct maker/checker, rejected and stale approvals, admin role lookup independent of tier/JWT claims, and wallet-vs-journal mismatch blocking. Those results predate the current top-up increment.

These results do not verify the Next.js lint/build, Android compilation, hosted CI, live Razorpay behavior, a persistent database migration, deployment, backup/restore, or release acceptance gates.

## 8. Tooling and implementation issues encountered

| Issue | Cause | Resolution / status |
|---|---|---|
| `'pwsh' is not recognized` when starting Maven Wrapper | `mvnw.cmd` searches for Windows PowerShell and falls back to `pwsh`; neither was on the current shell's PATH. | In the user's PowerShell session, add `C:\Windows\System32\WindowsPowerShell\v1.0` to `$env:Path`, then run `.\mvnw.cmd`. |
| `release version 25 not supported` | Maven was using JDK 21 even though a different terminal had shown Java 25. | Set `JAVA_HOME` and prepend its `bin` directory to PATH in the same shell; confirm `java`, `javac`, and `.\mvnw.cmd -version` report Java 25. |
| PowerShell parser rejected comma-separated `-Dtest` list | The comma-containing property was passed without PowerShell-safe quoting. | Quote the full `"-Dtest=ClassA,ClassB"` argument. A later plain `.\mvnw.cmd test` avoided that issue for the full suite. |
| Maven reported “No goals have been specified” | The wrapper invocation did not deliver a lifecycle goal; no tests ran in that attempt. | Re-run the exact wrapper command with `test` as a separate argument. |
| Compilation rejected duplicate local variable `existing` in `TopupService.createOrder` | The duplicate-key recovery branch redeclared a name already used in the method scope. | Rename the recovery-branch local to `existingAfterRace`. |
| Spring context failed to load due to missing Jackson 2 `ObjectMapper` bean | The application did not provide the Jackson 2 bean required by the new client; similar existing services construct their own mapper. | The provider client now owns its mapper; the test helper does not autowire an absent bean. |
| Test helper could not deserialize `Instant` | A manually constructed Jackson mapper lacked the Java Time module. | Read the JSON response as a tree and parse `createdAt` explicitly with `Instant.parse`. |
| New mismatch test failed after cleanup | The assertion expected the intentionally altered projection after a `finally` block had restored it. | Assert the mismatch while the test value is altered, and restore the row in `finally` so tests do not leak corrupted state. |
| Initial webhook integration context failed to load | New webhook services expected a Jackson 2 `ObjectMapper` bean, which this Spring Boot 4 application does not provide. | The webhook processor and intake service now construct their own parser, following the existing Razorpay API client pattern; focused Testcontainers tests and full suite then passed. |
| Admin reconciliation tests initially could not create admins | Admin authority was inferred from `tier='ADMIN'`, but V1 constrains tiers to `FREE` and `PREMIUM`. | Added a separate, database-provisioned admin-role table and load the role from the database for each authenticated request; a tier claim alone cannot grant admin access. |
| Reconciliation negative-path test polluted later transfers | A test deliberately changed the wallet row/projection without restoring it, affecting another test in the shared Testcontainers database. | Added `@AfterEach` cleanup restoring only the affected test wallet/projection from journal-derived balances; the focused suite then passed. |
| Initial Testcontainers run could not start | The test process could not access the Docker engine named pipe (`\\.\pipe\docker_engine`) while Docker Desktop was still starting. | Waited for Docker Desktop to report the engine running, then reran the Java test suite; the runner reported all tests passed. |
| Local Compose services are separate from Testcontainers | The test runner starts temporary database/cache containers for tests; it does not leave the developer's Compose stack running. | For host-run development, start `postgres` and `redis` with `docker compose up -d postgres redis` from `backend`; use `docker compose up -d --build` to start the full containerized stack. |
| Frontend validation could not run | npm is not available in the agent environment; local compile/dependency attempts and the dedicated dependency installer failed with `'npm' is not recognized`. The standalone validator also found no eval plan, whose required test assertion needs a usable test runner. | Removed the temporary Vitest/test-script edit to avoid leaving `package.json` inconsistent with `package-lock.json`. No eval plan was added or weakened. Frontend type/build and home-route HTTP probe remain unverified; no alternate package manager was used. |

## 9. Current limitations and release blockers

- The core payer Android APK, Keystore device registration, Room persistence, offline QR parsing, and onboarding are not implemented.
- Mode 1 *99#/123PAY guidance and honest status tracking are not implemented.
- Mode 2 grants, offline signed offers, merchant browser challenge, payer response signing, redemption, and one-time simulated settlement are not implemented.
- Journal coverage is incomplete for all economic events. Verified Razorpay test-mode captures now post to processor clearing and wallet liability atomically, and the narrowly scoped V27 repair posts eligible captured-but-unposted payments through that same atomic path. Refunds, payouts, settlement, and other economic events are not fully journaled. Projection-only mismatches can be rebuilt after a maker-checker approval; wallet-vs-journal and global journal discrepancies remain investigation-only.
- Cross-flow idempotency and database concurrency controls remain incomplete. P2P transfer and captured-top-up posting now use database row locks/idempotency and bounded retries for deadlock/serialization aborts; other financial mutations and their transaction/retry policies still need coverage.
- Payouts are safe only in the sense that they are disabled and timeout does not auto-refund. Provider submission, status reconciliation, refunds, and reviewer resolution are not implemented.
- Webhook raw-body authentication, durable deduplication, and a lease/retry/dead-letter worker are implemented. Known provider orders have captured-payment reconciliation, and `ORDER_UNKNOWN` intents use receipt lookup without creating replacement orders; both workflows pass Testcontainers scenarios. An empty receipt lookup remains unresolved, and no live or Razorpay sandbox account flow has been exercised.
- V26 adds admin-only inspection and audited replay/dismissal for webhook dead letters, review of provider-event payload conflicts, and evidence-backed dismissal of top-up review queue items. V27 adds maker-checker repair only when an authoritative captured payment exactly matches a review-required intent that has no recorded attempts. Duplicate/extra captures, intents with existing attempts, refunds, and broader financial corrections remain unresolved; dismissing a top-up still makes no financial change. A dismissed webhook cannot be replayed without a later eligible state transition.
- Outbox claiming, leases, bounded retry, dead-letter inspection, and audited manual replay are implemented. Email/SMS delivery remains at-least-once with a duplicate window after provider success/process crash; no provider idempotency capability has been verified. Operational alerts and a durable consumer-side dedupe mechanism for future side-effecting consumers remain outstanding.
- Reconciliation review and projection rebuild are implemented only for projection-only wallet mismatches. Broader discrepancy resolution, wallet-vs-journal corrections, and admin freeze/unfreeze maker-checker remain unimplemented. Admin-role provisioning is database-operator-only; there is no role-management UI/API.
- The transfer, reconciliation, webhook, admin-role, outbox, and top-up changes are uncommitted. The current source schema includes V27; V26 and V27 were applied only in disposable test databases. A production-like migration rehearsal and pre-migration `flyway_schema_history` inspection are required before applying migrations to any persistent environment.
- Security/operations release gates, full observability dashboards and alerts, runbooks, migration rehearsal, backup/restore drill, Android tests, frontend verification, and hosted CI execution remain outstanding.
- No `TECHNICAL_DEEP_DIVE.md` file exists in the repository. The backend context path is `/api/v1`, so the `/topups` controller mapping is externally `/api/v1/topups`; the frontend Top Up page is intentionally paused and does not yet call that API. Add API-contract documentation before re-enabling the page.

### 9.1 Primary blueprint release-gate assessment

| Gate | Current assessment | Evidence and remaining work |
|---|---|---|
| G0 - No client minting | **Pass (backend code path)** | The authenticated legacy `/topup/confirm` path returns 410; the wallet API is read-only; the chat action can only initiate a normal transfer; and top-up credit requires server-side provider capture verification. Retired-route tests pass. This does not certify a deployed environment. |
| G1 - Razorpay flow | **Partial** | Server-created test-mode orders, Checkout signature verification, provider status lookup, amount/currency checks, and atomic captured top-up posting exist and pass the backend Testcontainers suite. No live/sandbox account flow has been exercised. |
| G2 - Webhook safety | **Partial** | Raw-body HMAC, durable inbox, duplicate/conflict detection, leases, retries, provider-state checks, a shared atomic posting path, known-order capture reconciliation, receipt-based recovery, and admin-only audited review/replay are covered by Testcontainers. Empty receipt lookups, live/sandbox provider behavior, and operational alerting remain unresolved/unverified. |
| G3 - Ledger correctness | **Partial** | Double-entry journal foundation, transfer/adjustment posting, verified top-up clearing/liability posting, narrowly scoped maker-checker captured-payment repair, global checks, durable reconciliation cases, and maker-checker projection-only rebuild exist. Refund/payout/settlement events are not fully journaled, and legacy balance/suspense reconciliation is not production-approved. |
| G4 - Concurrency | **Partial** | P2P sender-scoped idempotency, deterministic wallet row locks, replay/conflict and concurrent overspend tests, and bounded whole-transaction retries for PostgreSQL deadlock/serialization SQLSTATEs exist for transfers and captured top-ups. Other financial command paths still need coverage. |
| G5 - Payout/refund | **Not met** | A stale payout can become `UNKNOWN` without an age-based refund. Provider submission/status reconciliation, reservation accounting, refund initiation/status recovery and journal accounting, cumulative refund ceilings, settlement matching, and late-success tests are not implemented; payouts must remain disabled. |
| G6 - Outbox/recovery | **Partial** | V22 claim leases, retries, dead-lettering, protected inspection, and audited manual replay are implemented. Email/SMS can still duplicate after provider success/process crash; consumer dedupe for future side effects, operational alerting, and financial-provider idempotency are outstanding. |
| G7 - Security | **Partial / not fully verified** | Secrets are configured fail-closed, rate limits and database-provisioned admin roles exist, and maker/checker identities are separated. Independent key-revocation evidence, a clean secret scan, complete object-authorization review, and admin MFA/dual-control operations remain outstanding. |
| G8 - Operations | **Not met** | No production-like migration rehearsal, restore drill, complete dashboards/alerts, reconciliation runbook, or incident-owner acceptance evidence has been produced. |
| G9 - Product truth | **Partial** | The implementation boundary correctly treats Razorpay as test-mode and Mode 2 as synthetic; Android, Mode 1 handoff, Mode 2 Web-Claim, and a complete user-facing truth review are not implemented/verified. |

The primary blueprint's short priority summary and its detailed remediation table label/order webhook, journal, and idempotency work differently. Continue by satisfying the financial controls and dependencies, not by treating those inconsistent P-labels as permission to skip a gate.

## 10. Recommended next work

Continue one blueprint-sized increment at a time:

1. Define and approve the refund funding policy required by G.3 (before/after settlement), then implement a separate idempotent refund workflow with provider references, UNKNOWN recovery, cumulative refund reservations/ceilings, maker-checker, and balanced journal entries. Do not use the V27 repair path for duplicate captures.
2. Verify Razorpay test-mode order, capture, webhook, retry, and ambiguous-outcome flows end-to-end with locally configured sandbox credentials. Do not paste credentials into chat.
3. Keep payouts disabled until provider references, authoritative status reconciliation, reservation accounting, refund ceilings, settlement matching, and late-success tests exist.
4. Add settlement import/matching, outbox operational alerting, and provider-aware consumer idempotency before any external financial command is connected; preserve the documented notification duplicate window.
5. Complete security and operational release gates: independent key-rotation evidence, secret scanning, object-authorization review, admin MFA/dual control, migration rehearsal, restore drill, alerts, and runbooks.
6. Only after the primary financial gates pass, add the Android foundation and secondary blueprint's product slices: registered payer key, synthetic grant, offline offer, merchant browser challenge, payer response signing, simulated journal posting, and audit evidence; then add Mode 1 handoff UX.

No code was deployed or committed for this increment. The working tree contains unrelated prior README/PROJECT_REPORT changes and an oddly named untracked file; those files were not edited or cleaned up. Do not stage either blueprint source file unless explicitly instructed.
