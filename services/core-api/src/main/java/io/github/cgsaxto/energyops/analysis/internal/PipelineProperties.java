package io.github.cgsaxto.energyops.analysis.internal;

import java.time.Duration;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Job pipeline settings (ADR-0005, ADR-0017).
 *
 * @param watchdogTimeout a QUEUED job not completed this long after its last request is requested again
 * @param maxAttempts     requests per job before it is marked FAILED
 */
@Validated
@ConfigurationProperties("energyops.analysis.pipeline")
record PipelineProperties(
		@DefaultValue("analysis-requests") @NotBlank String requestQueue,
		@DefaultValue("analysis-results") @NotBlank String resultQueue,
		@DefaultValue("PT60M") @NotNull Duration watchdogTimeout,
		@DefaultValue("3") @Min(1) int maxAttempts) {
}
