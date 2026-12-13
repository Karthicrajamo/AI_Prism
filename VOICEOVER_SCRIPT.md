# Prism – voiceover script

Read each paragraph in order, at a calm pace. Leave about **one second of silence** where you see **[pause]**, and between paragraphs. The pauses let the video show each result before you talk about it, and help match your voice to the screen.

The bold headings are for you only. Don't read them aloud.

Reading time: about **12–14 minutes** (about 1,700 words, plus the pauses).

---

**1. Introduction**

Hi, in this video I'll show you Prism, my capstone project. Prism is an LLM gateway and semantic cache, built with Java 21, Spring Boot and Spring AI. It's one front door that every app in a company goes through when it wants to talk to an AI model. It checks who is calling, enforces budgets and rate limits, remembers previous answers, picks the right model for each question, and switches to a backup when a provider fails. I'll start it from scratch, show how a request flows through the code, and then show every feature working live. [pause]

**2. Starting the backend**

To start the backend, I run one command: m-v-n-w spring-boot run. M-v-n-w is the Maven wrapper, so you don't even need Maven installed, only Java 21. You can also start it from IntelliJ, with the Run button on Prism Application. [pause] Look at the log. Prism loaded four providers. Alpha and beta are mock AI providers for testing, and OpenRouter and Ollama are real, free AI providers. It also loaded the model names: fast, smart, free-cloud and llama-local, and five team keys. The gateway runs on port 8080, and the two mock providers start automatically on ports 9001 and 9002, so there's nothing else to launch. [pause]

**3. Starting the frontend**

The frontend is a React console. In the frontend folder, I run n-p-m run dev. It starts on port 5173 and forwards every API call to the backend on 8080. [pause] I open localhost 5173 in the browser. Bottom left says "Gateway connected", so the frontend is talking to the backend. [pause]

**4. Tour of the console**

Here's a quick tour. The Overview page is a live picture of the traffic. The prism graphic shows where every request ended up: a cheap model, a strong model, the cache, rejected, or failed. Below it are this month's spend, the cache hit rate, latency and provider health, and it refreshes every two seconds. [pause] The Requests page logs every single request: the team, the model, the status, tokens, cost and latency. [pause] The Playground lets me send real requests as any team. [pause] The Cache page shows how often the semantic cache answers, per team. [pause] And on the Failover drills page, I can break a provider on purpose, to test failover. [pause]

**5. Sending one request**

Now let me send one request from the terminal and follow it through the code. [pause] This is a normal OpenAI-style request. The only difference is the key. It's a virtual key for the "search" team, so the team never sees the real provider key. I asked for the model "fast". [pause] Look at the headers Prism adds to every response. The provider was alpha, model alpha-small. Cache: miss, because this is the first time I asked. Fallback: false, so the main provider answered. And the exact cost of this request. [pause] Now let me show what happened inside.

**6. Controller and service**

The request arrives at the Chat Completions Controller. The controller is very thin: it just passes the key and the body to the service. [pause] All the logic lives in the Gateway Service, and the steps are numbered right in the code, with the cheapest checks first. Step one checks the virtual key: a wrong key gets 401. Step two validates the body. Step three resolves the model name: "fast" means alpha-small, with beta-small as the backup. Step four checks whether this team is allowed to use this model: if not, 403. Step five checks the monthly budget: over budget, 402. Step six is the rate limit: too many requests, 429. Step seven is smart routing, only for the "auto" model. Step eight is the semantic cache: a hit returns right away, for free. And step nine calls the AI provider, with retries and failover. [pause]

**7. Repository**

For the database, the service uses the Gateway Repository. Here it looks up the key, and here it adds the tokens and the cost to the team's monthly usage. It's plain SQL with JdbcTemplate, on an H2 database. [pause]

**8. How the call reaches the AI**

Now, how does the call actually reach the AI? Step nine calls run-chain. The model name becomes a chain: the main model first, then the backup. For each model, Prism finds the provider and calls it. If a call fails with a temporary error, it retries, waiting a little longer each time. If the provider is down, it moves to the next model in the chain. That's the whole failover, in one loop. [pause] At startup, Prism creates one adapter per provider. Each adapter builds a Spring AI Open-A-I-Api client, with that provider's address and its real API key. The real key lives only here. [pause] When the call happens, the adapter builds a chat completion request, and Spring AI sends the HTTP call to the provider. From the response, Prism takes the answer and the exact token counts, which is how the cost is exact. For streaming, it uses the streaming call instead and forwards each piece as it arrives. [pause] I use the low-level Open-A-I-Api, not Chat Client, because a gateway needs full control: exact token usage for billing, no hidden retries, and the raw stream. [pause] And the providers and model names come from a config file, not from code. The mock providers, OpenRouter and Ollama all speak the OpenAI format, so the same adapter talks to all of them. Adding a new provider is just a config change. So the flow is: controller, then service, then the repository for the data and the Spring AI adapter for the AI call. The classic Spring layers. [pause]

**9. Semantic cache**

Now let's see each feature working live, starting with the semantic cache. My first question was: how do I reset my password on the dashboard? Now I ask the same thing in different words: what are the steps to reset my dashboard password? [pause] Different words, same meaning. Prism turned both questions into vectors with Spring AI's embedding model, saw that they're similar enough, and answered from the cache. Cache: hit. Cost: zero. And the AI was never called. [pause]

**10. Smart routing**

Next, smart routing, with the model "auto". First an easy question: what is the capital of France? [pause] It went to the cheap small model. Now a hard one: design a rate limiter for a multi-tenant API, and explain the trade-offs. [pause] This one went to the large model. The hard question cost about forty-five times more, so it really pays to send easy questions to the cheap model. [pause] And Prism can explain why it chose that. "Design task," plus two. "Asks for trade-offs," plus two. A score of two or more goes to the smart model. No AI is called to make this decision, so it takes less than a millisecond. [pause]

**11. The rules: 401, 403, 402 and 429**

Prism also protects access and cost. A wrong key gets 401. [pause] The search team is only allowed to use "fast", so when it asks for "smart", it gets 403, and the message says which models are allowed. [pause] The budget-demo team has already spent its monthly budget, so it gets 402. [pause] And for the rate limit, I fire thirty requests at once at a team that's limited to ten per minute. [pause] Exactly ten get in, and twenty get 429. Never eleven, because the check and the count happen together, under one lock. [pause]

**12. Failover**

Now let's break something. On the Failover drills page, I set the alpha provider to "Down", as if a real provider had an outage. Every call to it now returns a 503 error. [pause] I send a test request, and it still works. It was served by beta, the backup, and it's marked as fallback. The app that sent the request didn't notice anything. [pause] Temporary errors, like a 500, are retried on the same provider up to three times. Errors that mean "down" or "busy", like a 503, a 429 or a timeout, go straight to the backup. [pause] I'll set alpha back to healthy. And on the Requests page, I can open that request and see exactly how it was routed: failover after alpha returned 503. Prism itself added only about two milliseconds. [pause]

**13. Streaming**

Streaming works too, word by word, like ChatGPT. [pause] Prism waits only for the first piece of the answer before it sends anything back, so if the first provider fails, it can still switch to the backup. [pause]

**14. A real AI model: Llama**

So far, all the answers came from the mock providers, so the results are repeatable. Now the same gateway talks to a real model. In the Playground, I pick the free-models team, and the model llama-local. That's Meta's Llama 3.2, with three billion parameters, running on this PC through Ollama. It's free, it works offline, and it needs no API key. [pause] I ask: what is Spring Boot? Answer in two sentences. [pause] Here's a real answer, streaming in. It was served by Ollama, Llama 3.2, the cost is zero, and the token counts come from the real model. [pause] Same gateway, same checks, same logging. The only difference is one line of config. [pause] The model free-cloud tries free cloud models on OpenRouter first, Gemma and then Nemotron. I haven't set an OpenRouter key, so those fail, and Prism falls back to the local Llama. The fallback header says so. With a key, the cloud model answers instead, with no code change. [pause]

**15. Data and rules**

The teams are defined in a JSON file: each team has a key, a monthly budget, a rate limit, its allowed models and its cache settings. The prices are in another file. [pause] And the admin API, protected by an admin token, gives the usage per team: requests, cache hits, tokens and cost. The console reads the same API. [pause]

**16. Tests**

Everything I showed is covered by automated tests: thirteen unit tests, for example two hundred threads racing for ten rate-limit slots, and eleven integration tests that start the whole gateway against fake providers. All twenty-four pass. [pause]

**17. Wrap-up**

To sum up: Prism gives every team one safe door to AI. Virtual keys, allowed-model lists, budgets and rate limits keep it under control. The semantic cache and smart routing make it cheaper. And retries and failover keep it answering when a provider fails. It works with mock providers for testing, and with real models like Llama through Ollama and OpenRouter, just by changing config. It's built with Spring Boot and Spring AI, in clean controller, service and repository layers, and you can run it with two commands. Thank you for watching!
