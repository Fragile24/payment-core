package com.paymentcore.payment.outbox;

public class OutboxStateException extends RuntimeException {

	private final OutboxStatus currentStatus;

	private final OutboxStatus targetStatus;

	public OutboxStateException(OutboxStatus currentStatus, OutboxStatus targetStatus) {
		super("Outbox event cannot transition from " + currentStatus + " to " + targetStatus + ".");
		this.currentStatus = currentStatus;
		this.targetStatus = targetStatus;
	}

	public OutboxStatus getCurrentStatus() {
		return currentStatus;
	}

	public OutboxStatus getTargetStatus() {
		return targetStatus;
	}

}
