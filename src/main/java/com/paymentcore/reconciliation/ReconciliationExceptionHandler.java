package com.paymentcore.reconciliation;

import com.paymentcore.common.api.ApiExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ReconciliationExceptionHandler {

	@ExceptionHandler(ReconciliationRunNotFoundException.class)
	ProblemDetail handleRunNotFound(ReconciliationRunNotFoundException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.NOT_FOUND, "RECONCILIATION_RUN_NOT_FOUND",
				"Reconciliation run not found", ex.getMessage(), request);
	}

	@ExceptionHandler(ReconciliationLeaseHeldException.class)
	ProblemDetail handleLeaseHeld(ReconciliationLeaseHeldException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.CONFLICT, "RECONCILIATION_LEASE_HELD",
				"Reconciliation lease held", ex.getMessage(), request);
	}

}
