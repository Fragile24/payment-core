package com.paymentcore.payment.event;

public final class PaymentEventHeaders {

	public static final String EVENT_TYPE = "eventType";

	public static final String AGGREGATE_TYPE = "aggregateType";

	public static final String AGGREGATE_ID = "aggregateId";

	public static final String OUTBOX_ATTEMPTS = "outboxAttempts";

	private PaymentEventHeaders() {
	}

}
