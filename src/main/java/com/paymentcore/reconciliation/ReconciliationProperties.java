package com.paymentcore.reconciliation;

import com.paymentcore.common.validation.Durations;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "app.reconciliation")
public record ReconciliationProperties(@Min(1) int batchSize, @NotNull Duration outboxStuckAfter,
		@NotNull Duration lockTtl, Duration driftGracePeriod) {

	public ReconciliationProperties {
		Durations.requireAtLeastOneMillis(outboxStuckAfter, "app.reconciliation.outbox-stuck-after");
		Durations.requireAtLeastOneMillis(lockTtl, "app.reconciliation.lock-ttl");
		if (driftGracePeriod == null) {
			driftGracePeriod = Duration.ZERO;
		}
		else {
			Durations.requireNonNegative(driftGracePeriod, "app.reconciliation.drift-grace-period");
		}
	}

	public ReconciliationProperties(int batchSize, Duration outboxStuckAfter, Duration lockTtl) {
		this(batchSize, outboxStuckAfter, lockTtl, Duration.ZERO);
	}

}
