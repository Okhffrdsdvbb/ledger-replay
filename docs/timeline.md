# How many orders can explain the same calls?

[Offline explorer](https://github.com/Okhffrdsdvbb/ledger-replay/releases/latest/download/ledger-timeline.html) · [中文实验](zh.md) · [Recorded inputs](../evidence/README.md)

Open the downloaded HTML file. In **History 10**, account 3 starts at 56,000 cents. C attempts to spend 65,000 and receives an insufficient-funds response. D credits it with 30,000. Those calls overlap. A real-time check alone allows either order.

D could legally move the money at the start of the batch. This would leave 86,000 cents available for C. Nothing else in the successful transfers could spend that balance. Putting D first would make C's rejection impossible. The explorer therefore marks D as a dead end. Select C, place it, and try D again.

## From a witness to every legal choice

The [witness checker](../scripts/history.py) returns one legal order, if it finds one. The [subset algorithm](../scripts/orders.py) counts all orders of distinct completed calls. It does this separately for each history.

For a set of completed calls `S`, try an unplaced call `i` only when both conditions hold.

1. Every operation ending **strictly before** the invocation of `i` belongs to `S`. Equal timestamps remain unordered.
2. Applying `i` with the sequential transfer model reproduces its status, body and replay header.

At the full set, the count is 1 if every balance matches the final snapshot and 0 otherwise. At a smaller set, sum the counts of all successor sets reached through legal steps. Each branch with a positive count is offered in the UI. A step that is legal immediately but leads to zero successful completions is recorded separately.

### Why the set alone is a sufficient key

A reachable set fixes both pieces of the sequential state. Every original 201 contributes a known additive delta. Each first 201 or 422 fixes the stored command, receipt and status for its key. The replay header distinguishes those original calls, and the model forbids two originals for one key. A conflict or replay changes no state.

Consequently any two accepted paths to the same set have identical balances and receipts. They admit the same suffixes. We still store *edges* explicitly because a reachable superset alone does not establish that a particular next step is legal. Adding partial responses, reads with hidden effects or unobserved writes would require revisiting this argument.

There are at most `2^n` subsets and `n × 2^(n−1)` candidate additions. The latter excludes the cost of applying a step, including receipt comparisons and copies of small dictionaries. The input model caps `n` at 10. Ten fully overlapping independent calls permit 3,628,800 orders in 1,024 states. The recorded batches have eight calls each.

## Check the evidence

~~~sh
python3 scripts/test_history.py -v
python3 scripts/test_orders.py -v
python3 scripts/timeline.py
~~~

Open `target/ledger-timeline.html`. To rebuild the page from your own recording, pass `--trace target/trace.json.gz`. The generator expects the supplied workload's format, fresh keys in every batch, at least one replay in each, nonnegative relative timestamps and integer amounts safe for display in JavaScript. Use disposable accounts and keep private traces local.

Across the 50 bundled histories, the number of compatible orders ranges from 24 to 720 per batch. The sum of these per-batch counts is 12,788. There are 1,377 reachable subsets with a valid completion across those independent graphs. In 39 such states, at least one immediate step would preclude every legal completion.

The [differential test](../scripts/test_orders.py) directly enumerates the 40,320 permutations of each batch and compares the **set of paths** with the subset algorithm. It checks real-time constraints independently and shares the transfer transition function. This detects enumeration and pruning mistakes but cannot independently validate that shared transition function. Separate negative controls exercise it.

**Move original last** constructs a counterexample. One original request is shifted after the final recorded response, preserving its duration, balances and receipts. An earlier replay would require an original that has yet to begin. Both methods find zero orders for every one of these 50 altered batches.

The browser follows the precomputed graph in the embedded HTML. It makes no requests to a database. The displayed order is a possible explanation of the observed calls. Exact commit timestamps, unfinished requests and other unrecorded actions are outside this experiment.
