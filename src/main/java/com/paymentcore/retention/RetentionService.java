package com.paymentcore.retention;

import com.paymentcore.common.scheduling.DatabaseJobLock;
import com.paymentcore.retention.RetentionRunResult.Target;
import com.paymentcore.retention.RetentionRunResult.TargetResult;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Lease-guarded batched retention cleanup for expired operational records.
 */
@Service
public class RetentionService {

	static final String JOB_NAME = "data-retention";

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
		String owner = UUID.randomUUID().toString();
		if (!jobLock.tryAcquire(JOB_NAME, owner, properties.lockTtl())) {
			meterRegistry.counter("retention.runs", "result", RetentionOutcome.SKIPPED.metricTag()).increment();
			log.info("Retention cleanup skipped: another instance holds job={}", JOB_NAME);
			return new RetentionRunResult(RetentionOutcome.SKIPPED, dryRun, startedAt, Instant.now(), List.of());
		}

		long startedAtNanos = System.nanoTime();
		try {
			List<TargetResult> targets = dryRun ? evaluateDryRun(startedAt) : purgeAllTargets(startedAt);

			RetentionOutcome outcome = dryRun ? RetentionOutcome.DRY_RUN : RetentionOutcome.COMPLETED;
			Duration duration = Duration.ofNanos(System.nanoTime() - startedAtNanos);
			List<TargetResult> immutableTargets = List.copyOf(targets);
			recordCompletedMetrics(outcome, immutableTargets, duration);
			log.info("Retention cleanup finished outcome={} dryRun={} duration={} targets={}", outcome, dryRun,
					duration, immutableTargets);
			return new RetentionRunResult(outcome, dryRun, startedAt, Instant.now(), immutableTargets);
		}
		catch (RuntimeException ex) {
			Duration duration = Duration.ofNanos(System.nanoTime() - startedAtNanos);
			meterRegistry.counter("retention.runs", "result", RetentionOutcome.FAILED.metricTag()).increment();
			meterRegistry.timer("retention.duration", "result", RetentionOutcome.FAILED.metricTag()).record(duration);
			log.error("Retention cleanup failed dryRun={}", dryRun, ex);
			throw ex;
		}
		finally {
			try {
				if (!jobLock.release(JOB_NAME, owner)) {
					meterRegistry.counter("retention.lease.expired").increment();
					log.warn("Retention lease expired before completion job={} owner={}", JOB_NAME, owner);
				}
			}
			catch (RuntimeException ex) {
				log.warn("Could not release retention lease owner={}", owner, ex);
			}
		}
	}

	private List<TargetResult> evaluateDryRun(Instant startedAt) {
		Instant idempotencyCutoff = startedAt.minus(properties.ttlFor(Target.IDEMPOTENCY_KEYS));
		Instant processedEventCutoff = startedAt.minus(properties.ttlFor(Target.PROCESSED_EVENTS));
		Instant publishedOutboxCutoff = startedAt.minus(properties.ttlFor(Target.PUBLISHED_OUTBOX));
		return jdbc.queryForObject("""
				SELECT
				    (SELECT count(*) FROM idempotency_keys WHERE created_at < ?) AS idempotency_keys,
				    (SELECT count(*) FROM processed_events WHERE processed_at < ?) AS processed_events,
				    (SELECT count(*) FROM outbox_events WHERE status = 'PUBLISHED' AND published_at < ?) AS published_outbox
				""", (rs, rowNum) -> List.of(
				new TargetResult(Target.IDEMPOTENCY_KEYS, idempotencyCutoff, rs.getLong("idempotency_keys"), 0L, 0),
				new TargetResult(Target.PROCESSED_EVENTS, processedEventCutoff, rs.getLong("processed_events"), 0L, 0),
				new TargetResult(Target.PUBLISHED_OUTBOX, publishedOutboxCutoff, rs.getLong("published_outbox"), 0L,
						0)),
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
		long eligibleCount = totalDeleted;
		if (batchesExecuted == properties.maxBatchesPerRun() && lastDeleted == properties.batchSize()) {
			eligibleCount += countRemainingEligible(target, cutoff);
		}
		return new TargetResult(target, cutoff, eligibleCount, totalDeleted, batchesExecuted);
	}

	private long countRemainingEligible(Target target, Instant cutoff) {
		Timestamp ts = Timestamp.from(cutoff);
		Long remaining = switch (target) {
			case IDEMPOTENCY_KEYS -> jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE created_at < ?",
					Long.class, ts);
			case PROCESSED_EVENTS -> jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE processed_at < ?",
					Long.class, ts);
			case PUBLISHED_OUTBOX -> jdbc.queryForObject(
					"SELECT count(*) FROM outbox_events WHERE status = 'PUBLISHED' AND published_at < ?", Long.class,
					ts);
		};
		return Objects.requireNonNullElse(remaining, 0L);
	}

	private int deleteExpiredBatch(Target target, Instant cutoff, int batchSize) {
		Timestamp ts = Timestamp.from(cutoff);
		if (target == Target.IDEMPOTENCY_KEYS) {
			List<String> deletedKeys = transactions.execute((status) -> jdbc.queryForList("""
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
					""", String.class, ts, batchSize));
			if (deletedKeys == null || deletedKeys.isEmpty()) {
				return 0;
			}
			evictIdempotencyCache(deletedKeys);
			return deletedKeys.size();
		}
		Integer deleted = transactions.execute((status) -> switch (target) {
			case PROCESSED_EVENTS -> jdbc.update("""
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
					""", ts, batchSize);
			case PUBLISHED_OUTBOX -> jdbc.update("""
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
					""", ts, batchSize);
			case IDEMPOTENCY_KEYS -> throw new AssertionError("Handled above");
		});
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
		meterRegistry.counter("retention.runs", "result", outcome.metricTag()).increment();
		meterRegistry.timer("retention.duration", "result", outcome.metricTag()).record(duration);
		for (TargetResult target : targets) {
			if (target.deletedCount() > 0) {
				meterRegistry.counter("retention.deleted", "target", target.target().metricTag())
					.increment(target.deletedCount());
			}
			if (target.eligibleCount() > 0) {
				meterRegistry.counter("retention.eligible", "target", target.target().metricTag())
					.increment(target.eligibleCount());
			}
		}
	}

	static class LeaseHeldException extends RuntimeException {

		LeaseHeldException() {
			super("Another instance currently holds the data retention lease. Try again shortly.");
		}

	}

	@Component
	@ConditionalOnProperty(name = "app.retention.enabled", havingValue = "true", matchIfMissing = true)
	static class Scheduler {

		private final RetentionService retentionService;

		Scheduler(RetentionService retentionService) {
			this.retentionService = retentionService;
		}

		@Scheduled(fixedDelayString = "${app.retention.interval-ms}",
				initialDelayString = "${app.retention.initial-delay-ms}")
		public void runOnSchedule() {
			try {
				retentionService.runCleanup();
			}
			catch (RuntimeException ex) {
				log.error("Scheduled retention cleanup failed; the next tick will try again", ex);
			}
		}

	}

}
