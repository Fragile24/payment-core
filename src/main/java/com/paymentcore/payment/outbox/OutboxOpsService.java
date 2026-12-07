package com.paymentcore.payment.outbox;

import com.paymentcore.common.api.QueryParameters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class OutboxOpsService {

	private static final int MAX_BATCH_REPLAY_LIMIT = 100;

	private static final String REPLAY_MODE_SINGLE = "single";

	private static final String REPLAY_MODE_BATCH = "batch";

	private static final String REPLAY_FAILED_BATCH_SQL = """
			UPDATE outbox_events
			SET status = 'PENDING',
			    attempts = 0,
			    last_error = NULL,
			    next_attempt_at = LEAST(now(), ?),
			    version = version + 1
			WHERE id IN (
			    SELECT id
			    FROM outbox_events
			    WHERE status = 'FAILED'
			    ORDER BY created_at ASC
			    LIMIT ?
			    FOR UPDATE SKIP LOCKED
			)
			RETURNING id
			""";

	private static final Logger log = LoggerFactory.getLogger(OutboxOpsService.class);

	private final OutboxEventRepository outboxEvents;

	private final JdbcTemplate jdbc;

	private final ApplicationEventPublisher eventPublisher;

	private final OutboxPublishMetrics metrics;

	public OutboxOpsService(OutboxEventRepository outboxEvents, JdbcTemplate jdbc,
			ApplicationEventPublisher eventPublisher, OutboxPublishMetrics metrics) {
		this.outboxEvents = outboxEvents;
		this.jdbc = jdbc;
		this.eventPublisher = eventPublisher;
		this.metrics = metrics;
	}

	@Transactional(readOnly = true)
	public Page<EventResponse> list(OutboxStatus status, Pageable pageable) {
		Page<OutboxEventRepository.EventSummary> page = status != null
				? outboxEvents.findProjectedByStatusOrderByCreatedAtDesc(status, pageable)
				: outboxEvents.findAllProjectedByOrderByCreatedAtDesc(pageable);
		return page.map(EventResponse::from);
	}

	@Transactional(readOnly = true)
	public EventResponse get(UUID outboxEventId) {
		return outboxEvents.findProjectedById(outboxEventId)
			.map(EventResponse::from)
			.orElseThrow(() -> new NotFoundException(outboxEventId));
	}

	@Transactional
	public EventResponse replay(UUID outboxEventId) {
		OutboxEvent event = outboxEvents.findByIdForUpdate(outboxEventId)
			.orElseThrow(() -> new NotFoundException(outboxEventId));
		event.replay();
		eventPublisher.publishEvent(new OutboxPublisher.Created(event.getId()));
		metrics.recordReplayed(REPLAY_MODE_SINGLE, 1);
		log.info("Outbox event replayed outboxId={} eventType={} aggregateId={}", event.getId(), event.getEventType(),
				event.getAggregateId());
		return EventResponse.from(event);
	}

	@Transactional
	public BatchReplayResponse replayFailed(int limit) {
		QueryParameters.requireLimit(limit, MAX_BATCH_REPLAY_LIMIT);
		Timestamp skewSafeCutoff = Timestamp.from(Instant.now());
		List<UUID> replayedIds = jdbc.queryForList(REPLAY_FAILED_BATCH_SQL, UUID.class, skewSafeCutoff, limit);
		replayedIds.forEach((id) -> eventPublisher.publishEvent(new OutboxPublisher.Created(id)));
		metrics.recordReplayed(REPLAY_MODE_BATCH, replayedIds.size());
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

		public static EventResponse from(OutboxEventRepository.EventSummary event) {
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
