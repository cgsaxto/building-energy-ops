package io.github.cgsaxto.energyops.analysis.internal;

import java.util.Optional;

import io.awspring.cloud.sqs.annotation.SqsListener;

import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Consumes {@code analysis-results}. The message is acknowledged (deleted) only when this method returns
 * normally: after the result was applied, or recognised as already applied. Exceptions leave it on the queue for
 * redelivery; invalid results end up in the DLQ after its maximum receives.
 */
@Component
class AnalysisResultListener {

	private final AnalysisResultService results;

	private final AnalysisFaults faults;

	AnalysisResultListener(AnalysisResultService results, Optional<AnalysisFaults> faults) {
		this.results = results;
		this.faults = faults.orElse(AnalysisFaults.NONE);
	}

	@SqsListener(value = "${energyops.analysis.pipeline.result-queue:analysis-results}",
			messageVisibilitySeconds = "${energyops.analysis.pipeline.result-visibility-seconds:60}")
	void on(String body) {
		AnalysisResultService.Completion completion = results.parse(body);
		// Every log line while applying it carries the job, as the worker's lines for the same job do (NFR-05).
		try (MDC.MDCCloseable _ = MDC.putCloseable("job.id", completion.jobId().toString())) {
			results.apply(completion);
			faults.afterResultCommitted(completion.jobId());
		}
	}
}
