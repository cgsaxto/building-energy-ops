package io.github.cgsaxto.energyops.ingestion.domain;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import io.github.cgsaxto.energyops.shared.time.DublinTime;

/**
 * Builds synthetic HDF files shaped like the real exports in docs/hdf-sample-check.md: reverse-
 * chronological rows, an export row before each import row, end-of-interval wall times without offset.
 * The values are deterministic, so tests can compute expected kWh. No real data is used.
 */
public final class SyntheticHdf {

	public static final String HEADER = "MPRN,Read Value,Read Type,Read Date and End Time";

	public static final String HEADER_WITH_SERIAL = "MPRN,Meter Serial Number,Read Value,Read Type,Read Date and End Time";

	public static final String MPRN = "10000000001";

	private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("dd-MM-uuuu HH:mm");

	private SyntheticHdf() {
	}

	/** Data lines (no header) for whole local days, newest first, import + export per interval. */
	public static List<String> lines(String mprn, LocalDate firstDay, LocalDate lastDay, String unit, boolean withExport) {
		Instant from = DublinTime.startOfDay(firstDay);
		Instant to = DublinTime.startOfDay(lastDay.plusDays(1));
		List<String> lines = new ArrayList<>();
		for (Instant end = to; end.isAfter(from); end = end.minus(Duration.ofMinutes(30))) {
			String wall = WALL.format(end.atZone(DublinTime.ZONE));
			if (withExport) {
				lines.add(mprn + ",0.000,Active Export Interval (" + unit + ")," + wall);
			}
			lines.add(mprn + "," + importValue(end.minus(Duration.ofMinutes(30))).toPlainString()
					+ ",Active Import Interval (" + unit + ")," + wall);
		}
		return lines;
	}

	public static List<String> importOnly(LocalDate day) {
		return lines(MPRN, day, day, "kW", false);
	}

	public static String file(List<String> dataLines) {
		return file(HEADER, dataLines);
	}

	public static String file(String header, List<String> dataLines) {
		return header + "\n" + String.join("\n", dataLines) + "\n";
	}

	/** Deterministic value for the interval starting at {@code start}: 1.000 to 1.900. */
	public static BigDecimal importValue(Instant start) {
		long halfHours = start.getEpochSecond() / 1800;
		return new BigDecimal("1.000").add(BigDecimal.valueOf(halfHours % 10, 1));
	}
}
