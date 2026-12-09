package io.github.cgsaxto.energyops.ingestion.domain;

import java.util.regex.Pattern;

/**
 * Spanish electricity supply-point identifier (<em>Código Universal de Punto de Suministro</em>, CNMC / Datadis).
 *
 * <p>Format: {@code ES} + 4-digit distributor code + 12-digit supply point number + 2 modulo-529 control
 * letters + optional 2-character border/point suffix (e.g. {@code 0F}, {@code 1P}), totalling 20 or 22
 * characters. Control letters follow the official Spanish 23-letter alphabet ({@value #CONTROL_ALPHABET}):
 * {@code R = digits16 % 529}, first letter {@code R / 23}, second letter {@code R % 23}.
 */
public record Cups(String value) {

	private static final Pattern FORMAT = Pattern.compile("^ES\\d{16}[A-Z]{2}([0-9][A-Z])?$");

	private static final String CONTROL_ALPHABET = "TRWAGMYFPDXBNJZSQVHLCKE";

	private static final int MODULUS = CONTROL_ALPHABET.length() * CONTROL_ALPHABET.length(); // 529

	public Cups {
		if (!isValid(value)) {
			throw new IllegalArgumentException("CUPS must be a valid 20- or 22-character Spanish CUPS with valid Mod-529 check letters");
		}
	}

	/** Computes the official 2-letter Spanish CUPS Mod-529 control code for a 16-digit distributor + point string. */
	public static String computeControlLetters(String sixteenDigits) {
		if (sixteenDigits == null || !sixteenDigits.matches("\\d{16}")) {
			throw new IllegalArgumentException("Expected exactly 16 digits for CUPS control-letter calculation");
		}
		long numeric = Long.parseLong(sixteenDigits);
		int remainder = (int) (numeric % MODULUS);
		char first = CONTROL_ALPHABET.charAt(remainder / CONTROL_ALPHABET.length());
		char second = CONTROL_ALPHABET.charAt(remainder % CONTROL_ALPHABET.length());
		return "" + first + second;
	}

	public static boolean isValid(String candidate) {
		if (candidate == null || !FORMAT.matcher(candidate).matches()) {
			return false;
		}
		String expected = computeControlLetters(candidate.substring(2, 18));
		return candidate.regionMatches(18, expected, 0, 2);
	}

	/** The 4-digit Spanish DSO code (e.g. {@code 0021} i-DE, {@code 0031} e-distribución, {@code 0022} UFD). */
	public String distributorCode() {
		return value.substring(2, 6);
	}

	/** The canonical 20-character CUPS without the optional 2-character suffix. */
	public String base20() {
		return value.substring(0, 20);
	}

	@Override
	public String toString() {
		return value;
	}
}
