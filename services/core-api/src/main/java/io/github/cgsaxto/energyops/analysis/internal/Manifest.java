package io.github.cgsaxto.energyops.analysis.internal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import io.github.cgsaxto.energyops.analysis.VerificationJobs;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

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

	/** manifest.json of a VERIFICATION job (contracts/analysis/verification-manifest.schema.json). */
	static byte[] verification(JsonMapper json, UUID jobId, String buildingCode, VerificationJobs.Spec spec,
			VerificationProperties properties, String extractKey, ExtractBuilder.Extract extract) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("schema_version", SCHEMA_VERSION);
		m.put("job_id", jobId.toString());
		m.put("kind", "VERIFICATION");
		m.put("building", pair("code", buildingCode, "timezone", "Europe/Dublin"));
		m.put("case", pair("reference", spec.caseReference(), "type", spec.caseType()));
		m.put("training", pair("from", spec.trainingFrom().toString(), "to", spec.trainingTo().toString()));
		m.put("fault", pair("from", spec.faultFrom().toString(), "to",
				DublinTime.localDate(spec.resolvedAt()).toString()));
		m.put("resolved_at", spec.resolvedAt().toString());
		m.put("reporting", pair("from", spec.reportingFrom().toString(), "to", spec.reportingTo().toString()));
		m.put("parameters", verificationParameters(properties, spec.seed()));
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("object_key", extractKey);
		e.put("sha256", extract.sha256());
		e.put("rows", extract.rows());
		m.put("extract", e);
		return json.writerWithDefaultPrettyPrinter().writeValueAsBytes(m);
	}

	static Map<String, Object> verificationParameters(VerificationProperties p, long seed) {
		Map<String, Object> parameters = new LinkedHashMap<>();
		parameters.put("min_training_weeks", p.minTrainingWeeks());
		parameters.put("min_complete_share", p.minCompleteShare());
		parameters.put("abs_threshold_kwh", p.absThresholdKwh());
		parameters.put("recovered_band_share", p.recoveredBandShare());
		parameters.put("recovered_rel_excess", p.recoveredRelExcess());
		parameters.put("partial_rel_excess", p.partialRelExcess());
		parameters.put("min_reporting_days", p.minReportingDays());
		parameters.put("estimated_min_fault_days", p.estimatedMinFaultDays());
		parameters.put("estimated_min_fault_weeks", p.estimatedMinFaultWeeks());
		parameters.put("estimated_max_estimated_share", p.estimatedMaxEstimatedShare());
		parameters.put("temperature_term_min_fault_days", p.temperatureTermMinFaultDays());
		parameters.put("bootstrap_iterations", p.bootstrapIterations());
		parameters.put("seed", seed);
		parameters.put("naive_window_days", p.naiveWindowDays());
		parameters.put("ci_scale", p.ciScale());
		return parameters;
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
		parameters.put("creep_weeks", p.creepWeeks());
		parameters.put("creep_min_rise", p.creepMinRise());
		parameters.put("creep_max_step_share", p.creepMaxStepShare());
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
