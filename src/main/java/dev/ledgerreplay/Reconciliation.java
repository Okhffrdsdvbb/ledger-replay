package dev.ledgerreplay;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class Reconciliation {
    record Account(long id, long openingCents, long balanceCents, BigDecimal projectedNet, long events) {}
    record Audit(BigDecimal openingCents, BigDecimal balanceCents,
                 long posted, long rejected, long consumed, long unapplied, long unacknowledged,
                 long balanceErrors, long bundleErrors, long projectionErrors, long deliveryErrors) {
        @JsonProperty
        boolean healthy() {
            return openingCents.compareTo(balanceCents) == 0
                && balanceErrors == 0 && bundleErrors == 0 && projectionErrors == 0 && deliveryErrors == 0;
        }

        @JsonProperty
        boolean converged() {
            return healthy() && unacknowledged == 0 && unapplied == 0 && consumed == posted;
        }
    }

    private final JdbcTemplate db;

    Reconciliation(JdbcTemplate db) {
        this.db = db;
    }

    List<Account> accounts() {
        return db.query("""
            SELECT a.id, a.opening_cents, a.balance_cents, f.net_cents, f.events
            FROM account a LEFT JOIN flow_projection f ON f.account_id=a.id ORDER BY a.id
            """, (r, n) -> new Account(r.getLong(1), r.getLong(2), r.getLong(3), r.getBigDecimal(4), r.getLong(5)));
    }

    Audit audit() {
        return db.queryForObject("SELECT * FROM ledger_audit", (r, n) -> new Audit(
            r.getBigDecimal("opening"), r.getBigDecimal("current_total"),
            r.getLong("posted"), r.getLong("rejected"), r.getLong("consumed"),
            r.getLong("unapplied"), r.getLong("unacknowledged"),
            r.getLong("balance_errors"), r.getLong("bundle_errors"),
            r.getLong("projection_errors"), r.getLong("delivery_errors")));
    }
}
