package com.paymentcore.common.api;

public class InvalidQueryParameterException extends RuntimeException {

	private final String field;

	public InvalidQueryParameterException(String field, String message) {
		super(message);
		this.field = field;
	}

	public String getField() {
		return field;
	}

}
