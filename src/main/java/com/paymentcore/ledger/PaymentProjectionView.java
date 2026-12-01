package com.paymentcore.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentProjectionView(UUID paymentId, String status, BigDecimal amount, String currency, long version,
		Instant updatedAt) {
}
