package dev.ledgerreplay;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** One immutable outcome per request key. All money is in integer cents. */
final class Ledger {
    record Transfer(long fromAccount, long toAccount, long amountCents) {
        Transfer {
            if (fromAccount <= 0 || toAccount <= 0 || fromAccount == toAccount || amountCents <= 0) {
                throw new IllegalArgumentException("Two distinct positive IDs and positive cents required");
            }
        }
    }

    record Receipt(UUID id, Transfer transfer, String status, String reason) {}
    record Result(Receipt receipt, boolean replayed) {}
    static final class KeyConflict extends RuntimeException {}

    private static final Pattern KEY = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,95}");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Runnable afterDebit;

    // The only failure hook is supplied at construction. There is no HTTP failpoint.
    Ledger(JdbcTemplate db, TransactionTemplate tx, Runnable afterDebit) {
        this.db = db;
        this.tx = tx;
        this.afterDebit = afterDebit;
    }

    Result submit(String key, Transfer command) {
        validateKey(key);
        Objects.requireNonNull(command);
        return Objects.requireNonNull(tx.execute(ignored -> execute(key, command)));
    }

    private Result execute(String key, Transfer c) {
        UUID id = UUID.randomUUID();
        int inserted = db.update("""
            INSERT INTO transfer_request(id, request_key, source_id, target_id, amount_cents, status)
            VALUES (?, ?, ?, ?, ?, 'PENDING')
            ON CONFLICT (request_key) DO NOTHING
            """, id, key, c.fromAccount(), c.toAccount(), c.amountCents());
        if (inserted == 0) {
            // The INSERT may have waited for another transaction. At READ COMMITTED
            // this new statement sees its winning row even if the INSERT snapshot didn't.
            Receipt saved = lookup(key).orElseThrow(() -> new IllegalStateException("Missing outcome"));
            if (!saved.transfer().equals(c)) throw new KeyConflict();
            return new Result(saved, true);
        }

        // A->B and B->A acquire account locks in the same global order.
        record Balance(long id, long cents) {}
        var accounts = db.query("""
            SELECT id, balance_cents FROM account
            WHERE id IN (?, ?) ORDER BY id FOR UPDATE
            """, (rs, i) -> new Balance(rs.getLong(1), rs.getLong(2)),
            c.fromAccount(), c.toAccount());
        if (accounts.size() != 2) return finish(id, c, "UNKNOWN_ACCOUNT");
        int src = accounts.getFirst().id() == c.fromAccount() ? 0 : 1;
        if (accounts.get(src).cents() < c.amountCents()) return finish(id, c, "INSUFFICIENT_FUNDS");
        if (accounts.get(1 - src).cents() > Long.MAX_VALUE - c.amountCents()) {
            return finish(id, c, "BALANCE_LIMIT");
        }

        requireOne(db.update("UPDATE account SET balance_cents = balance_cents - ? WHERE id = ?",
                c.amountCents(), c.fromAccount()));
        afterDebit.run();
        requireOne(db.update("UPDATE account SET balance_cents = balance_cents + ? WHERE id = ?",
                c.amountCents(), c.toAccount()));
        db.update("""
            INSERT INTO posting(transfer_id, account_id, delta_cents)
            VALUES (?, ?, ?), (?, ?, ?)
            """, id, c.fromAccount(), -c.amountCents(), id, c.toAccount(), c.amountCents());
        requireOne(db.update("INSERT INTO outbox(event_id) VALUES (?)", id));
        return finish(id, c, null);
    }

    private Result finish(UUID id, Transfer c, String reason) {
        String status = reason == null ? "POSTED" : "REJECTED";
        requireOne(db.update("""
            UPDATE transfer_request SET status=?, reason=? WHERE id=? AND status='PENDING'
            """, status, reason, id));
        return new Result(new Receipt(id, c, status, reason), false);
    }

    Optional<Receipt> lookup(String key) {
        validateKey(key);
        return db.query("""
            SELECT id, source_id, target_id, amount_cents, status, reason
            FROM transfer_request WHERE request_key=?
            """, Ledger::receipt, key).stream().findFirst();
    }

    private static Receipt receipt(ResultSet rs, int ignored) throws SQLException {
        var command = new Transfer(rs.getLong(2), rs.getLong(3), rs.getLong(4));
        return new Receipt(rs.getObject(1, UUID.class), command, rs.getString(5), rs.getString(6));
    }

    static void requireOne(int rows) {
        if (rows != 1) throw new IllegalStateException("Expected exactly one write");
    }

    private static void validateKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) throw new IllegalArgumentException("Invalid key");
    }
}
