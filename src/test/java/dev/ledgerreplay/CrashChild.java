package dev.ledgerreplay;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;

/** A sacrificial JVM. This class and its failpoints are absent from the application JAR. */
public final class CrashChild {
    private CrashChild() {}

    public static void main(String[] args) {
        String url = System.getenv("TEST_SCHEMA_URL");
        if (url == null || !url.matches(".*[?&]currentSchema=lr_test_[a-f0-9]{32}$")) {
            throw new IllegalArgumentException("Temporary test schema required");
        }
        var source = new DriverManagerDataSource(url, System.getenv("DB_USER"), System.getenv("DB_PASSWORD"));
        var db = new JdbcTemplate(source);
        var tx = LedgerApplication.isolatedTransactions(new JdbcTransactionManager(source));
        String mode = args[0];
        var ledger = new Ledger(db, tx, () -> {
            if (mode.equals("debit")) Runtime.getRuntime().halt(81);
        });
        var delivery = new Delivery(db, tx);
        switch (mode) {
            case "debit", "commit" -> {
                ledger.submit("crash-key", new Ledger.Transfer(1, 2, 1300));
                Runtime.getRuntime().halt(82);
            }
            case "apply", "claim" -> {
                var lease = delivery.claim(1, 60000).getFirst();
                if (mode.equals("claim")) Runtime.getRuntime().halt(83);
                delivery.apply(lease.eventId());
                Runtime.getRuntime().halt(84);
            }
            default -> throw new IllegalArgumentException("Unknown crash stage");
        }
    }
}
