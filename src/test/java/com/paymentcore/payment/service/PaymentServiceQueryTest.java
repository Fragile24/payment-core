package com.paymentcore.payment.service;

import com.paymentcore.payment.domain.PaymentAuditLog;
import com.paymentcore.payment.domain.PaymentStatus;
import com.paymentcore.payment.dto.PaymentResponse;
import com.paymentcore.payment.event.MessagingProperties;
import com.paymentcore.payment.outbox.OutboxEventRepository;
import com.paymentcore.payment.repository.IdempotencyRecordRepository;
import com.paymentcore.payment.repository.PaymentAuditLogRepository;
import com.paymentcore.payment.repository.PaymentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentServiceQueryTest {

	@Test
	void getAuditTrailSkipsExistenceQueryWhenAuditRowsExist() {
		PaymentRepository payments = mock(PaymentRepository.class);
		PaymentAuditLogRepository auditLogs = mock(PaymentAuditLogRepository.class);
		UUID paymentId = UUID.randomUUID();
		PaymentResponse.Audit entry = new PaymentResponse.Audit(UUID.randomUUID(),
				PaymentAuditLog.EventType.PAYMENT_CREATED, null, PaymentStatus.INITIATED, "created", Instant.now());
		when(auditLogs.findAuditEntriesByPaymentId(paymentId)).thenReturn(List.of(entry));

		PaymentService service = new PaymentService(payments, auditLogs, mock(IdempotencyRecordRepository.class),
				mock(OutboxEventRepository.class), mock(MessagingProperties.class),
				mock(ApplicationEventPublisher.class), JsonMapper.builder().build(), mock(TransactionTemplate.class),
				mock(RedisIdempotencyCache.class), mock(PaymentMetrics.class));

		List<PaymentResponse.Audit> result = service.getAuditTrail(paymentId);

		assertThat(result).containsExactly(entry);
		verify(payments, never()).existsById(paymentId);
	}

	@Test
	void getAuditTrailChecksPaymentExistenceWhenNoAuditRowsAreReturned() {
		PaymentRepository payments = mock(PaymentRepository.class);
		PaymentAuditLogRepository auditLogs = mock(PaymentAuditLogRepository.class);
		UUID paymentId = UUID.randomUUID();
		when(auditLogs.findAuditEntriesByPaymentId(paymentId)).thenReturn(List.of());
		when(payments.existsById(paymentId)).thenReturn(false);

		PaymentService service = new PaymentService(payments, auditLogs, mock(IdempotencyRecordRepository.class),
				mock(OutboxEventRepository.class), mock(MessagingProperties.class),
				mock(ApplicationEventPublisher.class), JsonMapper.builder().build(), mock(TransactionTemplate.class),
				mock(RedisIdempotencyCache.class), mock(PaymentMetrics.class));

		assertThatThrownBy(() -> service.getAuditTrail(paymentId)).isInstanceOf(PaymentService.NotFoundException.class);
		verify(payments).existsById(paymentId);
	}

}
