package com.paymentcore.reconciliation;

import com.paymentcore.common.api.PageResponse;
import com.paymentcore.ledger.ProjectionRow;
import com.paymentcore.reconciliation.ReconciliationService.FindingView;
import com.paymentcore.reconciliation.ReconciliationService.RunView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

class ReconciliationStore {

	private static final String SELECT_RUN_COLUMNS = """
			SELECT id, started_at, finished_at, status, payments_checked, mismatches, repaired,
			       orphan_projections, outbox_pending, outbox_stuck, outbox_failed, error
			FROM reconciliation_runs
			""";

	private static final String SELECT_RUNS_PAGE_SQL = SELECT_RUN_COLUMNS
			+ " ORDER BY started_at DESC, id DESC LIMIT ? OFFSET ?";

	private static final String COUNT_RUNS_SQL = "SELECT count(*) FROM reconciliation_runs";

	private static final String SELECT_RUN_BY_ID_SQL = SELECT_RUN_COLUMNS + " WHERE id = ?";

	private static final String SELECT_FINDINGS_BY_RUN_SQL = """
			SELECT id, run_id, type, payment_id, expected_status, actual_status, details, created_at
			FROM reconciliation_findings
			WHERE run_id = ?
			ORDER BY created_at ASC, id ASC
			""";

	private static final String SELECT_ORPHAN_PROJECTION_IDS_SQL = """
			SELECT pp.payment_id
			FROM payment_projection pp
			WHERE NOT EXISTS (SELECT 1 FROM payments p WHERE p.id = pp.payment_id)
			ORDER BY pp.payment_id
			LIMIT ?
			""";

	private static final String SELECT_SWEEP_COUNTS_SQL = """
			SELECT
			    (SELECT count(*) FROM payments) AS payments_checked,
			    (SELECT count(*) FROM payment_projection pp
			     WHERE NOT EXISTS (SELECT 1 FROM payments p WHERE p.id = pp.payment_id)) AS orphan_projections,
			    (SELECT count(*) FROM outbox_events WHERE status = 'PENDING') AS outbox_pending,
			    (SELECT count(*) FROM outbox_events
			     WHERE status = 'PENDING' AND created_at < now() - (? * INTERVAL '1 millisecond')) AS outbox_stuck,
			    (SELECT count(*) FROM outbox_events WHERE status = 'FAILED') AS outbox_failed
			""";

	private static final String PROJECTION_MISMATCH_FROM = """
			SELECT p.id, p.status AS expected_status, p.amount AS expected_amount,
			       p.currency AS expected_currency, p.version AS expected_version,
			       pp.status AS actual_status, pp.amount AS actual_amount,
			       pp.currency AS actual_currency, pp.version AS actual_version
			FROM payments p
			LEFT JOIN payment_projection pp ON pp.payment_id = p.id
			""";

	private static final String PROJECTION_DIVERGENCE_PREDICATE = """
			(pp.payment_id IS NULL OR pp.status <> p.status OR pp.version <> p.version
			 OR pp.amount <> p.amount OR pp.currency <> p.currency)
			""";

	private static final String SELECT_MISMATCHES_WITH_GRACE_SQL = PROJECTION_MISMATCH_FROM
			+ " WHERE p.updated_at <= now() - (? * INTERVAL '1 millisecond') AND " + PROJECTION_DIVERGENCE_PREDICATE
			+ " ORDER BY p.created_at LIMIT ?";

	private static final String SELECT_MISMATCHES_IMMEDIATE_SQL = PROJECTION_MISMATCH_FROM + " WHERE "
			+ PROJECTION_DIVERGENCE_PREDICATE + " ORDER BY p.created_at LIMIT ?";

	private static final String LOCK_AUTHORITATIVE_PAYMENTS_FOR_SHARE_SQL = """
			SELECT id, status, amount, currency, version
			FROM payments
			WHERE id = ANY(?)
			ORDER BY id
			FOR SHARE
			""";

	private static final String INSERT_RUNNING_RUN_SQL = """
			INSERT INTO reconciliation_runs (id, started_at, status)
			VALUES (?, now(), 'RUNNING')
			""";

	private static final String COMPLETE_RUN_SQL = """
			UPDATE reconciliation_runs
			SET finished_at = now(), status = 'COMPLETED', payments_checked = ?, mismatches = ?,
			    repaired = ?, orphan_projections = ?, outbox_pending = ?, outbox_stuck = ?, outbox_failed = ?
			WHERE id = ?
			RETURNING id, started_at, finished_at, status, payments_checked, mismatches, repaired,
			          orphan_projections, outbox_pending, outbox_stuck, outbox_failed, error
			""";

	private static final String INSERT_FINDINGS_BATCH_SQL = """
			INSERT INTO reconciliation_findings
			    (id, run_id, type, payment_id, expected_status, actual_status, details, created_at)
			SELECT gen_random_uuid(), ?, f.type, f.payment_id, f.expected_status, f.actual_status, f.details, now()
			FROM unnest(?::varchar[], ?::uuid[], ?::varchar[], ?::varchar[], ?::text[])
			    AS f(type, payment_id, expected_status, actual_status, details)
			""";

	private static final String FAIL_RUN_SQL = """
			UPDATE reconciliation_runs
			SET finished_at = now(), status = 'FAILED', error = ?
			WHERE id = ?
			""";

	private static final RowMapper<RunView> RUN_ROW_MAPPER = (rs, rowNum) -> new RunView(
			rs.getObject("id", UUID.class), toInstant(rs.getTimestamp("started_at")),
			toInstant(rs.getTimestamp("finished_at")), rs.getString("status"), rs.getLong("payments_checked"),
			rs.getLong("mismatches"), rs.getLong("repaired"), rs.getLong("orphan_projections"),
			rs.getLong("outbox_pending"), rs.getLong("outbox_stuck"), rs.getLong("outbox_failed"),
			rs.getString("error"));

	private static final RowMapper<FindingView> FINDING_ROW_MAPPER = (rs, rowNum) -> new FindingView(
			rs.getObject("id", UUID.class), rs.getObject("run_id", UUID.class),
			ReconciliationFindingType.valueOf(rs.getString("type")), rs.getObject("payment_id", UUID.class),
			rs.getString("expected_status"), rs.getString("actual_status"), rs.getString("details"),
			toInstant(rs.getTimestamp("created_at")));

	private static final RowMapper<ProjectionMismatch> MISMATCH_ROW_MAPPER = (rs, rowNum) -> {
		ProjectionRow expected = new ProjectionRow(rs.getObject("id", UUID.class), rs.getString("expected_status"),
				rs.getBigDecimal("expected_amount"), rs.getString("expected_currency"), rs.getLong("expected_version"));
		String actualStatus = rs.getString("actual_status");
		ProjectionRow actual = actualStatus == null ? null
				: new ProjectionRow(expected.paymentId(), actualStatus, rs.getBigDecimal("actual_amount"),
						rs.getString("actual_currency"), rs.getLong("actual_version"));
		return new ProjectionMismatch(expected, actual);
	};

	private static final RowMapper<ProjectionRow> AUTHORITATIVE_PAYMENT_ROW_MAPPER = (rs, rowNum) -> new ProjectionRow(
			rs.getObject("id", UUID.class), rs.getString("status"), rs.getBigDecimal("amount"),
			rs.getString("currency"), rs.getLong("version"));

	private final JdbcTemplate jdbc;

	ReconciliationStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	PageResponse<RunView> findRunsPage(int page, int size) {
		long offset = (long) page * size;
		List<RunView> rows = jdbc.query(SELECT_RUNS_PAGE_SQL, RUN_ROW_MAPPER, size, offset);
		return PageResponse.fromSlice(rows, page, size, this::countRuns);
	}

	Optional<RunView> findRunById(UUID runId) {
		return jdbc.query(SELECT_RUN_BY_ID_SQL, RUN_ROW_MAPPER, runId).stream().findFirst();
	}

	List<FindingView> findFindingsByRunId(UUID runId) {
		return jdbc.query(SELECT_FINDINGS_BY_RUN_SQL, FINDING_ROW_MAPPER, runId);
	}

	List<ProjectionMismatch> findProjectionMismatches(int limit, Duration driftGracePeriod) {
		long graceMillis = driftGracePeriod.toMillis();
		if (graceMillis > 0) {
			return jdbc.query(SELECT_MISMATCHES_WITH_GRACE_SQL, MISMATCH_ROW_MAPPER, graceMillis, limit);
		}
		return jdbc.query(SELECT_MISMATCHES_IMMEDIATE_SQL, MISMATCH_ROW_MAPPER, limit);
	}

	List<UUID> findOrphanProjectionIds(int limit) {
		return jdbc.queryForList(SELECT_ORPHAN_PROJECTION_IDS_SQL, UUID.class, limit);
	}

	SweepCounts fetchSweepCounts(Duration outboxStuckAfter) {
		return jdbc.queryForObject(SELECT_SWEEP_COUNTS_SQL,
				(rs, rowNum) -> new SweepCounts(rs.getLong("payments_checked"), rs.getLong("orphan_projections"),
						rs.getLong("outbox_pending"), rs.getLong("outbox_stuck"), rs.getLong("outbox_failed")),
				outboxStuckAfter.toMillis());
	}

	List<ProjectionRow> lockAuthoritativePaymentsInIdOrderForShare(List<UUID> paymentIds) {
		return jdbc.query((Connection conn) -> {
			PreparedStatement ps = conn.prepareStatement(LOCK_AUTHORITATIVE_PAYMENTS_FOR_SHARE_SQL);
			ps.setArray(1, conn.createArrayOf("uuid", paymentIds.toArray(UUID[]::new)));
			return ps;
		}, AUTHORITATIVE_PAYMENT_ROW_MAPPER);
	}

	UUID insertRunningRun() {
		UUID runId = UUID.randomUUID();
		jdbc.update(INSERT_RUNNING_RUN_SQL, runId);
		return runId;
	}

	RunView markRunCompleted(UUID runId, SweepSummary summary) {
		return jdbc.queryForObject(COMPLETE_RUN_SQL, RUN_ROW_MAPPER, summary.paymentsChecked(), summary.mismatches(),
				summary.repaired(), summary.orphanProjections(), summary.outboxPending(), summary.outboxStuck(),
				summary.outboxFailed(), runId);
	}

	void insertFindingsBatch(UUID runId, List<Finding> findings) {
		if (findings.isEmpty()) {
			return;
		}
		FindingColumns columns = FindingColumns.from(findings);
		jdbc.update((Connection conn) -> {
			PreparedStatement ps = conn.prepareStatement(INSERT_FINDINGS_BATCH_SQL);
			ps.setObject(1, runId);
			ps.setArray(2, conn.createArrayOf("varchar", columns.types()));
			ps.setArray(3, conn.createArrayOf("uuid", columns.paymentIds()));
			ps.setArray(4, conn.createArrayOf("varchar", columns.expectedStatuses()));
			ps.setArray(5, conn.createArrayOf("varchar", columns.actualStatuses()));
			ps.setArray(6, conn.createArrayOf("text", columns.details()));
			return ps;
		});
	}

	void markRunFailed(UUID runId, RuntimeException failure) {
		jdbc.update(FAIL_RUN_SQL, failure.getClass().getSimpleName() + ": " + failure.getMessage(), runId);
	}

	private long countRuns() {
		return Objects.requireNonNullElse(jdbc.queryForObject(COUNT_RUNS_SQL, Long.class), 0L);
	}

	private static Instant toInstant(Timestamp timestamp) {
		return timestamp != null ? timestamp.toInstant() : null;
	}

	record Finding(ReconciliationFindingType type, UUID paymentId, String expectedStatus, String actualStatus,
			String details) {
	}

	record SweepCounts(long paymentsChecked, long orphanProjections, long outboxPending, long outboxStuck,
			long outboxFailed) {
	}

	record SweepSummary(long paymentsChecked, long mismatches, long repaired, long orphanProjections,
			long outboxPending, long outboxStuck, long outboxFailed, List<Finding> findings) {
	}

	private record FindingColumns(String[] types, UUID[] paymentIds, String[] expectedStatuses, String[] actualStatuses,
			String[] details) {

		static FindingColumns from(List<Finding> findings) {
			int count = findings.size();
			String[] types = new String[count];
			UUID[] paymentIds = new UUID[count];
			String[] expectedStatuses = new String[count];
			String[] actualStatuses = new String[count];
			String[] details = new String[count];
			for (int i = 0; i < count; i++) {
				Finding finding = findings.get(i);
				types[i] = finding.type().name();
				paymentIds[i] = finding.paymentId();
				expectedStatuses[i] = finding.expectedStatus();
				actualStatuses[i] = finding.actualStatus();
				details[i] = finding.details();
			}
			return new FindingColumns(types, paymentIds, expectedStatuses, actualStatuses, details);
		}

	}

}
