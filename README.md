# LLM Budget Gateway

A server between a company's apps and its AI providers. It checks a team's remaining budget **before** a request is sent, and blocks the request if the money isn't there. The full design is in [SPEC.md](SPEC.md).

**The one promise:** a team's spent plus held money never goes above its monthly limit, even with hundreds of requests at once, crashes or provider failures. The only exception is a provider billing more than our price table allows. That is recorded in full and logged as an alert.

```mermaid
flowchart LR
    app[App] --> gateway[Gateway]
    gateway -->|first choice| a[Provider A]
    gateway -->|fallback| b[Provider B]
    gateway --> db[(Postgres:<br/>teams, budgets,<br/>holds, ledger)]
```

## How it works

1. Before each provider call, the most it could cost is set aside as a **hold**. If that does not fit the budget, the app gets `402` and no provider is called.
2. When the call ends, the hold is **settled**: the real cost is charged and the rest is freed.
3. If the real cost is unknown, the higher amount is charged and labelled `ESTIMATED` or `UNKNOWN`.
4. If a gateway crashes, a cleanup job finishes its holds once they expire, after 5 minutes.

| Part | Code |
|---|---|
| Holds and settling | [BudgetLedger](gateway/src/main/java/dev/budgetgateway/budget/BudgetLedger.java) |
| Cleanup job | [ExpiredHoldCleanup](gateway/src/main/java/dev/budgetgateway/budget/ExpiredHoldCleanup.java) |
| Retries and fallback | [AttemptRunner](gateway/src/main/java/dev/budgetgateway/chat/AttemptRunner.java) |
| Streaming | [StreamRelay](gateway/src/main/java/dev/budgetgateway/chat/StreamRelay.java) |
| Idempotency | [RequestStore](gateway/src/main/java/dev/budgetgateway/request/RequestStore.java) |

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

They cover T1 to T8 of the spec. After every budget and streaming test, the budgets are compared with the ledger and the open holds (SPEC section 7).

## Speed

Time added by the gateway itself, at 100 requests per second for 40 seconds after a 15 second warm-up:

| p50 | p99 | Target p99 |
|---|---|---|
| 4.84 ms | 7.12 ms | under 20 ms |

This is the slower of two runs (the other had a p99 of 6.65 ms). All requests came from one team, which is the hardest case because they share one budget row. Machine: Ryzen 5 5600, 16 GB RAM, Windows 11, with the gateway, Postgres, fake providers and k6 all in Docker Desktop (12 CPUs, 8 GB) on that one machine.

The first version missed the target, with a p99 between 76 and 456 ms. Requests were queueing for the budget row, which stayed locked across several round trips and disk syncs. Placing a hold is now one statement, settling updates the budget last, and the rate-limit counter no longer waits for the disk.

With the stack running, repeat it with:

```powershell
.\scripts\load-test.ps1
```

## Choices the spec left open

- Unknown request fields get `400`. A field such as `n` or `tools` could push the cost above the hold.
- If the connection breaks after a request was sent, it is treated like a timeout: charged as `UNKNOWN`, no retry on that provider.
- Other `4xx` replies from a provider are neither retried nor sent to the fallback.
- If a fallback attempt no longer fits the budget, the app gets the first provider's error, since `402` means no provider was called.
- If the gateway stops mid-request, the cleanup job also marks the request as failed. Otherwise its idempotency key would answer `409` for 24 hours.
- A stream that reaches the deadline is charged as `UNKNOWN`, even if part of it arrived. The provider may have billed for more than we received.
- A broken stream ends with an `error` event and no `[DONE]`.
- A disconnected app is noticed when the next piece of the stream is sent to it, and the provider call is then cancelled.
- Repeating an idempotency key whose first try failed but was charged gets `409`.
- `from` and `to` in the usage report are UTC days, both included.
