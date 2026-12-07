package com.paymentcore.payment.domain;

public enum PaymentStatus {
	INITIATED,
	AUTHORIZED,
	CAPTURED,
	FAILED,
	CANCELLED,
	REFUNDED
}
