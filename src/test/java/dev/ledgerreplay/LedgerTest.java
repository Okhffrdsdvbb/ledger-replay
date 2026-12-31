package dev.ledgerreplay;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"lab.relay.enabled=false", "server.address=127.0.0.1", "spring.main.banner-mode=off"})
@Timeout(80)
class LedgerTest {
    private static final String SCHEMA = "lr_test_" + UUID.randomUUID().toString().replace("-", "");
    private static final Ledger.Transfer A_TO_B = new Ledger.Transfer(1, 2, 1300);
    private static final String PAYLOAD = "{\"fromAccount\":1,\"toAccount\":2,\"amountCents\":1300}";
    private static final HttpClient CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();
    private static String testUrl;

    @Autowired Ledger ledger;
    @Autowired Delivery delivery;
    @Autowired Reconciliation audit;
    @Autowired JdbcTemplate db;
    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    private static String env(String name) {
        var value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Set " + name + " for PostgreSQL tests");
        return value;
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws SQLException {
        String url = env("DB_URL");
        if (!url.startsWith("jdbc:postgresql:") || url.toLowerCase().contains("currentschema=")) {
            throw new IllegalArgumentException("Use a PostgreSQL JDBC URL without currentSchema");
        }
        try (var connection = DriverManager.getConnection(url, env("DB_USER"), env("DB_PASSWORD"));
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
        }
        testUrl = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA;
        registry.add("spring.datasource.url", () -> testUrl);
        registry.add("spring.flyway.default-schema", () -> SCHEMA);
        registry.add("spring.flyway.schemas", () -> SCHEMA);
    }

    @AfterAll
    static void cleanup() throws SQLException {
        if (testUrl == null || !SCHEMA.matches("lr_test_[a-f0-9]{32}")) return;
        try (var connection = DriverManager.getConnection(env("DB_URL"), env("DB_USER"), env("DB_PASSWORD"));
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
        }
    }

    @BeforeEach
    void reset() {
        assertEquals(SCHEMA, db.queryForObject("SELECT current_schema()", String.class));
        db.execute("TRUNCATE inbox, outbox, posting, transfer_request");
        db.update("UPDATE account SET balance_cents=opening_cents");
        db.update("UPDATE flow_projection SET net_cents=0, events=0");
        assertTrue(audit.audit().converged());
    }

    private long balance(long account) {
        return db.queryForObject("SELECT balance_cents FROM account WHERE id=?", Long.class, account);
    }

    private long count(String table) {
        return db.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    // Virtual threads provide simultaneous callers. The Hikari pool bounds DB concurrency.
    private static <T> List<T> race(int n, IntFunction<Callable<T>> task) throws Exception {
        var ready = new CountDownLatch(n);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<T>>();
            for (int i = 0; i < n; i++) {
                var worker = task.apply(i);
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Start gate");
                    return worker.call();
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            release.countDown();
            var results = new ArrayList<T>();
            for (var future : futures) results.add(future.get(30, TimeUnit.SECONDS));
            return results;
        }
    }

    private HttpResponse<String> post(String key, String json) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/transfers"))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", key)
            .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void crash(String mode, int expected) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin",
            File.separatorChar == '\\' ? "java.exe" : "java").toString();
        var pb = new ProcessBuilder(java, "-Xmx96m", "-XX:ActiveProcessorCount=2", "-XX:+UseSerialGC",
            "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
            CrashChild.class.getName(), mode);
        pb.environment().put("TEST_SCHEMA_URL", testUrl);
        pb.redirectErrorStream(true);
        var child = pb.start();
        try {
            assertTrue(child.waitFor(25, TimeUnit.SECONDS), "Child JVM exceeded deadline");
            assertEquals(expected, child.exitValue(), () -> {
                try { return new String(child.getInputStream().readAllBytes()); }
                catch (Exception e) { return e.getMessage(); }
            });
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    private void expireLeases() {
        // Advance availability in the private schema. No time-based guess or sleep.
        db.update("UPDATE outbox SET available_at=clock_timestamp()-interval '1 second' WHERE delivered_at IS NULL");
    }

    @Test
    void concurrentHttpDuplicatesProduceOneImmutableReceipt() throws Exception {
        var replies = race(32, i -> () -> post("receipt-1", PAYLOAD));
        assertEquals(32, replies.stream().filter(r -> r.statusCode() == 201).count());
        assertEquals(1, replies.stream().map(HttpResponse::body).distinct().count());
        assertEquals(1, replies.stream().filter(r -> r.headers().firstValue("Idempotency-Replayed")
            .orElseThrow().equals("false")).count());
        assertEquals(409, post("receipt-1", PAYLOAD.replace("1300", "1900")).statusCode());
        assertEquals(98700, balance(1));
        assertEquals(101300, balance(2));
        assertEquals(1, count("transfer_request"));
        assertEquals(2, count("posting"));
        assertEquals(1, count("outbox"));
        assertTrue(audit.audit().healthy());
        assertFalse(audit.audit().converged());
    }

    @Test
    void mixedBodiesCompeteForOneKey() throws Exception {
        var results = race(24, i -> () -> {
            try {
                return ledger.submit("hot", new Ledger.Transfer(1, 2, (i % 2) + 1)).receipt().id().toString();
            } catch (Ledger.KeyConflict expected) {
                return "conflict";
            }
        });
        assertEquals(12, results.stream().filter("conflict"::equals).count());
        assertEquals(2, new HashSet<>(results).size());
        assertEquals(1, audit.audit().posted());
    }

    @Test
    void malformedPayloadsNeverGetAnIdempotencyRecord() throws Exception {
        for (String invalid : List.of("0", "-5", "1.8", "\"12\"", "null", "1e2", "9223372036854775808")) {
            assertEquals(400, post("bad", PAYLOAD.replace("1300", invalid)).statusCode(), invalid);
        }
        assertEquals(400, post("bad", PAYLOAD.replace("1300", "3,\"amountCents\":1")).statusCode());
        assertEquals(400, post("bad", PAYLOAD.replace("1300", "3,\"extra\":1")).statusCode());
        assertEquals(400, post("has spaces", PAYLOAD).statusCode());
        assertEquals(400, post("bad", PAYLOAD.replace(":2,", ":1,")).statusCode());
        assertEquals(0, count("transfer_request"));
    }

    @Test
    void businessRejectionRemainsStableAfterBalanceChanges() {
        var c = new Ledger.Transfer(1, 2, 100001);
        var rejected = ledger.submit("denied", c).receipt();
        assertEquals("INSUFFICIENT_FUNDS", rejected.reason());
        ledger.submit("fund", new Ledger.Transfer(3, 1, 1000));
        assertEquals(rejected, ledger.submit("denied", c).receipt());
        assertEquals("POSTED", ledger.submit("retry-with-new-intent", c).receipt().status());
        assertEquals("UNKNOWN_ACCOUNT", ledger.submit("missing", new Ledger.Transfer(1, 1000, 1)).receipt().reason());
        assertEquals(2, audit.audit().rejected());
        assertEquals(2, count("outbox"));
        assertTrue(audit.audit().healthy());
    }

    @Test
    void competingDebitsCannotOverdrawTheSource() throws Exception {
        race(64, i -> () -> ledger.submit("drain-" + i, new Ledger.Transfer(1, 2 + i % 8, 6000)));
        var result = audit.audit();
        assertEquals(16, result.posted());
        assertEquals(48, result.rejected());
        assertEquals(4000, balance(1));
        assertEquals(32, count("posting"));
        assertTrue(result.healthy());
    }

    @Test
    void opposingTransfersAndParallelRelaysConverge() throws Exception {
        race(160, i -> () -> ledger.submit("cross-" + i, i % 2 == 0
            ? new Ledger.Transfer(1, 2, 27) : new Ledger.Transfer(2, 1, 27)));
        assertEquals(100000, balance(1));
        assertEquals(100000, balance(2));
        var workers = race(4, i -> () -> {
            int n = 0, work;
            while ((work = delivery.pump(8, 30000)) > 0) n += work;
            return n;
        });
        assertEquals(160, workers.stream().mapToInt(Integer::intValue).sum());
        assertEquals(160, audit.audit().consumed());
        assertTrue(audit.audit().converged());
    }

    @Test
    void deferredChecksRejectMissingAndMisdirectedPostings() throws SQLException {
        for (boolean wrongTarget : List.of(false, true)) {
            try (var c = dataSource.getConnection(); var s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("""
                    INSERT INTO transfer_request(id,request_key,source_id,target_id,amount_cents,status)
                    VALUES ('00000000-0000-0000-0000-000000000001','broken',1,2,100,'POSTED')
                    """);
                s.executeUpdate("INSERT INTO posting SELECT id,1,-100 FROM transfer_request");
                if (wrongTarget) s.executeUpdate("INSERT INTO posting SELECT id,3,100 FROM transfer_request");
                s.executeUpdate("INSERT INTO outbox SELECT id FROM transfer_request");
                var failure = assertThrows(SQLException.class, c::commit);
                assertEquals("23514", failure.getSQLState());
                c.rollback();
            }
            assertEquals(0, count("transfer_request"));
            assertEquals(0, count("outbox"));
        }
    }

    @Test
    void historyIsImmutableAndAuditDetectsBalancedDrift() {
        ledger.submit("audit", A_TO_B);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
            () -> db.update("UPDATE posting SET delta_cents=1"));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
            () -> db.update("DELETE FROM transfer_request"));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
            () -> db.update("DELETE FROM outbox"));
        db.update("UPDATE account SET balance_cents=balance_cents+CASE WHEN id=1 THEN 1 ELSE -1 END WHERE id IN (1,2)");
        var result = audit.audit();
        assertEquals(result.openingCents(), result.balanceCents());
        assertEquals(2, result.balanceErrors());
        assertFalse(result.healthy());
    }

    @Test
    void lockedWorkIsSkippedAndFencingRejectsStaleAck() throws Exception {
        var first = ledger.submit("one", A_TO_B).receipt().id();
        var second = ledger.submit("two", A_TO_B).receipt().id();
        try (var c = dataSource.getConnection();
             var st = c.prepareStatement("SELECT event_id FROM outbox WHERE event_id=? FOR UPDATE")) {
            c.setAutoCommit(false);
            st.setObject(1, first);
            try (var locked = st.executeQuery()) {
                assertTrue(locked.next());
                var jobs = delivery.claim(2, 60000);
                assertEquals(1, jobs.size());
                assertEquals(second, jobs.getFirst().eventId());
            } finally {
                c.rollback();
            }
        }
        var old = delivery.claim(1, 60000).getFirst();
        assertEquals(first, old.eventId());
        assertFalse(delivery.acknowledge(old));
        expireLeases();
        var fresh = delivery.claim(2, 60000).stream().filter(x -> x.eventId().equals(first)).findFirst().orElseThrow();
        var applied = race(12, i -> () -> delivery.apply(first));
        assertEquals(1, applied.stream().filter(Boolean::booleanValue).count());
        assertFalse(delivery.acknowledge(old));
        assertTrue(delivery.acknowledge(fresh));
        assertFalse(delivery.acknowledge(fresh));
        assertTrue(audit.audit().healthy());
    }

    @Test
    void consumerRollsBackInboxAndProjectionTogether() {
        var id = ledger.submit("consumer", A_TO_B).receipt().id();
        db.update("DELETE FROM flow_projection WHERE account_id=2");
        try {
            assertThrows(IllegalStateException.class, () -> delivery.apply(id));
            assertEquals(0, count("inbox"));
            assertEquals(0L, db.queryForObject("SELECT events FROM flow_projection WHERE account_id=1", Long.class));
            assertFalse(audit.audit().healthy());
        } finally {
            db.update("INSERT INTO flow_projection(account_id) VALUES (2) ON CONFLICT DO NOTHING");
        }
        assertEquals(1, delivery.pump(1, 60000));
        assertTrue(audit.audit().converged());
    }

    @Test
    void relayDrainsMultipleBatchesWithinTheConfiguredBudget() {
        for (int i = 0; i < 60; i++) ledger.submit("work-" + i, new Ledger.Transfer(1, 2, 10));
        new Relay(delivery, 30000, 1).tick();
        assertEquals(36, audit.audit().unacknowledged());
        new Relay(delivery, 30000, 8).tick();
        assertEquals(60, audit.audit().consumed());
        assertTrue(audit.audit().converged());
        assertThrows(IllegalArgumentException.class, () -> new Relay(delivery, 1000, 0));
    }

    @Test
    void processDiesBetweenDebitAndCredit() throws Exception {
        crash("debit", 81);
        assertEquals(100000, balance(1));
        assertEquals(0, count("transfer_request"));
        assertFalse(ledger.submit("crash-key", A_TO_B).replayed());
        assertEquals(98700, balance(1));
        assertTrue(audit.audit().healthy());
    }

    @Test
    void processDiesAfterCommitBeforeReply() throws Exception {
        crash("commit", 82);
        assertTrue(ledger.submit("crash-key", A_TO_B).replayed());
        assertEquals(98700, balance(1));
        assertEquals(2, count("posting"));
        assertEquals(1, count("outbox"));
        assertTrue(audit.audit().healthy());
    }

    @Test
    void workerDiesAfterClaimBeforeApplying() throws Exception {
        ledger.submit("claim", A_TO_B);
        crash("claim", 83);
        assertEquals(0, count("inbox"));
        assertTrue(delivery.claim(1, 5000).isEmpty());
        expireLeases();
        assertEquals(1, delivery.pump(1, 10000));
        assertEquals(2L, db.queryForObject("SELECT attempts FROM outbox", Long.class));
        assertTrue(audit.audit().converged());
    }

    @Test
    void workerDiesAfterApplyingBeforeAck() throws Exception {
        ledger.submit("redelivery", A_TO_B);
        crash("apply", 84);
        var before = audit.audit();
        assertEquals(1, before.consumed());
        assertEquals(1, before.unacknowledged());
        assertEquals(0, before.unapplied());
        assertTrue(before.healthy());
        assertFalse(before.converged());
        expireLeases();
        assertEquals(1, delivery.pump(1, 10000));
        assertEquals(1, count("inbox"));
        assertEquals(2L, db.queryForObject("SELECT sum(events) FROM flow_projection", Long.class));
        assertTrue(audit.audit().converged());
    }
}
