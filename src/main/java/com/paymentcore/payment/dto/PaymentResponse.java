package com.paymentcore.payment.dto;

import com.paymentcore.payment.domain.Payment;
import com.paymentcore.payment.domain.PaymentAuditLog;
import com.paymentcore.payment.domain.PaymentStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentResponse(UUID id, PaymentStatus status, BigDecimal amount, String currency,
		String merchantReference, String description, long version, Instant createdAt, Instant updatedAt,
		Instant authorizedAt, Instant capturedAt, Instant refundedAt, Instant cancelledAt, Instant failedAt) {

	public static PaymentResponse from(Payment payment) {
		return new PaymentResponse(payment.getId(), payment.getStatus(), payment.getAmount(), payment.getCurrency(),
				payment.getMerchantReference(), payment.getDescription(), payment.getVersion(), payment.getCreatedAt(),
				payment.getUpdatedAt(), payment.getAuthorizedAt(), payment.getCapturedAt(), payment.getRefundedAt(),
				payment.getCancelledAt(), payment.getFailedAt());
	}

	public record Audit(UUID id, PaymentAuditLog.EventType eventType, PaymentStatus fromStatus, PaymentStatus toStatus,
			String details, Instant createdAt) {

		public static Audit from(PaymentAuditLog auditLog) {
			return new Audit(auditLog.getId(), auditLog.getEventType(), auditLog.getFromStatus(),
					auditLog.getToStatus(), auditLog.getDetails(), auditLog.getCreatedAt());
		}

	}

}
