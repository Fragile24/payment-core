package com.paymentcore.payment.service;

import com.paymentcore.payment.domain.IdempotencyRecord;
import com.paymentcore.payment.domain.Payment;
import com.paymentcore.payment.domain.PaymentAction;
import com.paymentcore.payment.domain.PaymentAuditLog;
import com.paymentcore.payment.domain.PaymentStatus;
import com.paymentcore.payment.dto.CreatePaymentRequest;
import com.paymentcore.payment.dto.PaymentResponse;
import com.paymentcore.payment.event.MessagingProperties;
import com.paymentcore.payment.outbox.OutboxEvent;
import com.paymentcore.payment.outbox.OutboxEventRepository;
import com.paymentcore.payment.outbox.OutboxPublisher;
import com.paymentcore.payment.repository.IdempotencyRecordRepository;
import com.paymentcore.payment.repository.PaymentAuditLogRepository;
import com.paymentcore.payment.repository.PaymentRepository;
import com.paymentcore.payment.service.PaymentRequestNormalizer.Normalized;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class PaymentService {

	private static final int MAX_CREATE_ATTEMPTS = 2;

	private final PaymentRepository payments;

	private final PaymentAuditLogRepository auditLogs;

	private final IdempotencyRecordRepository idempotencyRecords;

	private final OutboxEventRepository outboxEvents;

	private final MessagingProperties messagingProperties;

	private final ApplicationEventPublisher events;

	private final JsonMapper jsonMapper;

	private final TransactionTemplate transactions;

	private final RedisIdempotencyCache idempotencyCache;

	private final PaymentMetrics metrics;

	public PaymentService(PaymentRepository payments, PaymentAuditLogRepository auditLogs,
			IdempotencyRecordRepository idempotencyRecords, OutboxEventRepository outboxEvents,
			MessagingProperties messagingProperties, ApplicationEventPublisher events, JsonMapper jsonMapper,
			TransactionTemplate transactions, RedisIdempotencyCache idempotencyCache, PaymentMetrics metrics) {
		this.payments = payments;
		this.auditLogs = auditLogs;
		this.idempotencyRecords = idempotencyRecords;
		this.outboxEvents = outboxEvents;
		this.messagingProperties = messagingProperties;
		this.events = events;
		this.jsonMapper = jsonMapper;
		this.transactions = transactions;
		this.idempotencyCache = idempotencyCache;
		this.metrics = metrics;
	}

	public CreationResult create(String idempotencyKey, CreatePaymentRequest request) {
		Normalized normalized = PaymentRequestNormalizer.normalize(idempotencyKey, request);
		Optional<CreationResult> cached = idempotencyCache.lookup(normalized);
		if (cached.isPresent()) {
			CreationResult result = cached.get();
			metrics.recordCreated(result.outcome());
			return result;
		}

		CreationResult result = createOrReplayHandlingInsertRace(normalized);
		idempotencyCache.put(normalized, result.payment());
		metrics.recordCreated(result.outcome());
		return result;
	}

	public TransitionResult transition(UUID paymentId, PaymentAction action) {
		TransitionResult result = transactions.execute((status) -> applyTransition(paymentId, action));
		metrics.recordTransition(action, result.outcome());
		return result;
	}

	@Transactional(readOnly = true)
	public PaymentResponse get(UUID paymentId) {
		return payments.findById(paymentId).map(PaymentResponse::from).orElseThrow(() -> new NotFoundException(paymentId));
	}

	@Transactional(readOnly = true)
	public Page<PaymentResponse> list(Pageable pageable) {
		return payments.findAll(pageable).map(PaymentResponse::from);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public List<PaymentResponse.Audit> getAuditTrail(UUID paymentId) {
		List<PaymentResponse.Audit> entries = auditLogs.findAuditEntriesByPaymentId(paymentId);
		if (!entries.isEmpty()) {
			return entries;
		}
		if (!payments.existsById(paymentId)) {
			throw new NotFoundException(paymentId);
		}
		return entries;
	}

	private CreationResult createOrReplayHandlingInsertRace(Normalized normalized) {
		for (int attempt = 1;; attempt++) {
			try {
				return transactions.execute((status) -> createOrReplay(normalized));
			}
			catch (DataIntegrityViolationException ex) {
				if (attempt == MAX_CREATE_ATTEMPTS) {
					throw ex;
				}
			}
		}
	}

	private CreationResult createOrReplay(Normalized request) {
		return replayIfAlreadyRecorded(request).orElseGet(() -> initiateAndRecordNewPayment(request));
	}

	private Optional<CreationResult> replayIfAlreadyRecorded(Normalized request) {
		return idempotencyRecords.findProjectedByIdempotencyKey(request.idempotencyKey()).map((existing) -> {
			if (!existing.getRequestHash().equals(request.requestHash())) {
				throw new IdempotencyConflictException(request.idempotencyKey());
			}
			PaymentResponse snapshot = readSnapshot(request.idempotencyKey(), existing.getResponseBody());
			return new CreationResult(snapshot, CreationOutcome.REPLAYED);
		});
	}

	private CreationResult initiateAndRecordNewPayment(Normalized request) {
		Payment payment = Payment.initiate(request.amount(), request.currency(), request.merchantReference(),
				request.description());
		persistParentPaymentBeforeChildren(payment);

		PaymentResponse response = PaymentResponse.from(payment);
		idempotencyRecords.save(IdempotencyRecord.completed(request.idempotencyKey(), request.requestHash(),
				payment.getId(), writeSnapshot(response)));
		writeTrail(
				PaymentAuditLog.record(payment.getId(), PaymentAuditLog.EventType.PAYMENT_CREATED, null,
						payment.getStatus(), "Payment initiated via API"),
				OutboxEvent.paymentCreated(payment, messagingProperties, jsonMapper));
		return new CreationResult(response, CreationOutcome.CREATED);
	}

	private void persistParentPaymentBeforeChildren(Payment payment) {
		payments.saveAndFlush(payment);
	}

	private TransitionResult applyTransition(UUID paymentId, PaymentAction action) {
		Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow(() -> new NotFoundException(paymentId));
		PaymentStatus previousStatus = payment.getStatus();
		Payment.TransitionOutcome outcome = payment.apply(action);
		if (outcome == Payment.TransitionOutcome.APPLIED) {
			payments.saveAndFlush(payment);
			writeTrail(
					PaymentAuditLog.record(payment.getId(), PaymentAuditLog.EventType.PAYMENT_STATUS_CHANGED,
							previousStatus, action.targetStatus(), "Payment " + action.auditLabel() + " via API"),
					OutboxEvent.paymentStatusChanged(payment, previousStatus, messagingProperties, jsonMapper));
		}
		return new TransitionResult(PaymentResponse.from(payment), outcome);
	}

	private void writeTrail(PaymentAuditLog auditLog, OutboxEvent outboxEvent) {
		auditLogs.save(auditLog);
		OutboxEvent saved = outboxEvents.save(outboxEvent);
		events.publishEvent(new OutboxPublisher.Created(saved.getId()));
	}

	private String writeSnapshot(PaymentResponse response) {
		try {
			return jsonMapper.writeValueAsString(response);
		}
		catch (JacksonException ex) {
			throw new IllegalStateException("Could not serialize idempotent payment response.", ex);
		}
	}

	private PaymentResponse readSnapshot(String idempotencyKey, String responseBody) {
		try {
			return jsonMapper.readValue(responseBody, PaymentResponse.class);
		}
		catch (JacksonException ex) {
			throw new IllegalStateException(
					"Could not deserialize idempotent payment response for key " + idempotencyKey, ex);
		}
	}

	public enum CreationOutcome {

		CREATED, REPLAYED

	}

	public record CreationResult(PaymentResponse payment, CreationOutcome outcome) {
	}

	public record TransitionResult(PaymentResponse payment, Payment.TransitionOutcome outcome) {
	}

	public static class NotFoundException extends RuntimeException {

		public NotFoundException(UUID paymentId) {
			super("Payment " + paymentId + " was not found.");
		}

	}

	public static class IdempotencyConflictException extends RuntimeException {

		public IdempotencyConflictException(String idempotencyKey) {
			super("Idempotency-Key '" + idempotencyKey + "' was already used with a different request payload.");
		}

	}

}
