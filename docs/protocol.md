# Transfer and delivery protocol

## HTTP contract

All balances use integer cents. The service seeds accounts 1 through 16 with 100,000 cents each. A request key is a global, case-sensitive ASCII token of at most 96 characters, matching `[a-zA-Z0-9][a-zA-Z0-9._:-]{0,95}`. Keys have no expiry in this experiment. A new key means a new intent.

~~~sh
curl -sS -i http://127.0.0.1:8080/v1/transfers \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo.001' \
  -d '{"fromAccount":1,"toAccount":2,"amountCents":1300}'
curl -sS http://127.0.0.1:8080/v1/transfers/demo.001
curl -sS http://127.0.0.1:8080/v1/accounts
curl -sS http://127.0.0.1:8080/v1/audit
~~~

| Result | HTTP | Persistence and retry behavior |
|---|---:|---|
| Posted | 201 | Replaying the same command returns the original ID and body |
| Declined | 422 | Insufficient funds, unknown account or receiver overflow is a retained decision |
| Changed body under an existing key | 409 | The first decision stays intact |
| Invalid key, JSON or command | 400 | No receipt. Use distinct positive account IDs and positive whole cents |
| Database error, timeout or connection loss | 503 or no reply | Outcome can be unknown. Retry the same valid command and key |
| Lookup of an unseen key | 404 | An in-flight writer may still commit later |

`Idempotency-Replayed` is false on fresh 201/422 responses and true when returning a saved decision. Semantic equality compares the three typed integers, independent of JSON field order. Rejecting duplicate or unknown JSON fields prevents ambiguous retries. The example is a single-tenant system. A real multi-tenant key needs a properly authenticated scope.

## Write protocol

1. Insert a provisional request with a unique key using `ON CONFLICT DO NOTHING`. A concurrent duplicate may wait on that key. If the row already exists, a **new SQL statement** at READ COMMITTED retrieves the immutable result. That fresh statement matters when the conflicting row was invisible to the insert's initial snapshot.
2. Lock both account rows by ascending immutable ID. Distinct commands moving funds in opposite directions still use the same lock order. A rejection is durable, including when the sender is funded after the rejection.
3. Apply the debit and credit, write equal and opposite signed postings, add an outbox row, and finalize the request in one transaction. PostgreSQL checks the bundle at commit. The function re-reads the final request so the original pending row is never accepted as an outcome.
4. Return only after the transaction template commits. On an ambiguous transport or database failure, a client can reuse its key. A 503 alone does not establish that rollback occurred.

For cooperating clients, the transfer commit is the decision point. The account rows serialize overlapping writes, and the key serializes duplicate commands. Independent transactions on disjoint rows commute. The checker exercises this argument on small completed histories. It is not a proof for arbitrary clients, database operators or unbounded executions.

The schema enforces posting structure and immutability of finalized receipts, inbox rows and postings against ordinary updates/deletes. The service transaction maintains materialized balances. A privileged direct SQL write could change a balance, disable triggers or truncate a table. The [audit](../src/main/resources/db/migration/V2__reconciliation.sql) detects per-account drift even if the global sum is unchanged. Its full scan is intended for an experiment, not a high-frequency production health check.

## Delivery protocol

A worker claims up to 24 due events in a short transaction. The database clock sets the lease, and every claim increments `attempts`. A partial index on `(available_at, event_id)` covers undelivered rows. `SKIP LOCKED` lets other workers claim disjoint work. It is never used when checking balances.

The consumer then opens a new transaction. An inbox insertion on the event ID gates the projection. If it wins, it applies both signed deltas in ascending account order. Failure during projection updates rolls back the inbox insertion too. The projection is additive and tolerates out-of-order delivery.

A final transaction acknowledges the event only if the token is current and an inbox row exists. A stale worker could finish after the lease expires. Once a newer token is issued the stale acknowledgement cannot succeed. A consumer that already committed can safely receive the same event again.

| Child JVM exit | Surviving state | Observation after retry |
|---|---|---|
| 81, after debit | No committed request, postings or debit | A fresh transfer commits |
| 82, after transfer commit | Receipt, both postings and one event | Same receipt, no second debit |
| 83, after lease claim | One leased event without an inbox row | Reclaim after expiry, apply once |
| 84, after consumer commit | Inbox and projection present, acknowledgement missing | Reclaim, skip duplicate effect, acknowledge |

The [child JVM](../src/test/java/dev/ledgerreplay/CrashChild.java) has no code path in the server. It accepts only a generated test schema URL. Tests make the lease due in that schema instead of relying on sleeps. These tests terminate an application process. They do not cut power to a database host or reproduce network partitions.

**Healthy** means the global balance, per-account balances, transfer bundles, consumed projection and delivery markers agree at one statement snapshot. **Converged** additionally requires no pending or unapplied events and an inbox row for every posting bundle. Stopping a relay can leave a healthy but lagging ledger.

## Trade-offs

- A single PostgreSQL instance stores the source, queue and consumer tables. Separate commits create a real retry gap without an external broker. A separate consumer database would need its own durable inbox and an independent acknowledgement protocol.
- Processing more batches reduces sleep time under load. A cap prevents a permanently backlogged stream from occupying a scheduled tick indefinitely. The example has no dead-letter queue. A poison event will keep becoming due.
- Claim expiry can cause duplicate work. Fencing protects acknowledgement, and the inbox protects the projection. An external non-idempotent side effect would need its own protocol.
- The service keeps immutable outcomes. An unbounded production keyspace would require a clearly defined retention and retry contract.

## References

- [PostgreSQL on READ COMMITTED and ON CONFLICT](https://www.postgresql.org/docs/17/transaction-iso.html)
- [Explicit locking and lock order](https://www.postgresql.org/docs/17/explicit-locking.html)
- [SELECT locking clauses](https://www.postgresql.org/docs/17/sql-select.html)
- [Transactional outbox pattern](https://microservices.io/patterns/data/transactional-outbox.html) and [idempotent consumer](https://microservices.io/patterns/communication-style/idempotent-consumer.html)
- [Eventuate CDC](https://github.com/eventuate-foundation/eventuate-cdc) provides an example of separating the relay from an application using an external broker.
