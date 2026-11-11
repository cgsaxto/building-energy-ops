package io.github.cgsaxto.energyops.analysis.internal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.analysis.internal.DetectionWindows.Window;

/** manifest.json (contracts/analysis/manifest.schema.json), with a fixed field order for readable diffs. */
final class Manifest {

	static final int SCHEMA_VERSION = 1;

	private Manifest() {
	}

	static byte[] detection(JsonMapper json, UUID jobId, String buildingCode, Window training, Window evaluation,
			AnalysisProperties properties, String extractKey, ExtractBuilder.Extract extract) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("schema_version", SCHEMA_VERSION);
		m.put("job_id", jobId.toString());
		m.put("kind", "DETECTION");
		m.put("building", pair("code", buildingCode, "timezone", "Europe/Dublin"));
		m.put("training", range(training));
		m.put("evaluation", range(evaluation));
		m.put("parameters", parameters(properties));
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("object_key", extractKey);
		e.put("sha256", extract.sha256());
		e.put("rows", extract.rows());
		m.put("extract", e);
		return json.writerWithDefaultPrettyPrinter().writeValueAsBytes(m);
	}

	/** The detection parameters, as sent in the manifest and stored on the job. */
	static Map<String, Object> parameters(AnalysisProperties p) {
		Map<String, Object> parameters = new LinkedHashMap<>();
		parameters.put("rel_threshold", p.relThreshold());
		parameters.put("abs_threshold_kwh", p.absThresholdKwh());
		parameters.put("min_hours_above", p.minHoursAbove());
		parameters.put("min_consecutive_days", p.minConsecutiveDays());
		parameters.put("min_complete_share", p.minCompleteShare());
		parameters.put("min_training_weeks", p.minTrainingWeeks());
		return parameters;
	}

	private static Map<String, Object> range(Window window) {
		return pair("from", window.from().toString(), "to", window.to().toString());
	}

	private static Map<String, Object> pair(String k1, Object v1, String k2, Object v2) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put(k1, v1);
		m.put(k2, v2);
		return m;
	}
}
