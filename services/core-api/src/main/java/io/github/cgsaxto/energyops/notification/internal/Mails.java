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
			case "DATA_QUALITY" -> "Data quality";
			default -> type;
		};
	}

	private static String capital(String severity) {
		return severity.charAt(0) + severity.substring(1).toLowerCase(Locale.ROOT);
	}
}
