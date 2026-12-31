package dev.ledgerreplay;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootApplication
@EnableScheduling
public class LedgerApplication {
    public static void main(String[] args) {
        SpringApplication.run(LedgerApplication.class, args);
    }

    @Bean
    TransactionTemplate transactions(PlatformTransactionManager manager) {
        return isolatedTransactions(manager);
    }

    static TransactionTemplate isolatedTransactions(PlatformTransactionManager manager) {
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(10);
        return tx;
    }

    @Bean
    Ledger ledger(JdbcTemplate db, TransactionTemplate tx) {
        return new Ledger(db, tx, () -> {});
    }

    @Bean
    Delivery delivery(JdbcTemplate db, TransactionTemplate tx) {
        return new Delivery(db, tx);
    }
}
