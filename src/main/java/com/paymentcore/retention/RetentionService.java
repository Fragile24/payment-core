package com.paymentcore.retention;

import com.paymentcore.common.scheduling.DatabaseJobLock;
import com.paymentcore.retention.RetentionRunResult.Target;
import com.paymentcore.retention.RetentionRunResult.TargetResult;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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

	public RetentionService(JdbcTemplate jdbc, TransactionTemplate transactions, DatabaseJobLock jobLock,
			RetentionProperties properties, MeterRegistry meterRegistry) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.jobLock = jobLock;
		this.properties = properties;
		this.meterRegistry = meterRegistry;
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
		if (!jobLock.tryAcquire(JOB_NAME, owner, startedAt.plus(properties.lockTtl()))) {
			meterRegistry.counter("retention.runs", "result", RetentionOutcome.SKIPPED.metricTag()).increment();
			log.info("Retention cleanup skipped: another instance holds job={}", JOB_NAME);
			return new RetentionRunResult(RetentionOutcome.SKIPPED, dryRun, startedAt, Instant.now(), List.of());
		}

		long startedAtNanos = System.nanoTime();
		try {
			List<TargetResult> targets = new ArrayList<>();
			for (Target target : Target.values()) {
				Instant cutoff = startedAt.minus(properties.ttlFor(target));
				targets.add(dryRun ? evaluateDryRun(target, cutoff) : purgeTarget(target, cutoff));
			}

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
				jobLock.release(JOB_NAME, owner);
			}
			catch (RuntimeException ex) {
				log.warn("Could not release retention lease owner={}", owner, ex);
			}
		}
	}

	private TargetResult evaluateDryRun(Target target, Instant cutoff) {
		Timestamp ts = Timestamp.from(cutoff);
		Long count = switch (target) {
			case IDEMPOTENCY_KEYS -> jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE created_at < ?",
					Long.class, ts);
			case PROCESSED_EVENTS -> jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE processed_at < ?",
					Long.class, ts);
			case PUBLISHED_OUTBOX -> jdbc.queryForObject(
					"SELECT count(*) FROM outbox_events WHERE status = 'PUBLISHED' AND published_at < ?", Long.class,
					ts);
		};
		return new TargetResult(target, cutoff, count != null ? count : 0L, 0L, 0);
	}

	private TargetResult purgeTarget(Target target, Instant cutoff) {
		long totalDeleted = 0L;
		int batchesExecuted = 0;
		for (int batch = 0; batch < properties.maxBatchesPerRun(); batch++) {
			int deleted = deleteExpiredBatch(target, cutoff, properties.batchSize());
			batchesExecuted++;
			totalDeleted += deleted;
			if (deleted < properties.batchSize()) {
				break;
			}
		}
		return new TargetResult(target, cutoff, totalDeleted, totalDeleted, batchesExecuted);
	}

	private int deleteExpiredBatch(Target target, Instant cutoff, int batchSize) {
		Timestamp ts = Timestamp.from(cutoff);
		Integer deleted = transactions.execute((status) -> switch (target) {
			case IDEMPOTENCY_KEYS -> jdbc.update("""
					DELETE FROM idempotency_keys
					WHERE id IN (SELECT id FROM idempotency_keys WHERE created_at < ? ORDER BY created_at ASC LIMIT ?)
					""", ts, batchSize);
			case PROCESSED_EVENTS -> jdbc.update("""
					DELETE FROM processed_events
					WHERE (event_id, consumer) IN (
					    SELECT event_id, consumer FROM processed_events WHERE processed_at < ? ORDER BY processed_at ASC LIMIT ?
					)
					""", ts, batchSize);
			case PUBLISHED_OUTBOX -> jdbc.update("""
					DELETE FROM outbox_events
					WHERE id IN (
					    SELECT id FROM outbox_events WHERE status = 'PUBLISHED' AND published_at < ? ORDER BY published_at ASC LIMIT ?
					)
					""", ts, batchSize);
		});
		return deleted != null ? deleted : 0;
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
