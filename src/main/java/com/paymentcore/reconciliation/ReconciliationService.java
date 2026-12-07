package com.paymentcore.reconciliation;

import com.paymentcore.common.api.InvalidQueryParameterException;
import com.paymentcore.common.api.PageResponse;
import com.paymentcore.common.scheduling.DatabaseJobLock;
import com.paymentcore.ledger.PaymentProjectionStore;
import com.paymentcore.ledger.ProjectionRow;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Compares the source of truth with the read model and outbox backlog, repairs
 * missing/stale projections from {@code payments}, and records run history.
 */
@Service
public class ReconciliationService {

	static final String JOB_NAME = "payment-reconciliation";

	private static final int MAX_PAGE_SIZE = 100;

	private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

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

	private final JdbcTemplate jdbc;

	private final PaymentProjectionStore projection;

	private final TransactionTemplate transactions;

	private final TransactionTemplate repeatableReadTransactions;

	private final TransactionTemplate requiresNewTransactions;

	private final DatabaseJobLock jobLock;

	private final ReconciliationProperties properties;

	private final MeterRegistry meterRegistry;

	public ReconciliationService(JdbcTemplate jdbc, PaymentProjectionStore projection,
			PlatformTransactionManager transactionManager, DatabaseJobLock jobLock,
			ReconciliationProperties properties, MeterRegistry meterRegistry) {
		this.jdbc = jdbc;
		this.projection = projection;
		this.transactions = new TransactionTemplate(transactionManager);
		this.repeatableReadTransactions = new TransactionTemplate(transactionManager);
		this.repeatableReadTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		this.repeatableReadTransactions.setReadOnly(true);
		this.requiresNewTransactions = new TransactionTemplate(transactionManager);
		this.requiresNewTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.jobLock = jobLock;
		this.properties = properties;
		this.meterRegistry = meterRegistry;
	}

	public ReconciliationOutcome reconcile() {
		return reconcileInternal().outcome();
	}

	public TriggerResponse triggerManual() {
		ExecutionResult result = reconcileInternal();
		if (result.outcome() == ReconciliationOutcome.SKIPPED) {
			throw new LeaseHeldException();
		}
		return new TriggerResponse(result.outcome(), result.run());
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public PageResponse<RunView> listRuns(int page, int size) {
		if (page < 0) {
			throw new InvalidQueryParameterException("page", "Page index must be zero or greater.");
		}
		if (size < 1 || size > MAX_PAGE_SIZE) {
			throw new InvalidQueryParameterException("size", "Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
		}
		long offset = (long) page * size;
		List<RunView> rows = jdbc.query("""
				SELECT id, started_at, finished_at, status, payments_checked, mismatches, repaired,
				       orphan_projections, outbox_pending, outbox_stuck, outbox_failed, error
				FROM reconciliation_runs ORDER BY started_at DESC, id DESC LIMIT ? OFFSET ?
				""", RUN_ROW_MAPPER, size, offset);
		long total;
		if ((page == 0 && rows.size() < size) || (!rows.isEmpty() && rows.size() < size)) {
			total = offset + rows.size();
		}
		else {
			total = Objects.requireNonNullElse(
					jdbc.queryForObject("SELECT count(*) FROM reconciliation_runs", Long.class), 0L);
		}
		return PageResponse.of(rows, page, size, total);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public RunDetail getRun(UUID runId) {
		RunView run = findRunById(runId).orElseThrow(() -> new RunNotFoundException(runId));
		List<FindingView> findings = jdbc.query("""
				SELECT id, run_id, type, payment_id, expected_status, actual_status, details, created_at
				FROM reconciliation_findings WHERE run_id = ? ORDER BY created_at ASC, id ASC
				""", FINDING_ROW_MAPPER, runId);
		return new RunDetail(run, findings);
	}

	private ExecutionResult reconcileInternal() {
		String owner = UUID.randomUUID().toString();
		if (!jobLock.tryAcquire(JOB_NAME, owner, properties.lockTtl())) {
			meterRegistry.counter("reconciliation.runs", "result", "skipped").increment();
			log.info("Reconciliation skipped: another instance holds job={}", JOB_NAME);
			return new ExecutionResult(ReconciliationOutcome.SKIPPED, null);
		}

		UUID runId = startRun();
		long startedAt = System.nanoTime();
		try {
			Summary summary = sweep();
			RunView completedRun = completeRun(runId, summary);
			Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
			recordCompletedMetrics(summary, duration);
			log.info("Reconciliation completed runId={} duration={} checked={} mismatches={} repaired={} orphans={} "
					+ "outboxPending={} outboxStuck={} outboxFailed={}", runId, duration, summary.paymentsChecked(),
					summary.mismatches(), summary.repaired(), summary.orphanProjections(), summary.outboxPending(),
					summary.outboxStuck(), summary.outboxFailed());
			return new ExecutionResult(ReconciliationOutcome.COMPLETED, completedRun);
		}
		catch (RuntimeException ex) {
			failRun(runId, ex);
			Duration duration = Duration.ofNanos(System.nanoTime() - startedAt);
			meterRegistry.counter("reconciliation.runs", "result", "failed").increment();
			meterRegistry.timer("reconciliation.duration", "result", "failed").record(duration);
			log.error("Reconciliation failed runId={}", runId, ex);
			throw ex;
		}
		finally {
			try {
				if (!jobLock.release(JOB_NAME, owner)) {
					meterRegistry.counter("reconciliation.lease.expired").increment();
					log.warn("Reconciliation lease expired before completion job={} owner={}", JOB_NAME, owner);
				}
			}
			catch (RuntimeException ex) {
				log.warn("Could not release reconciliation lease owner={}", owner, ex);
			}
		}
	}

	private Summary sweep() {
		// Inspect mismatches, orphans, and counts on one REPEATABLE READ snapshot so
		// all sweep metrics agree on the exact same database state.
		SweepSnapshot snapshot = repeatableReadTransactions.execute((status) -> {
			List<ProjectionMismatch> mismatches = findProjectionMismatches(properties.batchSize());
			List<UUID> orphans = jdbc.queryForList("""
					SELECT pp.payment_id FROM payment_projection pp
					WHERE NOT EXISTS (SELECT 1 FROM payments p WHERE p.id = pp.payment_id)
					ORDER BY pp.payment_id LIMIT ?
					""", UUID.class, properties.batchSize());
			SweepCounts counts = fetchSweepCounts(properties.outboxStuckAfter());
			return new SweepSnapshot(mismatches, orphans, counts);
		});

		long repaired = repairProjections(snapshot.mismatches().stream().map(ProjectionMismatch::paymentId).toList());

		List<Finding> findings = new ArrayList<>();
		snapshot.mismatches()
			.forEach((m) -> findings
				.add(new Finding(m.type(), m.paymentId(), m.expectedStatus(), m.actualStatus(), m.details())));
		for (UUID paymentId : snapshot.orphans()) {
			findings.add(new Finding(ReconciliationFindingType.ORPHAN_PROJECTION, paymentId, null, null,
					"Projection row has no matching payment"));
		}
		if (snapshot.counts().outboxStuck() > 0) {
			findings.add(new Finding(ReconciliationFindingType.OUTBOX_PENDING_STUCK, null, null, null,
					snapshot.counts().outboxStuck() + " events have been pending for longer than "
							+ properties.outboxStuckAfter()));
		}
		if (snapshot.counts().outboxFailed() > 0) {
			findings.add(new Finding(ReconciliationFindingType.OUTBOX_FAILED, null, null, null,
					snapshot.counts().outboxFailed() + " events exhausted their retry budget"));
		}

		return new Summary(snapshot.counts().paymentsChecked(), snapshot.mismatches().size(), repaired,
				snapshot.counts().orphanProjections(), snapshot.counts().outboxPending(),
				snapshot.counts().outboxStuck(), snapshot.counts().outboxFailed(), findings);
	}

	private SweepCounts fetchSweepCounts(Duration outboxStuckAfter) {
		return jdbc.queryForObject("""
				SELECT
				    (SELECT count(*) FROM payments) AS payments_checked,
				    (SELECT count(*) FROM payment_projection pp
				     WHERE NOT EXISTS (SELECT 1 FROM payments p WHERE p.id = pp.payment_id)) AS orphan_projections,
				    (SELECT count(*) FROM outbox_events WHERE status = 'PENDING') AS outbox_pending,
				    (SELECT count(*) FROM outbox_events
				     WHERE status = 'PENDING' AND created_at < now() - (? * INTERVAL '1 millisecond')) AS outbox_stuck,
				    (SELECT count(*) FROM outbox_events WHERE status = 'FAILED') AS outbox_failed
				""", (rs, rowNum) -> new SweepCounts(rs.getLong("payments_checked"), rs.getLong("orphan_projections"),
				rs.getLong("outbox_pending"), rs.getLong("outbox_stuck"), rs.getLong("outbox_failed")),
				outboxStuckAfter.toMillis());
	}

	private List<ProjectionMismatch> findProjectionMismatches(int limit) {
		long graceMillis = properties.driftGracePeriod().toMillis();
		RowMapper<ProjectionMismatch> mapper = (rs, rowNum) -> {
			ProjectionRow expected = new ProjectionRow(rs.getObject("id", UUID.class), rs.getString("expected_status"),
					rs.getBigDecimal("expected_amount"), rs.getString("expected_currency"),
					rs.getLong("expected_version"));
			String actualStatus = rs.getString("actual_status");
			ProjectionRow actual = actualStatus == null ? null
					: new ProjectionRow(expected.paymentId(), actualStatus, rs.getBigDecimal("actual_amount"),
							rs.getString("actual_currency"), rs.getLong("actual_version"));
			return new ProjectionMismatch(expected, actual);
		};
		if (graceMillis > 0) {
			return jdbc.query("""
					SELECT p.id, p.status AS expected_status, p.amount AS expected_amount,
					       p.currency AS expected_currency, p.version AS expected_version,
					       pp.status AS actual_status, pp.amount AS actual_amount,
					       pp.currency AS actual_currency, pp.version AS actual_version
					FROM payments p
					LEFT JOIN payment_projection pp ON pp.payment_id = p.id
					WHERE p.updated_at <= now() - (? * INTERVAL '1 millisecond')
					  AND (pp.payment_id IS NULL OR pp.status <> p.status OR pp.version <> p.version
					       OR pp.amount <> p.amount OR pp.currency <> p.currency)
					ORDER BY p.created_at LIMIT ?
					""", mapper, graceMillis, limit);
		}
		return jdbc.query("""
				SELECT p.id, p.status AS expected_status, p.amount AS expected_amount,
				       p.currency AS expected_currency, p.version AS expected_version,
				       pp.status AS actual_status, pp.amount AS actual_amount,
				       pp.currency AS actual_currency, pp.version AS actual_version
				FROM payments p
				LEFT JOIN payment_projection pp ON pp.payment_id = p.id
				WHERE pp.payment_id IS NULL OR pp.status <> p.status OR pp.version <> p.version
				   OR pp.amount <> p.amount OR pp.currency <> p.currency
				ORDER BY p.created_at LIMIT ?
				""", mapper, limit);
	}

	long repairProjections(List<UUID> paymentIds) {
		if (paymentIds.isEmpty()) {
			return 0;
		}
		Long repaired = transactions.execute((status) -> {
			// Acquire FOR SHARE in canonical ID order so concurrent PaymentService transitions
			// (FOR UPDATE) serialize against repair and cannot have a newer committed state
			// overwritten by a stale snapshot.
			List<ProjectionRow> rows = jdbc.query((Connection conn) -> {
				PreparedStatement ps = conn.prepareStatement("""
						SELECT id, status, amount, currency, version
						FROM payments
						WHERE id = ANY(?)
						ORDER BY id
						FOR SHARE
						""");
				ps.setArray(1, conn.createArrayOf("uuid", paymentIds.toArray(UUID[]::new)));
				return ps;
			}, (rs, rowNum) -> new ProjectionRow(rs.getObject("id", UUID.class), rs.getString("status"),
					rs.getBigDecimal("amount"), rs.getString("currency"), rs.getLong("version")));
			return (long) projection.overwriteAll(rows);
		});
		return repaired != null ? repaired : 0L;
	}

	private UUID startRun() {
		return requiresNewTransactions.execute((status) -> {
			UUID runId = UUID.randomUUID();
			jdbc.update("INSERT INTO reconciliation_runs (id, started_at, status) VALUES (?, now(), 'RUNNING')", runId);
			return runId;
		});
	}

	private RunView completeRun(UUID runId, Summary summary) {
		return requiresNewTransactions.execute((status) -> {
			RunView completedRun = jdbc.queryForObject("""
					UPDATE reconciliation_runs
					SET finished_at = now(), status = 'COMPLETED', payments_checked = ?, mismatches = ?,
					    repaired = ?, orphan_projections = ?, outbox_pending = ?, outbox_stuck = ?, outbox_failed = ?
					WHERE id = ?
					RETURNING id, started_at, finished_at, status, payments_checked, mismatches, repaired,
					          orphan_projections, outbox_pending, outbox_stuck, outbox_failed, error
					""", RUN_ROW_MAPPER, summary.paymentsChecked(), summary.mismatches(), summary.repaired(),
					summary.orphanProjections(), summary.outboxPending(), summary.outboxStuck(), summary.outboxFailed(),
					runId);
			insertFindingsBatch(runId, summary.findings());
			return completedRun;
		});
	}

	private void insertFindingsBatch(UUID runId, List<Finding> findings) {
		if (findings.isEmpty()) {
			return;
		}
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
		jdbc.update((Connection conn) -> {
			PreparedStatement ps = conn.prepareStatement("""
					INSERT INTO reconciliation_findings
					    (id, run_id, type, payment_id, expected_status, actual_status, details, created_at)
					SELECT gen_random_uuid(), ?, f.type, f.payment_id, f.expected_status, f.actual_status, f.details, now()
					FROM unnest(?::varchar[], ?::uuid[], ?::varchar[], ?::varchar[], ?::text[])
					    AS f(type, payment_id, expected_status, actual_status, details)
					""");
			ps.setObject(1, runId);
			ps.setArray(2, conn.createArrayOf("varchar", types));
			ps.setArray(3, conn.createArrayOf("uuid", paymentIds));
			ps.setArray(4, conn.createArrayOf("varchar", expectedStatuses));
			ps.setArray(5, conn.createArrayOf("varchar", actualStatuses));
			ps.setArray(6, conn.createArrayOf("text", details));
			return ps;
		});
	}

	private void failRun(UUID runId, RuntimeException failure) {
		requiresNewTransactions.executeWithoutResult((status) -> jdbc.update(
				"UPDATE reconciliation_runs SET finished_at = now(), status = 'FAILED', error = ? WHERE id = ?",
				failure.getClass().getSimpleName() + ": " + failure.getMessage(), runId));
	}

	private Optional<RunView> findRunById(UUID runId) {
		return jdbc.query("""
				SELECT id, started_at, finished_at, status, payments_checked, mismatches, repaired,
				       orphan_projections, outbox_pending, outbox_stuck, outbox_failed, error
				FROM reconciliation_runs WHERE id = ?
				""", RUN_ROW_MAPPER, runId).stream().findFirst();
	}

	private void recordCompletedMetrics(Summary summary, Duration duration) {
		meterRegistry.counter("reconciliation.runs", "result", "completed").increment();
		meterRegistry.timer("reconciliation.duration", "result", "completed").record(duration);
		meterRegistry.counter("reconciliation.repaired").increment(summary.repaired());
		summary.findings()
			.forEach((f) -> meterRegistry.counter("reconciliation.findings", "type", f.type().name()).increment());
	}

	private static Instant toInstant(Timestamp timestamp) {
		return timestamp != null ? timestamp.toInstant() : null;
	}

	public record RunView(UUID id, Instant startedAt, Instant finishedAt, String status, long paymentsChecked,
			long mismatches, long repaired, long orphanProjections, long outboxPending, long outboxStuck,
			long outboxFailed, String error) {
	}

	public record FindingView(UUID id, UUID runId, ReconciliationFindingType type, UUID paymentId,
			String expectedStatus, String actualStatus, String details, Instant createdAt) {
	}

	public record RunDetail(RunView run, List<FindingView> findings) {
	}

	public record TriggerResponse(ReconciliationOutcome outcome, RunView run) {
	}

	static class LeaseHeldException extends RuntimeException {

		LeaseHeldException() {
			super("Reconciliation sweep is already running on another instance.");
		}

	}

	static class RunNotFoundException extends RuntimeException {

		RunNotFoundException(UUID runId) {
			super("Reconciliation run " + runId + " was not found.");
		}

	}

	private record Finding(ReconciliationFindingType type, UUID paymentId, String expectedStatus, String actualStatus,
			String details) {
	}

	private record SweepCounts(long paymentsChecked, long orphanProjections, long outboxPending, long outboxStuck,
			long outboxFailed) {
	}

	private record SweepSnapshot(List<ProjectionMismatch> mismatches, List<UUID> orphans, SweepCounts counts) {
	}

	private record Summary(long paymentsChecked, long mismatches, long repaired, long orphanProjections,
			long outboxPending, long outboxStuck, long outboxFailed, List<Finding> findings) {
	}

	private record ExecutionResult(ReconciliationOutcome outcome, RunView run) {
	}

	@Component
	@ConditionalOnProperty(name = "app.reconciliation.enabled", havingValue = "true", matchIfMissing = true)
	static class Scheduler {

		private final ReconciliationService reconciliationService;

		Scheduler(ReconciliationService reconciliationService) {
			this.reconciliationService = reconciliationService;
		}

		@Scheduled(fixedDelayString = "${app.reconciliation.interval-ms}",
				initialDelayString = "${app.reconciliation.initial-delay-ms}")
		public void reconcileOnSchedule() {
			try {
				reconciliationService.reconcile();
			}
			catch (RuntimeException ex) {
				log.error("Scheduled reconciliation failed; the next tick will try again", ex);
			}
		}

	}

}
