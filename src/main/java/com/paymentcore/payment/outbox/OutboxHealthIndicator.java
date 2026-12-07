package com.paymentcore.payment.outbox;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

@Component("outbox")
public class OutboxHealthIndicator implements HealthIndicator {

	private final OutboxEventRepository outboxEvents;

	private final OutboxProperties properties;

	public OutboxHealthIndicator(OutboxEventRepository outboxEvents, OutboxProperties properties) {
		this.outboxEvents = outboxEvents;
		this.properties = properties;
	}

	@Override
	public Health health() {
		OutboxEventRepository.BacklogCounts backlog = outboxEvents.countBacklog();
		long pending = backlog.getPending();
		long failed = backlog.getFailed();
		Health.Builder status = exceedsFailedThreshold(failed) ? Health.down() : Health.up();
		return status.withDetail("pending", pending)
			.withDetail("failed", failed)
			.withDetail("failedAlertThreshold", properties.failedHealthThreshold())
			.build();
	}

	private boolean exceedsFailedThreshold(long failedCount) {
		return failedCount > properties.failedHealthThreshold();
	}

}
