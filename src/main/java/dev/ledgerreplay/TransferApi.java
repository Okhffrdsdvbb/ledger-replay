package dev.ledgerreplay;

import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class TransferApi {
    private final Ledger ledger;
    private final Reconciliation reconciliation;

    TransferApi(Ledger ledger, Reconciliation reconciliation) {
        this.ledger = ledger;
        this.reconciliation = reconciliation;
    }

    @PostMapping(path="/v1/transfers", consumes=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Ledger.Receipt> post(@RequestHeader("Idempotency-Key") String key,
                                         @RequestBody Ledger.Transfer transfer) {
        var result = ledger.submit(key, transfer);
        var status = "POSTED".equals(result.receipt().status()) ? HttpStatus.CREATED : HttpStatus.UNPROCESSABLE_ENTITY;
        return ResponseEntity.status(status)
            .header("Idempotency-Replayed", Boolean.toString(result.replayed()))
            .body(result.receipt());
    }

    @GetMapping("/v1/transfers/{key}")
    ResponseEntity<Ledger.Receipt> lookup(@PathVariable String key) {
        return ResponseEntity.of(ledger.lookup(key));
    }

    @GetMapping("/v1/accounts")
    List<Reconciliation.Account> accounts() {
        return reconciliation.accounts();
    }

    @GetMapping("/v1/audit")
    Reconciliation.Audit audit() {
        return reconciliation.audit();
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "INVALID_REQUEST"));
    }

    @ExceptionHandler(Ledger.KeyConflict.class)
    ResponseEntity<Map<String, String>> conflict() {
        return ResponseEntity.status(409).body(Map.of("error", "KEY_REUSED_WITH_DIFFERENT_REQUEST"));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<Map<String, String>> unavailable() {
        // A disconnect during commit leaves the outcome unknown. Never advise
        // generating a new key. A retry with the same key can recover the receipt.
        return ResponseEntity.status(503).header("Retry-After", "1")
            .body(Map.of("error", "OUTCOME_UNKNOWN_RETRY_SAME_KEY"));
    }
}
