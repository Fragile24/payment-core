package com.paymentcore.reconciliation;

import com.paymentcore.common.api.PageResponse;
import com.paymentcore.common.api.QueryParameters;
import com.paymentcore.common.scheduling.DatabaseJobLock;
import com.paymentcore.common.scheduling.JobLease;
import com.paymentcore.ledger.PaymentProjectionStore;
import com.paymentcore.ledger.ProjectionRow;
import com.paymentcore.reconciliation.ReconciliationStore.Finding;
import com.paymentcore.reconciliation.ReconciliationStore.SweepCounts;
import com.paymentcore.reconciliation.ReconciliationStore.SweepSummary;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class ReconciliationService {

	static final String JOB_NAME = "payment-reconciliation";

	private static final int MAX_PAGE_SIZE = 100;

	private static final String METRIC_RUNS = "reconciliation.runs";

	private static final String METRIC_DURATION = "reconciliation.duration";

	private static final String METRIC_REPAIRED = "reconciliation.repaired";

	private static final String METRIC_FINDINGS = "reconciliation.findings";

	private static final String METRIC_LEASE_EXPIRED = "reconciliation.lease.expired";

	private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

	private final ReconciliationStore store;

	private final PaymentProjectionStore projection;

	private final TransactionTemplate transactions;

	private final TransactionTemplate repeatableReadTransactions;

	private final TransactionTemplate requiresNewTransactions;

	private final DatabaseJobLock jobLock;

	private final ReconciliationProperties properties;

	private final MeterRegistry meterRegistry;

	public ReconciliationService(JdbcTemplate jdbc, PaymentProjectionStore projection,
			PlatformTransactionManager transactionManager, DatabaseJobLock jobLock, ReconciliationProperties properties,
			MeterRegistry meterRegistry) {
		this.store = new ReconciliationStore(jdbc);
		this.projection = projection;
		this.transactions = new TransactionTemplate(transactionManager);
		this.repeatableReadTransactions = repeatableReadReadOnlyTemplate(transactionManager);
		this.requiresNewTransactions = requiresNewTemplate(transactionManager);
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
		QueryParameters.requirePage(page, size, MAX_PAGE_SIZE);
		return store.findRunsPage(page, size);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public RunDetail getRun(UUID runId) {
		RunView run = store.findRunById(runId).orElseThrow(() -> new RunNotFoundException(runId));
		return new RunDetail(run, store.findFindingsByRunId(runId));
	}

	long repairProjections(List<UUID> paymentIds) {
		if (paymentIds.isEmpty()) {
			return 0;
		}
		Long repaired = transactions.execute((status) -> {
			List<ProjectionRow> authoritativeRows = store.lockAuthoritativePaymentsInIdOrderForShare(paymentIds);
			return (long) projection.overwriteAll(authoritativeRows);
		});
		return repaired != null ? repaired : 0L;
	}

	private ExecutionResult reconcileInternal() {
		Optional<JobLease> lease = JobLease.tryAcquire(jobLock, JOB_NAME, properties.lockTtl());
		if (lease.isEmpty()) {
			meterRegistry.counter(METRIC_RUNS, "result", "skipped").increment();
			log.info("Reconciliation skipped: another instance holds job={}", JOB_NAME);
			return new ExecutionResult(ReconciliationOutcome.SKIPPED, null);
		}

		try {
			return executeReconciliationRun();
		}
		finally {
			releaseLease(lease.get());
		}
	}

	private ExecutionResult executeReconciliationRun() {
		UUID runId = requiresNewTransactions.execute((status) -> store.insertRunningRun());
		long startedAtNanos = System.nanoTime();
		try {
			SweepSummary summary = sweep();
			RunView completedRun = completeRun(runId, summary);
			Duration duration = Duration.ofNanos(System.nanoTime() - startedAtNanos);
			recordCompletedMetrics(summary, duration);
			log.info("Reconciliation completed runId={} duration={} checked={} mismatches={} repaired={} orphans={} "
					+ "outboxPending={} outboxStuck={} outboxFailed={}", runId, duration, summary.paymentsChecked(),
					summary.mismatches(), summary.repaired(), summary.orphanProjections(), summary.outboxPending(),
					summary.outboxStuck(), summary.outboxFailed());
			return new ExecutionResult(ReconciliationOutcome.COMPLETED, completedRun);
		}
		catch (RuntimeException ex) {
			requiresNewTransactions.executeWithoutResult((status) -> store.markRunFailed(runId, ex));
			Duration duration = Duration.ofNanos(System.nanoTime() - startedAtNanos);
			meterRegistry.counter(METRIC_RUNS, "result", "failed").increment();
			meterRegistry.timer(METRIC_DURATION, "result", "failed").record(duration);
			log.error("Reconciliation failed runId={}", runId, ex);
			throw ex;
		}
	}

	private SweepSummary sweep() {
		SweepSnapshot snapshot = captureConsistentSweepSnapshot();
		List<UUID> mismatchedPaymentIds = snapshot.mismatches().stream().map(ProjectionMismatch::paymentId).toList();
		long repaired = repairProjections(mismatchedPaymentIds);
		List<Finding> findings = assembleFindings(snapshot);
		SweepCounts counts = snapshot.counts();
		return new SweepSummary(counts.paymentsChecked(), snapshot.mismatches().size(), repaired,
				counts.orphanProjections(), counts.outboxPending(), counts.outboxStuck(), counts.outboxFailed(),
				findings);
	}

	private SweepSnapshot captureConsistentSweepSnapshot() {
		return repeatableReadTransactions.execute((status) -> {
			List<ProjectionMismatch> mismatches = store.findProjectionMismatches(properties.batchSize(),
					properties.driftGracePeriod());
			List<UUID> orphans = store.findOrphanProjectionIds(properties.batchSize());
			SweepCounts counts = store.fetchSweepCounts(properties.outboxStuckAfter());
			return new SweepSnapshot(mismatches, orphans, counts);
		});
	}

	private List<Finding> assembleFindings(SweepSnapshot snapshot) {
		List<Finding> findings = new ArrayList<>();
		snapshot.mismatches()
			.forEach((mismatch) -> findings.add(new Finding(mismatch.type(), mismatch.paymentId(),
					mismatch.expectedStatus(), mismatch.actualStatus(), mismatch.details())));
		for (UUID orphanPaymentId : snapshot.orphans()) {
			findings.add(new Finding(ReconciliationFindingType.ORPHAN_PROJECTION, orphanPaymentId, null, null,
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
		return findings;
	}

	private RunView completeRun(UUID runId, SweepSummary summary) {
		return requiresNewTransactions.execute((status) -> {
			RunView completedRun = store.markRunCompleted(runId, summary);
			store.insertFindingsBatch(runId, summary.findings());
			return completedRun;
		});
	}

	private void recordCompletedMetrics(SweepSummary summary, Duration duration) {
		meterRegistry.counter(METRIC_RUNS, "result", "completed").increment();
		meterRegistry.timer(METRIC_DURATION, "result", "completed").record(duration);
		meterRegistry.counter(METRIC_REPAIRED).increment(summary.repaired());
		summary.findings()
			.forEach((finding) -> meterRegistry.counter(METRIC_FINDINGS, "type", finding.type().name()).increment());
	}

	private void releaseLease(JobLease lease) {
		lease.release(() -> {
			meterRegistry.counter(METRIC_LEASE_EXPIRED).increment();
			log.warn("Reconciliation lease expired before completion job={} owner={}", JOB_NAME, lease.owner());
		}, (ex) -> log.warn("Could not release reconciliation lease owner={}", lease.owner(), ex));
	}

	private static TransactionTemplate repeatableReadReadOnlyTemplate(PlatformTransactionManager transactionManager) {
		TransactionTemplate template = new TransactionTemplate(transactionManager);
		template.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		template.setReadOnly(true);
		return template;
	}

	private static TransactionTemplate requiresNewTemplate(PlatformTransactionManager transactionManager) {
		TransactionTemplate template = new TransactionTemplate(transactionManager);
		template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		return template;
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

	private record SweepSnapshot(List<ProjectionMismatch> mismatches, List<UUID> orphans, SweepCounts counts) {
	}

	private record ExecutionResult(ReconciliationOutcome outcome, RunView run) {
	}

}
