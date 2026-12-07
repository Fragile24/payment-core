package com.paymentcore.payment.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentCreatedEvent(UUID eventId, UUID paymentId, BigDecimal amount, String currency,
		String merchantReference, String status, long paymentVersion, Instant occurredAt) {
}
