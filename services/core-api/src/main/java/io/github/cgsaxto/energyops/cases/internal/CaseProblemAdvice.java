package io.github.cgsaxto.energyops.cases.internal;

import io.github.cgsaxto.energyops.cases.domain.CaseRuleViolation;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** RFC 9457 answers for the case API's own failures (NFR-07). */
@RestControllerAdvice(assignableTypes = CaseController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class CaseProblemAdvice {

	@ExceptionHandler(CaseRuleViolation.class)
	ProblemDetail ruleViolation(CaseRuleViolation e) {
		HttpStatus status = switch (e.kind()) {
			case ILLEGAL_TRANSITION -> HttpStatus.CONFLICT;
			case FORBIDDEN -> HttpStatus.FORBIDDEN;
			case INVALID_INPUT -> HttpStatus.BAD_REQUEST;
		};
		return ProblemDetail.forStatusAndDetail(status, e.getMessage());
	}

	@ExceptionHandler(StaleCaseException.class)
	ProblemDetail stale(StaleCaseException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.PRECONDITION_FAILED, e.getMessage());
	}

	@ExceptionHandler(CaseController.PreconditionRequiredException.class)
	ProblemDetail preconditionRequired(CaseController.PreconditionRequiredException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.PRECONDITION_REQUIRED, e.getMessage());
	}
}
