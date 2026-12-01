package com.paymentcore.ledger;

import java.util.UUID;

public class PaymentProjectionNotFoundException extends RuntimeException {

	public PaymentProjectionNotFoundException(UUID paymentId) {
		super("Payment projection for " + paymentId + " was not found.");
	}

}
