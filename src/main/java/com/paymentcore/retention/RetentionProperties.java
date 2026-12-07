package com.paymentcore.retention;

import com.paymentcore.common.validation.Durations;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "app.retention")
public record RetentionProperties(boolean enabled, @Min(1000) long intervalMs, @Min(0) long initialDelayMs,
		@Min(1) @Max(10000) int batchSize, @Min(1) @Max(100) int maxBatchesPerRun,
		@NotNull Duration idempotencyKeyTtl, @NotNull Duration processedEventTtl, @NotNull Duration publishedOutboxTtl,
		@NotNull Duration lockTtl, boolean dryRun) {

	public RetentionProperties {
		Durations.requireAtLeastOneMillis(idempotencyKeyTtl, "app.retention.idempotency-key-ttl");
		Durations.requireAtLeastOneMillis(processedEventTtl, "app.retention.processed-event-ttl");
		Durations.requireAtLeastOneMillis(publishedOutboxTtl, "app.retention.published-outbox-ttl");
		Durations.requireAtLeastOneMillis(lockTtl, "app.retention.lock-ttl");
	}

	public Duration ttlFor(RetentionRunResult.Target target) {
		return switch (target) {
			case IDEMPOTENCY_KEYS -> idempotencyKeyTtl;
			case PROCESSED_EVENTS -> processedEventTtl;
			case PUBLISHED_OUTBOX -> publishedOutboxTtl;
		};
	}

}
