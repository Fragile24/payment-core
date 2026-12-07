package com.paymentcore.retention;

import com.paymentcore.common.scheduling.DatabaseJobLock;
import com.paymentcore.common.scheduling.JobLease;
import com.paymentcore.retention.RetentionRunResult.Target;
import com.paymentcore.retention.RetentionRunResult.TargetResult;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
public class RetentionService {

	static final String JOB_NAME = "data-retention";

	private static final String METRIC_RUNS = "retention.runs";

	private static final String METRIC_DURATION = "retention.duration";

	private static final String METRIC_DELETED = "retention.deleted";

	private static final String METRIC_ELIGIBLE = "retention.eligible";

	private static final String METRIC_LEASE_EXPIRED = "retention.lease.expired";

	private static final String COUNT_ALL_ELIGIBLE_SQL = """
			SELECT
			    (SELECT count(*) FROM idempotency_keys WHERE created_at < ?) AS idempotency_keys,
			    (SELECT count(*) FROM processed_events WHERE processed_at < ?) AS processed_events,
			    (SELECT count(*) FROM outbox_events WHERE status = 'PUBLISHED' AND published_at < ?) AS published_outbox
			""";

	private static final String COUNT_EXPIRED_IDEMPOTENCY_KEYS_SQL = "SELECT count(*) FROM idempotency_keys WHERE created_at < ?";

	private static final String COUNT_EXPIRED_PROCESSED_EVENTS_SQL = "SELECT count(*) FROM processed_events WHERE processed_at < ?";

	private static final String COUNT_EXPIRED_PUBLISHED_OUTBOX_SQL = "SELECT count(*) FROM outbox_events WHERE status = 'PUBLISHED' AND published_at < ?";

	private static final String DELETE_IDEMPOTENCY_KEYS_BATCH_SQL = """
			WITH batch AS (
			    SELECT ctid FROM idempotency_keys
			    WHERE created_at < ?
			    ORDER BY created_at ASC
			    LIMIT ?
			    FOR UPDATE SKIP LOCKED
			)
			DELETE FROM idempotency_keys target
			USING batch
			WHERE target.ctid = batch.ctid
			RETURNING target.idempotency_key
			""";

	private static final String DELETE_PROCESSED_EVENTS_BATCH_SQL = """
			WITH batch AS (
			    SELECT ctid FROM processed_events
			    WHERE processed_at < ?
			    ORDER BY processed_at ASC
			    LIMIT ?
			    FOR UPDATE SKIP LOCKED
			)
			DELETE FROM processed_events target
			USING batch
			WHERE target.ctid = batch.ctid
			""";

	private static final String DELETE_PUBLISHED_OUTBOX_BATCH_SQL = """
			WITH batch AS (
			    SELECT ctid FROM outbox_events
			    WHERE status = 'PUBLISHED' AND published_at < ?
			    ORDER BY published_at ASC
			    LIMIT ?
			    FOR UPDATE SKIP LOCKED
			)
			DELETE FROM outbox_events target
			USING batch
			WHERE target.ctid = batch.ctid
			""";

	private static final Logger log = LoggerFactory.getLogger(RetentionService.class);

	private final JdbcTemplate jdbc;

	private final TransactionTemplate transactions;

	private final DatabaseJobLock jobLock;

	private final RetentionProperties properties;

	private final MeterRegistry meterRegistry;

	private final StringRedisTemplate redis;

	private final String idempotencyCacheKeyPrefix;

	public RetentionService(JdbcTemplate jdbc, TransactionTemplate transactions, DatabaseJobLock jobLock,
			RetentionProperties properties, MeterRegistry meterRegistry,
			ObjectProvider<StringRedisTemplate> redisProvider,
			@Value("${app.idempotency.cache.key-prefix:payment-core:idempotency:}") String idempotencyCacheKeyPrefix) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.jobLock = jobLock;
		this.properties = properties;
		this.meterRegistry = meterRegistry;
		this.redis = redisProvider != null ? redisProvider.getIfAvailable() : null;
		this.idempotencyCacheKeyPrefix = idempotencyCacheKeyPrefix;
	}

	public RetentionRunResult runCleanup() {
		return runCleanup(properties.dryRun());
	}

	public RetentionRunResult triggerManual(boolean dryRun) {
		RetentionRunResult result = runCleanup(dryRun);
		if (result.outcome() == RetentionOutcome.SKIPPED) {
			throw new LeaseHeldException();
		}
		return result;
	}

	public RetentionRunResult runCleanup(boolean dryRun) {
		Instant startedAt = Instant.now();
		Optional<JobLease> lease = JobLease.tryAcquire(jobLock, JOB_NAME, properties.lockTtl());
		if (lease.isEmpty()) {
			meterRegistry.counter(METRIC_RUNS, "result", RetentionOutcome.SKIPPED.metricTag()).increment();
			log.info("Retention cleanup skipped: another instance holds job={}", JOB_NAME);
			return new RetentionRunResult(RetentionOutcome.SKIPPED, dryRun, startedAt, Instant.now(), List.of());
		}

		try {
			return executeCleanup(dryRun, startedAt);
		}
		finally {
			releaseLease(lease.get());
		}
	}

	private RetentionRunResult executeCleanup(boolean dryRun, Instant startedAt) {
		long startedAtNanos = System.nanoTime();
		try {
			List<TargetResult> targets = List.copyOf(dryRun ? evaluateDryRun(startedAt) : purgeAllTargets(startedAt));
			RetentionOutcome outcome = dryRun ? RetentionOutcome.DRY_RUN : RetentionOutcome.COMPLETED;
			Duration duration = Duration.ofNanos(System.nanoTime() - startedAtNanos);
			recordCompletedMetrics(outcome, targets, duration);
			log.info("Retention cleanup finished outcome={} dryRun={} duration={} targets={}", outcome, dryRun,
					duration, targets);
			return new RetentionRunResult(outcome, dryRun, startedAt, Instant.now(), targets);
		}
		catch (RuntimeException ex) {
			Duration duration = Duration.ofNanos(System.nanoTime() - startedAtNanos);
			meterRegistry.counter(METRIC_RUNS, "result", RetentionOutcome.FAILED.metricTag()).increment();
			meterRegistry.timer(METRIC_DURATION, "result", RetentionOutcome.FAILED.metricTag()).record(duration);
			log.error("Retention cleanup failed dryRun={}", dryRun, ex);
			throw ex;
		}
	}

	private List<TargetResult> evaluateDryRun(Instant startedAt) {
		Instant idempotencyCutoff = startedAt.minus(properties.ttlFor(Target.IDEMPOTENCY_KEYS));
		Instant processedEventCutoff = startedAt.minus(properties.ttlFor(Target.PROCESSED_EVENTS));
		Instant publishedOutboxCutoff = startedAt.minus(properties.ttlFor(Target.PUBLISHED_OUTBOX));
		return jdbc.queryForObject(COUNT_ALL_ELIGIBLE_SQL,
				(rs, rowNum) -> List.of(
						new TargetResult(Target.IDEMPOTENCY_KEYS, idempotencyCutoff, rs.getLong("idempotency_keys"), 0L,
								0),
						new TargetResult(Target.PROCESSED_EVENTS, processedEventCutoff, rs.getLong("processed_events"),
								0L, 0),
						new TargetResult(Target.PUBLISHED_OUTBOX, publishedOutboxCutoff, rs.getLong("published_outbox"),
								0L, 0)),
				Timestamp.from(idempotencyCutoff), Timestamp.from(processedEventCutoff),
				Timestamp.from(publishedOutboxCutoff));
	}

	private List<TargetResult> purgeAllTargets(Instant startedAt) {
		List<TargetResult> targets = new ArrayList<>();
		for (Target target : Target.values()) {
			Instant cutoff = startedAt.minus(properties.ttlFor(target));
			targets.add(purgeTarget(target, cutoff));
		}
		return targets;
	}

	private TargetResult purgeTarget(Target target, Instant cutoff) {
		long totalDeleted = 0L;
		int batchesExecuted = 0;
		int lastDeleted = 0;
		for (int batch = 0; batch < properties.maxBatchesPerRun(); batch++) {
			lastDeleted = deleteExpiredBatch(target, cutoff, properties.batchSize());
			batchesExecuted++;
			totalDeleted += lastDeleted;
			if (lastDeleted < properties.batchSize()) {
				break;
			}
		}
		boolean reachedRunCapWithMoreRowsPossible = batchesExecuted == properties.maxBatchesPerRun()
				&& lastDeleted == properties.batchSize();
		long eligibleCount = reachedRunCapWithMoreRowsPossible
				? totalDeleted + countRemainingEligible(target, cutoff) : totalDeleted;
		return new TargetResult(target, cutoff, eligibleCount, totalDeleted, batchesExecuted);
	}

	private long countRemainingEligible(Target target, Instant cutoff) {
		String sql = switch (target) {
			case IDEMPOTENCY_KEYS -> COUNT_EXPIRED_IDEMPOTENCY_KEYS_SQL;
			case PROCESSED_EVENTS -> COUNT_EXPIRED_PROCESSED_EVENTS_SQL;
			case PUBLISHED_OUTBOX -> COUNT_EXPIRED_PUBLISHED_OUTBOX_SQL;
		};
		return Objects.requireNonNullElse(jdbc.queryForObject(sql, Long.class, Timestamp.from(cutoff)), 0L);
	}

	private int deleteExpiredBatch(Target target, Instant cutoff, int batchSize) {
		Timestamp cutoffTimestamp = Timestamp.from(cutoff);
		return switch (target) {
			case IDEMPOTENCY_KEYS -> deleteExpiredIdempotencyKeysBatch(cutoffTimestamp, batchSize);
			case PROCESSED_EVENTS -> deleteBatchInTransaction(DELETE_PROCESSED_EVENTS_BATCH_SQL, cutoffTimestamp,
					batchSize);
			case PUBLISHED_OUTBOX -> deleteBatchInTransaction(DELETE_PUBLISHED_OUTBOX_BATCH_SQL, cutoffTimestamp,
					batchSize);
		};
	}

	private int deleteExpiredIdempotencyKeysBatch(Timestamp cutoffTimestamp, int batchSize) {
		List<String> deletedKeys = transactions.execute((status) -> jdbc
			.queryForList(DELETE_IDEMPOTENCY_KEYS_BATCH_SQL, String.class, cutoffTimestamp, batchSize));
		if (deletedKeys == null || deletedKeys.isEmpty()) {
			return 0;
		}
		evictIdempotencyCache(deletedKeys);
		return deletedKeys.size();
	}

	private int deleteBatchInTransaction(String deleteSql, Timestamp cutoffTimestamp, int batchSize) {
		Integer deleted = transactions.execute((status) -> jdbc.update(deleteSql, cutoffTimestamp, batchSize));
		return deleted != null ? deleted : 0;
	}

	private void evictIdempotencyCache(List<String> deletedKeys) {
		if (redis == null || deletedKeys.isEmpty()) {
			return;
		}
		List<String> redisKeys = deletedKeys.stream().map((key) -> idempotencyCacheKeyPrefix + key).toList();
		try {
			redis.delete(redisKeys);
		}
		catch (RuntimeException ex) {
			log.warn("Failed to evict {} expired idempotency keys from Redis cache: {}", redisKeys.size(),
					ex.getMessage());
		}
	}

	private void recordCompletedMetrics(RetentionOutcome outcome, List<TargetResult> targets, Duration duration) {
		meterRegistry.counter(METRIC_RUNS, "result", outcome.metricTag()).increment();
		meterRegistry.timer(METRIC_DURATION, "result", outcome.metricTag()).record(duration);
		for (TargetResult target : targets) {
			if (target.deletedCount() > 0) {
				meterRegistry.counter(METRIC_DELETED, "target", target.target().metricTag())
					.increment(target.deletedCount());
			}
			if (target.eligibleCount() > 0) {
				meterRegistry.counter(METRIC_ELIGIBLE, "target", target.target().metricTag())
					.increment(target.eligibleCount());
			}
		}
	}

	private void releaseLease(JobLease lease) {
		lease.release(() -> {
			meterRegistry.counter(METRIC_LEASE_EXPIRED).increment();
			log.warn("Retention lease expired before completion job={} owner={}", JOB_NAME, lease.owner());
		}, (ex) -> log.warn("Could not release retention lease owner={}", lease.owner(), ex));
	}

	static class LeaseHeldException extends RuntimeException {

		LeaseHeldException() {
			super("Another instance currently holds the data retention lease. Try again shortly.");
		}

	}

}
