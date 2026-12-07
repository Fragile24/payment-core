package com.paymentcore.payment.event;

import java.util.Arrays;
import java.util.Optional;

public enum PaymentEventType {

	CREATED("PAYMENT_CREATED"),

	STATUS_CHANGED("PAYMENT_STATUS_CHANGED");

	private final String wireName;

	PaymentEventType(String wireName) {
		this.wireName = wireName;
	}

	public String wireName() {
		return wireName;
	}

	public static Optional<PaymentEventType> fromWireName(String wireName) {
		return Arrays.stream(values()).filter((type) -> type.wireName.equals(wireName)).findFirst();
	}

}
