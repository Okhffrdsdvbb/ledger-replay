package dev.ledgerreplay;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Claim, consumer commit, and acknowledgement are deliberately separate transactions. */
final class Delivery {
    record Lease(UUID eventId, long attempt) {}
    record Flow(long accountId, BigDecimal delta) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    Delivery(JdbcTemplate db, TransactionTemplate tx) {
        this.db = db;
        this.tx = tx;
    }

    List<Lease> claim(int batch, long leaseMillis) {
        if (batch < 1 || batch > 100 || leaseMillis < 1 || leaseMillis > 3_600_000) {
            throw new IllegalArgumentException("Invalid worker limits");
        }
        return Objects.requireNonNull(tx.execute(ignored -> db.query("""
            WITH available AS (
                SELECT event_id FROM outbox
                WHERE delivered_at IS NULL AND available_at <= statement_timestamp()
                ORDER BY available_at, event_id
                LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE outbox o SET attempts = o.attempts + 1,
                available_at = clock_timestamp() + (? * interval '1 millisecond')
            FROM available a WHERE o.event_id = a.event_id
            RETURNING o.event_id, o.attempts
            """, (r, n) -> new Lease(r.getObject(1, UUID.class), r.getLong(2)), batch, leaseMillis)));
    }

    boolean apply(UUID id) {
        return Boolean.TRUE.equals(tx.execute(ignored -> {
            int inserted = db.update("""
                INSERT INTO inbox(event_id) VALUES (?) ON CONFLICT (event_id) DO NOTHING
                """, id);
            if (inserted == 0) return false;
            // An expired worker may still deliver. The inbox key, rather than
            // the lease, protects the consumer effect. Lock projections in order.
            var legs = db.query("""
                SELECT account_id, delta_cents FROM posting
                WHERE transfer_id = ? ORDER BY account_id
                """, (r, n) -> new Flow(r.getLong(1), r.getBigDecimal(2)), id);
            if (legs.size() != 2) throw new IllegalStateException("Incomplete event");
            for (var leg : legs) {
                Ledger.requireOne(db.update("""
                    UPDATE flow_projection SET net_cents=net_cents+?, events=events+1
                    WHERE account_id=?
                    """, leg.delta(), leg.accountId()));
            }
            return true;
        }));
    }

    boolean acknowledge(Lease lease) {
        // Fence stale claimants after a re-lease. A completed inbox write is
        // required, so an accidental early ack cannot silence undelivered work.
        return Boolean.TRUE.equals(tx.execute(ignored -> db.update("""
            UPDATE outbox o SET delivered_at=clock_timestamp()
            WHERE o.event_id=? AND o.attempts=? AND o.delivered_at IS NULL
              AND EXISTS (SELECT 1 FROM inbox i WHERE i.event_id=o.event_id)
            """, lease.eventId(), lease.attempt()) == 1));
    }

    int pump(int batch, long leaseMillis) {
        var leases = claim(batch, leaseMillis);
        for (var lease : leases) {
            apply(lease.eventId());
            acknowledge(lease);
        }
        return leases.size();
    }
}
