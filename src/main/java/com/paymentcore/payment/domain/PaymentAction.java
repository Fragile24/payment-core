package com.paymentcore.payment.domain;

import java.time.Instant;
import java.util.Set;
import java.util.function.BiConsumer;

public enum PaymentAction {

	AUTHORIZE(PaymentStatus.AUTHORIZED, Set.of(PaymentStatus.INITIATED), Payment::markAuthorized, "authorized"),

	CAPTURE(PaymentStatus.CAPTURED, Set.of(PaymentStatus.AUTHORIZED), Payment::markCaptured, "captured"),

	REFUND(PaymentStatus.REFUNDED, Set.of(PaymentStatus.CAPTURED), Payment::markRefunded, "refunded"),

	CANCEL(PaymentStatus.CANCELLED, Set.of(PaymentStatus.INITIATED, PaymentStatus.AUTHORIZED), Payment::markCancelled,
			"cancelled"),

	FAIL(PaymentStatus.FAILED, Set.of(PaymentStatus.INITIATED, PaymentStatus.AUTHORIZED), Payment::markFailed,
			"failed");

	private final PaymentStatus targetStatus;

	private final Set<PaymentStatus> allowedFromStatuses;

	private final BiConsumer<Payment, Instant> lifecycleTimestamp;

	private final String auditLabel;

	PaymentAction(PaymentStatus targetStatus, Set<PaymentStatus> allowedFromStatuses,
			BiConsumer<Payment, Instant> lifecycleTimestamp, String auditLabel) {
		this.targetStatus = targetStatus;
		this.allowedFromStatuses = allowedFromStatuses;
		this.lifecycleTimestamp = lifecycleTimestamp;
		this.auditLabel = auditLabel;
	}

	public PaymentStatus targetStatus() {
		return targetStatus;
	}

	public boolean appliesFrom(PaymentStatus currentStatus) {
		return allowedFromStatuses.contains(currentStatus);
	}

	public boolean isReplayOf(PaymentStatus currentStatus) {
		return currentStatus == targetStatus;
	}

	public String auditLabel() {
		return auditLabel;
	}

	void stampOn(Payment payment, Instant at) {
		lifecycleTimestamp.accept(payment, at);
	}

}
