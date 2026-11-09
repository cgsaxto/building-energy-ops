package io.github.cgsaxto.energyops.ingestion.domain;

import java.util.regex.Pattern;

/** Meter Point Reference Number: the 11-digit identifier of an Irish electricity connection. */
public record Mprn(String value) {

	private static final Pattern FORMAT = Pattern.compile("\\d{11}");

	public Mprn {
		if (value == null || !FORMAT.matcher(value).matches()) {
			throw new IllegalArgumentException("MPRN must be 11 digits");
		}
	}

	public static boolean isValid(String candidate) {
		return candidate != null && FORMAT.matcher(candidate).matches();
	}

	@Override
	public String toString() {
		return value;
	}
}
