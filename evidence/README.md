# Observations and reproduction

All accounts and IDs are synthetic. The experiments used Windows 11 x86-64, an Intel i7-14650HX, Amazon Corretto 21.0.13, PostgreSQL 17.12 and Python 3.12.10. The app used six maximum JDBC connections, two JVM-visible processors, Serial GC, a 192 MiB Java heap maximum and the remaining JVM flags shown in the [Dockerfile](../Dockerfile). The database used the settings in [compose.yaml](../compose.yaml). This local run was native Windows. JVM-visible processor count does not pin the application or limit the database to two CPU cores.

## Can the observed results happen in one legal order?

[Compressed HTTP trace](history.json.gz) · [Model checker](../scripts/history.py) · [Negative tests](../scripts/test_history.py)

~~~sh
python3 scripts/test_history.py -v
python3 scripts/history.py --check evidence/history.json.gz
~~~

50 independent batches of eight requests produced 400 completed HTTP calls, including **169 posted**, **81 rejected**, **84 replays** and **66 conflicts**. Timing-dependent winners can change those totals on another run. The application reported no balance, bundle, projection or delivery errors. The stored trace can be checked entirely offline.

Each batch runs five simultaneous requests followed by three more. The client records invocation and response times relative to the batch start with `perf_counter_ns`. For two calls A and B, a strict A.end < B.start requires A before B. For overlapping intervals, both orders are possible. The checker explores topological orders, maintains the simulated account balances and first receipt per key, and prunes illegal steps. It memoizes failed partial states. A complete order must match the observed final balances. It also checks continuity between batches and key/receipt separation. The offline verifier recomputes witnesses without trusting the stored witness list.

The model is deliberately small. It searches up to ten calls per history with a factorial worst case. It covers completed transfer calls, fresh keys per batch and before/after balances. It does not check arbitrary interleaved reads, timed-out calls, incomplete operations, cross-database effects or distributed consensus. A passing finite trace is evidence for that execution only. The negative tests demonstrate that the checker rejects impossible sequences even when total balances agree.

To collect new histories on an idle local instance, run `python3 scripts/history.py --rounds 50 --seed 911 --save target/trace.json.gz`.

## How much does sleeping between batches cost?

[One batch per tick](one-batch.json) · [Up to eight](eight-batches.json) · [Workload driver](../scripts/load.py)

The trigger interval was 250 ms after the previous tick finished. Each batch claims up to 24 rows. With only one batch per tick, one worker cannot deliver more than 96 events/s even if every SQL operation is instantaneous. During a burst, a queue builds despite fast HTTP replies. The change permits up to eight consecutive full batches, stopping early on a partial batch.

| Setting | Median send wall time | Median trial p50 | Median trial p95 | Median wait after last response | Peak sampled sum of RSS |
|---|---:|---:|---:|---:|---:|
| 1 batch | 1.165 s | 3.135 ms | 25.114 ms | 11.161 s | 451.63 MiB |
| Up to 8 | 1.194 s | 3.074 ms | 25.395 ms | 1.372 s | 436.29 MiB |

Both runs used a fresh schema and JVM. Each setting warmed up with 200 keys, followed by three consecutive trials of 1,000 keys with eight closed-loop clients and seed 204. Trial requests included 250 identical retries and 125 changed-body conflicts, for 1,375 total HTTP calls. The two settings were run sequentially, so machine drift can affect the result. Three trials are descriptive. This experiment does not establish a statistically significant difference in HTTP latency.

The client used loopback HTTP and timed each call from before connection through JSON decoding. Percentiles use the nearest-rank method. The post-response interval includes computing expected balances and polling the full audit at approximately 100 ms intervals until the projection caught up. The driver then compares each materialized account with a separately computed result. No writes were missing or charged twice in these trials. Last-response latency alone would have concealed the backlog.

Use `RELAY_BATCHES=1` or `RELAY_BATCHES=8` when starting the app. Run on separate clean lab instances if you want to reproduce the same starting state. On each instance, run the 200-key warm-up, then the second command three times.

~~~sh
python3 scripts/load.py --keys 200 --workers 8
python3 scripts/load.py --keys 1000 --workers 8 --seed 204
~~~

**Memory measurement.** A separate Windows sampler read each process's working set and private bytes through psutil at roughly 50 ms intervals, including the JVM and this isolated PostgreSQL process tree. The reported peak is the maximum of the per-sample sums. RSS sums can double-count shared pages. Sampling can miss transient peaks. They do not include the host OS, Docker, clients or Maven and are not a minimum RAM requirement. For a container deployment, inspect actual limits and usage with `docker compose stats --no-stream` and monitor the host during a workload.

The first timing pilot used Python 3.12's coarse Windows monotonic clock. After observing zero-length calls the driver switched to the high-resolution performance counter. All stored times and the trace were collected again after that correction.
