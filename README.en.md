<p align="center"><img src="docs/assets/header.svg" width="100%" alt="TokenHub · Multi-provider LLM API gateway"></p>

<div align="center">

**TokenHub routes one OpenAI-compatible Chat Completions endpoint to GLM, Qwen and Spark, with resumable streams and per-request billing.**

![Java 21+](docs/assets/badges/java.svg) ![Spring Boot 4](docs/assets/badges/spring-boot.svg) ![MySQL 8](docs/assets/badges/mysql.svg) ![Redis 7.2](docs/assets/badges/redis.svg) ![Kafka 3.9](docs/assets/badges/kafka.svg)

[Quick start](#quick-start) · [Gallery](docs/GALLERY.md) · [API](docs/API.md) · [Architecture](docs/ARCHITECTURE.md) · [Results](docs/RESULTS.md) · [MIT](LICENSE) · [简体中文](README.md)

</div>

[![The local gateway resumes an interrupted stream from its SSE cursor while preserving the request ID](docs/assets/resume.gif)](docs/GALLERY.md)

**Watch the request panel on the right.** Select **断网重连** during delivery. The SSE cursor continues from the last event while the request ID stays the same. After settlement, **同键重试** resubmits the original key and checks for HTTP `409` with that same ID. Both controls are exclusive to the local demo.

## Capabilities

| Question | How TokenHub handles it |
| --- | --- |
| How does it select a provider? | **Model routing** selects a channel and pricing version. **Timeouts and cooldowns** allow fallback only when switching is safe. |
| Does reconnecting regenerate the answer? | **Generation runs independently of delivery**. The client uses the request ID or **`X-Stream-Ref`** and the **SSE cursor** to resume on either node. Completed answers remain available for 24 hours. |
| What protects the wallet? | **Conditional MySQL reservations** guard shared credit. **`Idempotency-Key`** rejects duplicate submissions. A **unique ledger entry** guards against duplicate debits. |
| How are stopped streams billed? | **`STOPPING`** allows in-flight output to arrive. **Deferred settlement** prioritizes verified usage records and labels estimates when the evidence window expires. |
| What happens when a node exits? | **Heartbeats and leases** identify stale nodes. Recovery checks receipts, replay completeness and request state before settling or releasing a hold. |
| Who can make API calls? | **Role separation** keeps administration separate from model access. Developers manage multiple **API keys**. Administrators provision accounts and can issue keys for developers. |
| How do promotional credits work? | **Redis Lua** gates claims. **MySQL** enforces stock and one claim per account. **Kafka** triggers asynchronous wallet credits for onboarding and model launches. |

## Quick start

Install **JDK 21+, Python 3.10+ and Docker Compose v2**. The demo uses a local provider simulator and requires no paid API keys.

```bash
git clone https://github.com/soccergreat627-sys/tokenhub-showcase.git
cd tokenhub-showcase
python scripts/demo.py --cluster
```

Once the launcher prints the addresses, open [node A](http://127.0.0.1:28086/console/) or [node B](http://127.0.0.1:28088/console/). In your local `deploy/demo.env`, use `DEMO_MEMBER_PASSWORD` for `learner` or `ADMIN_INITIAL_PASSWORD` for `admin`. **Never publish this file or `deploy/runtime/`.**

<details>
<summary>ZIP download, Windows and WSL, sample call and shutdown</summary>

- For a [ZIP download](https://github.com/soccergreat627-sys/tokenhub-showcase/archive/refs/heads/main.zip), run only the final command from the directory containing `pom.xml`. Substitute `python3` where appropriate. The first build downloads Maven dependencies and container images.
- On Windows the launcher prefers the native Docker CLI and falls back to WSL Ubuntu. Maven Wrapper handles the build. The console needs no frontend build step.
- Sign in as `learner`, select a model and send a sample prompt. Alternatively, run `python scripts/example.py` in a second terminal to inspect the request ID, answer and usage.
- Press Ctrl+C in the launcher terminal. After Java exits, run `python scripts/demo.py --stop-infra` to stop the containers. Keep the generated credentials with the preserved data volume.

[Runbook](docs/RUNBOOK.md) · [Real provider configuration](docs/PROVIDERS.md) · [Security](SECURITY.md)

</details>

## Architecture

![Two gateway instances share MySQL, Redis and Kafka for reservations, delivery and settlement](docs/assets/architecture.svg)

The generation task holds concurrency slots, allowing the HTTP handler to return on disconnect. MySQL stores the ledger and encrypted replay pages. A bounded per-node ciphertext cache coalesces concurrent reads. Redis handles sessions, rate limits and stop notifications. Kafka wakes replay readers across nodes and triggers promotional credits.

**Follow a request**　[Controller](src/main/java/com/tokenhub/controller/ChatController.java) → [Reservation](src/main/java/com/tokenhub/billing/ReservationService.java) → [Streaming](src/main/java/com/tokenhub/stream/StreamRelay.java) → [Stop settlement](src/main/java/com/tokenhub/billing/StopSettlements.java)

## V20 verification

| Scenario | Observed result |
| --- | --- |
| [Automated regression](scripts/verify.py) | **497 Java tests passed in V20**. The latest run passed **498** including a new reconciliation case, plus 16 Python checks and 4 [client reader tests](scripts/console-stream.test.cjs). |
| [Independent streams across two nodes](scripts/parallel_demo.py) | Each of two isolated runs completed **32 requests, 32 cross-node resumes and 32 debits** with no remaining holds. |
| [Concurrent stop settlement](src/test/java/com/tokenhub/billing/ProviderStopRaceTest.java) | **32 simulated stopped streams, 64 concurrent settlement attempts, zero duplicate debits** across verified and estimated usage paths. |
| [Historical V17 live-provider baseline](docs/bench/V17-live.json) | **160 calls to GLM and Spark, zero duplicate gateway wallet debits**. All **144 cross-node resumes** matched replay event by event. |

<details>
<summary>Measurement details and limitations</summary>

- **V20** used a local simulator and two gateway JVMs on one host. Completion P95 was 3.203 s and 3.000 s in the two isolated runs. When the full regression suite ran concurrently, a client timed out. All 32 requests eventually completed on the server. Short runs cannot establish sustained capacity.
- The [32-reader test](scripts/stream_resume_test.py) followed a single generation. Every reader received the same 92 remaining events. The [results](docs/RESULTS.md) also cover earlier V12 and V13 short-stream measurements.
- **V17** predates the V20 admission and cache changes. Its live-provider results include 16 warmup resumes. Eight stopped streams lacked final usage, so gateway estimates cannot establish supplier charges.
- Run the [local checks](docs/RUNBOOK.md) sequentially with `stream_tester` idle. The scripts write demo transactions to your local database. Historical reports do not populate local orders.
- TokenHub supports a text subset of Chat Completions. Administrators provision accounts. Payments are sandbox-only. Public deployment still requires provider invoice verification, soak tests and a security review.

</details>

[Contributing](CONTRIBUTING.md) · Original code is available under the [MIT License](LICENSE). Third-party materials retain their [respective licenses](THIRD_PARTY_NOTICES.md).
