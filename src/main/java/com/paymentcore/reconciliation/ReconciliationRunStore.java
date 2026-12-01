package com.paymentcore.reconciliation;

import com.paymentcore.common.api.PageResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Persists reconciliation runs and findings.
 *
 * <p>The run row is committed before the sweep starts (so a crash still leaves a
 * visible {@code RUNNING} run for forensics) and updated afterwards. Findings
 * are written with the completion update in one transaction: a run is either
 * fully reported or not reported at all.</p>
 */
@Repository
public class ReconciliationRunStore {

	private static final RowMapper<ReconciliationRunView> RUN_ROW_MAPPER = (rs, rowNum) -> {
		Timestamp finishedAt = rs.getTimestamp("finished_at");
		return new ReconciliationRunView(rs.getObject("id", UUID.class), toInstant(rs.getTimestamp("started_at")),
				finishedAt != null ? finishedAt.toInstant() : null, rs.getString("status"),
				rs.getLong("payments_checked"), rs.getLong("mismatches"), rs.getLong("repaired"),
				rs.getLong("orphan_projections"), rs.getLong("outbox_pending"), rs.getLong("outbox_stuck"),
				rs.getLong("outbox_failed"), rs.getString("error"));
	};

	private static final RowMapper<ReconciliationFindingView> FINDING_ROW_MAPPER = (rs,
			rowNum) -> new ReconciliationFindingView(rs.getObject("id", UUID.class), rs.getObject("run_id", UUID.class),
					ReconciliationFindingType.valueOf(rs.getString("type")), rs.getObject("payment_id", UUID.class),
					rs.getString("expected_status"), rs.getString("actual_status"), rs.getString("details"),
					toInstant(rs.getTimestamp("created_at")));

	private final JdbcTemplate jdbc;

	public ReconciliationRunStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public UUID start() {
		UUID runId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO reconciliation_runs (id, started_at, status)
				VALUES (?, now(), 'RUNNING')
				""", runId);
		return runId;
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void complete(UUID runId, ReconciliationSummary summary) {
		jdbc.update("""
				UPDATE reconciliation_runs
				SET finished_at = now(), status = 'COMPLETED', payments_checked = ?, mismatches = ?,
				    repaired = ?, orphan_projections = ?, outbox_pending = ?, outbox_stuck = ?,
				    outbox_failed = ?
				WHERE id = ?
				""", summary.paymentsChecked(), summary.mismatches(), summary.repaired(),
				summary.orphanProjections(), summary.outboxPending(), summary.outboxStuck(), summary.outboxFailed(),
				runId);
		for (ReconciliationFinding finding : summary.findings()) {
			jdbc.update("""
					INSERT INTO reconciliation_findings
					    (id, run_id, type, payment_id, expected_status, actual_status, details, created_at)
					VALUES (?, ?, ?, ?, ?, ?, ?, now())
					""", UUID.randomUUID(), runId, finding.type().name(), finding.paymentId(),
					finding.expectedStatus(), finding.actualStatus(), finding.details());
		}
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void fail(UUID runId, RuntimeException failure) {
		jdbc.update("""
				UPDATE reconciliation_runs
				SET finished_at = now(), status = 'FAILED', error = ?
				WHERE id = ?
				""", failure.getClass().getSimpleName() + ": " + failure.getMessage(), runId);
	}

	public PageResponse<ReconciliationRunView> findRecentRuns(int page, int size) {
		long total = Objects.requireNonNullElse(
				jdbc.queryForObject("SELECT count(*) FROM reconciliation_runs", Long.class), 0L);
		List<ReconciliationRunView> rows = jdbc.query("""
				SELECT id, started_at, finished_at, status, payments_checked, mismatches, repaired,
				       orphan_projections, outbox_pending, outbox_stuck, outbox_failed, error
				FROM reconciliation_runs
				ORDER BY started_at DESC, id DESC
				LIMIT ? OFFSET ?
				""", RUN_ROW_MAPPER, size, (long) page * size);
		return PageResponse.of(rows, page, size, total);
	}

	public Optional<ReconciliationRunView> findRunById(UUID runId) {
		List<ReconciliationRunView> rows = jdbc.query("""
				SELECT id, started_at, finished_at, status, payments_checked, mismatches, repaired,
				       orphan_projections, outbox_pending, outbox_stuck, outbox_failed, error
				FROM reconciliation_runs
				WHERE id = ?
				""", RUN_ROW_MAPPER, runId);
		return rows.stream().findFirst();
	}

	public List<ReconciliationFindingView> findFindingsByRunId(UUID runId) {
		return jdbc.query("""
				SELECT id, run_id, type, payment_id, expected_status, actual_status, details, created_at
				FROM reconciliation_findings
				WHERE run_id = ?
				ORDER BY created_at ASC, id ASC
				""", FINDING_ROW_MAPPER, runId);
	}

	private static Instant toInstant(Timestamp timestamp) {
		return timestamp != null ? timestamp.toInstant() : null;
	}

}
