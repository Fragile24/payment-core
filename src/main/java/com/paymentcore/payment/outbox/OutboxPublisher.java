package com.paymentcore.payment.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Locale;
import java.util.UUID;

@Service
public class OutboxPublisher {

	private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

	private static final String UNEXPECTED_FAILURE_REASON = "unexpected";

	private final OutboxEventRepository outboxEvents;

	private final ConfirmedMessagePublisher messagePublisher;

	private final OutboxProperties properties;

	private final OutboxPublishMetrics metrics;

	public OutboxPublisher(OutboxEventRepository outboxEvents, ConfirmedMessagePublisher messagePublisher,
			OutboxProperties properties, OutboxPublishMetrics metrics) {
		this.outboxEvents = outboxEvents;
		this.messagePublisher = messagePublisher;
		this.properties = properties;
		this.metrics = metrics;
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void publish(UUID outboxEventId) {
		OutboxEvent event = outboxEvents.findByIdForUpdate(outboxEventId).orElse(null);
		if (event == null || !event.isPublishableNow()) {
			return;
		}

		long startedAtNanos = System.nanoTime();
		try {
			messagePublisher.publish(event);
			event.markPublished();
			metrics.recordConfirmed(elapsedSince(startedAtNanos));
			log.info("Outbox event published outboxId={} eventType={} aggregateId={}", event.getId(),
					event.getEventType(), event.getAggregateId());
		}
		catch (RuntimeException ex) {
			event.recordFailure(extractErrorMessage(ex), properties.maxAttempts(), properties.retryDelay());
			metrics.recordFailed(extractFailureReason(ex), elapsedSince(startedAtNanos));
			log.warn("Outbox publish failed outboxId={} attempts={} status={}", event.getId(), event.getAttempts(),
					event.getStatus(), ex);
		}
	}

	private static Duration elapsedSince(long startedAtNanos) {
		return Duration.ofNanos(System.nanoTime() - startedAtNanos);
	}

	private static String extractErrorMessage(RuntimeException ex) {
		return ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
	}

	private static String extractFailureReason(RuntimeException ex) {
		if (ex instanceof ConfirmedMessagePublisher.PublishException publishEx) {
			return publishEx.getReason().name().toLowerCase(Locale.ROOT);
		}
		return UNEXPECTED_FAILURE_REASON;
	}

	public record Created(UUID outboxEventId) {
	}

}
