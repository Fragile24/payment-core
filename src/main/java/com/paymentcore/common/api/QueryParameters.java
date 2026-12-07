package com.paymentcore.common.api;

public final class QueryParameters {

	private QueryParameters() {
	}

	public static void requirePage(int page, int size, int maxPageSize) {
		if (page < 0) {
			throw new InvalidQueryParameterException("page", "Page index must be zero or greater.");
		}
		if (size < 1 || size > maxPageSize) {
			throw new InvalidQueryParameterException("size", "Page size must be between 1 and " + maxPageSize + ".");
		}
	}

	public static void requireLimit(int limit, int maxLimit) {
		if (limit < 1 || limit > maxLimit) {
			throw new InvalidQueryParameterException("limit", "Limit must be between 1 and " + maxLimit + ".");
		}
	}

	public static String trimToNull(String value) {
		if (value == null) {
			return null;
		}
		String trimmed = value.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

}
