package com.paymentcore.payment.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentStatusChangedEvent(UUID eventId, UUID paymentId, String fromStatus, String toStatus,
		BigDecimal amount, String currency, long paymentVersion, Instant occurredAt) {
}
