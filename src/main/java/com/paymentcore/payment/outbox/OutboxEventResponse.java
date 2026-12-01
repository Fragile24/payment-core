package com.paymentcore.payment.outbox;

import java.time.Instant;
import java.util.UUID;

public record OutboxEventResponse(UUID id, String aggregateType, UUID aggregateId, String eventType, String exchange,
		String routingKey, OutboxStatus status, int attempts, Instant nextAttemptAt, String lastError,
		Instant createdAt, Instant publishedAt, long version) {

	public static OutboxEventResponse from(OutboxEvent event) {
		return new OutboxEventResponse(event.getId(), event.getAggregateType(), event.getAggregateId(),
				event.getEventType(), event.getExchange(), event.getRoutingKey(), event.getStatus(),
				event.getAttempts(), event.getNextAttemptAt(), event.getLastError(), event.getCreatedAt(),
				event.getPublishedAt(), event.getVersion());
	}

}
