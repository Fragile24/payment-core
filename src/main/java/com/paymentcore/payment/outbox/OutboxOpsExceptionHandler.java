package com.paymentcore.payment.outbox;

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
public class OutboxOpsExceptionHandler {

	@ExceptionHandler(OutboxEventNotFoundException.class)
	ProblemDetail handleNotFound(OutboxEventNotFoundException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.NOT_FOUND, "OUTBOX_EVENT_NOT_FOUND", "Outbox event not found",
				ex.getMessage(), request);
	}

	@ExceptionHandler(OutboxStateException.class)
	ProblemDetail handleInvalidState(OutboxStateException ex, HttpServletRequest request) {
		ProblemDetail problem = ApiExceptionHandler.problem(HttpStatus.CONFLICT, "INVALID_OUTBOX_STATE",
				"Invalid outbox state transition", ex.getMessage(), request);
		problem.setProperty("currentStatus", ex.getCurrentStatus());
		problem.setProperty("targetStatus", ex.getTargetStatus());
		return problem;
	}

}
