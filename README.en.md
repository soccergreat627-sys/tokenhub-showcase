[简体中文](README.md)

![TokenHub](docs/assets/header.svg)

# TokenHub

A Java API gateway for developers. Use one Chat Completions endpoint for GLM, Qwen and Spark, resume interrupted streams and inspect how each request was billed. An administrator provisions accounts. This self-hosted project includes a local demo that needs no paid provider credentials.

[Download source](https://github.com/soccergreat627-sys/tokenhub-showcase/archive/refs/heads/main.zip) · [Screenshots](docs/GALLERY.md) · [API](docs/API.md) · [Architecture](docs/ARCHITECTURE.md) · [Results](docs/RESULTS.md)

![Developer playground](docs/assets/answer.png)

Developers create or revoke their own keys. Administrators can issue keys to developers, but cannot use model endpoints. The console generates a fresh idempotency key on submission and resumes an interrupted stream without another generation request. The built-in API guide includes cURL, Python and JavaScript examples.

The request panel shows the gateway and upstream IDs, delivery node, SSE cursor, status and wallet changes. In local mode, use **断网重连** during streaming to disconnect the reader and resume. Once a call has settled successfully, **同键重试** resends its original key and checks for HTTP 409 with the same request ID.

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
- **Resume without regenerating.** A background virtual thread owns the generation slots. The HTTP handler can return on disconnect. MySQL stores ordered encrypted pages. A bounded per-node ciphertext cache coalesces concurrent reads from the same cursor. Kafka wakes readers, including those on other nodes.
- **Stop explicitly.** A conditional state transition coordinates stop and finalization. Redis notifies the generating node, with database polling as fallback. Missing receipts on stopped streams can be settled later using evidence or labeled estimates.
- **Deliver credits once.** Promotional packs subsidize onboarding and model launches. Each campaign caps the number of claims and the credit per claim. Redis gates entry, MySQL enforces stock and one claim per account, and Kafka triggers a credit to the shared wallet.

## Evidence and limits

In the V17 benchmark, two real text models were each exercised in two rounds of 32 simultaneous clients on one host. All 144 resume checks including warmups matched full replay. The 160 requests produced 160 test debits. Eight stopped streams had no final receipt. Their estimates cannot establish actual supplier charges. These historical figures predate the V20 concurrency and cache changes. The packaged local demo uses synthetic providers only.

The project implements a subset of the Chat Completions API. It is an engineering reference, with sandbox payments and no claim of production readiness. See [third-party notices](THIRD_PARTY_NOTICES.md) and [security](SECURITY.md).
