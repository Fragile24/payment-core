package com.paymentcore.payment.outbox;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select e from OutboxEvent e where e.id = :outboxEventId")
	Optional<OutboxEvent> findByIdForUpdate(@Param("outboxEventId") UUID outboxEventId);

	@Query(value = """
			SELECT id FROM outbox_events
			WHERE status = 'PENDING' AND COALESCE(next_attempt_at, created_at) <= now()
			ORDER BY COALESCE(next_attempt_at, created_at) ASC, created_at ASC
			LIMIT :limit
			FOR UPDATE SKIP LOCKED
			""", nativeQuery = true)
	List<UUID> findDueIds(@Param("limit") int limit);

	@Query(value = """
			SELECT
				(SELECT count(*) FROM outbox_events WHERE status = 'PENDING') AS pending,
				(SELECT count(*) FROM outbox_events WHERE status = 'FAILED') AS failed
			""", nativeQuery = true)
	BacklogCounts countBacklog();

	Optional<EventSummary> findProjectedById(UUID id);

	Page<EventSummary> findProjectedByStatusOrderByCreatedAtDesc(OutboxStatus status, Pageable pageable);

	Page<EventSummary> findAllProjectedByOrderByCreatedAtDesc(Pageable pageable);

	interface BacklogCounts {

		long getPending();

		long getFailed();

	}

	interface EventSummary {

		UUID getId();

		String getAggregateType();

		UUID getAggregateId();

		String getEventType();

		String getExchange();

		String getRoutingKey();

		OutboxStatus getStatus();

		int getAttempts();

		Instant getNextAttemptAt();

		String getLastError();

		Instant getCreatedAt();

		Instant getPublishedAt();

		long getVersion();

	}

}
