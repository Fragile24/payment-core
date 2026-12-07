package com.paymentcore.reconciliation;

public enum ReconciliationFindingType {

	MISSING_PROJECTION,

	STALE_PROJECTION,

	ORPHAN_PROJECTION,

	OUTBOX_PENDING_STUCK,

	OUTBOX_FAILED

}
