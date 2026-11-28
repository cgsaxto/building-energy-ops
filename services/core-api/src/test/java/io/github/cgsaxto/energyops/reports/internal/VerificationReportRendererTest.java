package io.github.cgsaxto.energyops.reports.internal;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.imageio.ImageIO;

import io.github.cgsaxto.energyops.reports.internal.ReportModel.CaseFacts;
import io.github.cgsaxto.energyops.reports.internal.ReportModel.Day;
import io.github.cgsaxto.energyops.reports.internal.ReportModel.Result;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

class VerificationReportRendererTest {

	static final UUID VERIFICATION = UUID.fromString("0192a000-0000-7000-8000-0000000000aa");

	final VerificationReportRenderer renderer = new VerificationReportRenderer();

	/** Cork's story: recovered, an indicative saving from two fault days (docs/demo-scenario.md). */
	static ReportModel cork() {
		return new ReportModel(
				new CaseFacts("EN-2026-0001", "NON_WORKING_DAY_HIGH_USAGE", "HIGH", "CRK-01", "Cork, Lapps Quay",
						LocalDate.of(2026, 10, 3), "HVAC_SCHEDULE", null,
						"Restored the weekend setback; vendor to preserve schedules",
						Instant.parse("2026-10-08T13:10:00Z"), "Aoife Demo"),
				result("RECOVERED", "INDICATIVE", null, "683.297", null, null, "19303.1"),
				List.of(day("2026-10-03", "FAULT", "252.981", "60.534", "192.447", null),
						day("2026-10-04", "FAULT", "207.441", "60.160", "147.281", null),
						day("2026-10-10", "REPORTING", "60.096", "60.592", "-0.496", "170.360"),
						day("2026-10-11", "REPORTING", "59.631", "60.451", "-0.820", "170.684"),
						day("2026-10-17", "REPORTING", "58.825", "60.895", "-2.070", "171.934"),
						day("2026-10-18", "REPORTING", "60.459", "60.913", "-0.454", "170.318")),
				Instant.parse("2026-10-23T07:05:00Z"));
	}

	static Result result(String outcome, String savings, String reason, String avoided, String ciLow, String ciHigh,
			String annual) {
		boolean estimable = avoided != null;
		return new Result(VERIFICATION, LocalDate.of(2026, 8, 8), LocalDate.of(2026, 10, 2), LocalDate.of(2026, 10, 9),
				LocalDate.of(2026, 10, 22), Instant.parse("2026-10-23T07:00:00Z"), "towt-separate-0.6.0", outcome,
				savings, reason, 2, new BigDecimal("1.0"), false, new BigDecimal("0.081"), new BigDecimal("-0.002"),
				false, estimable ? new BigDecimal(avoided) : null, ciLow == null ? null : new BigDecimal(ciLow),
				ciHigh == null ? null : new BigDecimal(ciHigh), estimable ? new BigDecimal("170.82") : null,
				estimable ? new BigDecimal("170.8") : null, estimable ? 113 : null,
				annual == null ? null : new BigDecimal(annual), annual == null ? null : new BigDecimal("4825.78"),
				annual == null ? null : new BigDecimal("4825.8"));
	}

	static Day day(String date, String period, String actual, String expected, String excess, String avoided) {
		return new Day(LocalDate.parse(date), period, true, new BigDecimal(actual), new BigDecimal(expected),
				new BigDecimal(excess), avoided == null ? null : new BigDecimal(avoided));
	}

	static String text(byte[] pdf) throws IOException {
		try (PDDocument doc = Loader.loadPDF(pdf)) {
			return new PDFTextStripper().getText(doc).replaceAll("\\s+", " "); // lines wrap anywhere
		}
	}

	static int pages(byte[] pdf) throws IOException {
		try (PDDocument doc = Loader.loadPDF(pdf)) {
			return doc.getNumberOfPages();
		}
	}

	@Test
	void theReportSaysWhetherTheFixWorkedAndLabelsTheSaving() throws IOException {
		byte[] pdf = sample("cork-indicative", cork());

		String text = text(pdf);
		assertThat(text).contains("Did the fix work?", "EN-2026-0001", "High usage on non-working days",
				"CRK-01 Cork, Lapps Quay");
		assertThat(text).contains("Recovered", "Consumption after the fix is back within the normal range.",
				"Reporting period 9 Oct 2026 to 22 Oct 2026");
		assertThat(text).contains("Indicative saving", "Based on 2 fault days: a point estimate");
		assertThat(text).contains("683 kWh", "19,303 kWh", "€4,826");
		assertThat(text).doesNotContain("90 %:"); // no interval claimed for an indicative saving
		assertThat(text).contains("HVAC schedule", "Restored the weekend setback", "8 Oct 2026, 14:10 by Aoife Demo");
		assertThat(text).contains("Before the fix", "After the fix", "Sat 3 Oct 2026 Before the fix 253 60.5 192 —",
				"Sat 10 Oct 2026 After the fix 60.1 60.6 −0.5 170");
		assertThat(text).contains("fitted on 8 Aug 2026 to 2 Oct 2026", "CV(RMSE) of 8.1 %", "NMBE of −0.2 %", "113 days");
		assertThat(text).contains("verification " + VERIFICATION, "model towt-separate-0.6.0", "Page 1 of 2");
		// The six-day table isn't split: it starts on page 2, after the chart.
		assertThat(text.indexOf("Day by day")).isGreaterThan(text.indexOf("Page 1 of 2"));
	}

	@Test
	void anEstimatedSavingCarriesItsInterval() throws IOException {
		ReportModel cork = cork();
		ReportModel estimated = new ReportModel(cork.caseFacts(),
				result("RECOVERED", "ESTIMATED", null, "478.584", "459.116", "502.051", "12480"), cork.days(),
				cork.generatedAt());

		String text = text(sample("galway-estimated", estimated));

		assertThat(text).contains("Estimated saving", "90 %: 459–502 kWh", "calibrated on held-out");
		assertThat(text).doesNotContain("Indicative saving");
	}

	@Test
	void aFaultStillPresentClaimsNoSaving() throws IOException {
		ReportModel cork = cork();
		ReportModel notFixed = new ReportModel(cork.caseFacts(),
				result("NOT_RECOVERED", "NOT_ESTIMABLE", "FAULT_NOT_RECOVERED", null, null, null, null), cork.days(),
				cork.generatedAt());

		String text = text(sample("cork-not-recovered", notFixed));

		assertThat(text).contains("Not recovered", "The fault is still present.", "Saving not estimable",
				"Fault still present: no saving confirmed yet.");
		assertThat(text).contains("No saving is reported while the fault is still present");
		assertThat(text).doesNotContain("A year, if the fault had stayed", "kWh · €");
	}

	@Test
	void theSameModelGivesTheSameBytes() {
		assertThat(renderer.render(cork())).isEqualTo(renderer.render(cork()));
	}

	@Test
	void textTheFontCannotDrawBecomesAQuestionMarkInsteadOfFailing() throws IOException {
		ReportModel cork = cork();
		CaseFacts c = cork.caseFacts();
		ReportModel odd = new ReportModel(new CaseFacts(c.reference(), c.type(), c.severity(), c.buildingCode(),
				c.buildingName(), c.firstAffectedDay(), "OTHER", "Vendor 修好了 🙂", "Reset the BMS\twith a tab",
				c.resolvedAt(), "Ciarán"), cork.result(), cork.days(), cork.generatedAt());

		String text = text(renderer.render(odd));

		assertThat(text).contains("Vendor ??? ?", "Ciarán");
	}

	@Test
	void longTextAndManyDaysFlowOntoMorePages() throws IOException {
		ReportModel cork = cork();
		CaseFacts c = cork.caseFacts();
		List<Day> days = new ArrayList<>();
		for (int i = 0; i < 70; i++) {
			days.add(day(LocalDate.of(2026, 8, 1).plusDays(i).toString(), i < 20 ? "FAULT" : "REPORTING", "61.0",
					"60.0", "1.0", i < 20 ? null : "120.0"));
		}
		ReportModel long_ = new ReportModel(new CaseFacts(c.reference(), c.type(), c.severity(), c.buildingCode(),
				c.buildingName(), c.firstAffectedDay(), c.rootCause(), null,
				"A very long account of what was done. ".repeat(40), c.resolvedAt(), null), cork.result(), days,
				cork.generatedAt());

		assertThatNoException().isThrownBy(() -> renderer.render(long_));
		byte[] pdf = sample("long", long_);
		assertThat(pages(pdf)).isGreaterThanOrEqualTo(3);
		assertThat(text(pdf)).contains("Page 3 of");
		// A heading moves with its content: the chart's heading is on the chart's page, not stranded below the case.
		try (PDDocument doc = Loader.loadPDF(pdf)) {
			PDFTextStripper first = new PDFTextStripper();
			first.setStartPage(1);
			first.setEndPage(1);
			assertThat(first.getText(doc)).doesNotContain("Before and after the fix");
		}
	}

	@Test
	void niceStepsAreRoundNumbers() {
		assertThat(VerificationReportRenderer.niceStep(50.6)).isEqualTo(100);
		assertThat(VerificationReportRenderer.niceStep(42)).isEqualTo(50);
		assertThat(VerificationReportRenderer.niceStep(18)).isEqualTo(20);
		assertThat(VerificationReportRenderer.niceStep(2.2)).isEqualTo(2.5);
	}

	/** Renders; with -Dreport.samples=<dir> also writes the PDF and a PNG per page there, to look at. */
	private byte[] sample(String name, ReportModel model) throws IOException {
		byte[] pdf = renderer.render(model);
		String dir = System.getProperty("report.samples");
		if (dir != null) {
			Path out = Path.of(dir);
			Files.createDirectories(out);
			Files.write(out.resolve(name + ".pdf"), pdf);
			try (PDDocument doc = Loader.loadPDF(pdf)) {
				PDFRenderer png = new PDFRenderer(doc);
				for (int i = 0; i < doc.getNumberOfPages(); i++) {
					ImageIO.write(png.renderImageWithDPI(i, 110), "png", out.resolve(name + "-" + (i + 1) + ".png").toFile());
				}
			}
		}
		return pdf;
	}
}
