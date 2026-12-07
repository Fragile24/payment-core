package com.paymentcore.payment.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.Locale;
import java.util.UUID;

/**
 * Publishes one row-locked outbox event and advances its delivery state machine.
 */
@Service
public class OutboxPublisher {

	private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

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

		long startedAt = System.nanoTime();
		try {
			messagePublisher.publish(event);
			event.markPublished();
			metrics.recordConfirmed(Duration.ofNanos(System.nanoTime() - startedAt));
			log.info("Outbox event published outboxId={} eventType={} aggregateId={}", event.getId(),
					event.getEventType(), event.getAggregateId());
		}
		catch (RuntimeException ex) {
			event.recordFailure(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(),
					properties.maxAttempts(), properties.retryDelay());
			String reason = ex instanceof ConfirmedMessagePublisher.PublishException publishEx
					? publishEx.getReason().name().toLowerCase(Locale.ROOT) : "unexpected";
			metrics.recordFailed(reason, Duration.ofNanos(System.nanoTime() - startedAt));
			log.warn("Outbox publish failed outboxId={} attempts={} status={}", event.getId(), event.getAttempts(),
					event.getStatus(), ex);
		}
	}

	public record Created(UUID outboxEventId) {
	}

	@Component
	static class ImmediateDispatcher {

		private final OutboxPublisher outboxPublisher;

		ImmediateDispatcher(OutboxPublisher outboxPublisher) {
			this.outboxPublisher = outboxPublisher;
		}

		@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
		public void onOutboxEventCreated(Created event) {
			try {
				outboxPublisher.publish(event.outboxEventId());
			}
			catch (RuntimeException ex) {
				log.warn("Immediate outbox dispatch failed outboxId={}; scheduler will retry", event.outboxEventId(),
						ex);
			}
		}

	}

}
