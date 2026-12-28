[简体中文](README.md)

![TokenHub](docs/assets/header.svg)

# TokenHub

A Java gateway for text generation with per-member budgets, resumable SSE delivery and auditable usage. The same Spring Boot application runs on one or more nodes. A local mock provider is included. No paid API credential is needed for the demo.

[Download source](https://github.com/soccergreat627-sys/tokenhub-showcase/archive/refs/heads/main.zip) · [Screenshots](docs/GALLERY.md) · [API](docs/API.md) · [Architecture](docs/ARCHITECTURE.md) · [Results](docs/RESULTS.md)

![Member playground](docs/assets/playground.png)

Members create or revoke their own keys. Administrators can issue keys to members, but cannot use model endpoints. The console generates a fresh idempotency key on submission and resumes an interrupted stream without another generation request. The built-in API guide includes cURL, Python and JavaScript examples.

The local launcher maps GLM, Qwen and Spark presets to offline samples. The [production profile guide](docs/PROVIDERS.md) describes how to configure separate HTTPS providers and real pricing. The configuration smoke test uses disposable credentials and does not contact these providers.

## Run locally

Use JDK 21+, Python 3.10+ and Docker Compose v2. The launcher uses a native Docker CLI when available, otherwise Windows can use Docker in WSL Ubuntu. Maven Wrapper downloads the build dependencies. The verified host was Windows with Ubuntu in WSL.

```bash
git clone https://github.com/soccergreat627-sys/tokenhub-showcase.git
cd tokenhub-showcase
python scripts/demo.py --cluster
```

Open [gateway A](http://127.0.0.1:28086/console/) or [gateway B](http://127.0.0.1:28088/console/). Use `python3` where appropriate. The first run generates local credentials in `deploy/demo.env`. Sign in as `learner` with the value of `DEMO_MEMBER_PASSWORD` or as `admin` with `ADMIN_INITIAL_PASSWORD`. Keep `stream_tester` idle for the integration checks.

In a second terminal, run the sample and then the tests sequentially. They use the local demo services and change only demo balances in a fresh installation.

```bash
python scripts/example.py
python scripts/stream_resume_test.py --require-kafka --readers32
python scripts/deferred_demo.py
```

Press Ctrl+C in the launcher terminal, then run `python scripts/demo.py --stop-infra`. This preserves the database volume. Keep the generated credentials with that volume. Never commit them.

## How it works

- **Reserve before dispatch.** A conditional MySQL update reserves wallet credit. The gateway releases database locks before the upstream network call. An idempotency key identifies the original request under a given API key.
- **Resume without regenerating.** A virtual thread reads the provider stream. Ordered encrypted pages are stored in MySQL. Kafka wakes readers. A disconnected client can read the same stream from its last complete event on another gateway.
- **Stop explicitly.** A conditional state transition coordinates stop and finalization. Redis notifies the generating node, with database polling as fallback. Missing receipts on stopped streams can be settled later using evidence or labeled estimates.
- **Deliver credits once.** Limited credit packs use Redis admission, transactional inventory checks, Kafka delivery, and a conditional credit operation. Workers requeue outstanding orders.

## Evidence and limits

Two real text models were each exercised in two rounds of 32 simultaneous clients on one host. All 144 resume checks including warmups matched full replay. The 160 requests produced 160 test debits. Eight stopped streams had no final receipt. Their estimates cannot establish actual supplier charges. The packaged local demo uses synthetic providers only.

The project implements a subset of the Chat Completions API. It is an engineering reference, with sandbox payments and no claim of production readiness. See [third-party notices](THIRD_PARTY_NOTICES.md) and [security](SECURITY.md).
