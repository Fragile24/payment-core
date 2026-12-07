package com.paymentcore.payment.outbox;

import com.paymentcore.common.api.InvalidQueryParameterException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class OutboxOpsService {

	private static final int MAX_BATCH_REPLAY_LIMIT = 100;

	private static final Logger log = LoggerFactory.getLogger(OutboxOpsService.class);

	private final OutboxEventRepository outboxEvents;

	private final ApplicationEventPublisher eventPublisher;

	private final OutboxPublishMetrics metrics;

	public OutboxOpsService(OutboxEventRepository outboxEvents, ApplicationEventPublisher eventPublisher,
			OutboxPublishMetrics metrics) {
		this.outboxEvents = outboxEvents;
		this.eventPublisher = eventPublisher;
		this.metrics = metrics;
	}

	@Transactional(readOnly = true)
	public Page<EventResponse> list(OutboxStatus status, Pageable pageable) {
		Page<OutboxEvent> page = status != null ? outboxEvents.findByStatusOrderByCreatedAtDesc(status, pageable)
				: outboxEvents.findAllByOrderByCreatedAtDesc(pageable);
		return page.map(EventResponse::from);
	}

	@Transactional(readOnly = true)
	public EventResponse get(UUID outboxEventId) {
		return outboxEvents.findById(outboxEventId)
			.map(EventResponse::from)
			.orElseThrow(() -> new NotFoundException(outboxEventId));
	}

	@Transactional
	public EventResponse replay(UUID outboxEventId) {
		OutboxEvent event = outboxEvents.findByIdForUpdate(outboxEventId)
			.orElseThrow(() -> new NotFoundException(outboxEventId));
		event.replay();
		eventPublisher.publishEvent(new OutboxPublisher.Created(event.getId()));
		metrics.recordReplayed("single", 1);
		log.info("Outbox event replayed outboxId={} eventType={} aggregateId={}", event.getId(), event.getEventType(),
				event.getAggregateId());
		return EventResponse.from(event);
	}

	@Transactional
	public BatchReplayResponse replayFailed(int limit) {
		if (limit < 1 || limit > MAX_BATCH_REPLAY_LIMIT) {
			throw new InvalidQueryParameterException("limit",
					"Limit must be between 1 and " + MAX_BATCH_REPLAY_LIMIT + ".");
		}
		List<UUID> candidateIds = outboxEvents.findIdsByStatusOrderByCreatedAtAsc(OutboxStatus.FAILED,
				PageRequest.of(0, limit));
		List<UUID> replayedIds = new ArrayList<>();
		for (UUID id : candidateIds) {
			OutboxEvent event = outboxEvents.findByIdForUpdate(id).orElse(null);
			if (event == null || !OutboxEvent.canReplay(event.getStatus())) {
				continue;
			}
			event.replay();
			eventPublisher.publishEvent(new OutboxPublisher.Created(event.getId()));
			replayedIds.add(event.getId());
		}
		metrics.recordReplayed("batch", replayedIds.size());
		log.info("Batch replayed failed outbox events count={}", replayedIds.size());
		return new BatchReplayResponse(replayedIds.size(), List.copyOf(replayedIds));
	}

	public record EventResponse(UUID id, String aggregateType, UUID aggregateId, String eventType, String exchange,
			String routingKey, OutboxStatus status, int attempts, Instant nextAttemptAt, String lastError,
			Instant createdAt, Instant publishedAt, long version) {

		public static EventResponse from(OutboxEvent event) {
			return new EventResponse(event.getId(), event.getAggregateType(), event.getAggregateId(),
					event.getEventType(), event.getExchange(), event.getRoutingKey(), event.getStatus(),
					event.getAttempts(), event.getNextAttemptAt(), event.getLastError(), event.getCreatedAt(),
					event.getPublishedAt(), event.getVersion());
		}

	}

	public record BatchReplayResponse(int replayedCount, List<UUID> replayedIds) {
	}

	static class NotFoundException extends RuntimeException {

		NotFoundException(UUID outboxEventId) {
			super("Outbox event " + outboxEventId + " was not found.");
		}

	}

}
