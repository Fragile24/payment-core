package com.paymentcore.reconciliation;

import java.util.UUID;

public class ReconciliationRunNotFoundException extends RuntimeException {

	public ReconciliationRunNotFoundException(UUID runId) {
		super("Reconciliation run " + runId + " was not found.");
	}

}
