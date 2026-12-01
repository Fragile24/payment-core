package com.paymentcore.reconciliation;

import java.time.Instant;
import java.util.UUID;

public record ReconciliationFindingView(UUID id, UUID runId, ReconciliationFindingType type, UUID paymentId,
		String expectedStatus, String actualStatus, String details, Instant createdAt) {
}
