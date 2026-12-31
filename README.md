# Ledger Replay

[![CI](https://github.com/Okhffrdsdvbb/ledger-replay/actions/workflows/ci.yml/badge.svg)](https://github.com/Okhffrdsdvbb/ledger-replay/actions/workflows/ci.yml)
[中文实操](docs/zh.md) · [Protocol](docs/protocol.md) · [Measurements](evidence/README.md) · [Small server](docs/deploy.md)

**What happens if the process dies after a transfer commits but before the HTTP reply?** Run the same request again, inspect its receipt, and compare the ledger with the asynchronous projection. This Java 21 and PostgreSQL lab tests four process exits and checks small concurrent histories against a sequential model.

![A single recorded transfer, eight replays and one changed-payload conflict](docs/lab.png)

All 16 accounts and balances are synthetic. The demo has no authentication. Keep it on loopback and use only disposable data.

## Try the history explorer

[Download one offline HTML file](https://github.com/Okhffrdsdvbb/ledger-replay/releases/latest/download/ledger-timeline.html) and open it in a browser. Select **History 10**. Call D would succeed right now. Why is the checker unwilling to put it first? Choose C, then D, and examine the balances. Switch to **Move original last** to force a contradiction.

![Time intervals for eight HTTP calls and possible next steps in a legal order](docs/timeline.png)

The explorer lets you follow any legal ordering of one eight-call batch. A subset dynamic program finds **24 to 720 legal orders per batch** in the 50 recorded histories. A separate test enumerates all 8! permutations per batch to check the complete set. [How it works](docs/timeline.md).

## Verify the recorded run from source

Python 3.10+ is enough for the offline experiment. Each history contains eight complete HTTP calls, invocation and response times, receipts, and balances before and after the race.

~~~sh
git clone https://github.com/Okhffrdsdvbb/ledger-replay.git
cd ledger-replay
python3 scripts/test_history.py
python3 scripts/history.py --check evidence/history.json.gz
~~~

The checker must find a sequential order consistent with the real-time edges of each history. The bundled trace has **50 histories and 400 calls**. The negative controls include a transfer from an empty account that succeeds before the funding call begins. Total balances alone would miss that error. [Read the checker](scripts/history.py) · [Understand the limits](evidence/README.md)

## Run the lab

A [prebuilt deployment archive](https://github.com/Okhffrdsdvbb/ledger-replay/releases/latest/download/ledger-replay-deploy.tar.gz) and [its SHA-256 file](https://github.com/Okhffrdsdvbb/ledger-replay/releases/latest/download/ledger-replay-deploy.tar.gz.sha256) are available for small Linux servers. Follow the [SSH and restore guide](docs/deploy.md). The package contains the JAR and Compose files. It needs Python 3.10+, Docker Compose v2 and network access for the container images.

With JDK 21, Maven 3.9+, Python 3.10+ and Docker Compose v2, run these commands from the repository root. The initial package command skips integration tests to build the JAR before PostgreSQL starts. See below to run all tests.

~~~sh
python3 scripts/configure.py
mvn -B -ntp package -DskipTests
docker compose up -d --build
python3 scripts/probe.py
~~~

Open [127.0.0.1:8080](http://127.0.0.1:8080). Click **Race 8 copies**, then **Repeat request**, then **Change +1 cent**. On fresh accounts the first request moves 1,300 cents from 1 to 2. Ten attempts produce one new receipt, eight replays and one HTTP 409. Keep the key to recover the original result after a disconnect.

~~~sh
python3 scripts/history.py --rounds 20
python3 scripts/load.py --keys 1000 --workers 8
docker compose down
~~~

The workload changes the simulated ledger. Use a quiet instance so the checker can account for every write. `down` stops the containers and preserves the named database volume. The [deployment guide](docs/deploy.md) covers prebuilding on another machine, SSH port forwarding and restart drills.

## The three commit boundaries

| Operation | Atomic changes | Recovery when the reply is missing |
|---|---|---|
| Transfer | Reserve key, lock accounts in ID order, update balances, append two postings, finalize receipt, insert outbox event | Reuse the key with identical typed fields |
| Consumer | Insert inbox ID and update two projection rows | A duplicate delivery finds the inbox row |
| Acknowledgement | Mark the leased event delivered if its attempt number is current | The lease expires and another worker retries |

Claiming the event is also an independent transaction. The relay uses `FOR UPDATE SKIP LOCKED`. Each re-lease increments a fencing token so a delayed worker cannot acknowledge the newer claim. A deferred PostgreSQL constraint rejects incomplete, unbalanced or misdirected posting bundles at commit. A separate audit reconstructs individual balances and the consumed projection from history.

See the [SQL constraints](src/main/resources/db/migration/V1__ledger.sql), [transfer path](src/main/java/dev/ledgerreplay/Ledger.java), [relay](src/main/java/dev/ledgerreplay/Delivery.java) and [audit view](src/main/resources/db/migration/V2__reconciliation.sql).

## Test on PostgreSQL

Use a dedicated local database. The following Bash commands start PostgreSQL bound to host loopback for Maven. Each test run creates a unique temporary schema and drops that schema at the end. No in-memory SQL substitute is used.

~~~sh
python3 scripts/configure.py
docker compose -f compose.yaml -f compose.test.yaml up -d --wait db
export DB_URL=jdbc:postgresql://127.0.0.1:55432/ledger DB_USER=ledger
export DB_PASSWORD="$(sed -n 's/^DB_PASSWORD=//p' .env)"
mvn -B -ntp verify
docker compose -f compose.yaml -f compose.test.yaml down
~~~

The [integration suite](src/test/java/dev/ledgerreplay/LedgerTest.java) covers concurrent duplicates, opposing transfers, insufficient funds, conflicting requests, corrupt bundles, stale lease holders and real child JVM exits. The test-only processes halt after the debit, after commit, after claim, and after applying an event. CI additionally restarts the containerized database with work still pending.

## An experiment that changed the relay

With one batch of 24 claims per tick, idle time dominated catch-up. Allowing at most eight full batches per tick reduced the median post-request wait including verification from **11.161 s to 1.372 s** across three runs per setting. Each run had 1,375 HTTP calls. Median trial p95 was 25.114 ms and 25.395 ms respectively. [Workload, raw data and memory caveats](evidence/README.md)

## Boundaries

This is a single-database reliability experiment with a local projection. It has no real payments, external broker, user identity or multi-region replication. Delivery can repeat. The consumer deduplicates only its local transactional effect. History retention, operational alerting, access controls and production incident handling are outside this lab.

The code, experiments and documentation were developed with OpenAI Codex. The [references and trade-offs](docs/protocol.md) distinguish the implemented protocol from related work.
