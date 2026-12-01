package com.paymentcore.ledger;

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
public class PaymentProjectionExceptionHandler {

	@ExceptionHandler(PaymentProjectionNotFoundException.class)
	ProblemDetail handleNotFound(PaymentProjectionNotFoundException ex, HttpServletRequest request) {
		return ApiExceptionHandler.problem(HttpStatus.NOT_FOUND, "PAYMENT_PROJECTION_NOT_FOUND",
				"Payment projection not found", ex.getMessage(), request);
	}

}
