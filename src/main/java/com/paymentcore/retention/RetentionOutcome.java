package com.paymentcore.retention;

public enum RetentionOutcome {

	COMPLETED("completed"), DRY_RUN("dry_run"), SKIPPED("skipped"), FAILED("failed");

	private final String metricTag;

	RetentionOutcome(String metricTag) {
		this.metricTag = metricTag;
	}

	public String metricTag() {
		return metricTag;
	}

}
