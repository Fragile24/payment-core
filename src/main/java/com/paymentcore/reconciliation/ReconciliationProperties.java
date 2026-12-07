package com.paymentcore.reconciliation;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Reconciliation settings. {@code app.reconciliation.enabled},
 * {@code app.reconciliation.interval-ms} and
 * {@code app.reconciliation.initial-delay-ms} are read by
 * {@link ReconciliationService.Scheduler} directly, so they are not bound here.
 */
@Validated
@ConfigurationProperties(prefix = "app.reconciliation")
public record ReconciliationProperties(@Min(1) int batchSize, @NotNull Duration outboxStuckAfter,
		@NotNull Duration lockTtl, Duration driftGracePeriod) {

	public ReconciliationProperties {
		if (outboxStuckAfter != null && outboxStuckAfter.toMillis() < 1) {
			throw new IllegalArgumentException("app.reconciliation.outbox-stuck-after must be at least 1ms");
		}
		if (lockTtl != null && lockTtl.toMillis() < 1) {
			throw new IllegalArgumentException("app.reconciliation.lock-ttl must be at least 1ms");
		}
		if (driftGracePeriod == null) {
			driftGracePeriod = Duration.ZERO;
		}
		else if (driftGracePeriod.isNegative()) {
			throw new IllegalArgumentException("app.reconciliation.drift-grace-period must not be negative");
		}
	}

	public ReconciliationProperties(int batchSize, Duration outboxStuckAfter, Duration lockTtl) {
		this(batchSize, outboxStuckAfter, lockTtl, Duration.ZERO);
	}

}
