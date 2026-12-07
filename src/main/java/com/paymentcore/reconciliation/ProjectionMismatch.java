package com.paymentcore.reconciliation;

import com.paymentcore.ledger.ProjectionRow;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record ProjectionMismatch(ProjectionRow expected, ProjectionRow actual) {

	public ProjectionMismatch {
		Objects.requireNonNull(expected, "expected");
	}

	public boolean isMissing() {
		return actual == null;
	}

	public UUID paymentId() {
		return expected.paymentId();
	}

	public String expectedStatus() {
		return expected.status();
	}

	public String actualStatus() {
		return actual == null ? null : actual.status();
	}

	public ReconciliationFindingType type() {
		return isMissing() ? ReconciliationFindingType.MISSING_PROJECTION : ReconciliationFindingType.STALE_PROJECTION;
	}

	public String details() {
		if (isMissing()) {
			return "Projection row does not exist";
		}
		List<String> differences = new ArrayList<>();
		recordDifference(differences, "status", actual.status(), expected.status(),
				!actual.status().equals(expected.status()));
		recordDifference(differences, "version", String.valueOf(actual.version()), String.valueOf(expected.version()),
				actual.version() != expected.version());
		recordDifference(differences, "amount", actual.amount().toPlainString(), expected.amount().toPlainString(),
				actual.amount().compareTo(expected.amount()) != 0);
		recordDifference(differences, "currency", actual.currency(), expected.currency(),
				!actual.currency().equals(expected.currency()));
		return "Projection differs from source: " + String.join(", ", differences);
	}

	private static void recordDifference(List<String> differences, String field, String actualValue,
			String expectedValue, boolean differs) {
		if (differs) {
			differences.add(field + " " + actualValue + " (source " + expectedValue + ")");
		}
	}

}
