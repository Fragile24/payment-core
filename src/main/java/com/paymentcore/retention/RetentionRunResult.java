package com.paymentcore.retention;

import java.time.Instant;
import java.util.List;

public record RetentionRunResult(RetentionOutcome outcome, boolean dryRun, Instant startedAt, Instant finishedAt,
		List<TargetResult> targets) {

	public enum Target {

		IDEMPOTENCY_KEYS("idempotency_keys"), PROCESSED_EVENTS("processed_events"),
		PUBLISHED_OUTBOX("published_outbox");

		private final String metricTag;

		Target(String metricTag) {
			this.metricTag = metricTag;
		}

		public String metricTag() {
			return metricTag;
		}

	}

	public record TargetResult(Target target, Instant cutoff, long eligibleCount, long deletedCount,
			int batchesExecuted) {
	}

}
