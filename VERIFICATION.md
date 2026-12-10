# Prism Verification Report (Spring AI build)

> **Fill this in on your machine.** Run each command below and paste its real output into the matching block. Section 0 lists what was already run before hand-over.

## 0. Checked before hand-over

These parts are plain Java and were compiled and run while the project was being written:

| Check | Result |
|---|---|
| `DifficultyRouter` on `data/routing_eval.jsonl` | 20/20 (length-only baseline 40%) |
| `DifficultyRouter` on `data/routing_eval_holdout.jsonl` | 8/12 (misses: hold_007, 009, 010, 011) |
| `ConceptEncoder` similarity: a1~a2 / a1~a3 / b1~b2 | 1.000 / 0.667 / 1.000 |
| Same question, different run salt / unrelated prompts | 0.750 / 0.236 (both below 0.85) |
| `SlidingWindowRateLimiter`: 50 virtual threads vs limit 10 | exactly 10 admitted |

| Java `mock` providers: replies, streaming, failure injection | identical to the starter pack's mock, including the reply chosen for each prompt |
| Java `smoke` test against the mocks and an API-identical stand-in gateway | 18 passed, 0 warnings, 0 failed |
| Java `load` test (30 requests, concurrency 10, limit 10) | 10 accepted, 20 rate limited; tokens and cost matched `/admin/usage` exactly |
| React console (`npm run build`, TypeScript strict) | builds clean; every page exercised in a browser with no console errors |

Every Spring AI and Spring Framework method the project calls was checked against the Spring AI v1.0.0 and Spring Framework v6.2.6 sources. The Spring gateway itself has not been run yet: `mvn test` on your machine is its first build.

## 1. Automated tests: `mvn test`

```
(paste here)
```
Expected: all tests in `UnitTests` and `GatewayIntegrationTest` pass.

## 2. Smoke test

`java -jar target/prism-gateway.jar smoke --url http://localhost:8080 --key prism-sk-search-1a2b3c --model fast`
```
(paste here)
```
Expected: 18 passed, 0 warnings, 0 failed.

## 3. Load test and reconciliation

`java -jar target/prism-gateway.jar load --url http://localhost:8080 --key prism-sk-free-7g8h9i --model fast --requests 30 --concurrency 10 --rpm-limit 10`
```
(paste here)
```
`curl -s -H 'X-Admin-Token: prism-admin-demo' 'http://localhost:8080/admin/usage?key=prism-sk-free-7g8h9i'`
```
(paste here)
```
Expected: 10 accepted and 20 rate-limited; requests, tokens and cost in the usage API match the client totals.

## 4. Routing eval

`java -jar target/prism-gateway.jar eval` and `java -jar target/prism-gateway.jar eval data/routing_eval_holdout.jsonl`
```
(paste here)
```
Explaining the 4 held-out misses: see the README, "Known limitations".

## 5. Failure drill (use the console's Failover drills page; record it in the video too)

| Drill | Command on alpha | Expected | Observed |
|---|---|---|---|
| Down | `{"mode":"down"}` | served by `beta/beta-small`, `x-prism-fallback: true` | |
| Slow | `{"mode":"ok","latency_ms":3000}` | about 2.5 s, then beta (timeout), no hang | |
| Flaky | `{"latency_ms":0,"fail_rate":0.3}` | requests still succeed (retries, occasional failover) | |
| Rate-limited | `{"mode":"rate_limited"}` | beta immediately | |
| Restore | `{"mode":"ok","fail_rate":0}` | back to `alpha/alpha-small` | |

## 6. Gateway added latency

Compare the median latency of 60 requests sent straight to `localhost:9001` with 60 sent through Prism (target: a few milliseconds).
