package com.paymentcore.reconciliation;

import java.time.Instant;
import java.util.UUID;

public record ReconciliationRunView(UUID id, Instant startedAt, Instant finishedAt, String status, long paymentsChecked,
		long mismatches, long repaired, long orphanProjections, long outboxPending, long outboxStuck,
		long outboxFailed, String error) {
}
