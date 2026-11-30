package io.github.cgsaxto.energyops;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.platform.MetricsRefresher;
import io.github.cgsaxto.energyops.verification.VerificationTestSupport;

import org.springframework.beans.factory.annotation.Autowired;

import software.amazon.awssdk.services.sqs.SqsAsyncClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * NFR-05 metrics on the management port: what Prometheus scrapes, without a token and never on the API's port.
 * Gauges are refreshed by calling the refreshers (tests run without the schedule).
 */
class MetricsIT extends VerificationTestSupport {

	@Autowired
	List<MetricsRefresher> refreshers;

	@Autowired
	SqsAsyncClient sqs;

	private String scrape() {
		refreshers.forEach(MetricsRefresher::refresh);
		var response = getManagement("/actuator/prometheus");
		assertThat(response.statusCode()).isEqualTo(200);
		return response.body();
	}

	/** The value of one series, e.g. {@code energyops_cases_open{...,sla_status="ON_TRACK"}}; -1 when absent. */
	private static double value(String scrape, String name, String label) {
		Matcher m = Pattern.compile("(?m)^" + Pattern.quote(name) + "\\{[^}]*" + Pattern.quote(label) + "[^}]*} (\\S+)$")
			.matcher(scrape);
		return m.find() ? Double.parseDouble(m.group(1)) : -1;
	}

	@Test
	void prometheusScrapesTheManagementPortWithoutATokenAndTheApiPortHasNone() {
		String scrape = scrape();

		assertThat(scrape).contains("application=\"core-api\"");
		for (String status : List.of("ON_TRACK", "DUE_SOON", "DUE_TODAY", "BREACHED", "NONE")) {
			assertThat(value(scrape, "energyops_cases_open", "sla_status=\"" + status + "\"")).isGreaterThanOrEqualTo(0);
		}
		assertThat(value(scrape, "energyops_sqs_queue_messages", "queue=\"analysis-requests\"")).isGreaterThanOrEqualTo(0);
		assertThat(value(scrape, "energyops_sqs_dlq_messages", "queue=\"analysis-requests-dlq\"")).isGreaterThanOrEqualTo(0);
		assertThat(value(scrape, "energyops_sqs_dlq_messages", "queue=\"analysis-results-dlq\"")).isGreaterThanOrEqualTo(0);
		assertThat(scrape).contains("energyops_analysis_jobs_queued", "energyops_analysis_jobs_stuck");
		assertThat(value(scrape, "energyops_analysis_job_duration_seconds_count", "kind=\"VERIFICATION\""))
			.isGreaterThanOrEqualTo(0);
		assertThat(scrape).contains("energyops_analysis_job_duration_seconds_bucket"); // a histogram, for quantiles
		assertThat(value(scrape, "energyops_import_batch_duration_seconds_count", "outcome=\"FAILED\""))
			.isGreaterThanOrEqualTo(0);

		assertThat(get("/actuator/prometheus", null).statusCode()).isEqualTo(404);
		assertThat(get("/actuator/prometheus", userToken("energy.manager")).statusCode()).isEqualTo(404);
	}

	private static double openCases(String scrape) {
		return List.of("ON_TRACK", "DUE_SOON", "DUE_TODAY", "BREACHED", "NONE").stream()
			.mapToDouble(status -> value(scrape, "energyops_cases_open", "sla_status=\"" + status + "\""))
			.sum();
	}

	@Test
	void anOpenCaseCountsByItsSlaStatus() throws Exception {
		double before = openCases(scrape());

		openCase("MTA-01", "10000001401");

		// Which status depends on today's date against its acknowledge-by date; it counts under exactly one.
		assertThat(openCases(scrape())).isEqualTo(before + 1);
	}

	@Test
	void anImportedDayIsTimedAndTheBuildingsDataHasALag() throws Exception {
		Fixture f = new Fixture(building("MTB-01", "10000001402"), "10000001402", null);
		double before = value(scrape(), "energyops_import_batch_duration_seconds_count", "outcome=\"COMPLETED\"");

		importDay(f, LocalDate.of(2026, 10, 5), 48);

		String scrape = scrape();
		assertThat(value(scrape, "energyops_import_batch_duration_seconds_count", "outcome=\"COMPLETED\""))
			.isEqualTo(before + 1);
		// The newest reading ends at 2026-10-06 00:00 Dublin; the lag is the time since, in seconds.
		assertThat(value(scrape, "energyops_import_lag_seconds", "building=\"MTB-01\"")).isGreaterThan(0);
	}

	@Test
	void aMessageInTheRequestQueueIsCountedWithoutTrippingDlqMetrics() throws Exception {
		String url = sqs.getQueueUrl(r -> r.queueName("analysis-requests")).get().queueUrl();
		double dlqBefore = value(scrape(), "energyops_sqs_dlq_messages", "queue=\"analysis-requests-dlq\"");
		sqs.sendMessage(r -> r.queueUrl(url).messageBody("{\"probe\":\"" + UUID.randomUUID() + "\"}")).get();
		try {
			String scrape = scrape();
			assertThat(value(scrape, "energyops_sqs_queue_messages", "queue=\"analysis-requests\"")).isGreaterThanOrEqualTo(1);
			assertThat(value(scrape, "energyops_sqs_dlq_messages", "queue=\"analysis-requests-dlq\"")).isEqualTo(dlqBefore);
		}
		finally {
			sqs.purgeQueue(r -> r.queueUrl(url)).get();
		}
	}

	@Test
	void aMessageInADeadLetterQueueIsCounted() throws Exception {
		String url = sqs.getQueueUrl(r -> r.queueName("analysis-results-dlq")).get().queueUrl();
		sqs.sendMessage(r -> r.queueUrl(url).messageBody("{\"poison\":\"" + UUID.randomUUID() + "\"}")).get();
		try {
			assertThat(value(scrape(), "energyops_sqs_dlq_messages", "queue=\"analysis-results-dlq\"")).isGreaterThanOrEqualTo(1);
		}
		finally {
			sqs.purgeQueue(r -> r.queueUrl(url)).get();
		}
	}

}
