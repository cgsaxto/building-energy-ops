package io.github.cgsaxto.energyops.shared.time;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** Result of resolving an Irish wall-clock time; callers must handle all three cases. */
public sealed interface LocalTimeResolution {

	/** The wall time maps to exactly one instant. */
	record Unique(Instant instant) implements LocalTimeResolution {
	}

	/** The wall time occurs twice (autumn clock change); the offsets are in chronological order. */
	record Ambiguous(LocalDateTime wallTime, List<ZoneOffset> offsets) implements LocalTimeResolution {
	}

	/** The wall time never occurs (spring clock change gap). */
	record Nonexistent(LocalDateTime wallTime) implements LocalTimeResolution {
	}
}
