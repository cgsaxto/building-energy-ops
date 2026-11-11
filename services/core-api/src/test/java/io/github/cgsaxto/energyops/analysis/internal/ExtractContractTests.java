package io.github.cgsaxto.energyops.analysis.internal;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** Java side of ADR-0021: the writer's columns and the validator's strictness match the shared contract. */
class ExtractContractTests {

	@Test
	void writerColumnsAreExactlyTheContractColumnsInOrder() {
		assertThat(ExtractBuilder.COLUMNS).containsExactlyElementsOf(Contracts.extractColumns());
	}

	@Test
	void manifestSchemaRejectsMalformedUuidsAndDates() {
		JsonNode bad = Contracts.JSON.readTree("""
				{"schema_version":1,"job_id":"not-a-uuid","kind":"DETECTION",
				 "building":{"code":"CRK-01","timezone":"Europe/Dublin"},
				 "training":{"from":"2026-02-30","to":"2026-10-02"},"evaluation":{"from":"2026-10-03","to":"2026-10-04"},
				 "parameters":{"rel_threshold":0.5,"abs_threshold_kwh":15,"min_hours_above":4,"min_consecutive_days":2,
				               "min_complete_share":0.9,"min_training_weeks":4},
				 "extract":{"object_key":"k","sha256":"%s","rows":1}}
				""".formatted("a".repeat(64)));

		assertThat(Contracts.validate(bad, "manifest.schema.json"))
			.extracting(e -> e.getInstanceLocation().toString())
			.contains("/job_id", "/training/from"); // JSON Pointer locations
	}
}
