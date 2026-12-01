package com.paymentcore.reconciliation;

public class ReconciliationLeaseHeldException extends RuntimeException {

	public ReconciliationLeaseHeldException() {
		super("Reconciliation sweep is already running on another instance.");
	}

}
