package com.paymentcore.payment.outbox;

import java.util.UUID;

public class OutboxEventNotFoundException extends RuntimeException {

	public OutboxEventNotFoundException(UUID outboxEventId) {
		super("Outbox event " + outboxEventId + " was not found.");
	}

}
