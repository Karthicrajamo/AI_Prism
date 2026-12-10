# Prism: live demo recording script

A step-by-step script for recording a walkthrough of the **running** project:
first how to start it, then how it works, shown live.

Each step has three parts:

- **Do**: what to type or click
- **You'll see**: what appears, so you know it worked
- **Say**: what to tell the viewer (read it as is, or in your own words)

Total time: about **12–14 minutes**. All commands are PowerShell and were tested on this machine.

---

## Before you record (checklist)

1. **Close everything that's already running.** Close old terminals and VS Code windows, so ports 8080, 5173, 9001 and 9002 are free.
2. **Open 3 PowerShell windows**, all in the project folder:
   ```powershell
   cd D:\Playground\Airtribe\prism-spring-ai\prism-spring
   ```
   - Terminal 1: backend
   - Terminal 2: frontend
   - Terminal 3: requests (curl)
3. **Open VS Code** on the project folder (for the code part).
4. **Make the text big:** zoom terminals and VS Code to about 150% so the recording is readable.
5. **If you rehearsed in the last hour**, the cache still remembers your rehearsal questions, so step 4.1 would say `hit` instead of `miss`. Wait an hour, or change the question a little in `demo/01-cache-first-question.json` and `demo/02-cache-paraphrased-question.json`.
6. **Optional, for an empty dashboard:** delete the `prism-db` folder before you start. This erases all logs and usage history (cannot be undone). Prism creates a fresh database on start.

The request bodies used below are ready in the `demo/` folder:

| File | What it asks |
|---|---|
| `demo/01-cache-first-question.json` | `fast`: "How do I reset my password on the dashboard?" |
| `demo/02-cache-paraphrased-question.json` | `fast`: same question in other words |
| `demo/03-auto-route-easy-question.json` | `auto`: "What is the capital of France?" |
| `demo/04-auto-route-hard-question.json` | `auto`: "Design a rate limiter … explain the trade-offs." |
| `demo/05-smart-model-request.json` | `smart`: "Explain CAP theorem." |
| `demo/06-streaming-response.json` | `fast` with `"stream": true` |
| `demo/07-llama-local-question.json` | `llama-local`: real Llama 3.2 3B on this PC via Ollama (free-models team key) |
| `demo/08-free-cloud-question.json` | `free-cloud`: OpenRouter free models, falling back to Llama if there's no OpenRouter key (free-models team key) |

---

## Part 0 · Intro (30 s)

**Do:** Show the project folder in VS Code.

**Say:**
> Hi, in this video I'll show you Prism, my capstone project. Prism is an LLM gateway built with Spring Boot and Spring AI. It's one front door that every app goes through when it wants to talk to an AI model. It checks who is calling, enforces budgets and rate limits, remembers previous answers, picks the right model, and switches to a backup if a provider fails. I'll start it from scratch, and then show how a request flows through it.

---

## Part 1 · Start the project (2 min)

### 1.1 Start the backend

**Do (Terminal 1):**
```powershell
.\mvnw spring-boot:run
```

**You'll see (after ~10 s):**
```
GatewayBeans : Loaded 4 providers [alpha, beta, openrouter, ollama], aliases [fast, smart, free-cloud, llama-local], 5 tenants
PrismApplication : Started PrismApplication in 7.5 seconds
MockProvidersStarter : Mock provider 'alpha' running on http://localhost:9001
MockProvidersStarter : Mock provider 'beta' running on http://localhost:9002
```

**Say:**
> To start the backend I run one command: mvnw spring-boot:run. mvnw is the Maven wrapper, so you don't even need Maven installed, only Java 21.
> Look at the log. Prism loaded 4 providers: alpha and beta are mock AI providers for testing, and OpenRouter and Ollama are real free AI providers. It loaded the model aliases fast, smart, free-cloud and llama-local, and 5 team keys.
> The gateway runs on port 8080, and the two mock AIs start automatically on ports 9001 and 9002, so there's nothing else to launch.

### 1.2 Start the frontend

**Do (Terminal 2):**
```powershell
cd frontend
npm run dev
```
(First time on a new machine: run `npm install` before `npm run dev`.)

**You'll see:** `VITE ... ready` and `Local: http://localhost:5173/`

**Say:**
> The frontend is a React console. I start it with npm run dev. It runs on port 5173 and forwards all API calls to the backend on 8080.

### 1.3 Open the console

**Do:** Open http://localhost:5173 in the browser.

**You'll see:** The **Overview** page, with **"Gateway connected"** at the bottom left.

**Say:**
> Here's the ops console. Bottom left says "Gateway connected", so the frontend is talking to the backend. Now let me show you how it works.

---

## Part 2 · Quick tour of the console (1 min)

**Do:** Click each page in the left menu, slowly.

| Page | Say |
|---|---|
| **Overview** | "Live picture of the traffic. The prism graphic shows where requests went: which model, the cache, rejected or failed. Below are spend, cache hit rate, latency and provider health. It refreshes every 2 seconds." |
| **Requests** | "Every request is logged: team, model, status, tokens, cost and latency. Click a row to see the details." |
| **Playground** | "Here I can send real requests as any team." (If you show the cache here, pick team **search** and model **fast**: the default team, research, has its cache turned off, so a paraphrase would show `miss`.) |
| **Cache** | "Stats for the semantic cache: hit rate per team and stored answers." |
| **Failover drills** | "Here I can break a mock provider on purpose to test failover." |

---

## Part 3 · Follow one request through the code (3 min)

### 3.1 Send a request

**Do (Terminal 3):**
```powershell
curl.exe -i http://localhost:8080/v1/chat/completions -H "Authorization: Bearer prism-sk-search-1a2b3c" -H "Content-Type: application/json" -d "@demo/01-cache-first-question.json"
```

**You'll see:**
```
HTTP/1.1 200
x-prism-provider: alpha/alpha-small
x-prism-cache: miss
x-prism-fallback: false
x-prism-cost-usd: 0.00001455
{"id":"chatcmpl-...","model":"alpha-small","choices":[{"message":{"content":"[alpha:alpha-small] ..."}}],"usage":{...}}
```

**Say:**
> This is a normal OpenAI-style request. The only difference is the key: prism-sk-search is a virtual key for the "search" team. The team never sees the real provider key.
> I asked for the model "fast". Look at the headers Prism adds to every response: the provider was alpha, model alpha-small. Cache: miss, because this is the first time. Fallback: false, the main provider answered. And the exact cost of this request.
> Now let me show what happened inside.

### 3.2 Walk through the code

**Do:** In VS Code, open the files below in order. Point at each line as you talk.

1. **`src/main/java/io/prism/gateway/controller/ChatCompletionsController.java`**, line 26

   > The request arrives at the controller. It's very thin: it just passes the key, the body and the response to the service.

2. **`service/GatewayService.java`**, line 99 (`handle`). Scroll down slowly through the numbered comments.

   > All the logic is in GatewayService. The steps are numbered right in the code, and the cheapest checks come first.
   > - Line 102, step 1: check the virtual key. Wrong key, 401.
   > - Line 112, step 2: validate the body. Bad JSON, 400.
   > - Line 144, step 3: resolve the alias. "fast" means alpha-small, with beta-small as backup.
   > - Line 153, step 4: is this team allowed to use this model? If not, 403.
   > - Line 161, step 5: monthly budget. Over budget, 402.
   > - Line 170, step 6: rate limit. Too many requests, 429.
   > - Line 179, step 7: smart routing, only for the "auto" model.
   > - Line 195, step 8: the semantic cache. A hit returns right away, for free.
   > - Line 211, step 9: call the AI provider, with retries and fallback.

3. **`repository/GatewayRepository.java`**: `findKey` (line 73) and `addUsage` (line 91)

   > The service uses the repository for the database: here it looks up the key, and here it adds the tokens and cost to the team's monthly usage. Plain SQL with JdbcTemplate on an H2 database.

4. **`provider/SpringAiOpenAiAdapter.java`**: `complete` (line 97)

   > And this is where the actual AI is called, using Spring AI's OpenAiApi client. Because every provider speaks the OpenAI format, the same code talks to the mocks, to OpenRouter and to Ollama.

5. **`data/gateway_config.sample.json`**

   > Providers and aliases come from this config file, not from code. Adding a provider is a config change.

**Say (wrap-up):**
> So the flow is: controller, then service, then repository and provider. The classic Spring layers.

---

## Part 4 · See each feature working live (4–5 min)

### 4.1 Semantic cache

**Do (Terminal 3):** Ask the same question in different words:
```powershell
curl.exe -i http://localhost:8080/v1/chat/completions -H "Authorization: Bearer prism-sk-search-1a2b3c" -H "Content-Type: application/json" -d "@demo/02-cache-paraphrased-question.json"
```

**You'll see:**
```
x-prism-provider: cache:alpha/alpha-small
x-prism-cache: hit
x-prism-cost-usd: 0
```

**Say:**
> The first question was "How do I reset my password on the dashboard?". This one is "What are the steps to reset my dashboard password?". Different words, same meaning. Prism turned both into vectors with Spring AI's EmbeddingModel, saw they're similar enough, and answered from the cache. Cache: hit, cost: zero, and the AI was never called.

**Do:** Open the **Cache** page in the console and point at the hit.

### 4.2 Smart routing with `auto`

**Do (Terminal 3):** An easy question, then a hard one, both with model `auto` (the research team is allowed to use it):
```powershell
curl.exe -i http://localhost:8080/v1/chat/completions -H "Authorization: Bearer prism-sk-research-4d5e6f" -H "Content-Type: application/json" -d "@demo/03-auto-route-easy-question.json"
```
```powershell
curl.exe -i http://localhost:8080/v1/chat/completions -H "Authorization: Bearer prism-sk-research-4d5e6f" -H "Content-Type: application/json" -d "@demo/04-auto-route-hard-question.json"
```

**You'll see:** the easy one gets `x-prism-provider: alpha/alpha-small` (cost ~0.0000135). The hard one gets `alpha/alpha-large` (cost ~0.0006).

**Do:** Ask Prism *why* it chose that:
```powershell
curl.exe -s -H "X-Admin-Token: prism-admin-demo" "http://localhost:8080/admin/route?prompt=Design%20a%20rate%20limiter%20and%20explain%20the%20trade-offs"
```

**You'll see:**
```
{"tier":"smart","difficulty":"complex","score":4.5,"reason":"complex: score 4.5 vs threshold 2.0 - open-ended design task (+2), asks for trade-offs (+2), multiple asks (+0.5)"}
```

**Say:**
> With the "auto" model, Prism decides for you. "What is the capital of France?" is easy, so it went to the cheap small model. The design question went to the large model. The hard one cost about 45 times more, so it's worth sending easy questions to the cheap model.
> And it explains why: "design task" plus 2, "asks for trade-offs" plus 2. A score of 2 or more goes to the smart model. No AI is called to decide, so it takes under a millisecond.

### 4.3 The rules: 401, 403, 402, 429

**Do (Terminal 3):** Run these one by one.

Wrong key, so **401**:
```powershell
curl.exe -i http://localhost:8080/v1/chat/completions -H "Authorization: Bearer wrong-key" -H "Content-Type: application/json" -d "@demo/01-cache-first-question.json"
```

Model not allowed for this team, so **403**:
```powershell
curl.exe -i http://localhost:8080/v1/chat/completions -H "Authorization: Bearer prism-sk-search-1a2b3c" -H "Content-Type: application/json" -d "@demo/05-smart-model-request.json"
```

Budget used up, so **402**:
```powershell
curl.exe -i http://localhost:8080/v1/chat/completions -H "Authorization: Bearer prism-sk-budget-demo-0j1k2l" -H "Content-Type: application/json" -d "@demo/01-cache-first-question.json"
```
(The budget-demo key has a tiny budget, $0.00001. Its first request of the month goes through, and every one after that gets 402. If you see 200, run it once more.)

Rate limit, so **429**: the load test sends 30 requests at once to the free-tier key (limit: 10 per minute):
```powershell
java -jar target\prism-gateway.jar load --url http://localhost:8080 --key prism-sk-free-7g8h9i --model fast --requests 30 --concurrency 10 --rpm-limit 10
```
(Needs the built jar. If `target\prism-gateway.jar` is missing, run `.\mvnw package -DskipTests` first, before recording.)

**You'll see:**
```
accepted (200):      10
rate limited (429):  20
Over-admission check OK: 10 accepted <= limit 10.
```

**Say:**
> A wrong key gets 401. The search team is only allowed to use "fast", so asking for "smart" gets 403, and the message says which models are allowed. The budget-demo team has spent its monthly budget, so 402. And for the rate limit, I fire 30 requests at once at a team limited to 10 per minute: exactly 10 get in, and 20 get 429. Never 11, because the check and the count happen under one lock.

**Do:** Open the **Requests** page and show the rejected rows.

### 4.4 Failover

**Do:** Console → **Failover drills**.
1. Under **alpha**, click **Down**.
2. Click **Send test request**.
3. Point at the result: served by **beta**, fallback **true**.
4. Click **Healthy** under alpha again.

**You'll see:** The test request is served by `beta/...` with fallback = true.

**Say:**
> Now let's break something. I set the alpha provider to Down, as if OpenAI had an outage. I send a request, and it still works: it was served by beta, the backup, and the fallback flag is true. The app didn't notice anything.
> Temporary errors like 500 are retried on the same provider up to 3 times. Errors that mean "down" or "busy", like 503, 429 or a timeout, go straight to the backup.
> I'll set alpha back to Healthy.

**Do:** Open **Overview** and point at provider health.

### 4.5 Streaming

**Do (Terminal 3):**
```powershell
curl.exe -N http://localhost:8080/v1/chat/completions -H "Authorization: Bearer prism-sk-search-1a2b3c" -H "Content-Type: application/json" -d "@demo/06-streaming-response.json"
```

**You'll see:** `data: {...chat.completion.chunk...}` lines arriving one by one, ending with `data: [DONE]`.

**Say:**
> Streaming works too, word by word, like ChatGPT. Prism waits only for the first chunk before sending the headers, so it can still switch to the backup if the first provider fails.

(Or show it in the **Playground**: tick **Stream tokens** and click **Send request**.)

---

## Part 5 · Where the data and rules live (1 min)

**Do:** Show `data/seed_keys.json` in VS Code, then run:
```powershell
curl.exe -s -H "X-Admin-Token: prism-admin-demo" "http://localhost:8080/admin/usage?key=prism-sk-search-1a2b3c"
```

**Say:**
> The teams are defined in seed_keys.json: each has a key, a monthly budget, a rate limit, allowed models and cache settings. Prices are in model_pricing.json.
> The admin API, protected by an admin token, gives the usage per team: requests, cache hits, tokens and cost. The console reads the same API.

---

## Part 6 · Tests (1 min, optional)

**Do (Terminal 3):**
```powershell
.\mvnw test
```
(About 1 minute. While it runs, open `src/test/java/io/prism/gateway/UnitTests.java`.)

**You'll see:** `Tests run: 24, Failures: 0, Errors: 0` and `BUILD SUCCESS`.

**Say:**
> Everything I showed is covered by automated tests: 13 unit tests, for example 200 threads racing for 10 rate-limit slots, and 11 integration tests that start the whole gateway against fake providers. All 24 pass.

---

## Part 7 · Wrap-up (30 s)

**Say:**
> To sum up: Prism gives every team one safe door to AI. Virtual keys, allowlists, budgets and rate limits keep it under control. The semantic cache and smart routing make it cheaper. And retries and failover keep it answering when a provider fails. It's built with Spring Boot and Spring AI in clean controller, service and repository layers, and you run it with two commands. Thank you for watching!

**Do:** Stop both servers with **Ctrl+C** in Terminal 1 and Terminal 2.

---

## If something goes wrong while recording

| Problem | Fix |
|---|---|
| `Port 8080 was already in use` | An old backend is still running. Close old terminals, or free the port with `Get-NetTCPConnection -LocalPort 8080 -State Listen \| % { Stop-Process -Id $_.OwningProcess }` and start again. |
| Log says `Mock provider 'alpha' not started: port 9001 is in use` | Old mocks still running. Same fix as above, with port 9001 (and 9002). |
| `mvnw` says `JAVA_HOME` is wrong | Open a **new** terminal (the setting only applies to new ones). |
| Frontend page is blank | Run `npm install` in `frontend`, then `npm run dev` again. |
| Step 4.1 says `miss` instead of `hit` | Send `demo/01-cache-first-question.json` first, then the paraphrase. |
| Step 3.1 says `hit` instead of `miss` | You asked it in the last hour: change the question in `demo/01-cache-first-question.json`. |
| Bottom left says the gateway is not connected | The backend isn't running: check Terminal 1. |
