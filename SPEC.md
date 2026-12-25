# LLM Budget Gateway: v1 Spec

## 1. What this is

A server that sits between a company's apps and its AI providers. Every AI request goes through it. It checks the team's remaining budget **before** the request is sent, and blocks the request if the money isn't there.

```
app  -->  gateway  -->  provider A
             |     -->  provider B (fallback)
             v
          Postgres (teams, budgets, holds, ledger)
```

**The one promise:** a team's `spent + held` never goes above its monthly limit, even with hundreds of requests at once, crashes or provider failures.

**The one known exception:** if a provider bills more than the maximum we calculated (for example, our price table is out of date), we record the true cost and raise an alert.

## 2. Words used here

| Word | Meaning |
|---|---|
| **Limit** | The most a team may spend this month |
| **Spent** | Money already charged this month |
| **Hold** | Money set aside for a request that is still running |
| **Settle** | Replace a hold with the real charge and free the rest |
| **Release** | Cancel a hold and charge nothing |
| **Attempt** | One call to one provider. A request can have several |
| **Ledger** | A list of every charge. Rows are added, never edited or deleted |

## 3. How one request flows

1. **Check the API key.** Unknown or revoked: `401`.
2. **Validate the body.** Text messages only in v1. Bad input: `400`.
3. **Check the rate limit.** Over the limit: `429`.
4. **Check the idempotency key**, if one was sent (section 5).
5. **Work out the maximum cost** and place a hold. Not enough budget: `402`, and no provider is called.
6. **Mark the attempt `IN_FLIGHT`**, then call the provider.
7. **Pass the response back** to the app, streaming if asked.
8. **Settle:** charge the real cost and free the rest of the hold.

**Rule:** never keep a database connection open while waiting for a provider. Steps 5, 6 and 8 are short, separate transactions. Otherwise a few slow AI calls would use up the connection pool and freeze everyone.

## 4. Money rules

### 4.1 Units
Store money as whole numbers of **nano-dollars** (1 USD = 1,000,000,000) in `BIGINT`. No `float` or `double` anywhere. A price of $0.15 per million tokens is exactly 150 nano-dollars per token.

### 4.2 How much to hold

```
hold = (max input tokens  x input price)
     + (max output tokens x output price)
```

- **Max output tokens:** the request's `max_tokens`. If missing, the gateway sets 1024 and sends that to the provider, so the provider enforces it.
- **Max input tokens:** the size of the message text in UTF-8 bytes, plus 16 per message for formatting. Byte-based tokenizers never produce more tokens than bytes, so this is a safe ceiling. It is often about 4x too high for English, but the extra is freed when the request ends.

### 4.3 Placing a hold safely

The check and the update must be **one SQL statement**. Reading the balance first and updating it afterwards lets two requests spend the same money.

```sql
UPDATE budgets
   SET held = held + :amount
 WHERE team_id = :team AND period = :period
   AND spent + held + :amount <= limit_amount;
```

One row updated means allowed. Zero rows means `402`. The `attempts` row is inserted in the same transaction.

### 4.4 What to charge when things go wrong

| What happened | Charge | Ledger label |
|---|---|---|
| Finished, provider reported usage | Real cost | `ACTUAL` |
| Provider returned an error, or we never connected | Nothing, release the hold | no entry |
| Stream broke, or the app disconnected, with no usage reported | Max input cost + output bytes received x output price, never above the hold | `ESTIMATED` |
| Request was sent, then no reply before the deadline | The full hold | `UNKNOWN` |
| Gateway crashed after sending | The full hold | `UNKNOWN` |

**Principle:** when unsure, charge the higher amount and label it. Too high can be corrected later. Too low breaks the promise.

If the app disconnects, cancel the provider call straight away.

### 4.5 Attempt states

```
HELD --> IN_FLIGHT --> SETTLED
  |          |
  +----------+-------> RELEASED
```

`SETTLED` and `RELEASED` are final. Every change checks the current state, so only one process can finish an attempt:

```sql
UPDATE attempts SET state = 'SETTLED'
 WHERE id = :id AND state = 'IN_FLIGHT';
```

If this updates zero rows, someone else already finished it. Stop, and don't touch the budget. The attempt, budget and ledger updates happen in one transaction.

### 4.6 Cleaning up after a crash

- Each provider call has a hard total deadline of **120 seconds**, including streaming.
- Each hold expires after **300 seconds**. A live call can therefore never outlast its hold.
- A cleanup job runs every 30 seconds and looks for expired holds:
  - `HELD` was never sent: release it.
  - `IN_FLIGHT` may have been billed: settle the full hold as `UNKNOWN`.

### 4.7 Months
Budgets run on UTC calendar months. A request is charged to the month its hold was placed in, even if it finishes after midnight.

## 5. Other behaviour

**Retries and fallback**
- Each model name maps to an ordered list of up to two providers.
- On `429`, `5xx` or a failed connection: retry the same provider once after a short random delay, then try the next one.
- On a timeout: skip the retry and go straight to the next provider.
- Every attempt gets **its own hold**, since the provider may bill for each.
- Once any output has reached the app, never retry. The app would get two answers mixed together.

**Idempotency** (stops a repeated request being billed twice)
- The app may send an `Idempotency-Key` header. Keys are unique per team and kept for 24 hours.
- Same key, different body: `422`.
- Same key, still running: `409`.
- Same key, finished, not streamed: return the saved response.
- Same key, finished, streamed: `409` with the original request ID. No replay in v1.
- Same key, failed with nothing charged: allowed to run again.

**Rate limit:** a counter per team per minute in Postgres. Known weakness: a burst across the minute boundary can briefly reach twice the limit. Accepted for v1.

**If Postgres is down**
- New requests get `503`. Without the database we can't check budgets, so we don't spend.
- Requests already running finish normally. Settling is retried 3 times, then left to the cleanup job.

**API keys:** 32 random bytes, shown once. Store only the SHA-256 hash and a short prefix for display.

**Privacy:** never log prompts or responses. Response text is saved only for idempotent requests, for 24 hours.

## 6. API

| Method and path | Purpose |
|---|---|
| `POST /v1/chat/completions` | OpenAI-style chat, `stream` true or false |
| `POST /admin/teams` | Create a team with a monthly limit and requests per minute |
| `POST /admin/teams/{id}/keys` | Create an API key |
| `DELETE /admin/keys/{id}` | Revoke a key |
| `GET /admin/usage?from=&to=&group_by=team,model,day` | Spend report from the ledger |

Admin endpoints use one token from an environment variable.

## 7. Tables

- `teams`: id, name, monthly_limit, requests_per_minute
- `api_keys`: id, team_id, key_hash (unique), prefix, revoked_at
- `budgets`: team_id, period, limit_amount, spent, held. Primary key (team_id, period). Created on a team's first request each month
- `requests`: id, team_id, idempotency_key, body_hash, state, saved_response, created_at. Unique (team_id, idempotency_key)
- `attempts`: id, request_id, team_id, period, provider, model, hold_amount, state, expires_at
- `ledger`: id, attempt_id (unique), team_id, period, provider, model, input_tokens, output_tokens, amount, label, latency_ms, created_at
- `rate_windows`: team_id, minute, count. Primary key (team_id, minute)

`requests` and `attempts` also record outcome and timing, so failed calls that cost nothing are still visible.

**Must always be true** (checked at the end of every test):
1. `budgets.spent` = sum of that team and month's `ledger.amount`
2. `budgets.held` = sum of its `HELD` and `IN_FLIGHT` holds
3. `spent + held <= limit_amount`

## 8. Stack

- Java 21 with virtual threads, and the current stable Spring Boot (Spring MVC)
- Postgres, Flyway for migrations, `JdbcClient` with hand-written SQL. No JPA, because the SQL is the point of this project
- JUnit and Testcontainers, k6 for load tests, Docker Compose
- **Fake provider:** a small separate service that can be told to be slow, return errors, hang, or cut a stream after N chunks. Run two copies
- **Real provider:** one adapter for any OpenAI-compatible API, off by default

No Redis in v1. Add it only if a load test shows Postgres is the bottleneck.

## 9. Milestones

Finish each one, with its test passing, before starting the next.

| # | Build | Done when |
|---|---|---|
| **M1** | Project setup, tables, teams, keys, fake provider, simple non-streaming pass-through | `docker compose up` works and one request gets an answer |
| **M2** | Holds, settling, ledger | Tests T1 and T2 pass |
| **M3** | Streaming, deadlines, disconnects | T3 and T4 pass |
| **M4** | Cleanup job, retries, fallback | T5 and T6 pass |
| **M5** | Idempotency, rate limit, usage report | T7 and T8 pass |
| **M6** | Load test, README with results and a diagram | T9 is measured and published |

## 10. Tests

- **T1 No overspend:** the budget fits exactly 50 holds. Send 500 requests at once, with the fake provider holding its replies until all 500 are decided. Exactly 50 are allowed and 450 get `402`.
- **T2 Settling:** the real cost is charged and the rest of the hold is freed.
- **T3 Broken stream:** cut after N chunks. One `ESTIMATED` entry, no higher than the hold.
- **T4 Timeout:** the provider hangs. One `UNKNOWN` entry for the full hold.
- **T5 Crash:** kill the gateway with requests running, then restart. Within 6 minutes no hold is left open. (Use shorter times in tests.)
- **T6 Fallback:** provider A fails, B answers. The app sees one normal response.
- **T7 Repeat request:** send the same idempotency key 20 times at once. One provider call, one charge.
- **T8 Rate limit:** at a limit of 60 per minute, the 61st request in the same minute gets `429`.
- **T9 Speed:** the gateway's own added time at 100 requests per second, reported as p50 and p99. Target: p99 under 20 ms. Publish the real number and the machine used, even if it misses.

## 11. Not in v1

Dashboard, prompt caching, smart routing, images, tool calls, user accounts, more than two providers per model, manual ledger corrections.

## 12. Who writes what

**Chirag writes by hand:** placing holds, settling, the cleanup job and stream handling (sections 4 and 5).

**Claude Code can write:** project setup, migrations, admin endpoints, the fake provider, Docker files, k6 scripts and test scaffolding.

**Instructions for Claude Code:** work on one milestone at a time. For the hand-written parts, review and explain, but don't write the code unless asked. Run all tests before saying something is done. If the spec is unclear, ask rather than guess.
