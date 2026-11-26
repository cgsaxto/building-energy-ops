package io.github.cgsaxto.energyops.notification.internal;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.notification.internal.NotificationStore.Row;

/** Plain-text emails for a group of notification rows of one kind and one recipient. Pure. */
final class Mails {

	static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM uuuu", Locale.ENGLISH);

	record Mail(String to, String subject, String body) {
	}

	private Mails() {
	}

	static Mail render(List<Row> rows, String name, NotificationProperties properties) {
		Row first = rows.getFirst();
		JsonNode p = first.payload();
		StringBuilder body = new StringBuilder("Hello ").append(name == null ? "" : name).append(",\n\n");
		String subject = switch (first.kind()) {
			case "CASE_ASSIGNED" -> {
				body.append(rows.size() == 1 ? "A case has been assigned to you:\n\n"
						: rows.size() + " cases have been assigned to you:\n\n");
				for (Row row : rows) {
					JsonNode r = row.payload();
					body.append("- ").append(r.get("reference").asString()).append("  ");
					String type = label(r.get("type").asString());
					if (!type.isEmpty()) {
						body.append(type).append(", ");
					}
					body.append(r.get("severity").asString()).append(" severity");
					if (r.has("acknowledgeBy")) {
						body.append(". Acknowledge by ").append(day(r, "acknowledgeBy")).append(", resolve by ")
							.append(day(r, "resolveBy"));
					}
					body.append("\n  ").append(properties.linkTo(r.get("reference").asString())).append('\n');
				}
				yield rows.size() == 1
						? "[" + p.get("reference").asString() + "] " + capital(p.get("severity").asString()) + " case for "
								+ p.get("building").asString() + " assigned to you"
						: rows.size() + " cases for " + p.get("building").asString() + " assigned to you";
			}
			case "SLA_APPROACHING" -> {
				body.append("Case ").append(p.get("reference").asString()).append(" (").append(p.get("building").asString())
					.append(", ").append(p.get("severity").asString()).append(") must be ").append(verb(p))
					.append(" by ").append(day(p, "dueOn")).append(".\n\n")
					.append(properties.linkTo(p.get("reference").asString())).append('\n');
				yield "[" + p.get("reference").asString() + "] " + noun(p) + " due " + day(p, "dueOn");
			}
			case "SLA_BREACHED" -> {
				body.append("Case ").append(p.get("reference").asString()).append(" (").append(p.get("building").asString())
					.append(", ").append(p.get("severity").asString()).append(") should have been ").append(verb(p))
					.append(" by ").append(day(p, "dueOn")).append(".\n\n")
					.append(properties.linkTo(p.get("reference").asString())).append('\n');
				yield "[" + p.get("reference").asString() + "] " + noun(p) + " overdue since " + day(p, "dueOn");
			}
			case "VERIFICATION_DEFERRED" -> {
				String ref = p.get("reference").asString();
				body.append("Case ").append(ref).append(" (").append(p.get("building").asString()).append(", ")
					.append(label(p.get("type").asString())).append(") was resolved, but it won't be verified from the ")
					.append("meter readings.\n\n").append(p.get("reason").asString()).append("\n\n")
					.append(properties.linkTo(ref)).append('\n');
				yield "[" + ref + "] Resolved: verification deferred, close it as unverified after checking";
			}
			case "VERIFICATION_RESULT" -> {
				String ref = p.get("reference").asString();
				String outcome = p.get("outcome").asString();
				body.append("The verification of case ").append(ref).append(" (").append(p.get("building").asString())
					.append(") over ").append(day(p, "reportingFrom")).append(" to ").append(day(p, "reportingTo"))
					.append(" found: ").append(recovery(outcome, p.get("extension").asBoolean())).append("\n\n");
				if (p.has("previousOutcome")) {
					body.append("This replaces the earlier result (").append(p.get("previousOutcome").asString())
						.append("): readings in the period were revised.\n\n");
				}
				body
					.append(savings(p)).append('\n');
				if (p.get("lowConfidence").asBoolean()) {
					body.append("\nThe normal baseline doesn't meet ASHRAE Guideline 14, so treat the figures with care.\n");
				}
				body.append('\n').append(properties.linkTo(ref)).append('\n');
				yield "[" + ref + "] " + switch (outcome) {
					case "RECOVERED" -> "Verified: back to normal";
					case "INSUFFICIENT_DATA" -> "Verification: not enough data yet";
					default -> "Verification: not recovered, case reopened";
				};
			}
			case "IMPORT_FAILED" -> {
				body.append("The meter file ").append(p.get("filename").asString())
					.append(" was rejected as a whole and nothing from it was imported.\n\nReason: ")
					.append(p.get("reason").asString()).append("\nBatch: ").append(p.get("batchId").asString()).append('\n');
				yield "Import failed: " + p.get("filename").asString();
			}
			case "JOB_FAILED" -> {
				body.append("Analysis for ").append(p.get("building").asString())
					.append(" gave up after its retries, so no anomalies were looked for in that run.\n\nReason: ")
					.append(p.get("reason").asString()).append("\nJob: ").append(p.get("jobId").asString()).append('\n');
				yield "Analysis failed for " + p.get("building").asString();
			}
			default -> throw new IllegalArgumentException("Unknown notification kind " + first.kind());
		};
		body.append("\n-- \nBuilding Energy Ops\n");
		return new Mail(first.email(), subject, body.toString());
	}

	private static String recovery(String outcome, boolean extension) {
		return switch (outcome) {
			case "RECOVERED" -> "consumption is back to normal. The case is verified.";
			case "PARTIALLY_RECOVERED" -> "consumption improved but isn't back to normal. The case is reopened.";
			case "NOT_RECOVERED" -> "consumption isn't back to normal. The case is reopened.";
			case "WORSENED" -> "after adjusting for the weather, the excess is larger than before. The case is reopened.";
			default -> extension ? "too little complete data. The reporting period is extended by a week."
					: "too little complete data, and no extensions are left. The energy manager can close the case "
							+ "as unverified.";
		};
	}

	/** ADR-0014: savings are reported separately from recovery, and never claim more than the data supports. */
	private static String savings(JsonNode p) {
		String annual = p.has("annualKwh") ? " About " + p.get("annualKwh").asString() + " kWh a year"
				+ (p.has("annualEur") ? " (EUR " + p.get("annualEur").asString() + ")" : "")
				+ (p.has("annualKgCo2") ? ", " + p.get("annualKgCo2").asString() + " kg CO2" : "") + "." : "";
		return switch (p.get("savingsStatus").asString()) {
			case "ESTIMATED" -> "Estimated saving over the reporting period: " + p.get("avoidedKwh").asString()
					+ " kWh (90 % CI " + p.get("avoidedCiLowKwh").asString() + " to " + p.get("avoidedCiHighKwh").asString()
					+ ")." + annual;
			case "INDICATIVE" -> "Indicative saving, based on " + p.get("faultDays").asInt() + " fault day"
					+ (p.get("faultDays").asInt() == 1 ? "" : "s") + ": about " + p.get("avoidedKwh").asString()
					+ " kWh over the reporting period." + annual + " No confidence interval is claimed.";
			default -> switch (p.path("savingsReason").asString("")) {
				case "FAULT_NOT_RECOVERED" -> "Fault still present: no saving confirmed yet.";
				case "NOT_APPLICABLE" -> "Data-quality cases don't save energy, so no savings are estimated.";
				default -> "No savings estimate: the data doesn't support one.";
			};
		};
	}

	private static String verb(JsonNode p) {
		return p.get("sla").asString().equals("RESOLVE") ? "resolved" : "acknowledged";
	}

	private static String noun(JsonNode p) {
		return p.get("sla").asString().equals("RESOLVE") ? "Resolution" : "Acknowledgement";
	}

	private static String day(JsonNode p, String field) {
		return DAY.format(LocalDate.parse(p.get(field).asString()));
	}

	private static String label(String type) {
		return switch (type) {
			case "NON_WORKING_DAY_HIGH_USAGE" -> "High usage on non-working days";
			case "AFTER_HOURS_BASELOAD_CREEP" -> "Night-time base load creeping up";
			case "DATA_QUALITY" -> "Data quality";
			default -> type;
		};
	}

	private static String capital(String severity) {
		return severity.charAt(0) + severity.substring(1).toLowerCase(Locale.ROOT);
	}
}
