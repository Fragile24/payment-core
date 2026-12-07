package com.paymentcore.payment.repository;

import com.paymentcore.payment.domain.PaymentAuditLog;
import com.paymentcore.payment.dto.PaymentResponse;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface PaymentAuditLogRepository extends JpaRepository<PaymentAuditLog, UUID> {

	@Query("""
			select new com.paymentcore.payment.dto.PaymentResponse$Audit(
				a.id, a.eventType, a.fromStatus, a.toStatus, a.details, a.createdAt)
			from PaymentAuditLog a
			where a.paymentId = :paymentId
			order by a.createdAt asc
			""")
	List<PaymentResponse.Audit> findAuditEntriesByPaymentId(@Param("paymentId") UUID paymentId);

}
