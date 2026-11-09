package io.github.cgsaxto.energyops.shared.time;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneRules;
import java.util.List;

/**
 * DST-aware conversions between Irish wall-clock time and instants.
 *
 * <p>Rule of thumb used throughout the code base: <strong>convert to an instant first, then do
 * arithmetic</strong>. Subtracting minutes from a local time can step into the spring gap or the repeated
 * autumn hour (ADR-0019).
 */
public final class DublinTime {

	public static final ZoneId ZONE = ZoneId.of("Europe/Dublin");

	private static final ZoneRules RULES = ZONE.getRules();

	private DublinTime() {
	}

	/** Resolves a wall time without guessing: unique, ambiguous (autumn) or nonexistent (spring). */
	public static LocalTimeResolution resolve(LocalDateTime wallTime) {
		List<ZoneOffset> offsets = RULES.getValidOffsets(wallTime);
		return switch (offsets.size()) {
			case 1 -> new LocalTimeResolution.Unique(wallTime.toInstant(offsets.getFirst()));
			case 0 -> new LocalTimeResolution.Nonexistent(wallTime);
			default -> new LocalTimeResolution.Ambiguous(wallTime, List.copyOf(offsets));
		};
	}

	/** The local (Irish) calendar date an instant falls on. */
	public static LocalDate localDate(Instant instant) {
		return LocalDate.ofInstant(instant, ZONE);
	}

	/** Start of the local day, as an instant. */
	public static Instant startOfDay(LocalDate date) {
		return date.atStartOfDay(ZONE).toInstant();
	}

	/** Real length of a local day: 23, 24 or 25 hours. */
	public static Duration lengthOfDay(LocalDate date) {
		return Duration.between(startOfDay(date), startOfDay(date.plusDays(1)));
	}

	/** Number of intervals of the given length in a local day, e.g. 46, 48 or 50 for 30 minutes. */
	public static int intervalsInDay(LocalDate date, Duration interval) {
		Duration day = lengthOfDay(date);
		if (day.toNanos() % interval.toNanos() != 0) {
			throw new IllegalArgumentException(interval + " does not divide the day " + date);
		}
		return Math.toIntExact(day.dividedBy(interval));
	}
}
