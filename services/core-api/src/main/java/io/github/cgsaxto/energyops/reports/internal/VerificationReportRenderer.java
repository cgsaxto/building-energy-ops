package io.github.cgsaxto.energyops.reports.internal;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import io.github.cgsaxto.energyops.reports.internal.ReportModel.CaseFacts;
import io.github.cgsaxto.energyops.reports.internal.ReportModel.Day;
import io.github.cgsaxto.energyops.reports.internal.ReportModel.Result;

import org.apache.pdfbox.pdmodel.PDDocumentInformation;

import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.CRITICAL;
import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.GOOD;
import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.GRID;
import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.INK;
import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.LINE;
import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.MARGIN;
import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.MUTED;
import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.SERIES;
import static io.github.cgsaxto.energyops.reports.internal.PdfCanvas.WARNING;

/**
 * Renders a verification report (VER-07) as an A4 PDF: the verdict (recovery and the saving with its label,
 * ADR-0014), the case, a before/after chart of the days the verification judged, the days as a table, and how
 * the figures were worked out. Wording follows the console's. Pure: the same model gives the same bytes.
 */
final class VerificationReportRenderer {

	private static final Locale IE = Locale.forLanguageTag("en-IE");

	private static final ZoneId DUBLIN = ZoneId.of("Europe/Dublin");

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", IE);

	private static final DateTimeFormatter WEEKDAY = DateTimeFormatter.ofPattern("EEE d MMM", IE);

	private static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", IE);

	private static final float CHART_HEIGHT = 190;

	private static final Color SERIES_INCOMPLETE = new Color(0x9dc4f1);

	record Outcome(String label, Color color, String meaning) {
	}

	static final Map<String, Outcome> RECOVERY = Map.of(
			"RECOVERED", new Outcome("Recovered", GOOD, "Consumption after the fix is back within the normal range."),
			"PARTIALLY_RECOVERED", new Outcome("Partly recovered", WARNING,
					"The excess has at least halved, but consumption isn't back to normal."),
			"NOT_RECOVERED", new Outcome("Not recovered", CRITICAL, "The fault is still present."),
			"WORSENED", new Outcome("Worse", CRITICAL, "Consumption is higher than during the fault."),
			"INSUFFICIENT_DATA", new Outcome("Not enough data", MUTED,
					"Too few complete days after the fix to judge; the reporting period is extended."));

	static final Map<String, String> SAVINGS_REASON = Map.of(
			"FAULT_NOT_RECOVERED", "Fault still present: no saving confirmed yet.",
			"NO_VALID_BASELINE", "No valid normal baseline for this building yet.",
			"NO_FAULT_DAYS", "No complete fault days to compare against.",
			"INSUFFICIENT_DATA", "Not enough data after the fix.");

	/** Why no saving is reported, as the method section says it. */
	static final Map<String, String> NO_SAVING = Map.of(
			"FAULT_NOT_RECOVERED", "No saving is reported while the fault is still present: a saving needs the fault to "
					+ "have gone.",
			"NO_VALID_BASELINE", "No saving is reported: the building has no valid normal baseline yet, too little "
					+ "history or a baseline that fails the ASHRAE Guideline 14 fit criteria.",
			"NO_FAULT_DAYS", "No saving is reported: there were no complete fault days to measure the fault by.",
			"INSUFFICIENT_DATA", "No saving is reported: there weren't enough complete days after the fix.");

	static final Map<String, String> CASE_TYPE = Map.of(
			"NON_WORKING_DAY_HIGH_USAGE", "High usage on non-working days",
			"AFTER_HOURS_BASELOAD_CREEP", "Night-time base load creeping up",
			"DATA_QUALITY", "Meter data quality");

	static final Map<String, String> ROOT_CAUSE = Map.of(
			"HVAC_SCHEDULE", "HVAC schedule", "HVAC_FAULT", "HVAC fault", "LIGHTING_SCHEDULE", "Lighting schedule",
			"EQUIPMENT_LEFT_ON", "Equipment left on", "OCCUPANCY_CHANGE", "Occupancy change", "METER_OR_DATA",
			"Meter or data", "OTHER", "Other");

	byte[] render(ReportModel m) {
		CaseFacts c = m.caseFacts();
		Result r = m.result();
		try (PdfCanvas pdf = new PdfCanvas()) {
			info(pdf, m);
			header(pdf, m);
			verdict(pdf, r);
			caseFacts(pdf, c);
			if (!m.days().isEmpty()) {
				section(pdf, "Before and after the fix", CHART_HEIGHT + 20);
				chart(pdf, m.days());
				// A table that fits on one page is kept together; a longer one starts with at least a few rows.
				float table = 16 * (m.days().size() + 1) + 6;
				float page = PdfCanvas.SIZE.getHeight() - PdfCanvas.MARGIN - PdfCanvas.BOTTOM - 40;
				section(pdf, "Day by day", table < page ? table : 16 * 4);
				table(pdf, m.days());
			}
			section(pdf, "How this was worked out", 60);
			method(pdf, r);
			pdf.footers(c.reference() + " · verification " + r.verificationId() + " · model "
					+ (r.modelVersion() == null ? "unknown" : r.modelVersion()));
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			pdf.doc.save(out);
			return out.toByteArray();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Fixed metadata and document id, so rendering the same model twice gives identical bytes. */
	private static void info(PdfCanvas pdf, ReportModel m) {
		PDDocumentInformation info = pdf.doc.getDocumentInformation();
		info.setTitle("Verification report " + m.caseFacts().reference());
		info.setSubject(CASE_TYPE.getOrDefault(m.caseFacts().type(), m.caseFacts().type()) + " at "
				+ m.caseFacts().buildingCode());
		info.setAuthor("Building Energy Ops");
		info.setCreator("Building Energy Ops");
		Calendar created = new GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT);
		created.setTimeInMillis(m.generatedAt().toEpochMilli());
		info.setCreationDate(created);
		pdf.doc.setDocumentId(m.result().verificationId().getMostSignificantBits());
	}

	private static void header(PdfCanvas pdf, ReportModel m) {
		CaseFacts c = m.caseFacts();
		pdf.text(MARGIN, pdf.y - 8, pdf.bold, 9, MUTED, "Building Energy Ops · Verification report");
		pdf.textRight(PdfCanvas.SIZE.getWidth() - MARGIN, pdf.y - 8, pdf.regular, 9, MUTED,
				"Generated " + at(m.generatedAt()));
		pdf.y -= 40;
		pdf.text(MARGIN, pdf.y, pdf.bold, 22, INK, "Did the fix work?");
		pdf.y -= 22;
		pdf.text(MARGIN, pdf.y, pdf.regular, 12, MUTED,
				c.reference() + " · " + CASE_TYPE.getOrDefault(c.type(), c.type()) + " · " + c.buildingCode() + " "
						+ c.buildingName());
		pdf.y -= 26;
	}

	private void verdict(PdfCanvas pdf, Result r) {
		Outcome o = RECOVERY.getOrDefault(r.recoveryOutcome(),
				new Outcome(String.valueOf(r.recoveryOutcome()), MUTED, ""));
		float top = pdf.y;
		float x = MARGIN + 18;
		float inner = PdfCanvas.width() - 30;
		pdf.y -= 26;
		icon(pdf, x + 7, pdf.y + 5, r.recoveryOutcome(), o.color());
		pdf.text(x + 22, pdf.y, pdf.bold, 16, INK, o.label());
		pdf.y -= 6;
		pdf.paragraph(x, inner, pdf.regular, 10.5f, INK, o.meaning() + " Reporting period "
				+ day(r.reportingFrom()) + " to " + day(r.reportingTo()) + "; verified " + at(r.completedAt()) + ".");
		pdf.y -= 8;
		savings(pdf, r, x, inner);
		pdf.y -= 14;
		pdf.strokeRect(MARGIN, pdf.y, PdfCanvas.width(), top - pdf.y, LINE, 0.75f);
		pdf.fillRect(MARGIN, pdf.y, 4, top - pdf.y, o.color());
		pdf.y -= 10;
	}

	/** Status icons drawn as lines: the font has no check or cross. */
	private static void icon(PdfCanvas pdf, float cx, float cy, String outcome, Color color) {
		switch (String.valueOf(outcome)) {
			case "RECOVERED" -> {
				pdf.line(cx - 6, cy, cx - 2, cy - 5, color, 2.2f);
				pdf.line(cx - 2, cy - 5, cx + 6, cy + 5, color, 2.2f);
			}
			case "NOT_RECOVERED", "WORSENED" -> {
				pdf.line(cx - 5, cy - 5, cx + 5, cy + 5, color, 2.2f);
				pdf.line(cx - 5, cy + 5, cx + 5, cy - 5, color, 2.2f);
			}
			case "PARTIALLY_RECOVERED" -> {
				pdf.line(cx, cy + 6, cx, cy - 2, color, 2.4f);
				pdf.line(cx, cy - 6, cx, cy - 6.2f, color, 2.6f);
			}
			default -> pdf.line(cx - 6, cy, cx + 6, cy, color, 2.2f);
		}
	}

	private void savings(PdfCanvas pdf, Result r, float x, float inner) {
		String status = String.valueOf(r.savingsStatus());
		String chip = switch (status) {
			case "ESTIMATED" -> "Estimated saving";
			case "INDICATIVE" -> "Indicative saving";
			default -> "Saving not estimable";
		};
		String explanation = switch (status) {
			case "ESTIMATED" -> "Enough fault days to estimate the saving with a 90 % interval.";
			case "INDICATIVE" -> "Based on " + (r.faultDaysUsed() == null ? "a few" : r.faultDaysUsed()) + " fault "
					+ (Integer.valueOf(1).equals(r.faultDaysUsed()) ? "day" : "days")
					+ ": a point estimate, too little to claim an interval.";
			default -> SAVINGS_REASON.getOrDefault(String.valueOf(r.savingsReason()), String.valueOf(r.savingsReason()));
		};
		float chipWidth = pdf.textWidth(pdf.bold, 9, chip) + 14;
		pdf.y -= 18;
		pdf.strokeRect(x, pdf.y - 4, chipWidth, 15, INK, 0.75f);
		pdf.text(x + 7, pdf.y, pdf.bold, 9, INK, chip);
		List<String> lines = pdf.wrap(pdf.regular, 10.5f, explanation, inner - chipWidth - 8);
		for (int i = 0; i < lines.size(); i++) {
			pdf.text(x + chipWidth + 8, pdf.y - i * 14.7f, pdf.regular, 10.5f, INK, lines.get(i));
		}
		pdf.y -= (lines.size() - 1) * 14.7f;
		if (!"ESTIMATED".equals(status) && !"INDICATIVE".equals(status)) {
			return;
		}
		pdf.y -= 34;
		float col = x + 200;
		pdf.text(x, pdf.y + 12, pdf.regular, 8.5f, MUTED, "Avoided over the reporting period");
		pdf.text(col, pdf.y + 12, pdf.regular, 8.5f, MUTED, "A year, if the fault had stayed");
		pdf.y -= 6;
		String avoided = kwh(r.avoidedKwh());
		pdf.text(x, pdf.y, pdf.bold, 15, INK, avoided);
		if ("ESTIMATED".equals(status) && r.avoidedCiLowKwh() != null && r.avoidedCiHighKwh() != null) {
			pdf.text(x + pdf.textWidth(pdf.bold, 15, avoided) + 6, pdf.y, pdf.regular, 9.5f, MUTED,
					"(90 %: " + number(r.avoidedCiLowKwh()) + "–" + kwh(r.avoidedCiHighKwh()) + ")");
		}
		String annual = kwh(r.annualKwh());
		pdf.text(col, pdf.y, pdf.bold, 15, INK, annual);
		float after = col + pdf.textWidth(pdf.bold, 15, annual) + 6;
		String eur = r.annualEur() == null ? "" : "· " + eur(r.annualEur()) + " · ";
		pdf.text(after, pdf.y, pdf.regular, 9.5f, MUTED, eur + (r.annualKgCo2() == null ? "" : number(r.annualKgCo2())));
		if (r.annualKgCo2() != null) {
			float w = pdf.textWidth(pdf.regular, 9.5f, eur + number(r.annualKgCo2()) + " ");
			pdf.co2(after + w, pdf.y, pdf.regular, 9.5f, MUTED);
		}
	}

	/** A section heading, on a new page unless {@code following} points of its content still fit below it. */
	private static void section(PdfCanvas pdf, String title, float following) {
		pdf.ensure(34 + following);
		pdf.y -= 28;
		pdf.text(MARGIN, pdf.y, pdf.bold, 13, INK, title);
		pdf.y -= 6;
	}

	private void caseFacts(PdfCanvas pdf, CaseFacts c) {
		section(pdf, "The case", 60);
		List<String[]> rows = new ArrayList<>();
		rows.add(new String[] { "Building", c.buildingCode() + " " + c.buildingName() });
		rows.add(new String[] { "Fault from", day(c.firstAffectedDay()) + " · " + sentence(c.severity()) + " severity" });
		if (c.rootCause() != null) {
			rows.add(new String[] { "Root cause", ROOT_CAUSE.getOrDefault(c.rootCause(), sentence(c.rootCause()))
					+ (c.rootCauseNote() == null || c.rootCauseNote().isBlank() ? "" : ": " + c.rootCauseNote()) });
		}
		if (c.actionTaken() != null) {
			rows.add(new String[] { "Action taken", c.actionTaken() });
		}
		if (c.resolvedAt() != null) {
			rows.add(new String[] { "Resolved", at(c.resolvedAt()) + (c.resolvedBy() == null ? "" : " by " + c.resolvedBy()) });
		}
		float valueX = MARGIN + 100;
		for (String[] row : rows) {
			float before = pdf.y;
			pdf.paragraph(valueX, PdfCanvas.width() - 100, pdf.regular, 10.5f, INK, row[1]);
			pdf.text(MARGIN, before - 14.7f + 3.15f, pdf.regular, 9, MUTED, row[0]);
			pdf.y -= 3;
		}
	}

	/**
	 * Each judged day as a column of actual with a tick at the normal baseline, fault days then the reporting period,
	 * one empty slot apart (as in the console's chart).
	 */
	private void chart(PdfCanvas pdf, List<Day> days) {
		float height = CHART_HEIGHT;
		List<Day> fault = days.stream().filter(d -> "FAULT".equals(d.period())).toList();
		List<Day> reporting = days.stream().filter(d -> "REPORTING".equals(d.period())).toList();
		List<Day> ordered = new ArrayList<>(fault);
		ordered.addAll(reporting);
		int gap = !fault.isEmpty() && !reporting.isEmpty() ? 1 : 0;
		int slots = fault.size() + gap + reporting.size();

		float left = MARGIN + 36;
		float right = MARGIN + PdfCanvas.width();
		float top = pdf.y - 46;
		float base = pdf.y - height;
		float step = (right - left) / Math.max(slots, 1);
		float bar = Math.min(18, step * 0.55f);
		double max = ordered.stream()
			.flatMap(d -> java.util.stream.Stream.of(d.actualKwh(), d.expectedKwh()))
			.filter(java.util.Objects::nonNull)
			.mapToDouble(BigDecimal::doubleValue)
			.max()
			.orElse(1);
		double tick = niceStep(max / 5);
		double ceiling = Math.ceil(max / tick) * tick;
		java.util.function.DoubleUnaryOperator yOf = v -> base + (top - base) * v / ceiling;

		// legend
		pdf.fillRect(MARGIN, pdf.y - 13, 9, 9, SERIES);
		pdf.text(MARGIN + 13, pdf.y - 12, pdf.regular, 9, MUTED, "Actual");
		pdf.line(MARGIN + 60, pdf.y - 8.5f, MARGIN + 72, pdf.y - 8.5f, MUTED, 2);
		pdf.text(MARGIN + 76, pdf.y - 12, pdf.regular, 9, MUTED,
				"Normal baseline (what the building uses without the fault)");

		for (double t = 0; t <= ceiling + 1e-9; t += tick) {
			float yy = (float) yOf.applyAsDouble(t);
			pdf.rule(left, right, yy, t == 0 ? LINE : GRID, 0.6f);
			pdf.textRight(left - 6, yy - 3, pdf.regular, 8, MUTED, number(BigDecimal.valueOf(t)));
		}
		pdf.text(MARGIN, top + 10, pdf.regular, 8, MUTED, "kWh");

		String[][] groups = { { "Before the fix", " · fault days" }, { "After the fix", " · reporting period" } };
		int[][] spans = { { 0, fault.size() - 1 }, { fault.size(), ordered.size() - 1 } };
		for (int g = 0; g < 2; g++) {
			if (spans[g][1] < spans[g][0]) {
				continue;
			}
			float x0 = left + slot(spans[g][0], fault.size(), gap) * step;
			float x1 = left + (slot(spans[g][1], fault.size(), gap) + 1) * step;
			pdf.text(x0 + 2, top + 10, pdf.bold, 9, INK, groups[g][0]);
			pdf.text(x0 + 2 + pdf.textWidth(pdf.bold, 9, groups[g][0]), top + 10, pdf.regular, 9, MUTED, groups[g][1]);
			pdf.rule(x0 + 2, x1 - 2, top + 4, LINE, 0.6f);
		}

		// Day labels thinned to fit: every k-th, so that a label (about 50 pt) never meets the next one.
		int every = Math.max(1, (int) Math.ceil(54 / step));
		for (int i = 0; i < ordered.size(); i++) {
			Day d = ordered.get(i);
			float cx = left + (slot(i, fault.size(), gap) + 0.5f) * step;
			if (d.actualKwh() != null) {
				float h = (float) yOf.applyAsDouble(d.actualKwh().doubleValue()) - base;
				Color fill = d.complete() ? SERIES : SERIES_INCOMPLETE; // PDF fills take no alpha: a mixed tint
				pdf.column(cx - bar / 2, base, bar, h, fill);
			}
			if (d.expectedKwh() != null) {
				float ey = (float) yOf.applyAsDouble(d.expectedKwh().doubleValue());
				pdf.line(cx - bar / 2 - 3, ey, cx + bar / 2 + 3, ey, Color.WHITE, 4.5f);
				pdf.line(cx - bar / 2 - 3, ey, cx + bar / 2 + 3, ey, MUTED, 1.8f);
			}
			if (i % every == 0) {
				pdf.textCentre(cx, base - 12, pdf.regular, 7.5f, MUTED, d.date().format(WEEKDAY));
			}
		}
		pdf.y = base - 18;
	}

	private static int slot(int i, int faultDays, int gap) {
		return i < faultDays ? i : i + gap;
	}

	static double niceStep(double raw) {
		if (raw <= 0) {
			return 1;
		}
		double magnitude = Math.pow(10, Math.floor(Math.log10(raw)));
		for (double f : new double[] { 1, 2, 2.5, 5, 10 }) {
			if (raw <= f * magnitude) {
				return f * magnitude;
			}
		}
		return 10 * magnitude;
	}

	private void table(PdfCanvas pdf, List<Day> days) {
		float[] right = { 0, 0, 290, 375, 430, PdfCanvas.width() };
		String[] heads = { "Day", "Period", "Actual", "Normal baseline", "Excess", "Avoided" };
		float row = 16;
		Runnable header = () -> {
			pdf.ensure(row * 2);
			pdf.y -= row;
			for (int i = 0; i < heads.length; i++) {
				if (i < 2) {
					pdf.text(MARGIN + (i == 0 ? 0 : 90), pdf.y, pdf.regular, 8.5f, MUTED, heads[i]);
				}
				else {
					pdf.textRight(MARGIN + right[i], pdf.y, pdf.regular, 8.5f, MUTED, heads[i]);
				}
			}
			pdf.rule(MARGIN, MARGIN + PdfCanvas.width(), pdf.y - 5, LINE, 0.6f);
		};
		header.run();
		for (Day d : days.stream().sorted(java.util.Comparator.comparing(Day::date)).toList()) {
			if (pdf.y - row < PdfCanvas.BOTTOM) {
				pdf.newPage();
				header.run();
			}
			pdf.y -= row;
			pdf.text(MARGIN, pdf.y, pdf.regular, 9.5f, INK, d.date().format(WEEKDAY) + " " + d.date().getYear());
			pdf.text(MARGIN + 90, pdf.y, pdf.regular, 9.5f, INK,
					("FAULT".equals(d.period()) ? "Before the fix" : "After the fix") + (d.complete() ? "" : " (incomplete)"));
			BigDecimal[] values = { d.actualKwh(), d.expectedKwh(), d.excessKwh(), d.avoidedKwh() };
			for (int i = 0; i < values.length; i++) {
				pdf.textRight(MARGIN + right[i + 2], pdf.y, pdf.regular, 9.5f, INK,
						values[i] == null ? "—" : precise(values[i]));
			}
			pdf.rule(MARGIN, MARGIN + PdfCanvas.width(), pdf.y - 5, GRID, 0.5f);
		}
		pdf.y -= 6;
	}

	private void method(PdfCanvas pdf, Result r) {
		float w = PdfCanvas.width();
		List<String> paragraphs = new ArrayList<>();
		String fit = r.cvRmse() == null ? ""
				: " It fits that history with a CV(RMSE) of " + percent(r.cvRmse())
						+ (r.nmbe() == null ? "" : " and an NMBE of " + percent(r.nmbe())) + ".";
		paragraphs.add("The normal baseline is what the building uses without the fault: a time-of-week and temperature "
				+ "model (TOWT) fitted on " + (r.baselineFrom() == null ? "the weeks before the fault"
						: day(r.baselineFrom()) + " to " + day(r.baselineTo()) + ", before the fault")
				+ (Boolean.TRUE.equals(r.weatherAdjusted()) ? ", and adjusted for the weather of each day" : "") + "." + fit);
		paragraphs.add("Each day's excess is its actual consumption minus that baseline. The fix is judged on the "
				+ "reporting period's days: recovered when they fall within the baseline's normal band and the remaining "
				+ "excess is small"
				+ (r.bandShare() == null ? "" : " (" + percent(r.bandShare()) + " of them fell within the band here)")
				+ "; partly recovered when the excess has at least halved.");
		switch (String.valueOf(r.savingsStatus())) {
			case "ESTIMATED" -> paragraphs.add("The saving is estimated: the fault was seen on enough days, over at "
					+ "least two weeks, to put a 90 % interval around it. The interval is calibrated on held-out "
					+ "simulated cases; it describes how often such intervals hold over many cases, not a probability "
					+ "for this one.");
			case "INDICATIVE" -> paragraphs.add("The saving is indicative: the fault was seen on only "
					+ (r.faultDaysUsed() == null ? "a few" : r.faultDaysUsed()) + " days, too few to claim an "
					+ "interval. Read it as an order of magnitude, kept apart from estimated savings.");
			default -> paragraphs.add(NO_SAVING.getOrDefault(String.valueOf(r.savingsReason()),
					"No saving is reported: it couldn't be estimated."));
		}
		if (r.annualKwh() != null) {
			paragraphs.add("The yearly figures assume the fault would have recurred on every affected day of the year "
					+ "after the reporting period" + (r.affectedDaysPerYear() == null ? ""
							: " (" + r.affectedDaysPerYear() + " days on the organisation's calendar)")
					+ ", priced at the day rate and emission factor in force at the end of the reporting period.");
		}
		if (Boolean.TRUE.equals(r.lowConfidence())) {
			paragraphs.add("Caution: the baseline fits this building's history poorly, so treat these figures with care.");
		}
		for (String p : paragraphs) {
			pdf.paragraph(MARGIN, w, pdf.regular, 10, INK, p);
			pdf.y -= 6;
		}
	}

	// --- formatting ----------------------------------------------------------------------------------

	private static String day(LocalDate d) {
		return d == null ? "" : d.format(DAY);
	}

	private static String at(Instant i) {
		return i == null ? "" : i.atZone(DUBLIN).format(AT);
	}

	private static String number(BigDecimal v) {
		NumberFormat f = NumberFormat.getIntegerInstance(IE);
		return minus(f.format(v.setScale(0, RoundingMode.HALF_UP)));
	}

	/** A typographic minus, not a hyphen: "−0.5". */
	private static String minus(String formatted) {
		return formatted.startsWith("-") ? "−" + formatted.substring(1) : formatted;
	}

	private static String kwh(BigDecimal v) {
		return v == null ? "—" : number(v) + " kWh";
	}

	/** Small values keep a decimal: "60.5", "1,284". */
	private static String precise(BigDecimal v) {
		if (v.abs().compareTo(BigDecimal.valueOf(100)) >= 0) {
			return number(v);
		}
		NumberFormat f = NumberFormat.getNumberInstance(IE);
		f.setMinimumFractionDigits(1);
		f.setMaximumFractionDigits(1);
		return minus(f.format(v));
	}

	private static String eur(BigDecimal v) {
		NumberFormat f = NumberFormat.getCurrencyInstance(IE);
		f.setMaximumFractionDigits(0);
		return f.format(v.setScale(0, RoundingMode.HALF_UP));
	}

	private static String percent(BigDecimal share) {
		return minus(share.multiply(BigDecimal.valueOf(100)).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros()
			.toPlainString()) + " %";
	}

	private static String sentence(String code) {
		if (code == null || code.isEmpty()) {
			return "";
		}
		String s = code.toLowerCase(IE).replace('_', ' ');
		return Character.toUpperCase(s.charAt(0)) + s.substring(1);
	}
}
