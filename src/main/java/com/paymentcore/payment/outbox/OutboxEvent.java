package com.paymentcore.payment.outbox;

import com.paymentcore.payment.domain.Payment;
import com.paymentcore.payment.domain.PaymentStatus;
import com.paymentcore.payment.event.MessagingProperties;
import com.paymentcore.payment.event.PaymentCreatedEvent;
import com.paymentcore.payment.event.PaymentEventType;
import com.paymentcore.payment.event.PaymentStatusChangedEvent;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Entity
@Table(name = "outbox_events")
public class OutboxEvent {

	private static final String PAYMENT_AGGREGATE = "PAYMENT";

	private static final Set<Transition> ALLOWED_TRANSITIONS = Set.of(
			new Transition(OutboxStatus.PENDING, OutboxStatus.PUBLISHED),
			new Transition(OutboxStatus.PENDING, OutboxStatus.PENDING),
			new Transition(OutboxStatus.PENDING, OutboxStatus.FAILED),
			new Transition(OutboxStatus.FAILED, OutboxStatus.PENDING));

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "aggregate_type", nullable = false, length = 64)
	private String aggregateType;

	@Column(name = "aggregate_id", nullable = false)
	private UUID aggregateId;

	@Column(name = "event_type", nullable = false, length = 64)
	private String eventType;

	@Column(name = "exchange", nullable = false, length = 255)
	private String exchange;

	@Column(name = "routing_key", nullable = false, length = 255)
	private String routingKey;

	@Column(name = "payload", nullable = false, columnDefinition = "text")
	private String payload;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 32)
	private OutboxStatus status;

	@Column(name = "attempts", nullable = false)
	private int attempts;

	@Column(name = "next_attempt_at")
	private Instant nextAttemptAt;

	@Column(name = "last_error", columnDefinition = "text")
	private String lastError;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "published_at")
	private Instant publishedAt;

	@Version
	@Column(name = "version", nullable = false)
	private long version;

	protected OutboxEvent() {
	}

	public static OutboxEvent pending(String aggregateType, UUID aggregateId, String eventType, String exchange,
			String routingKey, String payload) {
		OutboxEvent event = new OutboxEvent();
		event.aggregateType = aggregateType;
		event.aggregateId = aggregateId;
		event.eventType = eventType;
		event.exchange = exchange;
		event.routingKey = routingKey;
		event.payload = payload;
		event.status = OutboxStatus.PENDING;
		event.attempts = 0;
		event.createdAt = Instant.now();
		event.nextAttemptAt = event.createdAt;
		return event;
	}

	public static OutboxEvent paymentCreated(Payment payment, MessagingProperties messaging, JsonMapper jsonMapper) {
		PaymentCreatedEvent event = new PaymentCreatedEvent(UUID.randomUUID(), payment.getId(), payment.getAmount(),
				payment.getCurrency(), payment.getMerchantReference(), payment.getStatus().name(), payment.getVersion(),
				Instant.now());
		return serialize(payment.getId(), PaymentEventType.CREATED, messaging.exchange(), messaging.createdRoutingKey(),
				event, jsonMapper);
	}

	public static OutboxEvent paymentStatusChanged(Payment payment, PaymentStatus previousStatus,
			MessagingProperties messaging, JsonMapper jsonMapper) {
		PaymentStatusChangedEvent event = new PaymentStatusChangedEvent(UUID.randomUUID(), payment.getId(),
				previousStatus.name(), payment.getStatus().name(), payment.getAmount(), payment.getCurrency(),
				payment.getVersion(), Instant.now());
		return serialize(payment.getId(), PaymentEventType.STATUS_CHANGED, messaging.exchange(),
				messaging.statusChangedRoutingKey(), event, jsonMapper);
	}

	private static OutboxEvent serialize(UUID paymentId, PaymentEventType eventType, String exchange, String routingKey,
			Object payload, JsonMapper jsonMapper) {
		try {
			return pending(PAYMENT_AGGREGATE, paymentId, eventType.wireName(), exchange, routingKey,
					jsonMapper.writeValueAsString(payload));
		}
		catch (JacksonException ex) {
			throw new IllegalStateException("Could not serialize outbox event " + eventType.wireName(), ex);
		}
	}

	public static boolean canTransition(OutboxStatus from, OutboxStatus to) {
		return ALLOWED_TRANSITIONS.contains(new Transition(from, to));
	}

	public static boolean canReplay(OutboxStatus from) {
		return from == OutboxStatus.FAILED;
	}

	public static OutboxStatus afterFailure(int attempts, int maxAttempts) {
		return attempts >= maxAttempts ? OutboxStatus.FAILED : OutboxStatus.PENDING;
	}

	public boolean isPublishableNow() {
		return status == OutboxStatus.PENDING && (nextAttemptAt == null || !nextAttemptAt.isAfter(Instant.now()));
	}

	public void markPublished() {
		requireTransition(OutboxStatus.PUBLISHED);
		this.status = OutboxStatus.PUBLISHED;
		this.publishedAt = Instant.now();
		this.nextAttemptAt = null;
		this.lastError = null;
	}

	public void recordFailure(String error, int maxAttempts, Duration retryDelay) {
		requireTransition(OutboxStatus.PENDING);
		this.attempts++;
		this.lastError = error;
		OutboxStatus nextStatus = afterFailure(this.attempts, maxAttempts);
		requireTransition(nextStatus);
		this.status = nextStatus;
		this.nextAttemptAt = nextStatus == OutboxStatus.PENDING ? Instant.now().plus(retryDelay) : null;
	}

	public void retryNow() {
		requireTransition(OutboxStatus.PENDING);
		this.status = OutboxStatus.PENDING;
		this.nextAttemptAt = Instant.now();
	}

	public void replay() {
		if (!canReplay(this.status)) {
			throw new StateException(this.status, OutboxStatus.PENDING);
		}
		this.status = OutboxStatus.PENDING;
		this.attempts = 0;
		this.lastError = null;
		this.nextAttemptAt = Instant.now();
	}

	private void requireTransition(OutboxStatus targetStatus) {
		if (!canTransition(this.status, targetStatus)) {
			throw new StateException(this.status, targetStatus);
		}
	}

	public UUID getId() {
		return id;
	}

	public String getAggregateType() {
		return aggregateType;
	}

	public UUID getAggregateId() {
		return aggregateId;
	}

	public String getEventType() {
		return eventType;
	}

	public String getExchange() {
		return exchange;
	}

	public String getRoutingKey() {
		return routingKey;
	}

	public String getPayload() {
		return payload;
	}

	public OutboxStatus getStatus() {
		return status;
	}

	public int getAttempts() {
		return attempts;
	}

	public Instant getNextAttemptAt() {
		return nextAttemptAt;
	}

	public String getLastError() {
		return lastError;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

	public Instant getPublishedAt() {
		return publishedAt;
	}

	public long getVersion() {
		return version;
	}

	private record Transition(OutboxStatus from, OutboxStatus to) {
	}

	public static class StateException extends RuntimeException {

		private final OutboxStatus currentStatus;

		private final OutboxStatus targetStatus;

		public StateException(OutboxStatus currentStatus, OutboxStatus targetStatus) {
			super("Outbox event cannot transition from " + currentStatus + " to " + targetStatus + ".");
			this.currentStatus = currentStatus;
			this.targetStatus = targetStatus;
		}

		public OutboxStatus getCurrentStatus() {
			return currentStatus;
		}

		public OutboxStatus getTargetStatus() {
			return targetStatus;
		}

	}

}
