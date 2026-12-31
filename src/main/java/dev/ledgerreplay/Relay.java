package dev.ledgerreplay;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "lab.relay.enabled", havingValue = "true")
final class Relay {
    private static final Logger LOG = LoggerFactory.getLogger(Relay.class);
    private final Delivery delivery;
    private final long leaseMillis;
    private final int maxBatches;

    Relay(Delivery delivery, @Value("${lab.relay.lease-ms}") long leaseMillis,
          @Value("${lab.relay.max-batches}") int maxBatches) {
        this.delivery = delivery;
        if (leaseMillis <= 0 || leaseMillis > 3_600_000) throw new IllegalArgumentException("Bad lease");
        this.leaseMillis = leaseMillis;
        if (maxBatches < 1 || maxBatches > 32) throw new IllegalArgumentException("Bad batch limit");
        this.maxBatches = maxBatches;
    }

    @Scheduled(fixedDelayString = "${lab.relay.delay-ms}")
    void tick() {
        try {
            // Avoid sleeping between full batches, but bound one tick so shutdown
            // and other scheduled work are not starved by an endless backlog.
            for (int i = 0; i < maxBatches; i++) {
                if (delivery.pump(24, leaseMillis) < 24) break;
            }
        } catch (RuntimeException ex) {
            // No terminal failure state in this lab. Unacknowledged work becomes
            // visible again after the lease, even if the process itself stops.
            LOG.warn("Delivery interrupted ({}). Unacknowledged leases will expire", ex.getClass().getSimpleName());
        }
    }
}
