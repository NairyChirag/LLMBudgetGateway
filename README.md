# LLM Budget Gateway

A server between a company's apps and its AI providers. It checks a team's remaining budget **before** a request is sent, and blocks the request if the money isn't there. The full design is in [SPEC.md](SPEC.md).

> **Work in progress: budgets are not enforced yet.** Placing holds, settling, the cleanup job and streaming are still to be written. Docker Compose runs the gateway as a plain pass-through until then.

```mermaid
flowchart LR
    app[App] --> gateway[Gateway]
    gateway -->|first choice| a[Provider A]
    gateway -->|fallback| b[Provider B]
    gateway --> db[(Postgres:<br/>teams, budgets,<br/>holds, ledger)]
```

## Status

| Part | State |
|---|---|
| Teams, API keys, validation, rate limit, idempotency, usage report | Done, tested |
| Retries and fallback for non-streamed requests | Done, tested |
| `503` when Postgres is down | Done, tested |
| Holds and settling: `JdbcBudgetLedger` | **To do**, tests ready (T1, T2, T4, T6, T7) |
| Cleanup job: `ExpiredHoldCleanup` | **To do**, test ready (T5) |
| Streaming: `StreamRelay` | **To do**, tests ready (T3 and more) |

The unfinished parts answer `501`. With `GATEWAY_BUDGET_ENFORCED=true`, which is the default outside Compose, no request reaches a provider until holds work.

## Run it

Only Docker is needed.

```powershell
docker compose up --build
```

Then, in another PowerShell window:

```powershell
$admin = @{ Authorization = "Bearer local-admin-token" }
$team = Invoke-RestMethod -Method Post http://localhost:8080/admin/teams -Headers $admin -ContentType application/json -Body '{"name":"demo","monthly_limit_usd":5,"requests_per_minute":60}'
$key = Invoke-RestMethod -Method Post "http://localhost:8080/admin/teams/$($team.id)/keys" -Headers $admin
Invoke-RestMethod -Method Post http://localhost:8080/v1/chat/completions -Headers @{ Authorization = "Bearer $($key.key)" } -ContentType application/json -Body '{"model":"demo-model","messages":[{"role":"user","content":"hi"}]}'
```

Set `GATEWAY_ADMIN_TOKEN` to change the admin token, and `GATEWAY_PORT` if 8080 is taken.

The two fake providers listen on ports 9101 and 9102. Tell one to misbehave with `POST /control`:

```powershell
Invoke-RestMethod -Method Post http://localhost:9101/control -Body '{"mode":"ERROR","status":503}'
```

Modes are `OK`, `ERROR`, `HANG`, `CUT` and `GATE`. All options are in [Behaviour.java](fake-provider/src/main/java/dev/budgetgateway/fake/Behaviour.java).

## Test it

Maven runs in Docker, so no Java is needed. The script mounts the Docker socket so that Testcontainers can start Postgres.

```powershell
.\scripts\mvn.ps1 test
```

Tests for the unfinished parts are tagged `handwritten` and skipped by default. To run only those:

```powershell
.\scripts\mvn.ps1 test "-Dgroups=handwritten" "-DexcludedGroups="
```

After each one, the budget is compared with the ledger and the open holds (SPEC section 7).

## Speed

Time added by the gateway itself, at 100 requests per second for 40 seconds after a 15 second warm-up:

| p50 | p99 | Target p99 |
|---|---|---|
| 2.52 ms | 3.65 ms | under 20 ms |

**This is a baseline, not the final T9 result.** It was measured without holds or settling, which will add three transactions per request. Machine: Ryzen 5 5600, 16 GB RAM, Windows 11, everything in Docker Desktop (12 CPUs, 8 GB) on that one machine.

With the stack running, repeat it with:

```powershell
.\scripts\load-test.ps1
```

## Choices the spec left open

- Unknown request fields get `400`. A field such as `n` or `tools` could push the cost above the hold.
- If the connection breaks after a request was sent, it is treated like a timeout: charged as `UNKNOWN`, no retry on that provider.
- Other `4xx` replies from a provider are neither retried nor sent to the fallback.
- If a fallback attempt no longer fits the budget, the app gets the first provider's error, since `402` means no provider was called.
- Repeating an idempotency key whose first try failed but was charged gets `409`.
- `from` and `to` in the usage report are UTC days, both included.
