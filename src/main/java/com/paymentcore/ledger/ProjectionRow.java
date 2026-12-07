package com.paymentcore.ledger;

import java.math.BigDecimal;
import java.util.UUID;

public record ProjectionRow(UUID paymentId, String status, BigDecimal amount, String currency, long version) {
}
