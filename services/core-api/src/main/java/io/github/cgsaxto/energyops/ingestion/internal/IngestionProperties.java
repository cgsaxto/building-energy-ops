package io.github.cgsaxto.energyops.ingestion.internal;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

/**
 * @param dropPrefix       where providers drop files; only top-level objects are scanned
 * @param archivePrefix    where every received file is kept (source of truth for re-processing)
 * @param failedPrefix     where failed files are copied for the energy manager to inspect
 * @param maxRejectedShare ADR-0009 threshold of counted rejections
 * @param maxAttempts      tries before a batch that keeps throwing is marked FAILED (ADR-0020)
 */
@Validated
@ConfigurationProperties("energyops.ingestion")
record IngestionProperties(
		@DefaultValue("meter-drop/") @NotBlank String dropPrefix,
		@DefaultValue("raw-archive/") @NotBlank String archivePrefix,
		@DefaultValue("meter-drop/failed/") @NotBlank String failedPrefix,
		@DefaultValue("0.05") @DecimalMin("0") @DecimalMax("1") BigDecimal maxRejectedShare,
		@DefaultValue("3") @Min(1) int maxAttempts,
		@DefaultValue("20MB") DataSize maxFileSize,
		@DefaultValue("1000") @Min(0) int maxRejectionsInReport) {
}
